package io.paradaux.treasury.services;

import io.paradaux.treasury.model.Page;
import io.paradaux.treasury.model.economy.*;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

public interface LedgerService {

    // ---- Startup ----

    /**
     * Ensures all primitive GOVERNMENT accounts exist (starting-balances, tax-income, fines).
     * Safe to call multiple times; no-ops if accounts already exist.
     * Must be called once from Treasury.onEnable() after the injector is created.
     */
    void bootstrapGovernmentAccounts();

    // ---- Player account lifecycle ----

    /**
     * Returns the PERSONAL account for the given player, creating and funding it
     * with the configured starting balance if it does not yet exist. An account that
     * already exists is returned as it is and never funded, even at a zero balance.
     */
    Account resolveOrCreatePersonal(UUID playerUuid);

    /**
     * Gives a joining player their PERSONAL account and, at most once, the starting balance.
     * It is paid when this call creates the account, or when the account already exists and
     * {@code firstJoin} is true and the account has not received one, for example under a
     * previous owner. A returning player's existing account is left unchanged.
     *
     * @param firstJoin whether the player has never played on this server before
     */
    Account onboardPlayer(UUID playerUuid, boolean firstJoin);

    // ---- Transfers ----

    /** Direct value transfer (no plugin SYSTEM postings). */
    long transfer(TransferRequest req);

    /**
     * Outcome of a transfer that also reports whether it moved money. {@code created}
     * is {@code true} only when a fresh ledger txn was written; it is {@code false}
     * when the client dedup key collapsed the call onto an existing txn — via the
     * pre-insert check <em>or</em> a concurrent-insert race on {@code uq_ledger_dedup} —
     * i.e. no new money moved.
     */
    record TransferResult(long txnId, boolean created) {}

    /**
     * Like {@link #transfer(TransferRequest)} but reports whether it actually created a
     * new txn or deduplicated onto an existing one. Use when the caller must act only on
     * a real money movement (notifications, counters); it is race-safe where a pre-check
     * via a separate read is not, because the collapse is detected inside the same
     * transactional insert (e.g. salary payouts, tax collection).
     *
     * <p>A dedup key must name one logical operation that may be retried (a salary run
     * entry, a tax collection, a trade). Don't derive one from the wall clock for an
     * operation that has no retry path, such as a command invocation: two identical
     * invocations are two operations and must both move money (PAR-570).
     */
    TransferResult transferChecked(TransferRequest req);

    /**
     * {@link #transferChecked} that also records the tax classification of the new txn in
     * {@code ledger_txn_tax}, in the same transaction, so the two commit or roll back together.
     * A deduplicated replay records nothing. A failure to write the row never affects the
     * transfer: it is logged at ERROR and the transfer result is returned, because the tax has
     * moved money and the backfill fills a missing row. A bracket key longer than 255
     * characters is recorded as {@code null} with a warning. Callers resolve the {@code treasury.tax_side_table}
     * flag and call plain {@link #transferChecked} when it is off.
     *
     * @param taxKind    one of {@code personal}, {@code corporate}, {@code income}, {@code sales}
     * @param bracketKey collection-time bracket, or {@code null}
     */
    TransferResult transferTaxChecked(
            TransferRequest req, String taxKind, @org.jetbrains.annotations.Nullable String bracketKey);

    /**
     * Sweeps the freshly-locked positive balance of {@code fromAccountId} into
     * {@code toAccountId} in one ledger transaction. The amount moved is read under the
     * same {@code FOR UPDATE} lock (ascending account-id order, identical to
     * {@link #transfer(TransferRequest)}) that guards the move, so a concurrent credit or
     * debit cannot strand a residual or overdraw the source. The DB trigger remains the
     * sole balance writer. Returns the sweep's txn id, or empty if the locked balance was
     * not positive (nothing to move). See {@code TreasuryApi.sweepAll}.
     */
    java.util.OptionalLong sweepAll(
            int fromAccountId, int toAccountId, String memo, UUID initiator, String sourcePlugin);

    /**
     * Admin override transfer: identical to {@link #transfer(TransferRequest)} but
     * bypasses the {@code requires_authorization} gate on either account. Intended
     * for console / {@code treasury.admin.transfer} operators who are the authority
     * by virtue of the permission, not account membership. Overdraft / insufficient
     * funds rules still apply.
     */
    long adminTransfer(TransferRequest req);

    /** Vault-style: withdraw from player's account into plugin SYSTEM (burn). */
    long vaultWithdraw(
            String pluginName,
            UUID playerUuid,
            BigDecimal amount,
            String memo,
            UUID initiator,
            @Nullable UUID authorizer,
            @Nullable String idempotencyKey);

    /** Vault-style: deposit from plugin SYSTEM (mint) into player's account. */
    long vaultDeposit(
            String pluginName,
            UUID playerUuid,
            BigDecimal amount,
            String memo,
            UUID initiator,
            @Nullable UUID authorizer,
            @Nullable String idempotencyKey);

    // ---- Admin economy operations ----

    /** Admin give: mint money from the "Eco" GOVERNMENT account to a player. */
    long adminGive(UUID playerUuid, BigDecimal amount, String memo, UUID adminUuid);

    /** Admin take: burn money from a player into the "Eco" GOVERNMENT account. */
    long adminTake(UUID playerUuid, BigDecimal amount, String memo, UUID adminUuid);

    /**
     * Admin set: adjusts a player's balance to exactly {@code targetAmount} by
     * issuing a give or take against the Eco account.
     * Returns the txn ID of the adjustment, or empty if the balance was already correct.
     */
    Optional<Long> adminSet(UUID playerUuid, BigDecimal targetAmount, String memo, UUID adminUuid);

    /** Admin reset: sets a player's balance to the configured starting balance. */
    void adminReset(UUID playerUuid, UUID adminUuid);

    // ---- Transaction history ----

    /** Paginated transaction history for an account (most recent first). */
    Page<TransactionEntry> getTransactionHistory(int accountId, int offset, int limit);

    /** Merged paginated transaction history across several accounts (most recent first). */
    Page<TransactionEntry> getTransactionHistory(Collection<Integer> accountIds, int offset, int limit);

    /** Single transaction lookup by ID. */
    LedgerTxn getTransaction(long txnId);

    /** All postings belonging to a transaction. */
    List<LedgerPosting> getPostingsForTransaction(long txnId);
}
