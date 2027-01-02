package io.paradaux.treasury.internal.api;

import com.google.inject.Inject;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.api.TaxApi;
import io.paradaux.treasury.internal.model.config.GovernmentConfiguration;
import io.paradaux.treasury.internal.model.config.SourceIncomeTaxConfiguration;
import io.paradaux.treasury.internal.model.config.TaxCycleConfiguration;
import io.paradaux.treasury.internal.utils.AccountFactory;
import io.paradaux.treasury.internal.utils.Money;
import io.paradaux.treasury.internal.utils.TreasuryConstants;
import io.paradaux.treasury.mappers.AccountMapper;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.TransferRequest;
import io.paradaux.treasury.model.tax.TaxCollection;
import io.paradaux.treasury.model.tax.TaxCycleType;
import io.paradaux.treasury.model.tax.TaxResult;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.EconomyNotifier;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.services.TaxCycleRegistry;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Production implementation of {@link TaxApi}.
 *
 * <p>All money movement delegates to {@link LedgerService#transfer} so every tax
 * collection appears in the double-entry audit trail automatically. Cycle-related
 * state (next-fire times, registered participants, the active accumulator session)
 * lives on {@link TaxCycleRegistry}; this class only handles collection.
 */
@Slf4j
public class TaxApiImpl implements TaxApi {

    /** Release flag: record each collected tax in {@code ledger_txn_tax} (ADT-248). */
    public static final String RECORD_TAX_FLAG = "treasury.tax_side_table";

    private final LedgerService ledgerService;
    private final AccountMapper accountMapper;
    private final AccountService accountService;
    private final GovernmentConfiguration govConfig;
    private final TaxCycleConfiguration cycleConfig;
    private final SourceIncomeTaxConfiguration sourceIncomeTaxConfig;
    private final TaxCycleRegistry cycleRegistry;
    private final EconomyNotifier notifier;
    private final FeatureFlagApi flags;

    /** Lazily resolved and cached ID of the default tax-collection account. */
    private volatile Integer defaultTaxAccountId;

    /** Lazily resolved and cached ID of the source income tax destination account. */
    private Destination sourceIncomeTaxAccountId;

    private record Destination(String name, int id) {}

    @Inject
    public TaxApiImpl(
            LedgerService ledgerService,
            AccountMapper accountMapper,
            AccountService accountService,
            GovernmentConfiguration govConfig,
            TaxCycleConfiguration cycleConfig,
            SourceIncomeTaxConfiguration sourceIncomeTaxConfig,
            TaxCycleRegistry cycleRegistry,
            EconomyNotifier notifier,
            FeatureFlagApi flags) {
        this.ledgerService = ledgerService;
        this.accountMapper = accountMapper;
        this.accountService = accountService;
        this.govConfig = govConfig;
        this.cycleConfig = cycleConfig;
        this.sourceIncomeTaxConfig = sourceIncomeTaxConfig;
        this.cycleRegistry = cycleRegistry;
        this.notifier = notifier;
        this.flags = flags;
    }

    // ---- Core collection ----

    @Override
    public TaxResult collectTax(TaxCollection collection) {
        BigDecimal amount = collection.amount();

        if (amount == null || amount.compareTo(Money.MINIMUM_AMOUNT) < 0) {
            cycleRegistry.recordSkipped();
            return new TaxResult.Skipped("Amount " + amount + " is below the $0.01 minimum");
        }

        int destinationId = resolveDestination(collection.destinationAccountId());

        LedgerService.TransferResult transfer;
        try {
            TransferRequest request = new TransferRequest(
                    collection.sourceAccountId(),
                    destinationId,
                    amount,
                    collection.description(),
                    collection.initiator(),
                    null,
                    collection.pluginSystem(),
                    collection.dedupKey());
            String taxKind = flags.isEnabled(RECORD_TAX_FLAG) ? taxKindOf(collection) : null;
            transfer = taxKind != null
                    ? ledgerService.transferTaxChecked(request, taxKind, collection.bracketKey())
                    : ledgerService.transferChecked(request);
        } catch (Exception e) {
            log.warn(
                    "Tax collection failed: type={} src={} amount={} reason={}",
                    collection.taxType(),
                    collection.sourceAccountId(),
                    amount,
                    e.getMessage(),
                    e);
            cycleRegistry.recordFailed();
            return new TaxResult.Failed(e.getMessage() != null ? e.getMessage() : "Transfer failed");
        }

        // The transfer has committed. Counting and notifying run outside the money
        // try so a failure here can never turn a collected tax into a Failed result.
        long txnId = transfer.txnId();
        TaxResult result = new TaxResult.Collected(txnId, amount, destinationId);
        if (!transfer.created()) {
            // A replay of an already-collected tax (same dedup key): report the
            // original txn, but don't count or notify it a second time (PAR-325).
            log.debug("Tax collection deduplicated onto existing txn={}", txnId);
            return result;
        }
        try {
            cycleRegistry.recordCollected(destinationId, collection.taxType(), amount);
        } catch (RuntimeException e) {
            log.warn("Could not record collected tax in the cycle report: txn={}", txnId, e);
        }
        try {
            notifier.notifyTaxCollected(collection.sourceAccountId(), collection.taxType(), amount);
        } catch (RuntimeException e) {
            log.warn("Could not send tax collected notice: txn={}", txnId, e);
        }
        log.debug(
                "Tax collected: type={} amount={} src={} dest={} txn={}",
                collection.taxType(),
                amount,
                collection.sourceAccountId(),
                destinationId,
                txnId);
        return result;
    }

    @Override
    public List<TaxResult> collectBatch(List<TaxCollection> collections) {
        List<TaxResult> results = new ArrayList<>(collections.size());
        for (TaxCollection collection : collections) {
            results.add(collectTax(collection));
        }
        return results;
    }

    // ---- Rate-based convenience ----

    @Override
    public TaxResult collectRateTax(
            int sourceAccountId,
            int destinationAccountId,
            BigDecimal transactionAmount,
            BigDecimal rate,
            String taxType,
            String description,
            UUID initiator,
            @Nullable String pluginSystem,
            byte @Nullable [] dedupKey) {
        BigDecimal tax = TaxApi.computeTax(transactionAmount, rate);
        if (tax.compareTo(Money.MINIMUM_AMOUNT) < 0) {
            return new TaxResult.Skipped("Computed tax " + tax + " is below the $0.01 minimum (rate=" + rate + ", base="
                    + transactionAmount + ")");
        }
        return collectTax(TaxCollection.toAccount(
                sourceAccountId, destinationAccountId, tax, taxType, description, initiator, pluginSystem, dedupKey));
    }

    @Override
    public TaxResult collectRateTax(
            int sourceAccountId,
            BigDecimal transactionAmount,
            BigDecimal rate,
            String taxType,
            String description,
            UUID initiator,
            @Nullable String pluginSystem,
            byte @Nullable [] dedupKey) {
        BigDecimal tax = TaxApi.computeTax(transactionAmount, rate);
        if (tax.compareTo(Money.MINIMUM_AMOUNT) < 0) {
            return new TaxResult.Skipped("Computed tax " + tax + " is below the $0.01 minimum (rate=" + rate + ", base="
                    + transactionAmount + ")");
        }
        return collectTax(TaxCollection.toDefaultAccount(
                sourceAccountId, tax, taxType, description, initiator, pluginSystem, dedupKey));
    }

    // ---- Default tax account ----

    @Override
    public int getDefaultTaxAccountId() {
        if (defaultTaxAccountId == null) {
            synchronized (this) {
                if (defaultTaxAccountId == null) {
                    defaultTaxAccountId = resolveOrCreateTaxAccount();
                }
            }
        }
        return defaultTaxAccountId;
    }

    @Override
    public String getDefaultTaxAccountName() {
        return govConfig.getTaxIncomeAccount();
    }

    // ---- Cycle schedule introspection (delegates to registry) ----

    @Override
    public boolean isCycleEnabled(TaxCycleType cycleType) {
        return switch (cycleType) {
            case DAILY -> cycleConfig.isDailyEnabled();
            case WEEKLY -> cycleConfig.isWeeklyEnabled();
            case MONTHLY -> cycleConfig.isMonthlyEnabled();
        };
    }

    @Override
    public Optional<Instant> getNextFireTime(TaxCycleType cycleType) {
        return cycleRegistry.getNextFireTime(cycleType);
    }

    @Override
    public void registerCycleParticipant(String pluginName, TaxCycleType... cycleTypes) {
        cycleRegistry.registerCycleParticipant(pluginName, cycleTypes);
    }

    @Override
    public Set<String> getCycleParticipants(TaxCycleType cycleType) {
        return cycleRegistry.getCycleParticipants(cycleType);
    }

    // ---- Source income tax ----

    @Override
    public TaxResult applySourceIncomeTax(
            @NotNull UUID playerUuid, @NotNull BigDecimal depositAmount, @NotNull String pluginName) {
        SourceIncomeTaxConfiguration.Snapshot sourceIncomeTaxConfig = this.sourceIncomeTaxConfig.snapshot();
        if (!sourceIncomeTaxConfig.isEnabled()) {
            return new TaxResult.Skipped("Source income tax is disabled");
        }

        BigDecimal rate = sourceIncomeTaxConfig.getEffectiveRate(pluginName);
        if (rate.compareTo(BigDecimal.ZERO) <= 0) {
            return new TaxResult.Skipped("Effective rate for plugin '" + pluginName + "' is 0");
        }

        Integer playerAccountId = accountMapper.findPersonalAccountId(playerUuid);
        if (playerAccountId == null) {
            return new TaxResult.Skipped("No personal account for player " + playerUuid);
        }

        BigDecimal taxAmount = TaxApi.computeTax(depositAmount, rate);
        if (taxAmount.compareTo(Money.MINIMUM_AMOUNT) < 0) {
            return new TaxResult.Skipped("Computed income tax " + taxAmount + " is below the $0.01 minimum (rate="
                    + rate + ", deposit=" + depositAmount + ")");
        }

        int destinationId = resolveSourceIncomeTaxDestination(sourceIncomeTaxConfig.getGovernmentAccount());

        TaxCollection collection = TaxCollection.toAccount(
                playerAccountId,
                destinationId,
                taxAmount,
                "source-income-tax",
                "Income tax on deposit from " + pluginName + " (" + accountService.formatAmount(depositAmount) + ")",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                "treasury",
                null);

        return collectTax(collection);
    }

    // ---- Private helpers ----

    /**
     * The {@code ledger_txns.tax_kind} value the tax regime is classified under, or {@code null}
     * when it is not one the ledger classifies. The pairs are exactly those the V51 expression
     * matches (plugin system, compared case-insensitively as the column's collation does, and message), so the side table and the virtual column agree.
     */
    static @Nullable String taxKindOf(TaxCollection collection) {
        String plugin = collection.pluginSystem();
        if (plugin == null) return null;
        return switch (collection.taxType()) {
            case "personal-balance-tax" -> "treasury".equalsIgnoreCase(plugin) ? "personal" : null;
            case "balance_tax" -> "business".equalsIgnoreCase(plugin) ? "corporate" : null;
            case "source-income-tax" -> "treasury".equalsIgnoreCase(plugin) ? "income" : null;
            case "chestshop-sales-tax" -> "ChestShop".equalsIgnoreCase(plugin) ? "sales" : null;
            default -> null;
        };
    }

    private int resolveDestination(@Nullable Integer explicit) {
        return explicit != null ? explicit : getDefaultTaxAccountId();
    }

    private synchronized int resolveSourceIncomeTaxDestination(String accountName) {
        if (sourceIncomeTaxAccountId == null || !sourceIncomeTaxAccountId.name().equals(accountName)) {
            Account account = accountMapper.findActiveGovernmentAccountByName(accountName);
            if (account != null) {
                sourceIncomeTaxAccountId = new Destination(accountName, account.getAccountId());
            } else {
                log.warn("Tax government account '{}' not found — routing to default tax account", accountName);
                sourceIncomeTaxAccountId = new Destination(accountName, getDefaultTaxAccountId());
            }
        }
        return sourceIncomeTaxAccountId.id();
    }

    private int resolveOrCreateTaxAccount() {
        String accountName = getDefaultTaxAccountName();
        Account existing = accountMapper.findActiveGovernmentAccountByName(accountName);
        if (existing != null) return existing.getAccountId();

        // An archived account with this name still counts: creating another would duplicate it.
        Account archived = accountMapper.findGovernmentAccountByName(accountName);
        if (archived != null) {
            log.error(
                    "Default tax-collection account '{}' (id={}) is archived; still routing tax to it. "
                            + "Unarchive it or change the configured account.",
                    accountName,
                    archived.getAccountId());
            return archived.getAccountId();
        }

        // Primitive GOVERNMENT account: overdraft on, -1 = unlimited credit (faucet/sink).
        Account account = AccountFactory.primitiveGovernment(accountName);
        try {
            account = account.withAccountId(accountMapper.insertAccount(account));
        } catch (RuntimeException e) {
            throw AccountFactory.insertFailure(accountName, e);
        }
        accountMapper.seedBalance(account.getAccountId());
        log.warn(
                "Default tax-collection account '{}' was missing — created on demand. "
                        + "bootstrapGovernmentAccounts() should have created it.",
                accountName);
        return account.getAccountId();
    }
}
