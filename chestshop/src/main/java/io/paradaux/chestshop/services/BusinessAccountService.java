package io.paradaux.chestshop.services;

import io.paradaux.business.api.BusinessApi;
import io.paradaux.chestshop.model.Account;
import io.paradaux.treasury.api.TreasuryApi;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

/**
 * Resolves and access-checks Business-plugin firm accounts against the Treasury/Business APIs
 * (the {@code B:<base36 id>} owner sign form, and legacy firm-name form). Split out of
 * {@code EconomyService} (PAR-282): this is read-only account resolution, not money movement,
 * and hosting it in its own leaf service — holding just the API handles, depending on no other
 * ChestShop service — dissolved the former {@code AccountService ↔ EconomyService} construction
 * cycle. The synthetic-UUID codec is the shared {@link io.paradaux.chestshop.utils.BusinessAccountUtil}.
 */
public interface BusinessAccountService {

    /** Wire the resolved Treasury handle + optional Business API in once available (enable time). */
    void bind(TreasuryApi treasury, @Nullable BusinessApi businessApi);

    /**
     * Resolve a business-account sign name ({@code B:<base36 id>}, {@code A:alias}, or a legacy
     * PlayerBusinesses firm name) to a ChestShop {@link Account}, or {@code null}.
     */
    Account resolveBusinessAccount(String name);

    /**
     * The firm that owns Treasury account {@code accountId}, or {@code null} when no firm does (or
     * Business is not installed). The link is immutable for the account's lifetime, so a hit is
     * served from memory forever; a cold lookup loads on the calling thread once. Used where a
     * firm id is only data (the market record), never for an access decision.
     */
    @Nullable
    Integer firmIdOfAccount(int accountId);

    enum Action {
        CREATE,
        DESTROY,
        STOCK
    }

    boolean canAccessBusinessAccount(Player player, Account account, Action action);

    /** Worker entry point. No live player state is read during ledger queries. */
    default boolean canAccessBusinessAccount(java.util.UUID playerId, Account account, Action action) {
        return false;
    }

    default boolean canAccessBusinessAccount(Player player, Account account) {
        return canAccessBusinessAccount(player, account, Action.STOCK);
    }
}
