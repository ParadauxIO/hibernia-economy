package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.paradaux.business.api.BusinessApi;
import io.paradaux.business.api.FirmApi;
import io.paradaux.business.api.StaffApi;
import io.paradaux.business.model.Firm;
import io.paradaux.business.model.RolePermission;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.services.BusinessAccountService;
import io.paradaux.chestshop.utils.BusinessAccountUtil;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.AccountType;
import java.util.Locale;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Read-only firm-account resolution and access checks over mocked Treasury/Business APIs — the
 * {@code B:<base36>} native form, the legacy firm-name form, and the permission fallbacks.
 */
class BusinessAccountServiceImplTest {

    private TreasuryApi treasury;
    private BusinessApi business;
    private FirmApi firms;
    private StaffApi staff;
    private BusinessAccountServiceImpl service;
    private final java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000);

    @BeforeEach
    void setUp() {
        treasury = mock(TreasuryApi.class);
        business = mock(BusinessApi.class);
        firms = mock(FirmApi.class);
        staff = mock(StaffApi.class);
        lenient().when(business.firms()).thenReturn(firms);
        lenient().when(business.staff()).thenReturn(staff);
        service = new BusinessAccountServiceImpl(Runnable::run, () -> false, now::get);
    }

    private static io.paradaux.treasury.model.economy.Account treasuryAccount(int id, String display) {
        return treasuryAccount(id, display, AccountType.BUSINESS);
    }

    private static io.paradaux.treasury.model.economy.Account treasuryAccount(
            int id, String display, AccountType type) {
        io.paradaux.treasury.model.economy.Account a = io.paradaux.treasury.model.economy.Account.builder()
                .accountId(id)
                .displayName(display)
                .accountType(type)
                .build();
        return a;
    }

    // ── resolveBusinessAccount ────────────────────────────────────────────────

    @Test
    void resolve_rejectsNullShortAndNonPrefixedNames() {
        service.bind(treasury, business);
        assertThat(service.resolveBusinessAccount(null)).isNull();
        assertThat(service.resolveBusinessAccount("B:")).isNull(); // too short (< 3)
        assertThat(service.resolveBusinessAccount("XYZ")).isNull(); // no "B:" prefix
    }

    @Test
    void resolve_nativeBase36Id() {
        service.bind(treasury, business);
        when(treasury.getAccountById(46)).thenReturn(treasuryAccount(46, "Acme Corp")); // 1A base36 = 46

        Account account = service.resolveBusinessAccount("B:1A");

        assertThat(account).isNotNull();
        assertThat(account.getName()).isEqualTo("Acme Corp");
        assertThat(account.getShortName()).isEqualTo("B:1A");
        assertThat(account.getUuid()).isEqualTo(BusinessAccountUtil.toBusinessUuid(46));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(
            value = AccountType.class,
            names = {"PERSONAL", "GOVERNMENT", "SYSTEM"})
    void resolve_nativeIdRefusesNonBusinessAccounts(AccountType type) {
        // ADT-220: B:<id> must not let a shop pay out of a player's or government's account.
        service.bind(treasury, business);
        when(treasury.getAccountById(46)).thenReturn(treasuryAccount(46, "Victim", type));

        assertThat(service.resolveBusinessAccount("B:1A")).isNull();
    }

    @Test
    void resolve_nativeIdKeepsArchivedBusinessWalletForStockRecovery() {
        service.bind(treasury, business);
        var archived = treasuryAccount(46, "Disbanded");
        archived = archived.withArchived(true);
        when(treasury.getAccountById(46)).thenReturn(archived);

        assertThat(service.resolveBusinessAccount("B:1A")).isNotNull();
    }

    @Test
    void resolve_legacyFirmNameRefusesNonBusinessDefaultAccount() {
        service.bind(treasury, business);
        Firm firm = mock(Firm.class);
        when(firm.getDefaultAccountId()).thenReturn(7);
        when(firms.getFirm("My Shop")).thenReturn(firm);
        when(treasury.getAccountById(7)).thenReturn(treasuryAccount(7, "Someone", AccountType.PERSONAL));

        assertThat(service.resolveBusinessAccount("B:My Shop")).isNull();
    }

    @Test
    void resolve_legacyFirmName_fallsThroughToNameLookup() {
        service.bind(treasury, business);
        // "My Shop" is not base-36 (space) -> NumberFormatException -> firm-name lookup.
        Firm firm = mock(Firm.class);
        when(firm.getDefaultAccountId()).thenReturn(7);
        when(firms.getFirm("My Shop")).thenReturn(firm);
        when(treasury.getAccountById(7)).thenReturn(treasuryAccount(7, "My Shop Ltd"));

        Account account = service.resolveBusinessAccount("B:My Shop");

        assertThat(account).isNotNull();
        assertThat(account.getName()).isEqualTo("My Shop Ltd");
        assertThat(account.getUuid()).isEqualTo(BusinessAccountUtil.toBusinessUuid(7));
    }

    @Test
    void resolve_base36IdMissing_fallsBackToFirmLookup() {
        service.bind(treasury, business);
        when(treasury.getAccountById(46)).thenReturn(null); // no such treasury account for the id
        Firm firm = mock(Firm.class);
        when(firm.getDefaultAccountId()).thenReturn(99);
        when(firms.getFirm("1A")).thenReturn(firm);
        when(treasury.getAccountById(99)).thenReturn(treasuryAccount(99, "Recovered"));

        Account account = service.resolveBusinessAccount("B:1A");

        assertThat(account).isNotNull();
        assertThat(account.getName()).isEqualTo("Recovered");
    }

    @Test
    void resolve_firmWithoutDefaultAccount_yieldsNull() {
        service.bind(treasury, business);
        when(treasury.getAccountById(anyInt())).thenReturn(null);
        Firm firm = mock(Firm.class);
        when(firm.getDefaultAccountId()).thenReturn(null); // firm exists but has no default account
        when(firms.getFirm("1A")).thenReturn(firm);

        assertThat(service.resolveBusinessAccount("B:1A")).isNull();
    }

    @Test
    void resolve_base36IdMissing_andNoSuchFirm_yieldsNull() {
        service.bind(treasury, business);
        when(treasury.getAccountById(46)).thenReturn(null);
        when(firms.getFirm("1A")).thenReturn(null); // firm lookup misses too

        assertThat(service.resolveBusinessAccount("B:1A")).isNull();
    }

    @Test
    void resolve_noBusinessApi_andNoTreasuryAccount_yieldsNull() {
        service.bind(treasury, null);
        when(treasury.getAccountById(46)).thenReturn(null);

        assertThat(service.resolveBusinessAccount("B:1A")).isNull();
    }

    @Test
    void resolve_swallowsUnexpectedErrors() {
        service.bind(treasury, business);
        when(treasury.getAccountById(46)).thenThrow(new RuntimeException("db down"));

        assertThat(service.resolveBusinessAccount("B:1A")).isNull();
    }

    @Test
    void resolve_nativeBusinessShowsFirmRatherThanWalletLabel() {
        service.bind(treasury, business);
        when(treasury.getAccountById(46)).thenReturn(treasuryAccount(46, "ChestShops"));
        Firm firm = new Firm(7, "Acme Hardware", null, null, null, 99, null, null, null);
        when(firms.getFirmByAccountId(46)).thenReturn(firm);

        Account account = service.resolveBusinessAccount("B:1A");

        assertThat(account.getName()).isEqualTo("Acme Hardware");
        assertThat(account.getShortName()).isEqualTo("B:1A");
        assertThat(account.getUuid()).isEqualTo(BusinessAccountUtil.toBusinessUuid(46));
        // A rename is picked up by the background refresh once the short TTL has passed: the first
        // lookup after it still serves the old name, the next one the new name.
        when(firms.getFirmById(7)).thenReturn(new Firm(7, "Acme Renamed", null, null, null, 99, null, null, null));
        now.addAndGet(BusinessAccountServiceImpl.DISPLAY_NAME_REFRESH_MS);
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("Acme Hardware");
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("Acme Renamed");
    }

    @Test
    void resolve_aliasBusinessShowsFirmAndPreservesAliasIdentity() {
        service.bind(treasury, business);
        when(firms.resolveShopAlias("acme")).thenReturn(46);
        when(treasury.getAccountById(46)).thenReturn(treasuryAccount(46, "ChestShops"));
        Firm firm = new Firm(7, "Acme Hardware", null, null, null, 99, null, null, null);
        when(firms.getFirmByAccountId(46)).thenReturn(firm);

        Account account = service.resolveBusinessAccount("A:acme");

        assertThat(account.getName()).isEqualTo("Acme Hardware");
        assertThat(account.getShortName()).isEqualTo("A:acme");
        assertThat(account.getUuid()).isEqualTo(BusinessAccountUtil.toBusinessUuid(46));
    }

    @Test
    void resolve_legacyBusinessShowsFirmRatherThanWalletLabel() {
        service.bind(treasury, business);
        Firm firm = new Firm(7, "Acme Hardware", null, null, null, 46, null, null, null);
        when(firms.getFirm("Old Shop")).thenReturn(firm);
        when(firms.getFirmByAccountId(46)).thenReturn(firm);
        when(treasury.getAccountById(46)).thenReturn(treasuryAccount(46, "ChestShops"));

        Account account = service.resolveBusinessAccount("B:Old Shop");

        assertThat(account.getName()).isEqualTo("Acme Hardware");
        assertThat(account.getShortName()).isEqualTo("B:1A");
        assertThat(account.getUuid()).isEqualTo(BusinessAccountUtil.toBusinessUuid(46));
    }

    @Test
    void resolve_missingBusinessApiKeepsWalletLabelAndIdentity() {
        service.bind(treasury, null);
        when(treasury.getAccountById(46)).thenReturn(treasuryAccount(46, "ChestShops"));
        Account account = service.resolveBusinessAccount("B:1A");
        assertThat(account.getName()).isEqualTo("ChestShops");
        assertThat(account.getUuid()).isEqualTo(BusinessAccountUtil.toBusinessUuid(46));
    }

    @Test
    void resolve_blankFirmNameKeepsWalletLabel() {
        service.bind(treasury, business);
        when(treasury.getAccountById(46)).thenReturn(treasuryAccount(46, "ChestShops"));
        Firm firm = new Firm(null, " ", null, null, null, null, null, null, null);
        when(firms.getFirmByAccountId(46)).thenReturn(firm);
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("ChestShops");
        when(firms.getFirmByAccountId(46)).thenReturn(new Firm(null, null, null, null, null, null, null, null, null));
        assertThat(service.resolveBusinessAccount("B:1A").getName()).isEqualTo("ChestShops");
    }

    @Test
    void resolve_displayLookupFailureKeepsWalletIdentity() {
        service.bind(treasury, business);
        when(treasury.getAccountById(46)).thenReturn(treasuryAccount(46, "ChestShops"));
        when(firms.getFirmByAccountId(46)).thenThrow(new IllegalStateException("unavailable"));
        Account account = service.resolveBusinessAccount("B:1A");
        assertThat(account.getName()).isEqualTo("ChestShops");
        assertThat(account.getUuid()).isEqualTo(BusinessAccountUtil.toBusinessUuid(46));
    }

    // ── canAccessBusinessAccount ──────────────────────────────────────────────

    private Player player(UUID id) {
        Player p = mock(Player.class);
        lenient().when(p.getUniqueId()).thenReturn(id);
        lenient().when(p.getName()).thenReturn("player");
        return p;
    }

    private static Account businessAccount(int accountId) {
        return new Account(
                "Firm",
                "B:" + Integer.toString(accountId, 36).toUpperCase(Locale.ROOT),
                BusinessAccountUtil.toBusinessUuid(accountId));
    }

    @Test
    void access_rejectsNullOrNonBusinessAccounts() {
        service.bind(treasury, business);
        Player p = player(UUID.randomUUID());

        assertThat(service.canAccessBusinessAccount(p, null)).isFalse();
        assertThat(service.canAccessBusinessAccount(p, new Account("x", null, UUID.randomUUID())))
                .isFalse();
        assertThat(service.canAccessBusinessAccount(p, new Account("x", "P:1", UUID.randomUUID())))
                .isFalse();
        // "B:" short name but not a synthetic business UUID.
        assertThat(service.canAccessBusinessAccount(p, new Account("x", "B:1", UUID.randomUUID())))
                .isFalse();
    }

    @Test
    void creationDoesNotGrantStockOrDestruction() {
        service.bind(treasury, business);
        UUID pid = UUID.randomUUID();
        when(staff.hasPermissionForAccount(5, pid, RolePermission.CHESTSHOP_CREATE))
                .thenReturn(true);
        var account = businessAccount(5);
        var actor = player(pid);
        assertThat(service.canAccessBusinessAccount(actor, account, BusinessAccountService.Action.CREATE))
                .isTrue();
        assertThat(service.canAccessBusinessAccount(actor, account, BusinessAccountService.Action.DESTROY))
                .isFalse();
        assertThat(service.canAccessBusinessAccount(actor, account)).isFalse();
    }

    @Test
    void access_grantedByFirmStaffPermission() {
        service.bind(treasury, business);
        UUID pid = UUID.randomUUID();
        when(staff.hasPermissionForAccount(eq(5), eq(pid), eq(RolePermission.CHESTSHOP_STOCK)))
                .thenReturn(true);

        assertThat(service.canAccessBusinessAccount(player(pid), businessAccount(5)))
                .isTrue();
    }

    @Test
    void access_grantedToWalletOwnerWhenNoLiveFirmOwnsTheAccount() {
        service.bind(treasury, business);
        UUID pid = UUID.randomUUID();
        when(staff.hasPermissionForAccount(anyInt(), any(), any())).thenReturn(false);
        when(firms.getFirmByAccountId(5)).thenReturn(null); // disbanded -> former proprietor recovers stock
        when(treasury.getAccountById(5)).thenReturn(treasuryAccount(5, "Disbanded"));
        when(treasury.isOwnerForAccountId(pid, 5)).thenReturn(true);

        assertThat(service.canAccessBusinessAccount(player(pid), businessAccount(5)))
                .isTrue();
    }

    @Test
    void access_deniedToOthersWhenNoLiveFirmOwnsTheAccount() {
        // ADT-225: an unlinked wallet is recoverable by its owner only, not by every player.
        service.bind(treasury, business);
        UUID pid = UUID.randomUUID();
        when(staff.hasPermissionForAccount(anyInt(), any(), any())).thenReturn(false);
        when(firms.getFirmByAccountId(5)).thenReturn(null);
        when(treasury.getAccountById(5)).thenReturn(treasuryAccount(5, "Disbanded"));
        when(treasury.isOwnerForAccountId(pid, 5)).thenReturn(false);

        assertThat(service.canAccessBusinessAccount(player(pid), businessAccount(5)))
                .isFalse();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(
            value = AccountType.class,
            names = {"PERSONAL", "GOVERNMENT", "SYSTEM"})
    void access_unownedFallbackRefusesNonBusinessAccounts(AccountType type) {
        // ADT-220: no firm owns a personal or government account; that must not read as "disbanded".
        service.bind(treasury, business);
        when(staff.hasPermissionForAccount(anyInt(), any(), any())).thenReturn(false);
        when(firms.getFirmByAccountId(5)).thenReturn(null);
        when(treasury.getAccountById(5)).thenReturn(treasuryAccount(5, "Victim", type));

        assertThat(service.canAccessBusinessAccount(player(UUID.randomUUID()), businessAccount(5)))
                .isFalse();
    }

    @Test
    void access_deniedWhenFirmOwnsItButNoPermission() {
        service.bind(treasury, business);
        UUID pid = UUID.randomUUID();
        when(staff.hasPermissionForAccount(anyInt(), any(), any())).thenReturn(false);
        when(firms.getFirmByAccountId(5)).thenReturn(mock(Firm.class));

        assertThat(service.canAccessBusinessAccount(player(pid), businessAccount(5)))
                .isFalse();
    }

    @Test
    void access_onlyAllowsOwnerWhenBusinessAbsent() {
        service.bind(treasury, null);
        UUID pid = UUID.randomUUID();

        assertThat(service.canAccessBusinessAccount(player(pid), businessAccount(5)))
                .isFalse();
        org.mockito.Mockito.verify(treasury, org.mockito.Mockito.never()).isAccountMember(pid, 5);
        when(treasury.isOwnerForAccountId(pid, 5)).thenReturn(true);
        assertThat(service.canAccessBusinessAccount(player(pid), businessAccount(5)))
                .isTrue();

        // neither -> false
        when(treasury.isOwnerForAccountId(pid, 5)).thenReturn(false);
        assertThat(service.canAccessBusinessAccount(player(pid), businessAccount(5)))
                .isFalse();
    }

    @Test
    void access_swallowsUnexpectedErrors() {
        service.bind(treasury, business);
        when(business.staff()).thenThrow(new RuntimeException("boom"));

        assertThat(service.canAccessBusinessAccount(player(UUID.randomUUID()), businessAccount(5)))
                .isFalse();
    }

    @Test
    void resolve_aliasKeepsVisibleNameAndStableAccountIdentity() {
        service.bind(treasury, business);
        when(firms.resolveShopAlias("acme")).thenReturn(46);
        when(treasury.getAccountById(46)).thenReturn(treasuryAccount(46, "Acme"));
        Account result = service.resolveBusinessAccount("a:acme");
        assertThat(result.getShortName()).isEqualTo("A:acme");
        assertThat(result.getUuid()).isEqualTo(BusinessAccountUtil.toBusinessUuid(46));
        when(firms.resolveShopAlias("missing")).thenReturn(null);
        assertThat(service.resolveBusinessAccount("A:missing")).isNull();
        org.mockito.Mockito.verify(firms, org.mockito.Mockito.never()).getFirm(any());
    }

    @Test
    void resolve_aliasRequiresBusinessAndLiveAccount() {
        service.bind(treasury, null);
        assertThat(service.resolveBusinessAccount("A:acme")).isNull();
        service.bind(treasury, business);
        when(firms.resolveShopAlias("acme")).thenReturn(46);
        assertThat(service.resolveBusinessAccount("A:acme")).isNull();
        var account = treasuryAccount(46, "Acme");
        account = account.withArchived(true);
        when(treasury.getAccountById(46)).thenReturn(account);
        assertThat(service.resolveBusinessAccount("A:acme")).isNull();
    }

    @Test
    void resolve_aliasRejectsDigitsAndPunctuationBeforeLookup() {
        service.bind(treasury, business);
        for (String alias : java.util.List.of("123", "acme1", "ac1me", "1acme", "acme-shop", "acme_shop", "")) {
            assertThat(service.resolveBusinessAccount("A:" + alias)).isNull();
        }
        org.mockito.Mockito.verifyNoInteractions(firms, treasury);
    }

    @Test
    void resolve_retiredAtAliasFormNoLongerResolves() {
        // PAR-528: B:@alias was replaced by A:alias outright.
        service.bind(treasury, business);
        lenient().when(firms.resolveShopAlias("acme")).thenReturn(46);
        lenient().when(treasury.getAccountById(46)).thenReturn(treasuryAccount(46, "Acme"));

        assertThat(service.resolveBusinessAccount("B:@acme")).isNull();
        org.mockito.Mockito.verify(firms, org.mockito.Mockito.never()).resolveShopAlias(any());
    }

    @Test
    void access_grantedForAliasAccountByFirmStaffPermission() {
        service.bind(treasury, business);
        UUID pid = UUID.randomUUID();
        when(staff.hasPermissionForAccount(eq(46), eq(pid), eq(RolePermission.CHESTSHOP_STOCK)))
                .thenReturn(true);

        Account alias = new Account("Acme", "A:acme", BusinessAccountUtil.toBusinessUuid(46));
        assertThat(service.canAccessBusinessAccount(player(pid), alias)).isTrue();
    }
}
