package io.paradaux.treasury.services;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.google.inject.util.Modules;
import io.paradaux.treasury.guice.DatabaseModule;
import io.paradaux.treasury.internal.model.config.BalanceTaxConfiguration;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import io.paradaux.treasury.testsupport.TestServicesModule;
import java.math.BigDecimal;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Balance tax with {@code tax.balance.max-proration-weeks} set (ADT-243). */
class BalanceTaxMaxProrationIT extends IntegrationTestBase {

    private static final long ONE_WEEK_SECS = 7L * 24 * 3600;
    private static final long T0 = 1_700_000_000L;

    private LedgerService ledgerService;
    private AccountService accountService;
    private BalanceTaxService balanceTaxService;
    private PlayerDirectoryService directory;

    @BeforeEach
    void wire() {
        this.injector = Guice.createInjector(
                new DatabaseModule(this.dataSource),
                Modules.override(new TestServicesModule()).with(new FourWeekLimit()));
        ledgerService = injector.getInstance(LedgerService.class);
        accountService = injector.getInstance(AccountService.class);
        balanceTaxService = injector.getInstance(BalanceTaxService.class);
        directory = injector.getInstance(PlayerDirectoryService.class);
        ledgerService.bootstrapGovernmentAccounts();
    }

    private void login(UUID player, long epochSeconds) {
        Long previous = directory.recordLogin(player, "P" + player.toString().substring(0, 8), epochSeconds);
        balanceTaxService.collect(player, previous, epochSeconds);
    }

    private UUID playerWith(String balance) {
        UUID player = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);
        ledgerService.adminSet(player, new BigDecimal(balance), "setup", UUID.randomUUID());
        login(player, T0);
        return player;
    }

    @Test
    void sixtyWeekGap_chargesTheCappedWindow() {
        UUID player = playerWith("100000.00");

        login(player, T0 + 60 * ONE_WEEK_SECS);

        // 4 weeks at 1 %: 100 000 x 0.01 x 4 = 4 000.00
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("96000.00");
    }

    @Test
    void gapExactlyAtTheLimit_chargesTheFullWindow() {
        UUID player = playerWith("100000.00");

        login(player, T0 + 4 * ONE_WEEK_SECS);

        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("96000.00");
    }

    @Test
    void gapBelowTheLimit_isProratedAsBefore() {
        UUID player = playerWith("100000.00");

        login(player, T0 + 2 * ONE_WEEK_SECS);

        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("98000.00");
    }

    @Test
    void chargeLargerThanTheBalance_takesTheBalanceNotNothing() {
        // A 1000 % weekly rate makes even one capped window exceed the balance.
        this.injector = Guice.createInjector(
                new DatabaseModule(this.dataSource),
                Modules.override(new TestServicesModule()).with(new HugeRate()));
        ledgerService = injector.getInstance(LedgerService.class);
        accountService = injector.getInstance(AccountService.class);
        balanceTaxService = injector.getInstance(BalanceTaxService.class);
        directory = injector.getInstance(PlayerDirectoryService.class);
        ledgerService.bootstrapGovernmentAccounts();
        UUID player = playerWith("100000.00");

        login(player, T0 + 60 * ONE_WEEK_SECS);

        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("0.00");
    }

    private static NavigableMap<BigDecimal, BigDecimal> brackets(String rate) {
        NavigableMap<BigDecimal, BigDecimal> brackets = new TreeMap<>();
        brackets.put(new BigDecimal("0.00"), BigDecimal.ZERO);
        brackets.put(new BigDecimal("100000.00"), new BigDecimal(rate));
        return brackets;
    }

    static class FourWeekLimit extends AbstractModule {
        @Provides
        @Singleton
        BalanceTaxConfiguration config() {
            return BalanceTaxConfiguration.forTesting(true, "DCGovernment", brackets("0.01"), 4);
        }
    }

    static class HugeRate extends AbstractModule {
        @Provides
        @Singleton
        BalanceTaxConfiguration config() {
            return BalanceTaxConfiguration.forTesting(true, "DCGovernment", brackets("1"), 4);
        }
    }
}
