package io.paradaux.treasury.services.impl;

import com.google.inject.Inject;
import io.paradaux.treasury.api.TaxApi;
import io.paradaux.treasury.internal.model.config.BalanceTaxConfiguration;
import io.paradaux.treasury.internal.utils.Money;
import io.paradaux.treasury.internal.utils.TreasuryConstants;
import io.paradaux.treasury.mappers.AccountMapper;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountBalance;
import io.paradaux.treasury.model.tax.TaxCollection;
import io.paradaux.treasury.model.tax.TaxResult;
import io.paradaux.treasury.services.BalanceTaxService;
import io.paradaux.treasury.utils.Idempotency;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.mybatis.guice.transactional.Transactional;

/**
 * Default {@link BalanceTaxService}: computes and collects the prorated personal
 * balance tax owed since a player's previous login. See {@link BalanceTaxService}
 * for the tax formula and the login-clock ownership contract.
 */
@Slf4j
public class BalanceTaxServiceImpl implements BalanceTaxService {

    /** Seconds in one week, used for proration. */
    private static final long SECONDS_PER_WEEK_LONG = 7L * 24 * 3600;

    private static final BigDecimal SECONDS_PER_WEEK = BigDecimal.valueOf(SECONDS_PER_WEEK_LONG);

    private final BalanceTaxConfiguration config;
    private final TaxApi taxApi;
    private final AccountMapper accountMapper;

    /** Lazily cached destination account ID. */
    private Destination destinationAccountId;

    private record Destination(String name, int id) {}

    @Inject
    public BalanceTaxServiceImpl(BalanceTaxConfiguration config, TaxApi taxApi, AccountMapper accountMapper) {
        this.config = config;
        this.taxApi = taxApi;
        this.accountMapper = accountMapper;
    }

    @Override
    @Transactional
    public void collect(@NotNull UUID playerUuid, Long previousLoginEpoch, long loginEpochSecs) {
        BalanceTaxConfiguration.Snapshot config = this.config.snapshot();
        if (!config.isEnabled()) return;
        if (previousLoginEpoch == null) {
            // First ever login — nothing to prorate against.
            return;
        }

        long secondsElapsed = loginEpochSecs - previousLoginEpoch;
        if (secondsElapsed <= 0) {
            // Clock skew or same-second reconnect — skip.
            return;
        }

        // 3. Resolve personal account.
        Integer accountId = accountMapper.findPersonalAccountId(playerUuid);
        if (accountId == null) {
            // Account hasn't been created yet (will be created by FirstPlayerJoinEvent).
            return;
        }

        // 4. Read current balance (pre-login snapshot is the taxable amount).
        AccountBalance ab = accountMapper.readBalance(accountId);
        if (ab == null) {
            return;
        }
        BigDecimal balance = ab.getBalance();
        if (balance == null || balance.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }

        // 5. Determine bracket rate.
        var bracket = config.getBrackets().bracketAt(balance);
        if (bracket == null) return;
        BigDecimal weeklyRate = bracket.rate();
        if (weeklyRate.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }

        // 6. Prorate over the elapsed period.
        long chargedSeconds = secondsElapsed;
        long maxWeeks = config.maxProrationWeeks();
        if (maxWeeks > 0) {
            if (maxWeeks <= Long.MAX_VALUE / SECONDS_PER_WEEK_LONG) {
                chargedSeconds = Math.min(secondsElapsed, maxWeeks * SECONDS_PER_WEEK_LONG);
            }
        }
        BigDecimal proration = BigDecimal.valueOf(chargedSeconds).divide(SECONDS_PER_WEEK, 10, RoundingMode.HALF_EVEN);

        BigDecimal taxAmount = balance.multiply(weeklyRate).multiply(proration).setScale(2, RoundingMode.HALF_EVEN);
        if (maxWeeks > 0 && taxAmount.compareTo(balance) > 0) {
            taxAmount = balance;
        }

        if (taxAmount.compareTo(Money.MINIMUM_AMOUNT) < 0) {
            return;
        }

        // 7. Build and collect. Dedup key = sha256("balance-tax:{uuid}:{loginEpoch}").
        byte[] dedupKey = Idempotency.sha256("balance-tax:" + playerUuid + ":" + loginEpochSecs);
        int destId = resolveDestinationAccountId(config.getGovernmentAccount());

        TaxCollection collection = TaxCollection.toAccount(
                        accountId,
                        destId,
                        taxAmount,
                        "personal-balance-tax",
                        "Personal balance tax (" + formatPeriod(chargedSeconds) + " @ "
                                + weeklyRate
                                        .multiply(BigDecimal.valueOf(100))
                                        .stripTrailingZeros()
                                        .toPlainString() + "%/wk)" + bracket.ledgerTag(),
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        "treasury",
                        dedupKey)
                .withBracketKey(bracket.key());

        TaxResult result = taxApi.collectTax(collection);

        if (result instanceof TaxResult.Collected c) {
            log.debug(
                    "Personal balance tax ${} collected from {} (txn {}, period {})",
                    c.amountCharged(),
                    playerUuid,
                    c.txnId(),
                    formatPeriod(chargedSeconds));
        } else if (result instanceof TaxResult.Skipped s) {
            log.debug(
                    "Personal balance tax skipped for {} (period {}): {}",
                    playerUuid,
                    formatPeriod(secondsElapsed),
                    s.reason());
        } else if (result instanceof TaxResult.Failed f) {
            log.warn(
                    "Personal balance tax collection failed for {} (amount=${}, period={}): {}",
                    playerUuid,
                    taxAmount,
                    formatPeriod(secondsElapsed),
                    f.errorMessage());
        }
    }

    // ---- Helpers ----

    private synchronized int resolveDestinationAccountId(String accountName) {
        if (destinationAccountId == null || !destinationAccountId.name().equals(accountName)) {
            Account account = accountMapper.findActiveGovernmentAccountByName(accountName);
            if (account != null) {
                destinationAccountId = new Destination(accountName, account.getAccountId());
            } else {
                log.warn("Tax government account '{}' not found — routing to default tax account", accountName);
                destinationAccountId = new Destination(accountName, taxApi.getDefaultTaxAccountId());
            }
        }
        return destinationAccountId.id();
    }

    /** Formats an elapsed-seconds value as "Xd Yh" for ledger descriptions. */
    private static String formatPeriod(long seconds) {
        long days = seconds / 86400;
        long hours = (seconds % 86400) / 3600;
        if (days > 0) {
            return days + "d " + hours + "h";
        }
        long mins = (seconds % 3600) / 60;
        return hours + "h " + mins + "m";
    }
}
