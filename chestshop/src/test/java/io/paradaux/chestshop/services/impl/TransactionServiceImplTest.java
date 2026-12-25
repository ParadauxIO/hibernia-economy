package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.services.MarketSyncService;
import io.paradaux.chestshop.services.MetricsService;
import io.paradaux.chestshop.services.PostTradeReactions;
import io.paradaux.chestshop.services.SettledPurchasePublisher;
import io.paradaux.chestshop.services.StockCounterService;
import io.paradaux.chestshop.services.TradeContextFactory;
import io.paradaux.chestshop.services.TradeSettlement;
import io.paradaux.chestshop.services.TradeValidator;
import java.util.UUID;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Pass-through coverage for {@link TransactionServiceImpl}: {@code prepare} and
 * {@code clearNotificationCooldowns} delegate to their collaborators. The staged trade pipeline
 * ({@code submit}, {@code validateStaged}, the post-trade reactions) is covered by
 * {@code StagedTradeTest}. Every collaborator is a Mockito mock; the economy is a
 * {@link FakeEconomy} hand-double (mocking {@code EconomyService} loads Treasury types absent from
 * the test runtime).
 */
class TransactionServiceImplTest {

    private TradeContextFactory contextFactory;
    private TradeValidator validator;
    private TradeSettlement settlement;
    private PostTradeReactions postTrade;
    private FakeEconomy economy;
    private StockCounterService stockCounter;
    private MarketSyncService market;
    private MetricsService metrics;
    private SettledPurchasePublisher purchases;

    private TransactionServiceImpl service;

    @BeforeEach
    void setUp() {
        contextFactory = mock(TradeContextFactory.class);
        validator = mock(TradeValidator.class);
        settlement = mock(TradeSettlement.class);
        postTrade = mock(PostTradeReactions.class);
        economy = new FakeEconomy();
        stockCounter = mock(StockCounterService.class);
        market = mock(MarketSyncService.class);
        metrics = mock(MetricsService.class);
        purchases = mock(SettledPurchasePublisher.class);

        service = new TransactionServiceImpl(
                contextFactory,
                validator,
                settlement,
                postTrade,
                economy,
                stockCounter,
                market,
                metrics,
                purchases,
                io.paradaux.chestshop.support.ManualTradeScheduler.inline(),
                mock(io.paradaux.hibernia.framework.i18n.Message.class),
                mock(TradeRecoveryService.class));
    }

    // ═══════════════════════════ delegating methods ═══════════════════════════

    @Test
    void prepare_delegatesToContextFactory() {
        Sign s = mock(Sign.class);
        Player p = mock(Player.class);
        PendingTransaction expected = mock(PendingTransaction.class);
        lenient().when(contextFactory.prepare(s, p, Action.RIGHT_CLICK_BLOCK)).thenReturn(expected);

        assertThat(service.prepare(s, p, Action.RIGHT_CLICK_BLOCK)).isSameAs(expected);
        verify(contextFactory).prepare(s, p, Action.RIGHT_CLICK_BLOCK);
    }

    @Test
    void clearNotificationCooldowns_delegatesToValidator() {
        UUID id = UUID.randomUUID();
        service.clearNotificationCooldowns(id);
        verify(validator).clearNotificationCooldowns(id);
    }

    /**
     * Hand-written {@link io.paradaux.chestshop.services.EconomyService} double. It can't be a
     * Mockito mock: the interface's {@code bind(TreasuryApi, int, TaxApi)} forces ByteBuddy to load
     * Treasury API types that are deliberately absent from the test runtime. A concrete empty
     * {@code bind} body avoids that. Declared {@code private} so the JUnit Platform discovery scan
     * (which calls {@code getMethods()} on non-private test-source classes) skips it before it would
     * hit the same missing-type resolution. Behaviour is driven through public fields.
     */
    private static final class FakeEconomy implements io.paradaux.chestshop.services.EconomyService {
        boolean ownerEconomicallyActive = true;
        java.util.function.BiPredicate<java.util.UUID, java.math.BigDecimal> hasFunds = (u, a) -> true;
        java.util.function.Function<java.util.UUID, java.math.BigDecimal> balance = u -> java.math.BigDecimal.ZERO;
        boolean hasAccount = true;
        boolean settleResult = true;

        @Override
        public void bind(
                io.paradaux.treasury.api.TreasuryApi treasury,
                int systemAccountId,
                io.paradaux.treasury.api.TaxApi taxApi) {
            /* unused headless */
        }

        @Override
        public String format(java.math.BigDecimal amount) {
            return amount.toPlainString();
        }

        @Override
        public boolean isOwnerEconomicallyActive(boolean unlimitedOwner) {
            return ownerEconomicallyActive;
        }

        @Override
        public boolean deposit(java.util.UUID target, java.math.BigDecimal amount, org.bukkit.World world) {
            return true;
        }

        @Override
        public boolean withdraw(java.util.UUID target, java.math.BigDecimal amount, org.bukkit.World world) {
            return true;
        }

        @Override
        public boolean hasFunds(java.util.UUID account, java.math.BigDecimal amount) {
            return hasFunds.test(account, amount);
        }

        @Override
        public java.math.BigDecimal getBalance(java.util.UUID account) {
            return balance.apply(account);
        }

        @Override
        public boolean hasAccount(java.util.UUID account) {
            return hasAccount;
        }

        @Override
        public io.paradaux.chestshop.services.EconomyService.SettleResult settle(
                java.math.BigDecimal amount,
                org.bukkit.entity.Player initiator,
                java.util.UUID partner,
                io.paradaux.chestshop.model.Transaction txn) {
            return settleResult
                    ? io.paradaux.chestshop.services.EconomyService.SettleResult.SETTLED
                    : io.paradaux.chestshop.services.EconomyService.SettleResult.REFUSED;
        }

        @Override
        public void migrateLegacyBusinessSign(io.paradaux.chestshop.model.Transaction event) {}
    }
}
