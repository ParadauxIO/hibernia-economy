package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.api.BusinessApi;
import io.paradaux.business.model.RolePermission;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.services.BusinessAccountService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.utils.BusinessAccountUtil;
import io.paradaux.common.cache.RefreshingCache;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.AccountType;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Nullable;

/**
 * Resolves and access-checks Business-plugin firm accounts against the Treasury/Business APIs
 * (the {@code B:<base36 id>} owner sign form, and legacy firm-name form). Split out of
 * {@code EconomyService} (PAR-282): this is read-only account resolution, not money movement,
 * and hosting it in its own leaf service — holding just the API handles, depending on no other
 * ChestShop service — dissolves the former {@code AccountService ↔ EconomyService} construction
 * cycle (AccountService needed EconomyService <em>only</em> for these two methods, and now
 * depends on this leaf directly). The synthetic-UUID codec is the shared
 * {@link BusinessAccountUtil}.
 *
 * <p><b>Caching (PAR-592).</b> Resolution runs on shop interactions, often on the server main
 * thread, so the Business lookups beneath it are cached. Each is a bounded
 * {@link RefreshingCache} (stale-while-revalidate, single-flight refresh on the async scheduler):
 * <ul>
 *   <li>account id to firm id: positive results never expire. {@code firm_accounts} has a unique
 *       key on {@code account_id}, so an account is linked to at most one firm for its whole life
 *       (links are soft-removed, never moved to another firm).</li>
 *   <li>firm id to display name: short TTL, refreshed in the background.</li>
 *   <li>shop alias / legacy firm name to account id: short TTL, refreshed in the background.</li>
 * </ul>
 * On the main thread a cold alias or legacy-name lookup still loads synchronously once, because a
 * wrong "no such shop" answer is worse than one slow query; afterwards it is served from memory.
 * A cold display name falls back to the wallet label while the load runs. Access decisions
 * ({@link #canAccessBusinessAccount}) are <em>never</em> cached: permissions and link liveness
 * are read from Business on every call.
 */
@Singleton
@Slf4j
public class BusinessAccountServiceImpl implements BusinessAccountService {

    /** Effectively never: immutable mappings are not aged out. */
    private static final long FOREVER_MS = Long.MAX_VALUE / 4;

    static final long DISPLAY_NAME_REFRESH_MS = 60_000L;
    static final long DISPLAY_NAME_HARD_TTL_MS = 600_000L;
    static final long ROUTE_REFRESH_MS = 30_000L;
    static final long ROUTE_HARD_TTL_MS = 600_000L;
    static final long NEGATIVE_TTL_MS = 5_000L;
    static final int MAX_ENTRIES = 4_096;

    private volatile TreasuryApi treasury;

    @Nullable
    private volatile BusinessApi businessApi;

    private final BooleanSupplier onMainThread;
    private final RefreshingCache<Integer, Integer> firmIdByAccount;
    private final RefreshingCache<Integer, String> displayNameByFirm;
    private final RefreshingCache<String, Integer> accountByAlias;
    private final RefreshingCache<String, Integer> accountByLegacyName;

    @Inject
    public BusinessAccountServiceImpl(JavaPlugin plugin) {
        this(
                task -> Bukkit.getScheduler().runTaskAsynchronously(plugin, task),
                BusinessAccountServiceImpl::isServerMainThread,
                System::currentTimeMillis);
    }

    /** Standalone/test wiring: refreshes run inline and the caller is never treated as the main thread. */
    public BusinessAccountServiceImpl() {
        this(Runnable::run, () -> false, System::currentTimeMillis);
    }

    BusinessAccountServiceImpl(Executor executor, BooleanSupplier onMainThread, LongSupplier clock) {
        this.onMainThread = onMainThread;
        Consumer<Throwable> onError = e -> log.warn("Could not refresh Business lookup cache", e);
        this.displayNameByFirm = new RefreshingCache<>(
                firmId -> displayNameOf(requireBusiness().firms().getFirmById(firmId)),
                executor,
                clock,
                DISPLAY_NAME_REFRESH_MS,
                DISPLAY_NAME_HARD_TTL_MS,
                NEGATIVE_TTL_MS,
                MAX_ENTRIES,
                onError);
        this.firmIdByAccount = new RefreshingCache<>(
                accountId -> {
                    io.paradaux.business.model.Firm firm =
                            requireBusiness().firms().getFirmByAccountId(accountId);
                    if (firm == null) return null;
                    // The same query returned the firm: seed its display name so one load
                    // completes the whole display-name lookup.
                    displayNameByFirm.put(firm.getFirmId(), displayNameOf(firm));
                    return firm.getFirmId();
                },
                executor,
                clock,
                FOREVER_MS,
                FOREVER_MS,
                NEGATIVE_TTL_MS,
                MAX_ENTRIES,
                onError);
        this.accountByAlias = new RefreshingCache<>(
                alias -> requireBusiness().firms().resolveShopAlias(alias),
                executor,
                clock,
                ROUTE_REFRESH_MS,
                ROUTE_HARD_TTL_MS,
                NEGATIVE_TTL_MS,
                MAX_ENTRIES,
                onError);
        this.accountByLegacyName = new RefreshingCache<>(
                name -> {
                    io.paradaux.business.model.Firm firm =
                            requireBusiness().firms().getFirm(name);
                    return firm == null ? null : firm.getDefaultAccountId();
                },
                executor,
                clock,
                ROUTE_REFRESH_MS,
                ROUTE_HARD_TTL_MS,
                NEGATIVE_TTL_MS,
                MAX_ENTRIES,
                onError);
    }

    @Nullable
    private static String displayNameOf(io.paradaux.business.model.@Nullable Firm firm) {
        if (firm == null
                || firm.getDisplayName() == null
                || firm.getDisplayName().isBlank()) return null;
        return firm.getDisplayName();
    }

    private static boolean isServerMainThread() {
        try {
            return Bukkit.isPrimaryThread();
        } catch (RuntimeException noServer) {
            return false;
        }
    }

    private BusinessApi requireBusiness() {
        BusinessApi api = businessApi;
        if (api == null) throw new IllegalStateException("Business API not bound");
        return api;
    }

    /** Wire the resolved Treasury handle + optional Business API in once available (enable time). */
    @Override
    public void bind(TreasuryApi treasury, @Nullable BusinessApi businessApi) {
        this.treasury = treasury;
        this.businessApi = businessApi;
        firmIdByAccount.invalidateAll();
        displayNameByFirm.invalidateAll();
        accountByAlias.invalidateAll();
        accountByLegacyName.invalidateAll();
    }

    @Override
    public Account resolveBusinessAccount(String name) {
        if (name == null || name.length() < 3) {
            return null;
        }
        // A: is its own namespace, so an alias cannot collide with base-36 ids or legacy names.
        boolean alias = name.regionMatches(true, 0, "A:", 0, 2);
        if (!alias && !name.regionMatches(true, 0, "B:", 0, 2)) {
            return null;
        }
        try {
            String token = name.substring(2);
            int accountId = -1;
            io.paradaux.treasury.model.economy.Account treasuryAccount = null;

            if (alias) {
                if (businessApi == null || !token.matches("[A-Za-z]{1,12}")) return null;
                // Aliases are case-insensitive: one cache entry per alias, whatever the sign's case.
                Integer resolved = accountByAlias.getBlocking(token.toLowerCase(Locale.ROOT));
                if (resolved == null) return null;
                treasuryAccount = treasury.getAccountById(resolved);
                if (!isBusinessWallet(treasuryAccount) || treasuryAccount.isArchived()) return null;
                return new Account(
                        businessDisplayName(resolved, treasuryAccount.getDisplayName()),
                        "A:" + token,
                        BusinessAccountUtil.toBusinessUuid(resolved));
            }

            // Native form: the suffix is a base-36 Treasury account id (e.g. B:1A).
            try {
                accountId = Integer.parseInt(token, 36);
                treasuryAccount = treasury.getAccountById(accountId);
                // A B: id names a firm wallet only. Personal, government and system ids would
                // otherwise let any player open a shop paid out of someone else's account (ADT-220).
                if (!isBusinessWallet(treasuryAccount)) treasuryAccount = null;
            } catch (NumberFormatException notBase36) {
                // e.g. a legacy firm name containing spaces — fall through to the name lookup.
            }

            // Legacy form: the suffix is an old PlayerBusinesses firm *name* (e.g. b:My Shop).
            if (treasuryAccount == null && businessApi != null) {
                Integer defaultAccountId = accountByLegacyName.getBlocking(token);
                if (defaultAccountId != null) {
                    accountId = defaultAccountId;
                    treasuryAccount = treasury.getAccountById(accountId);
                    if (!isBusinessWallet(treasuryAccount)) treasuryAccount = null;
                }
            }

            if (treasuryAccount != null) {
                String displayName = businessDisplayName(accountId, treasuryAccount.getDisplayName());
                String shortName = SignService.businessAccountSignName(accountId);
                return new Account(displayName, shortName, BusinessAccountUtil.toBusinessUuid(accountId));
            }
        } catch (Exception e) {
            log.warn("Treasury: Could not resolve business account for " + name, e);
        }
        return null;
    }

    // Archived wallets still resolve: a disbanded firm's shops stay reachable for stock recovery (PAR-29).
    private static boolean isBusinessWallet(io.paradaux.treasury.model.economy.Account account) {
        return account != null && account.getAccountType() == AccountType.BUSINESS;
    }

    /**
     * The shop owner is the firm, not the label of its selected Treasury wallet. Display
     * enrichment only: on the main thread a cold entry returns the wallet label and warms the
     * cache in the background; elsewhere it loads inline.
     */
    private String businessDisplayName(int accountId, String walletName) {
        if (businessApi != null) {
            try {
                String name = firmDisplayName(accountId);
                if (name != null) return name;
            } catch (RuntimeException unavailable) {
                // Display enrichment must not change whether the existing wallet resolves.
                log.warn("Could not look up business shop owner display name; using wallet label", unavailable);
            }
        }
        return walletName;
    }

    @Override
    @Nullable
    public Integer firmIdOfAccount(int accountId) {
        return businessApi == null ? null : firmIdByAccount.getBlocking(accountId);
    }

    @Nullable
    private String firmDisplayName(int accountId) {
        if (onMainThread.getAsBoolean()) {
            Integer firmId = firmIdByAccount.getAsync(accountId, null);
            return firmId == null ? null : displayNameByFirm.getAsync(firmId, null);
        }
        Integer firmId = firmIdByAccount.getBlocking(accountId);
        return firmId == null ? null : displayNameByFirm.getBlocking(firmId);
    }

    /**
     * Whether {@code player} may use a business account as a shop owner. Authoritative: nothing
     * here is cached, every call reads Business/Treasury (PAR-592 caches only the immutable and
     * display-only lookups above).
     */
    @Override
    public boolean canAccessBusinessAccount(Player player, Account account, Action action) {
        return canAccessBusinessAccount(player.getUniqueId(), account, action);
    }

    @Override
    public boolean canAccessBusinessAccount(UUID playerUuid, Account account, Action action) {
        if (account == null || account.getShortName() == null) {
            return false;
        }
        String shortName = account.getShortName().toUpperCase(Locale.ROOT);
        if (!shortName.startsWith("B:") && !shortName.startsWith("A:")) {
            return false;
        }
        UUID uuid = account.getUuid();
        if (!BusinessAccountUtil.isBusinessUuid(uuid)) {
            return false;
        }
        try {
            int accountId = (int) uuid.getLeastSignificantBits();

            if (businessApi != null) {
                if (businessApi
                        .staff()
                        .hasPermissionForAccount(
                                accountId,
                                playerUuid,
                                switch (action) {
                                    case CREATE -> RolePermission.CHESTSHOP_CREATE;
                                    case DESTROY -> RolePermission.CHESTSHOP_DESTROY;
                                    case STOCK -> RolePermission.CHESTSHOP_STOCK;
                                })) {
                    return true;
                }
                // PAR-29: no live firm owns this account (disbanded, or archived and unlinked) —
                // its owner can still recover their stock. Only a business wallet qualifies: no
                // firm ever owns a personal or government account (ADT-220). Only the wallet's
                // Treasury owner, the firm's last proprietor, gets in (ADT-225).
                return businessApi.firms().getFirmByAccountId(accountId) == null
                        && isBusinessWallet(treasury.getAccountById(accountId))
                        && treasury.isOwnerForAccountId(playerUuid, accountId);
            }
            // Money access alone never authorizes stock operations.
            return treasury.isOwnerForAccountId(playerUuid, accountId);
        } catch (Exception e) {
            log.warn("Treasury: Could not check access for " + playerUuid + " on account " + account.getShortName(), e);
            return false;
        }
    }
}
