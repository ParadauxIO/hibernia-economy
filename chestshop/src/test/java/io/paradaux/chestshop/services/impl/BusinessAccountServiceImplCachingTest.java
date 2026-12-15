package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.business.api.BusinessApi;
import io.paradaux.business.api.FirmApi;
import io.paradaux.business.api.StaffApi;
import io.paradaux.business.model.Firm;
import io.paradaux.business.model.RolePermission;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.utils.BusinessAccountUtil;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.AccountType;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * PAR-592: the immutable and display-only Business lookups under account resolution are cached
 * (and never queried on the main thread once warm), while access decisions stay authoritative.
 */
class BusinessAccountServiceImplCachingTest {

    private static final int ACCOUNT = 46; // "1A" in base 36
    private static final int FIRM = 7;

    private final Queue<Runnable> pending = new ArrayDeque<>();
    private final Executor manual = pending::add;
    private final AtomicBoolean mainThread = new AtomicBoolean(false);
    private final AtomicLong now = new AtomicLong(1_000);

    private TreasuryApi treasury;
    private FirmApi firms;
    private StaffApi staff;
    private BusinessAccountServiceImpl service;

    @BeforeEach
    void setUp() {
        treasury = mock(TreasuryApi.class);
        BusinessApi business = mock(BusinessApi.class);
        firms = mock(FirmApi.class);
        staff = mock(StaffApi.class);
        when(business.firms()).thenReturn(firms);
        when(business.staff()).thenReturn(staff);
        service = new BusinessAccountServiceImpl(manual, mainThread::get, now::get);
        service.bind(treasury, business);
        when(treasury.getAccountById(ACCOUNT)).thenReturn(wallet(ACCOUNT, "ChestShops", AccountType.BUSINESS));
    }

    private void runPending() {
        Runnable r;
        while ((r = pending.poll()) != null) r.run();
    }

    private static io.paradaux.treasury.model.economy.Account wallet(int id, String label, AccountType type) {
        return io.paradaux.treasury.model.economy.Account.builder()
                .accountId(id)
                .displayName(label)
                .accountType(type)
                .build();
    }

    private static Firm firm(String name) {
        return new Firm(FIRM, name, null, null, null, ACCOUNT, null, null, null);
    }

    private static Account businessAccount() {
        return new Account("Acme", "B:1A", BusinessAccountUtil.toBusinessUuid(ACCOUNT));
    }

    private static Player player(UUID id) {
        Player p = mock(Player.class);
        when(p.getUniqueId()).thenReturn(id);
        return p;
    }

    // ---- account -> firm id: immutable, cached without expiry ------------------

    @Test
    void accountToFirmIdIsCachedForeverAndOnlyTheNameRefreshes() {
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));
        when(firms.getFirmById(FIRM)).thenReturn(firm("Acme"));

        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("Acme");
        now.addAndGet(24L * 3_600_000L);
        service.resolveBusinessAccount("B:1A"); // name past its hard TTL: reloaded, id still cached
        runPending();
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("Acme");

        verify(firms, times(1)).getFirmByAccountId(ACCOUNT);
        verify(firms, times(1)).getFirmById(FIRM);
    }

    @Test
    void unlinkedAccountIsOnlyRememberedBrieflySoALaterLinkIsSeen() {
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(null);
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("ChestShops");
        service.resolveBusinessAccount("B:1A");
        verify(firms, times(1)).getFirmByAccountId(ACCOUNT);

        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));
        now.addAndGet(BusinessAccountServiceImpl.NEGATIVE_TTL_MS);

        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("Acme");
    }

    // ---- account -> firm id as data (market owner classification) --------------

    @Test
    void firmIdOfAccountIsLoadedOnceAndThenServedFromMemoryWhateverTheThread() {
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));

        assertThat(service.firmIdOfAccount(ACCOUNT)).isEqualTo(FIRM); // cold: loads on the caller
        mainThread.set(true);
        now.addAndGet(24L * 3_600_000L);
        assertThat(service.firmIdOfAccount(ACCOUNT)).isEqualTo(FIRM);

        verify(firms, times(1)).getFirmByAccountId(ACCOUNT);
    }

    @Test
    void firmIdOfAnAccountNoFirmOwnsIsNullAndRetriedOnlyAfterTheNegativeTtl() {
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(null);

        assertThat(service.firmIdOfAccount(ACCOUNT)).isNull();
        assertThat(service.firmIdOfAccount(ACCOUNT)).isNull();
        verify(firms, times(1)).getFirmByAccountId(ACCOUNT);

        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));
        now.addAndGet(BusinessAccountServiceImpl.NEGATIVE_TTL_MS);
        assertThat(service.firmIdOfAccount(ACCOUNT)).isEqualTo(FIRM);
    }

    @Test
    void firmIdOfAccountWithoutTheBusinessPluginIsNullAndAsksNothing() {
        BusinessAccountServiceImpl noBusiness = new BusinessAccountServiceImpl(manual, mainThread::get, now::get);
        noBusiness.bind(treasury, null);

        assertThat(noBusiness.firmIdOfAccount(ACCOUNT)).isNull();

        verifyNoInteractions(firms);
    }

    @Test
    void rebindingForgetsTheFirmsOfTheOldBusinessApi() {
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));
        assertThat(service.firmIdOfAccount(ACCOUNT)).isEqualTo(FIRM);

        BusinessApi other = mock(BusinessApi.class);
        FirmApi otherFirms = mock(FirmApi.class);
        when(other.firms()).thenReturn(otherFirms);
        when(otherFirms.getFirmByAccountId(ACCOUNT)).thenReturn(null);
        service.bind(treasury, other);

        assertThat(service.firmIdOfAccount(ACCOUNT)).isNull();
    }

    // ---- main thread: no Business query for the display name -------------------

    @Test
    void mainThreadColdDisplayNameUsesWalletLabelAndWarmsInBackground() {
        mainThread.set(true);
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));

        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("ChestShops");
        verifyNoInteractions(firms);
        assertThat(pending).hasSize(1);

        runPending();
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("Acme");
        verify(firms, times(1)).getFirmByAccountId(ACCOUNT);
    }

    @Test
    void mainThreadStaleDisplayNameIsServedWhileRefreshingOffThread() {
        mainThread.set(true);
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));
        service.resolveBusinessAccount("B:1A");
        runPending();
        clearInvocations(firms);

        when(firms.getFirmById(FIRM)).thenReturn(firm("Acme Renamed"));
        now.addAndGet(BusinessAccountServiceImpl.DISPLAY_NAME_REFRESH_MS);

        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("Acme");
        verify(firms, never()).getFirmById(anyInt());
        runPending();
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("Acme Renamed");
    }

    @Test
    void displayNameFailureOnTheWorkerLeavesTheWalletLabel() {
        mainThread.set(true);
        when(firms.getFirmByAccountId(ACCOUNT)).thenThrow(new IllegalStateException("db down"));

        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("ChestShops");
        runPending();
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("ChestShops");
    }

    // ---- shop alias: short TTL, case-insensitive, single entry -----------------

    @Test
    void aliasIsCachedAcrossCasesAndRefreshedInTheBackgroundAfterTheTtl() {
        when(firms.resolveShopAlias("acme")).thenReturn(ACCOUNT);

        assertThat(service.resolveBusinessAccount("A:Acme").getShortName()).isEqualTo("A:Acme");
        assertThat(service.resolveBusinessAccount("A:ACME").getShortName()).isEqualTo("A:ACME");
        verify(firms, times(1)).resolveShopAlias("acme");

        // The alias moves to nowhere: after the TTL the old route is still served once while the
        // refresh runs off-thread, then it stops resolving.
        mainThread.set(true);
        when(firms.resolveShopAlias("acme")).thenReturn(null);
        now.addAndGet(BusinessAccountServiceImpl.ROUTE_REFRESH_MS);
        assertThat(service.resolveBusinessAccount("A:acme")).isNotNull();
        verify(firms, times(1)).resolveShopAlias("acme");
        runPending();
        assertThat(service.resolveBusinessAccount("A:acme")).isNull();
    }

    @Test
    void unknownAliasIsRememberedBrieflyThenReChecked() {
        when(firms.resolveShopAlias("ghost")).thenReturn(null);

        assertThat(service.resolveBusinessAccount("A:ghost")).isNull();
        assertThat(service.resolveBusinessAccount("A:ghost")).isNull();
        verify(firms, times(1)).resolveShopAlias("ghost");

        when(firms.resolveShopAlias("ghost")).thenReturn(ACCOUNT);
        now.addAndGet(BusinessAccountServiceImpl.NEGATIVE_TTL_MS);
        assertThat(service.resolveBusinessAccount("A:ghost")).isNotNull();
    }

    @Test
    void aliasLookupIsNotServedPastTheHardTtl() {
        when(firms.resolveShopAlias("acme")).thenReturn(ACCOUNT);
        service.resolveBusinessAccount("A:acme");

        when(firms.resolveShopAlias("acme")).thenReturn(null);
        now.addAndGet(BusinessAccountServiceImpl.ROUTE_HARD_TTL_MS);

        assertThat(service.resolveBusinessAccount("A:acme")).isNull();
    }

    // ---- legacy firm name ------------------------------------------------------

    @Test
    void legacyFirmNameRouteIsCached() {
        when(firms.getFirm("Old Shop")).thenReturn(firm("Acme"));
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));
        Firm withDefault = new Firm(FIRM, "Acme", null, null, null, ACCOUNT, null, null, null);
        when(firms.getFirm("Old Shop")).thenReturn(withDefault);

        assertThat(service.resolveBusinessAccount("B:Old Shop")).isNotNull();
        assertThat(service.resolveBusinessAccount("B:Old Shop")).isNotNull();

        verify(firms, times(1)).getFirm("Old Shop");
    }

    @Test
    void rebindingDropsEveryCachedLookup() {
        when(firms.resolveShopAlias("acme")).thenReturn(ACCOUNT);
        service.resolveBusinessAccount("A:acme");

        BusinessApi other = mock(BusinessApi.class);
        FirmApi otherFirms = mock(FirmApi.class);
        when(other.firms()).thenReturn(otherFirms);
        when(otherFirms.resolveShopAlias("acme")).thenReturn(null);
        service.bind(treasury, other);

        assertThat(service.resolveBusinessAccount("A:acme")).isNull();
    }

    // ---- access decisions are never cached -------------------------------------

    @Test
    void permissionChecksAreNeverCached() {
        UUID playerId = UUID.randomUUID();
        Player p = player(playerId);
        when(staff.hasPermissionForAccount(ACCOUNT, playerId, RolePermission.CHESTSHOP_STOCK))
                .thenReturn(true)
                .thenReturn(false);
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));

        assertThat(service.canAccessBusinessAccount(p, businessAccount())).isTrue();
        // Permission revoked: the very next check must see it, with no TTL in between.
        assertThat(service.canAccessBusinessAccount(p, businessAccount())).isFalse();

        verify(staff, times(2)).hasPermissionForAccount(ACCOUNT, playerId, RolePermission.CHESTSHOP_STOCK);
    }

    @Test
    void accessChecksStayLiveEvenAfterTheFirmIdIsCached() {
        UUID owner = UUID.randomUUID();
        Player p = player(owner);
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));
        when(firms.getFirmById(FIRM)).thenReturn(firm("Acme"));
        service.resolveBusinessAccount("B:1A"); // caches account -> firm
        when(staff.hasPermissionForAccount(eq(ACCOUNT), any(), any())).thenReturn(false);
        when(treasury.isOwnerForAccountId(owner, ACCOUNT)).thenReturn(true);

        // The firm is live, so the wallet owner is not a recoverer.
        assertThat(service.canAccessBusinessAccount(p, businessAccount())).isFalse();

        // The firm disbands and unlinks: the cached id must not keep the owner out.
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(null);
        assertThat(service.canAccessBusinessAccount(p, businessAccount())).isTrue();
    }

    @Test
    void refreshThatFindsNoFirmOrNoNameFallsBackToTheWalletLabel() {
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("Acme");

        now.addAndGet(BusinessAccountServiceImpl.DISPLAY_NAME_HARD_TTL_MS);
        when(firms.getFirmById(FIRM)).thenReturn(null);
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("ChestShops");

        now.addAndGet(BusinessAccountServiceImpl.DISPLAY_NAME_HARD_TTL_MS);
        when(firms.getFirmById(FIRM)).thenReturn(new Firm(FIRM, null, null, null, null, ACCOUNT, null, null, null));
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("ChestShops");
    }

    @Test
    void productionConstructorResolvesWithoutAServerPresent() {
        BusinessAccountServiceImpl injected =
                new BusinessAccountServiceImpl(mock(org.bukkit.plugin.java.JavaPlugin.class));
        BusinessApi business = mock(BusinessApi.class);
        when(business.firms()).thenReturn(firms);
        when(firms.getFirmByAccountId(ACCOUNT)).thenReturn(firm("Acme"));
        injected.bind(treasury, business);

        // With no Bukkit server (or no scheduler) the lookup must still answer, never throw.
        assertThat(injected.resolveBusinessAccount("B:1A")).isNotNull();
    }
}
