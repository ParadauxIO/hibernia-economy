package io.paradaux.treasury.services.impl;

import com.google.inject.Inject;
import io.paradaux.common.NameReservationErrors;
import io.paradaux.common.cache.RefreshingCache;
import io.paradaux.common.flags.NameNamespaceFlags;
import io.paradaux.hibernia.framework.exceptions.ConflictException;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.internal.model.config.CommandLimitsConfiguration;
import io.paradaux.treasury.internal.model.config.EconomyConfiguration;
import io.paradaux.treasury.mappers.AccountMapper;
import io.paradaux.treasury.mappers.MembershipMapper;
import io.paradaux.treasury.model.Page;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountBalance;
import io.paradaux.treasury.model.economy.AccountType;
import io.paradaux.treasury.model.economy.AccountTypeTotal;
import io.paradaux.treasury.model.economy.BalanceEntry;
import io.paradaux.treasury.model.economy.EconomySummary;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.cache.AccountRedirectCache;
import io.paradaux.treasury.services.cache.PersonalAccountCache;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.exceptions.PersistenceException;
import org.mybatis.guice.transactional.Transactional;

@Slf4j
public class AccountServiceImpl implements AccountService {

    private final AccountMapper accountMapper;
    private final MembershipMapper membershipMapper;
    private final AccountRedirectCache redirectCache;
    private final PersonalAccountCache personalAccountCache;
    private final EconomyConfiguration economyConfig;
    private final CommandLimitsConfiguration limits;
    private final FeatureFlagApi flags;
    // DecimalFormat is not thread-safe; use a ThreadLocal so each thread gets its own instance.
    // Rebuilt when the configured pattern changes so `economy.format` reloads live via
    // /treasury reload, consistent with currency-name reload (ADT format-pattern-not-reloaded).
    private volatile ThreadLocal<DecimalFormat> formatter;
    private volatile String formatterPattern;

    @Inject
    public AccountServiceImpl(
            AccountMapper accountMapper,
            MembershipMapper membershipMapper,
            AccountRedirectCache redirectCache,
            PersonalAccountCache personalAccountCache,
            EconomyConfiguration economyConfig,
            CommandLimitsConfiguration limits,
            FeatureFlagApi flags) {
        this.accountMapper = accountMapper;
        this.membershipMapper = membershipMapper;
        this.redirectCache = redirectCache;
        this.personalAccountCache = personalAccountCache;
        this.economyConfig = economyConfig;
        this.limits = limits;
        this.flags = flags;
        this.formatterPattern = economyConfig.getEconomyFormat();
        this.formatter = newFormatter(this.formatterPattern);
    }

    private static ThreadLocal<DecimalFormat> newFormatter(String pattern) {
        return ThreadLocal.withInitial(() -> {
            DecimalFormat fmt = new DecimalFormat(pattern);
            fmt.setRoundingMode(RoundingMode.HALF_EVEN);
            return fmt;
        });
    }

    // ---- Balance ----

    @Override
    @Transactional
    public BigDecimal getBalanceReadOnly(int accountId) {
        AccountBalance b = accountMapper.readBalance(accountId);
        return b == null ? BigDecimal.ZERO : b.getBalance();
    }

    @Override
    @Transactional
    public Map<Integer, BigDecimal> getBalancesByIds(Collection<Integer> accountIds) {
        if (accountIds == null || accountIds.isEmpty()) {
            return Map.of();
        }
        Map<Integer, BigDecimal> byId = new LinkedHashMap<>();
        for (AccountBalance b : accountMapper.readBalances(new ArrayList<>(accountIds))) {
            byId.put(b.getAccountId(), b.getBalance());
        }
        return byId;
    }

    @Override
    @Transactional
    public BigDecimal getBalanceByOwnerUuid(UUID ownerUuid) {
        Integer accountId = findPersonalAccountId(ownerUuid);
        if (accountId == null) return BigDecimal.ZERO;
        AccountBalance b = accountMapper.readBalance(accountId);
        return b == null ? BigDecimal.ZERO : b.getBalance();
    }

    @Override
    @Transactional
    public Map<UUID, BigDecimal> getDisplayBalances(Collection<UUID> playerUuids) {
        Map<UUID, Integer> resolved = new LinkedHashMap<>();
        for (UUID uuid : playerUuids) {
            Integer accountId = findRedirectedAccount(uuid).orElse(null);
            if (accountId == null && !hasGovernmentNameCollision(uuid)) {
                accountId = findPersonalAccountId(uuid);
            }
            resolved.put(uuid, accountId);
        }
        var ids = resolved.values().stream().filter(Objects::nonNull).distinct().toList();
        Map<Integer, BigDecimal> balances = getBalancesByIds(ids);
        Map<UUID, BigDecimal> result = new LinkedHashMap<>();
        resolved.forEach((uuid, id) ->
                result.put(uuid, id == null ? BigDecimal.ZERO : balances.getOrDefault(id, BigDecimal.ZERO)));
        return result;
    }

    @Override
    @Transactional
    public boolean hasFunds(int accountId, BigDecimal amount) {
        AccountBalance b = accountMapper.readBalance(accountId);
        if (b == null) return false;
        return b.getBalance().compareTo(amount) >= 0;
    }

    // ---- Account lookups ----

    @Override
    @Transactional
    public Account getAccountByUUID(UUID ownerUuid) {
        Integer accountId = findPersonalAccountId(ownerUuid);
        if (accountId == null) return null;
        return accountMapper.findById(accountId);
    }

    @Override
    @Transactional
    public Account getAccountById(int accountId) {
        return accountMapper.findById(accountId);
    }

    @Override
    @Transactional
    public Map<Integer, Account> getAccountsByIds(Collection<Integer> accountIds) {
        if (accountIds == null || accountIds.isEmpty()) {
            return Map.of();
        }
        Map<Integer, Account> byId = new LinkedHashMap<>();
        for (Account a : accountMapper.findByIds(new ArrayList<>(accountIds))) {
            byId.put(a.getAccountId(), a);
        }
        return byId;
    }

    @Override
    @Transactional
    public List<Account> getAccountsByOwner(UUID ownerUuid) {
        return accountMapper.findAccountsByOwner(ownerUuid);
    }

    @Override
    @Transactional
    public List<Account> getAccountsByTypeAndOwner(AccountType accountType, UUID ownerUuid) {
        return accountMapper.findAccountsByTypeAndOwner(accountType, ownerUuid);
    }

    @Override
    @Transactional
    public List<Account> getAccountsByMember(UUID memberUuid) {
        return accountMapper.findAccountsByMember(memberUuid);
    }

    @Override
    @Transactional
    public boolean hasAccountByAccountId(int accountId) {
        return accountMapper.findById(accountId) != null;
    }

    @Override
    @Transactional
    public boolean hasAccountByOwnerUuid(UUID ownerUuid) {
        return findPersonalAccountId(ownerUuid) != null;
    }

    // ---- Access control checks ----

    @Override
    @Transactional
    public boolean isAccountMember(UUID uuid, int accountId) {
        return membershipMapper.isMember(accountId, uuid) > 0;
    }

    @Override
    @Transactional
    public boolean isOwnerForAccountId(UUID uuid, int accountId) {
        Account account = accountMapper.findById(accountId);
        return account != null && uuid.equals(account.getOwnerUuid());
    }

    @Override
    @Transactional
    public boolean canAccessAccount(UUID uuid, int accountId) {
        return isOwnerForAccountId(uuid, accountId)
                || membershipMapper.isAuthorizer(accountId, uuid) > 0
                || membershipMapper.isMember(accountId, uuid) > 0;
    }

    @Override
    @Transactional
    public boolean accountHasBalance(UUID uuid, int accountId) {
        if (!canAccessAccount(uuid, accountId)) return false;
        return getBalanceReadOnly(accountId).compareTo(BigDecimal.ZERO) > 0;
    }

    // ---- Personal account convenience ----

    @Override
    @Transactional
    public boolean hasPersonalAccount(UUID ownerUuid) {
        return findPersonalAccountId(ownerUuid) != null;
    }

    @Override
    @Transactional
    public Integer findPersonalAccountId(UUID ownerUuid) {
        if (ownerUuid == null) return null;
        Integer cached = personalAccountCache.get(ownerUuid);
        if (cached != null) {
            // Account owners can be changed outside this plugin, so confirm the mapping.
            if (accountMapper.isPersonalAccountOwnedBy(cached, ownerUuid)) return cached;
            personalAccountCache.invalidate(ownerUuid);
        }
        Integer id = accountMapper.findPersonalAccountId(ownerUuid);
        if (id != null) {
            // Committed read of an immutable UUID->id mapping — safe to cache.
            personalAccountCache.put(ownerUuid, id);
        }
        // Never cache a negative: the account may be created later.
        return id;
    }

    @Override
    @Transactional
    public int getPersonalAccountId(UUID ownerUuid) {
        Integer id = findPersonalAccountId(ownerUuid);
        if (id == null) throw new NoSuchElementException("No PERSONAL account for " + ownerUuid);
        return id;
    }

    @Override
    @Transactional
    public int getOrCreatePersonalAccountId(UUID ownerUuid) {
        Integer existing = findPersonalAccountId(ownerUuid);
        if (existing != null) return existing;
        // Freshly created: do NOT cache here. The insert is only durable once this
        // transaction commits; caching now would leave a stale id if it rolls back.
        // The id is cached on the next resolve, which reads the committed row.
        Account account = buildPersonalAccount(ownerUuid);
        try {
            account = account.withAccountId(accountMapper.insertAccount(account));
            accountMapper.seedBalance(account.getAccountId());
            return account.getAccountId();
        } catch (PersistenceException e) {
            // Concurrent first-login: another thread/process inserted this player's
            // PERSONAL account between our check and insert, tripping the
            // uq_one_personal_per_player unique constraint. Re-resolve to the
            // committed row (with a locking read so REPEATABLE READ sees it) instead
            // of propagating the duplicate-key error (ADT-33).
            Integer raced = accountMapper.findPersonalAccountIdLocking(ownerUuid);
            if (raced != null) {
                return raced;
            }
            throw e;
        }
    }

    // ---- System account convenience ----

    @Override
    @Transactional
    public int getOrCreateSystemAccountId(String pluginName, UUID owner) {
        Account existing = accountMapper.findSystemAccountForPlugin(pluginName);
        if (existing != null) return existing.getAccountId();
        // Vault bridge SYSTEM accounts are faucets/sinks. credit_limit = -1
        // disables the credit-limit check — the account can mint and burn freely.
        Account acc = new Account(0, AccountType.SYSTEM, owner, pluginName, false, false, true, BigDecimal.valueOf(-1));
        try {
            acc = acc.withAccountId(accountMapper.insertAccount(acc));
            accountMapper.seedBalance(acc.getAccountId());
            log.info("Created SYSTEM account for plugin '{}' (id={})", pluginName, acc.getAccountId());
            return acc.getAccountId();
        } catch (PersistenceException e) {
            // Concurrent first-resolve: another thread/process inserted this
            // plugin's SYSTEM account between our check and insert, tripping
            // uq_one_system_per_plugin (V24). Re-resolve to the committed row (with
            // a locking read so REPEATABLE READ sees it) instead of propagating the
            // duplicate-key error — mirrors getOrCreatePersonalAccountId (ADT-74).
            Integer raced = accountMapper.findSystemAccountIdForPluginLocking(pluginName);
            if (raced != null) {
                return raced;
            }
            throw e;
        }
    }

    // ---- Account lifecycle ----

    @Override
    @Transactional
    public Account createAccount(AccountType accountType, UUID ownerUuid, String displayName) {
        Objects.requireNonNull(accountType, "accountType");
        Objects.requireNonNull(ownerUuid, "ownerUuid");
        Objects.requireNonNull(displayName, "displayName");
        displayName = displayName.replaceAll("^ +| +$", "");

        Account account = Account.builder()
                .accountType(accountType)
                .ownerUuid(ownerUuid)
                .displayName(displayName)
                .requiresAuthorization(false)
                .isArchived(false)
                .build();
        if (accountType == AccountType.SYSTEM) {
            // SYSTEM accounts are faucets/sinks that mint and burn freely — they ignore
            // credit limits. Default them to the -1 sentinel so the sentinel and the
            // type-based OverdraftPolicy check agree (PAR-319). Mirrors the direct
            // faucet defaults in getOrCreateSystemAccountId.
            account = account.withAllowOverdraft(true);
            account = account.withCreditLimit(BigDecimal.valueOf(-1));
        } else {
            account = account.withAllowOverdraft(false);
            account = account.withCreditLimit(BigDecimal.ZERO);
        }

        try {
            account = account.withAccountId(accountMapper.insertAccount(account));
        } catch (RuntimeException e) {
            NameReservationErrors.userMessage(e).ifPresent(message -> {
                // Preserve the JDBC cause so other plugin classloaders can classify the signal.
                throw new ConflictException(message, e);
            });
            throw e;
        }
        accountMapper.seedBalance(account.getAccountId());
        log.debug(
                "Created {} account '{}' (id={}, owner={})",
                accountType,
                displayName,
                account.getAccountId(),
                ownerUuid);
        return account;
    }

    @Override
    @Transactional
    public void updateAccount(Account account) {
        Objects.requireNonNull(account, "account");
        if (account.getDisplayName() != null) {
            account = account.withDisplayName(account.getDisplayName().replaceAll("^ +| +$", ""));
        }
        if (accountMapper.findById(account.getAccountId()) == null) {
            throw new IllegalArgumentException("Account not found: " + account.getAccountId());
        }
        try {
            accountMapper.updateAccount(account);
        } catch (RuntimeException e) {
            NameReservationErrors.userMessage(e).ifPresent(message -> {
                // Preserve the JDBC cause so other plugin classloaders can classify the signal.
                throw new ConflictException(message, e);
            });
            throw e;
        }
    }

    @Override
    @Transactional
    public void renameAccount(int accountId, String displayName) {
        Objects.requireNonNull(displayName, "displayName");
        String trimmed = displayName.replaceAll("^ +| +$", "");
        try {
            if (accountMapper.updateDisplayName(accountId, trimmed) == 0 && accountMapper.findById(accountId) == null) {
                throw new IllegalArgumentException("Account not found: " + accountId);
            }
        } catch (RuntimeException e) {
            NameReservationErrors.userMessage(e).ifPresent(message -> {
                // Preserve the JDBC cause so other plugin classloaders can classify the signal.
                throw new ConflictException(message, e);
            });
            throw e;
        }
    }

    @Override
    @Transactional
    public void reassignOwner(int accountId, UUID newOwnerUuid) {
        Objects.requireNonNull(newOwnerUuid, "newOwnerUuid");
        Account account = accountMapper.findById(accountId);
        if (account == null) {
            throw new IllegalArgumentException("Account not found: " + accountId);
        }
        accountMapper.updateOwner(accountId, newOwnerUuid);
        log.debug("Reassigned owner of account id={} to {}", accountId, newOwnerUuid);
    }

    @Override
    @Transactional
    public void archiveAccount(int accountId) {
        Account account = accountMapper.findById(accountId);
        if (account == null) throw new IllegalArgumentException("Account not found: " + accountId);
        account = account.withArchived(true);
        accountMapper.updateAccount(account);
        log.debug("Archived account id={}", accountId);
    }

    @Override
    @Transactional
    public void unarchiveAccount(int accountId) {
        Account account = accountMapper.findById(accountId);
        if (account == null) throw new IllegalArgumentException("Account not found: " + accountId);
        account = account.withArchived(false);
        accountMapper.updateAccount(account);
        log.debug("Unarchived account id={}", accountId);
    }

    // ---- Government account lookup ----

    @Override
    @Transactional
    public Account getGovernmentAccountByName(String name) {
        return accountMapper.findGovernmentAccountByName(name);
    }

    @Override
    @Transactional
    public boolean hasGovernmentNameCollision(UUID playerUuid) {
        return accountMapper.hasGovernmentNameCollision(playerUuid);
    }

    @Override
    @Transactional
    public boolean governmentAccountExists(String name) {
        return accountMapper.existsGovernmentAccountByName(name);
    }

    @Override
    @Transactional
    public List<Account> listGovernmentAccounts() {
        return accountMapper.findAllGovernmentAccounts();
    }

    @Override
    @Transactional
    public Account getBusinessAccountByName(String name) {
        return accountMapper.findBusinessAccountByName(name);
    }

    /**
     * When the name namespace is enforced, a bare label or "<label> Corporate Account" resolves only
     * if exactly one active BUSINESS account carries it. Otherwise the pick between duplicates would be
     * arbitrary. The firm lookup (step 1) is unchanged, and so is everything while not enforcing.
     *
     * <p>Deliberately not {@code @Transactional}: the interface's default method never was. Each
     * lookup keeps its own short transaction, and no Treasury connection is held while the Business
     * plugin answers step 1.
     */
    @Override
    public Account resolveBusinessAccountByToken(String token) {
        if (!NameNamespaceFlags.isEnforcing(flags::isEnabled)) {
            return AccountService.super.resolveBusinessAccountByToken(token);
        }
        java.util.OptionalInt firmAccountId = findFirmDefaultAccountId(token);
        if (firmAccountId.isPresent()) {
            return activeAccountOrNull(firmAccountId.getAsInt());
        }
        // An ambiguous label stops the lookup: falling through to the next form would still be a guess.
        List<Account> plain = accountMapper.findActiveBusinessAccountsByName(token);
        if (plain.size() > 1) return null;
        if (plain.size() == 1) return plain.get(0);
        List<Account> corporate = accountMapper.findActiveBusinessAccountsByName(token + " Corporate Account");
        return corporate.size() == 1 ? corporate.get(0) : null;
    }

    @Override
    @Transactional
    public java.util.Optional<Integer> findRedirectedAccount(UUID uuid) {
        if (uuid == null) return java.util.Optional.empty();
        // Cache-backed: the full redirect set is mirrored in memory, so a hit
        // never touches the DB. Stays @Transactional so the one-time lazy warm
        // (a single bulk read) joins the caller's MyBatis session.
        return java.util.Optional.ofNullable(redirectCache.get(uuid));
    }

    // ---- Balance top ----

    private record TopKey(int offset, int limit) {}

    /**
     * The /baltop and /economy caches for one configured lifetime. A value is served for
     * {@code seconds}, then refreshed by the next reader, and dropped after four times that.
     */
    private record LeaderboardCaches(
            int seconds,
            RefreshingCache<TopKey, Page<BalanceEntry>> topBalances,
            RefreshingCache<Boolean, EconomySummary> economySummary) {}

    private final Object leaderboardLock = new Object();
    private volatile LeaderboardCaches leaderboardCaches;

    /**
     * The caches for {@code limits.leaderboard-cache-seconds}, rebuilt when a reload changes
     * the value. Empty when the value is 0, which turns the cache off.
     */
    private java.util.Optional<LeaderboardCaches> leaderboardCaches() {
        int seconds = limits.getLeaderboardCacheSeconds();
        if (seconds <= 0) return java.util.Optional.empty();
        LeaderboardCaches current = leaderboardCaches;
        if (current == null || current.seconds() != seconds) {
            synchronized (leaderboardLock) {
                current = leaderboardCaches;
                if (current == null || current.seconds() != seconds) {
                    long ttlMs = seconds * 1000L;
                    current = new LeaderboardCaches(
                            seconds,
                            newLeaderboardCache(this::loadTopBalances, ttlMs, 256, "balance leaderboard"),
                            newLeaderboardCache(ignored -> computeEconomySummary(), ttlMs, 1, "economy summary"));
                    leaderboardCaches = current;
                }
            }
        }
        return java.util.Optional.of(current);
    }

    private <K, V> RefreshingCache<K, V> newLeaderboardCache(
            java.util.function.Function<K, V> loader, long ttlMs, int maxEntries, String what) {
        return new RefreshingCache<>(
                loader,
                Runnable::run,
                System::currentTimeMillis,
                ttlMs,
                ttlMs * 4,
                ttlMs,
                maxEntries,
                e -> log.warn("Refreshing the {} failed", what, e));
    }

    private Page<BalanceEntry> loadTopBalances(TopKey key) {
        return new Page<>(
                accountMapper.getTopBalances(key.limit(), key.offset()),
                accountMapper.countPersonalAccounts(),
                key.offset(),
                key.limit());
    }

    @Override
    public Page<BalanceEntry> getTopBalances(int offset, int limit) {
        TopKey key = new TopKey(offset, limit);
        return leaderboardCaches()
                .map(caches -> caches.topBalances().getBlocking(key))
                .orElseGet(() -> loadTopBalances(key));
    }

    @Override
    public Page<BalanceEntry> getTopBalancesAmong(Collection<UUID> owners, int offset, int limit) {
        if (owners == null || owners.isEmpty()) return new Page<>(List.of(), 0, offset, limit);
        // Bounded by the online player count, so one query and an in-memory page.
        List<BalanceEntry> ranked = accountMapper.getBalancesForOwners(owners);
        int from = Math.min(offset, ranked.size());
        int to = (int) Math.min((long) from + limit, ranked.size());
        return new Page<>(ranked.subList(from, to), ranked.size(), offset, limit);
    }

    @Override
    public EconomySummary getEconomySummary() {
        return leaderboardCaches()
                .map(caches -> caches.economySummary().getBlocking(Boolean.TRUE))
                .orElseGet(this::computeEconomySummary);
    }

    private EconomySummary computeEconomySummary() {
        BigDecimal personal = BigDecimal.ZERO;
        BigDecimal business = BigDecimal.ZERO;
        BigDecimal government = BigDecimal.ZERO;

        for (AccountTypeTotal row : accountMapper.getEconomyTotalsByType()) {
            BigDecimal total = row.getTotal() != null ? row.getTotal() : BigDecimal.ZERO;
            switch (row.getAccountType()) {
                case PERSONAL -> personal = total;
                case BUSINESS -> business = total;
                case GOVERNMENT -> government = total;
                default -> {
                    /* SYSTEM is excluded by the query */
                }
            }
        }
        return new EconomySummary(personal, business, government);
    }

    // ---- Formatting ----

    @Override
    public String formatAmount(BigDecimal amount) {
        // Rebuild the formatter if economy.format changed via /treasury reload, so the
        // pattern updates live like the currency names (ADT format-pattern-not-reloaded).
        String current = economyConfig.getEconomyFormat();
        if (!current.equals(formatterPattern)) {
            formatter = newFormatter(current);
            formatterPattern = current;
        }
        BigDecimal scaled = amount.setScale(2, RoundingMode.HALF_EVEN);
        return formatter.get().format(scaled);
    }

    @Override
    public String getCurrencyNameSingular() {
        return economyConfig.getCurrencyNameSingular();
    }

    @Override
    public String getCurrencyNamePlural() {
        return economyConfig.getCurrencyNamePlural();
    }

    // ---- Private helpers ----

    static Account buildPersonalAccount(UUID ownerUuid) {
        Account account = Account.builder()
                .accountType(AccountType.PERSONAL)
                .ownerUuid(ownerUuid)
                .displayName(ownerUuid.toString())
                .requiresAuthorization(false)
                .isArchived(false)
                .allowOverdraft(false)
                .creditLimit(BigDecimal.ZERO)
                .build();
        return account;
    }
}
