package io.paradaux.treasury.services.impl;

import com.google.inject.Inject;
import io.paradaux.common.OverdraftPolicy;
import io.paradaux.treasury.internal.model.config.EconomyConfiguration;
import io.paradaux.treasury.internal.model.config.GovernmentConfiguration;
import io.paradaux.treasury.internal.utils.AccountFactory;
import io.paradaux.treasury.internal.utils.Money;
import io.paradaux.treasury.internal.utils.TreasuryConstants;
import io.paradaux.treasury.mappers.AccountMapper;
import io.paradaux.treasury.mappers.LedgerMapper;
import io.paradaux.treasury.model.Page;
import io.paradaux.treasury.model.economy.*;
import io.paradaux.treasury.model.economy.AccountType;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.services.MembershipService;
import io.paradaux.treasury.services.cache.PersonalAccountCache;
import io.paradaux.treasury.services.cache.PluginSystemAccountCache;
import io.paradaux.treasury.utils.Idempotency;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.exceptions.PersistenceException;
import org.jetbrains.annotations.Nullable;
import org.mybatis.guice.transactional.Transactional;

@Slf4j
public class LedgerServiceImpl implements LedgerService {

    private final AccountMapper accountMapper;
    private final MembershipService membershipService;
    private final LedgerMapper ledgerMapper;
    private final AccountService accountService;
    private final PluginSystemAccountCache systemAccountCache;
    private final PersonalAccountCache personalAccountCache;
    private final EconomyConfiguration economyConfig;
    private final GovernmentConfiguration govConfig;

    @Inject
    public LedgerServiceImpl(
            AccountMapper accountMapper,
            MembershipService membershipService,
            LedgerMapper ledgerMapper,
            AccountService accountService,
            PluginSystemAccountCache cache,
            PersonalAccountCache personalAccountCache,
            EconomyConfiguration economyConfig,
            GovernmentConfiguration govConfig) {
        this.accountMapper = accountMapper;
        this.membershipService = membershipService;
        this.ledgerMapper = ledgerMapper;
        this.accountService = accountService;
        this.systemAccountCache = cache;
        this.personalAccountCache = personalAccountCache;
        this.economyConfig = economyConfig;
        this.govConfig = govConfig;
    }

    // ---- Startup ----

    @Override
    @Transactional
    public void bootstrapGovernmentAccounts() {
        ensurePrimitiveGovernmentAccount(govConfig.getStartingBalancesAccount());
        ensurePrimitiveGovernmentAccount(govConfig.getTaxIncomeAccount());
        ensurePrimitiveGovernmentAccount(govConfig.getFinesAccount());
    }

    /**
     * Ensures a primitive GOVERNMENT account exists with the unlimited-credit
     * sentinel ({@code credit_limit = -1}). Forward-migrates legacy rows that
     * pre-date this convention.
     */
    private void ensurePrimitiveGovernmentAccount(String name) {
        Account existing = getOrCreateGovernmentAccount(name);
        if (existing.getCreditLimit() == null || existing.getCreditLimit().signum() >= 0) {
            existing = existing.withCreditLimit(BigDecimal.valueOf(-1));
            accountMapper.updateAccount(existing);
            log.info(
                    "Migrated GOVERNMENT account '{}' (id={}) to credit_limit=-1 (unlimited)",
                    name,
                    existing.getAccountId());
        }
    }

    // ---- Player account lifecycle ----

    @Override
    @Transactional
    public Account resolveOrCreatePersonal(UUID playerUuid) {
        Account existing = findExistingPersonal(playerUuid);
        // An existing account is never funded here, whatever its balance. Imported accounts hold no
        // starting-balance key, so a zero balance says nothing about whether the player is new.
        return existing != null ? existing : createFundedPersonal(playerUuid);
    }

    @Override
    @Transactional
    public Account onboardPlayer(UUID playerUuid, boolean firstJoin) {
        Account existing = findExistingPersonal(playerUuid);
        if (existing == null) return createFundedPersonal(playerUuid);
        // A salary or /pay can create the account before the player ever joins; they are still owed
        // their starting balance on that first join. The dedup key belongs to the player, so an account
        // moved to them from another player is checked for the starting balance it already received.
        if (firstJoin && !hasReceivedStartingBalance(existing)) grantStartingBalance(playerUuid, existing);
        return existing;
    }

    /** The player's PERSONAL account with its balance row in place, or {@code null} if there is none. */
    private @Nullable Account findExistingPersonal(UUID playerUuid) {
        Integer existingId = accountMapper.findPersonalAccountId(playerUuid);
        if (existingId == null) return null;
        if (accountMapper.readBalance(existingId) == null) {
            accountMapper.seedBalance(existingId);
        }
        personalAccountCache.put(playerUuid, existingId);
        return accountMapper.findById(existingId);
    }

    private Account createFundedPersonal(UUID playerUuid) {
        int newPersonalId = accountService.getOrCreatePersonalAccountId(playerUuid);
        Account personal = accountMapper.findById(newPersonalId);
        if (personal == null) {
            // The duplicate-insert recovery can return an account committed after
            // this REPEATABLE READ snapshot. Read the current row, as the id
            // recovery does, rather than dereferencing the stale snapshot's null.
            personal = accountMapper.lockAccountFlagsForShare(newPersonalId);
        }

        grantStartingBalance(playerUuid, personal);
        return personal;
    }

    private boolean hasReceivedStartingBalance(Account personal) {
        Account startingGov = getOrCreateGovernmentAccount(govConfig.getStartingBalancesAccount());
        return ledgerMapper.hasReceivedFrom(personal.getAccountId(), startingGov.getAccountId());
    }

    /** Pays the configured starting balance. The dedup key limits it to once per player. */
    private void grantStartingBalance(UUID playerUuid, Account personal) {
        BigDecimal startingBalance = economyConfig.getStartingBalance();
        if (startingBalance == null || startingBalance.signum() <= 0) {
            // Nothing to grant. A transfer request rejects a non-positive amount, so building
            // one would throw and leave the player without an account.
            return;
        }
        Account startingGov = getOrCreateGovernmentAccount(govConfig.getStartingBalancesAccount());
        byte[] dedup = Idempotency.sha256("starting-balance:" + playerUuid);
        TransferRequest seedReq = new TransferRequest(
                startingGov.getAccountId(),
                personal.getAccountId(),
                startingBalance,
                "Initial player funds",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                dedup);
        transfer(seedReq);
    }

    // ---- Core transfer (double-entry) ----

    @Override
    @Transactional
    public long transfer(TransferRequest req) {
        return transferInternal(req, false).txnId();
    }

    @Override
    @Transactional
    public long adminTransfer(TransferRequest req) {
        return transferInternal(req, true).txnId();
    }

    @Override
    @Transactional
    public TransferResult transferChecked(TransferRequest req) {
        return transferInternal(req, false);
    }

    /** Width of {@code ledger_txn_tax.bracket_key}. */
    private static final int MAX_BRACKET_KEY_LENGTH = 255;

    @Override
    @Transactional
    public TransferResult transferTaxChecked(TransferRequest req, String taxKind, @Nullable String bracketKey) {
        TransferResult result = transferInternal(req, false);
        if (result.created()) {
            String key = bracketKey;
            if (key != null && key.length() > MAX_BRACKET_KEY_LENGTH) {
                log.warn("Bracket key of txn={} is {} characters; recording none", result.txnId(), key.length());
                key = null;
            }
            try {
                ledgerMapper.insertTxnTax(result.txnId(), taxKind, key);
            } catch (RuntimeException e) {
                // The tax itself has moved money and must stand: a missing side row is filled by the backfill.
                log.error("Could not record the tax kind of txn={} kind={}", result.txnId(), taxKind, e);
            }
        }
        return result;
    }

    private TransferResult transferInternal(TransferRequest req, boolean bypassAuthorization) {
        Objects.requireNonNull(req, "transfer request");
        Money.requirePositive(req.amount(), "amount > 0");

        // A same-account transfer is a net-zero no-op with unspecified semantics
        // (it would post +x and -x to one balance row). Reject it up front rather
        // than letting it write a meaningless pair of postings (ADT-33).
        if (req.fromAccountId() == req.toAccountId()) {
            throw new IllegalArgumentException("Cannot transfer to the same account (id=" + req.fromAccountId() + ")");
        }

        if (req.dedupKey() != null) {
            LedgerTxn existing = ledgerMapper.findByDedupKey(req.dedupKey());
            if (existing != null) return new TransferResult(existing.getTxnId(), false);
        }

        // Load both account rows in a single round-trip.
        int fromId = req.fromAccountId();
        int toId = req.toAccountId();
        Account from = null;
        Account to = null;
        for (Account a : accountMapper.findByIds(List.of(fromId, toId))) {
            if (a.getAccountId() == fromId) from = a;
            if (a.getAccountId() == toId) to = a;
        }
        // A resolve-or-create in this transaction may have recovered an account
        // inserted by another transaction after our snapshot (concurrent login).
        // Preserve the batched hot path, but resolve missing rows with a current
        // read before rejecting the transfer. A genuinely missing row stays null.
        if (from == null) from = accountMapper.lockAccountFlagsForShare(fromId);
        if (to == null) to = accountMapper.lockAccountFlagsForShare(toId);
        if (from == null || to == null) {
            throw new IllegalArgumentException("Account not found (from=" + fromId + ", to=" + toId + ")");
        }

        if (!bypassAuthorization && (from.isRequiresAuthorization() || to.isRequiresAuthorization())) {
            UUID auth = req.authorizer();
            if (auth == null) throw new SecurityException("Authorizer required");
            if (from.isRequiresAuthorization() && !membershipService.isAuthorizer(from.getAccountId(), auth)) {
                throw new SecurityException("Authorizer not permitted on source account");
            }
            if (to.isRequiresAuthorization() && !membershipService.isAuthorizer(to.getAccountId(), auth)) {
                throw new SecurityException("Authorizer not permitted on destination account");
            }
        }

        // The insufficient-funds / overdraft invariant applies only to the SOURCE, and
        // only when it is limited. Overdraft semantics:
        //   allow_overdraft = false                  → balance must stay ≥ 0
        //   allow_overdraft = true,  credit_limit ≥ 0 → balance ≥ -credit_limit
        //   allow_overdraft = true,  credit_limit < 0 → unlimited (system faucet/sink)
        // When a check is required we lock BOTH balance rows FOR UPDATE in ascending
        // account_id order (one round-trip) so the read is serialised and lock
        // acquisition is globally ordered. Unlimited-source transfers need no check, so
        // we skip the explicit lock and let the AFTER-INSERT posting trigger take the
        // (shorter-held) row locks at insert time — cutting hold time on shared
        // GOVERNMENT/SYSTEM accounts. Deadlock-freedom holds because the posting inserts
        // below are also ascending-ordered, so every path acquires low-id before high-id.
        // Read the SOURCE overdraft flags under a shared row lock rather than from
        // the unlocked findByIds snapshot above. Otherwise a concurrent flip of
        // allow_overdraft / credit_limit (in a separate txn via updateAccount) could
        // be missed, and a now-limited account would be treated as unlimited and
        // overdraw (ADT-10). The shared lock excludes only the (rare) exclusive flag
        // flip, so concurrent transfers from a shared faucet still run in parallel.
        // (The treasury-rest-api engine deliberately does NOT take this lock — it has no
        // path that writes these flags, so the race can't arise there. Keep the two in
        // sync only if that ever changes; see TransferService's parity note.)
        Account lockedFrom = accountMapper.lockAccountFlagsForShare(fromId);
        if (lockedFrom == null) {
            throw new IllegalArgumentException("Account not found (from=" + fromId + ")");
        }
        // Unlimited sources (SYSTEM faucet/sinks, or the credit_limit=-1 sentinel) need no
        // balance check and thus no balance lock; any limited source is checked against the
        // shared OverdraftPolicy floor so this engine and treasury-rest-api decide identically
        // (PAR-319 overdraft-parity).
        boolean sourceIsSystem = lockedFrom.getAccountType() == AccountType.SYSTEM;
        if (!OverdraftPolicy.isUnlimited(lockedFrom.isAllowOverdraft(), lockedFrom.getCreditLimit(), sourceIsSystem)) {
            AccountBalance fromBal = null;
            for (AccountBalance b : accountMapper.lockBalances(List.of(fromId, toId))) {
                if (b.getAccountId() == fromId) {
                    fromBal = b;
                    break;
                }
            }
            if (fromBal == null) {
                throw new IllegalStateException("Missing balance row for source account " + fromId);
            }
            if (!OverdraftPolicy.isWithinFloor(
                    fromBal.getBalance(),
                    Money.normalize(req.amount()),
                    lockedFrom.isAllowOverdraft(),
                    lockedFrom.getCreditLimit(),
                    sourceIsSystem)) {
                throw new IllegalStateException("Insufficient funds");
            }
        }

        final long txnId;
        try {
            txnId = insertTxn(req.message(), req.initiator(), req.authorizer(), req.pluginSystem(), req.dedupKey());
        } catch (PersistenceException e) {
            // Concurrent identical-dedup-key transfer: another thread/process inserted
            // a ledger_txn with this client_dedup_key between our findByDedupKey check
            // above and this insert, tripping uq_ledger_dedup. The unique constraint
            // already prevented the double-spend; re-resolve to the committed txn id
            // (locking read so REPEATABLE READ sees it) and return it instead of
            // propagating the duplicate-key error (ADT-73, mirrors the *Locking
            // re-resolves in AccountServiceImpl, ADT-74).
            if (req.dedupKey() != null && isDuplicateKey(e)) {
                LedgerTxn raced = ledgerMapper.findByDedupKeyLocking(req.dedupKey());
                if (raced != null) {
                    log.debug(
                            "Transfer deduplicated on concurrent insert: returning existing txn={}", raced.getTxnId());
                    return new TransferResult(raced.getTxnId(), false);
                }
            }
            throw e;
        }

        postDoubleEntry(txnId, fromId, toId, req.amount(), req.message());
        log.debug(
                "Transfer txn={} from={} to={} amount={} plugin={}",
                txnId,
                fromId,
                toId,
                req.amount(),
                req.pluginSystem());
        return new TransferResult(txnId, true);
    }

    private static boolean isDuplicateKey(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException sql && sql.getErrorCode() == 1062) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Trusted-caller contract: this does not check that either account exists, nor their
     * {@code requires_authorization} or archive state. The caller decides which accounts may
     * be swept.
     */
    @Override
    @Transactional
    public java.util.OptionalLong sweepAll(
            int fromAccountId, int toAccountId, String memo, UUID initiator, String sourcePlugin) {
        Objects.requireNonNull(memo, "memo");
        Objects.requireNonNull(initiator, "initiator");
        if (fromAccountId == toAccountId) {
            throw new IllegalArgumentException("Cannot sweep to the same account (id=" + fromAccountId + ")");
        }

        // Lock BOTH balance rows FOR UPDATE in ascending account_id order — identical
        // ordering to transferInternal's lock and to the ascending posting inserts below
        // — so a sweep and a concurrent A→B / B→A transfer can never deadlock. The source
        // amount is read from this freshly-locked row, not a stale account_balances_mat
        // snapshot, so a credit landing after the caller's snapshot is included and a
        // debit can't make the sweep overdraw (conservation stays exact).
        int firstId = Math.min(fromAccountId, toAccountId);
        int secondId = Math.max(fromAccountId, toAccountId);
        AccountBalance sourceBalance = null;
        for (AccountBalance b : accountMapper.lockBalances(List.of(firstId, secondId))) {
            if (b.getAccountId() == fromAccountId) {
                sourceBalance = b;
                break;
            }
        }
        if (sourceBalance == null) {
            throw new IllegalStateException("Missing balance row for source account " + fromAccountId);
        }

        BigDecimal amount = sourceBalance.getBalance();
        if (amount == null || amount.signum() <= 0) {
            log.debug("Sweep no-op: locked balance on account {} is {} (nothing to move)", fromAccountId, amount);
            return java.util.OptionalLong.empty();
        }

        long txnId = insertTxn(memo, initiator, null, sourcePlugin, null);
        postDoubleEntry(txnId, fromAccountId, toAccountId, amount, memo);
        log.debug("Swept locked balance {} from account {} to {} (txn={})", amount, fromAccountId, toAccountId, txnId);
        return java.util.OptionalLong.of(txnId);
    }

    /**
     * Emits the two balanced postings (debit source, credit destination) for a settled
     * amount, ascending account_id so the per-row balance trigger acquires balance-row
     * locks in a consistent global order. The {@code trg_postings_ai} trigger — never an
     * application UPDATE — applies the {@code account_balances_mat} deltas. Shared by
     * {@link #transferInternal} and {@link #sweepAll} so both write the ledger identically.
     */
    private void postDoubleEntry(long txnId, int fromId, int toId, BigDecimal amount, String message) {
        LedgerPosting fromPosting = new LedgerPosting(null, txnId, fromId, amount.negate(), message);
        LedgerPosting toPosting = new LedgerPosting(null, txnId, toId, amount, message);
        ledgerMapper.insertPostings(fromId <= toId ? List.of(fromPosting, toPosting) : List.of(toPosting, fromPosting));
    }

    // ---- Vault compatibility ----

    @Override
    @Transactional
    public long vaultWithdraw(
            String pluginName,
            UUID playerUuid,
            BigDecimal amount,
            String memo,
            UUID initiator,
            @Nullable UUID authorizer,
            @Nullable String idempotencyKey) {
        Money.requirePositive(amount, "amount > 0");
        int systemId = systemAccountCache.getOrCreate(pluginName, initiator);
        int playerAccountId = resolveVaultAccountId(playerUuid);
        byte[] dedup = idempotencyKey == null ? null : Idempotency.sha256(idempotencyKey);
        return transfer(
                new TransferRequest(playerAccountId, systemId, amount, memo, initiator, authorizer, pluginName, dedup));
    }

    @Override
    @Transactional
    public long vaultDeposit(
            String pluginName,
            UUID playerUuid,
            BigDecimal amount,
            String memo,
            UUID initiator,
            @Nullable UUID authorizer,
            @Nullable String idempotencyKey) {
        Money.requirePositive(amount, "amount > 0");
        int systemId = systemAccountCache.getOrCreate(pluginName, initiator);
        int playerAccountId = resolveVaultAccountId(playerUuid);
        byte[] dedup = idempotencyKey == null ? null : Idempotency.sha256(idempotencyKey);
        return transfer(
                new TransferRequest(systemId, playerAccountId, amount, memo, initiator, authorizer, pluginName, dedup));
    }

    /**
     * Resolves the account_id a Vault call should target for a UUID:
     * an {@code account_redirects} entry takes precedence (used to
     * route legacy "player" UUIDs like DCGovernment / GovReserve onto
     * their canonical GOVERNMENT accounts), falling through to the
     * usual PERSONAL resolve-or-create path otherwise, unless the current player
     * name also identifies an active GOVERNMENT account (which must be refused).
     *
     * <p>Native callers don't go through this — they target accounts
     * by ID directly via {@link #transfer(TransferRequest)}.
     */
    private int resolveVaultAccountId(UUID playerUuid) {
        Optional<Integer> redirected = accountService.findRedirectedAccount(playerUuid);
        if (redirected.isPresent()) return redirected.get();
        if (accountService.hasGovernmentNameCollision(playerUuid)) {
            throw new IllegalArgumentException(
                    "Ambiguous player/government account; configure an explicit Vault redirect");
        }
        Integer cached = personalAccountCache.get(playerUuid);
        if (cached != null) {
            // Account owners can be changed outside this plugin, so confirm the mapping.
            if (accountMapper.isPersonalAccountOwnedBy(cached, playerUuid)) return cached;
            personalAccountCache.invalidate(playerUuid);
        }
        // Miss: resolve (creating and funding the account if there is none).
        // resolveOrCreatePersonal caches the id only when it reads an existing,
        // committed account — never a freshly created (possibly-rolled-back) one.
        return resolveOrCreatePersonal(playerUuid).getAccountId();
    }

    // ---- Admin economy operations ----

    @Override
    @Transactional
    public long adminGive(UUID playerUuid, BigDecimal amount, String memo, UUID adminUuid) {
        Money.requirePositive(amount, "amount > 0");
        Account ecoAccount = getOrCreateGovernmentAccount(TreasuryConstants.ECO_ACCOUNT_NAME);
        Account player = resolveOrCreatePersonal(playerUuid);
        long txnId = transfer(new TransferRequest(
                ecoAccount.getAccountId(),
                player.getAccountId(),
                amount,
                memo,
                adminUuid,
                null,
                TreasuryConstants.ECO_PLUGIN_SYSTEM,
                null));
        log.info("Admin give: admin={} player={} amount={} txn={}", adminUuid, playerUuid, amount, txnId);
        return txnId;
    }

    @Override
    @Transactional
    public long adminTake(UUID playerUuid, BigDecimal amount, String memo, UUID adminUuid) {
        Money.requirePositive(amount, "amount > 0");
        Account ecoAccount = getOrCreateGovernmentAccount(TreasuryConstants.ECO_ACCOUNT_NAME);
        Account player = resolveOrCreatePersonal(playerUuid);
        long txnId = transfer(new TransferRequest(
                player.getAccountId(),
                ecoAccount.getAccountId(),
                amount,
                memo,
                adminUuid,
                null,
                TreasuryConstants.ECO_PLUGIN_SYSTEM,
                null));
        log.info("Admin take: admin={} player={} amount={} txn={}", adminUuid, playerUuid, amount, txnId);
        return txnId;
    }

    @Override
    @Transactional
    public Optional<Long> adminSet(UUID playerUuid, BigDecimal targetAmount, String memo, UUID adminUuid) {
        Account player = resolveOrCreatePersonal(playerUuid);
        // Lock the balance row (FOR UPDATE) before reading it: adminSet is a
        // read-modify-write (compute delta = target - current) and the follow-up
        // give/take runs in this same transaction, so the lock is held across both.
        // An unlocked read let two concurrent `/eco set` land the wrong final
        // balance (ADT-33).
        AccountBalance bal = accountMapper.lockBalance(player.getAccountId());
        BigDecimal current = bal == null ? BigDecimal.ZERO : bal.getBalance();
        BigDecimal delta = targetAmount.subtract(current);
        if (delta.signum() == 0) return Optional.empty();
        if (delta.signum() > 0) {
            return Optional.of(adminGive(playerUuid, delta, memo, adminUuid));
        } else {
            return Optional.of(adminTake(playerUuid, delta.abs(), memo, adminUuid));
        }
    }

    @Override
    @Transactional
    public void adminReset(UUID playerUuid, UUID adminUuid) {
        BigDecimal starting = Money.normalize(economyConfig.getStartingBalance());
        adminSet(playerUuid, starting, "Admin reset balance", adminUuid);
    }

    // ---- Transaction history ----

    /** Last history page that is served, matching the in-game command's page limit. */
    static final int MAX_HISTORY_PAGE = 10_000;

    /** History page size used by the in-game commands. */
    static final int HISTORY_PAGE_SIZE = 10;

    /** Largest page size a history read honours. */
    static final int MAX_HISTORY_LIMIT = 100;

    /** Largest offset a history read honours; deeper requests return this page. */
    static final int MAX_HISTORY_OFFSET = (MAX_HISTORY_PAGE - 1) * HISTORY_PAGE_SIZE;

    @Override
    @Transactional
    public Page<TransactionEntry> getTransactionHistory(int accountId, int offset, int limit) {
        offset = Math.min(offset, MAX_HISTORY_OFFSET);
        limit = Math.min(limit, MAX_HISTORY_LIMIT);
        List<TransactionEntry> items = ledgerMapper.findTransactionsByAccount(accountId, limit, offset);
        int total = ledgerMapper.countTransactionsByAccount(accountId);
        return new Page<>(items, total, offset, limit);
    }

    @Override
    @Transactional
    public Page<TransactionEntry> getTransactionHistory(Collection<Integer> accountIds, int offset, int limit) {
        if (accountIds == null || accountIds.isEmpty()) {
            return new Page<>(List.of(), 0, offset, limit);
        }
        offset = Math.min(offset, MAX_HISTORY_OFFSET);
        limit = Math.min(limit, MAX_HISTORY_LIMIT);
        List<Integer> ids = new ArrayList<>(new java.util.LinkedHashSet<>(accountIds));
        List<TransactionEntry> items = ledgerMapper.findTransactionsByAccounts(ids, limit, offset);
        int total = ledgerMapper.countTransactionsByAccounts(ids);
        return new Page<>(items, total, offset, limit);
    }

    @Override
    @Transactional
    public LedgerTxn getTransaction(long txnId) {
        return ledgerMapper.findTxnById(txnId);
    }

    @Override
    @Transactional
    public List<LedgerPosting> getPostingsForTransaction(long txnId) {
        return ledgerMapper.findPostingsByTxnId(txnId);
    }

    // ---- Private helpers ----

    private long insertTxn(
            String message,
            UUID initiator,
            @Nullable UUID authorizer,
            @Nullable String pluginSystem,
            byte @Nullable [] dedup) {
        LedgerTxn txn = LedgerTxn.builder()
                .message(message)
                .initiatorUuid(initiator)
                .authorizerUuid(authorizer)
                .pluginSystem(pluginSystem)
                .clientDedupKey(dedup)
                .build();
        txn = txn.withTxnId(ledgerMapper.insertTxnEntity(txn));
        return txn.getTxnId();
    }

    private Account getOrCreateGovernmentAccount(String name) {
        Account existing = accountMapper.findGovernmentAccountByName(name);
        if (existing != null) {
            if (accountMapper.readBalance(existing.getAccountId()) == null) {
                accountMapper.seedBalance(existing.getAccountId());
                log.warn(
                        "Government account '{}' (id={}) was missing its balance row — re-seeded",
                        name,
                        existing.getAccountId());
            }
            return existing;
        }

        // Primitive GOVERNMENT accounts (starting-balances, tax-income, fines, Eco)
        // are system faucets/sinks; the -1 sentinel disables the credit-limit check.
        Account account = AccountFactory.primitiveGovernment(name);
        try {
            account = account.withAccountId(accountMapper.insertAccount(account));
        } catch (RuntimeException e) {
            throw AccountFactory.insertFailure(name, e);
        }
        accountMapper.seedBalance(account.getAccountId());
        log.info("Created GOVERNMENT account '{}' (id={})", name, account.getAccountId());
        return account;
    }
}
