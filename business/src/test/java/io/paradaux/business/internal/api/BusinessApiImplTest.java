package io.paradaux.business.internal.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmEmployee;
import io.paradaux.business.internal.model.FirmPlayer;
import io.paradaux.business.internal.model.FirmRole;
import io.paradaux.business.internal.model.FirmRolePermission;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.business.services.FirmRequestService;
import io.paradaux.business.services.FirmRoleService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.services.FirmTransactionService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BusinessApiImplTest {

    @Mock
    FirmService firmService;

    @Mock
    FirmStaffService staffService;

    @Mock
    FirmRoleService roleService;

    @Mock
    FirmRequestService requestService;

    @Mock
    FirmPlayerService playerService;

    @Mock
    FirmAccountService accountService;

    @Mock
    FirmTransactionService transactionService;

    private BusinessApiImpl api;
    private final UUID actor = UUID.randomUUID();
    private final UUID target = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        api = new BusinessApiImpl(
                firmService,
                staffService,
                roleService,
                requestService,
                playerService,
                accountService,
                transactionService);
    }

    @Test
    void firms_shopAliasResolvesThroughAccountService() {
        when(accountService.resolveShopAlias("acme")).thenReturn(46);
        when(accountService.resolveShopAlias("unknown")).thenReturn(null);
        assertThat(api.firms().resolveShopAlias("acme")).isEqualTo(46);
        assertThat(api.firms().resolveShopAlias("unknown")).isNull();
    }

    // ---- FirmApi delegate ----

    @Test
    void firms_getFirm_delegates() {
        Firm f = new Firm();
        when(firmService.getAnyFirmByNameOrId("Acme")).thenReturn(f);
        assertThat(api.firms().getFirm("Acme"))
                .isEqualTo(new io.paradaux.business.model.Firm(null, null, null, null, null, null, null, null, null));
    }

    @Test
    void firms_getFirmByName_doesNotInterpretNumericNamesAsIds() {
        Firm named = new Firm();
        named.setFirmId(99);
        when(firmService.getAnyFirmByName("42")).thenReturn(named);
        assertThat(api.firms().getFirmByName("42"))
                .extracting(io.paradaux.business.model.Firm::getFirmId)
                .isEqualTo(99);
        verify(firmService, never()).getAnyFirmByNameOrId(any());
        verify(firmService, never()).getAnyFirmById(anyInt());
    }

    @Test
    void firms_getTotalBalance_delegates() {
        when(transactionService.getAggregateBalance(7)).thenReturn(new java.math.BigDecimal("1234.50"));
        assertThat(api.firms().getTotalBalance(7)).isEqualByComparingTo("1234.50");
    }

    @Test
    void firms_getFormattedTotalBalance_delegates() {
        when(transactionService.getFormattedAggregateBalance(7)).thenReturn("$1,234.50");
        assertThat(api.firms().getFormattedTotalBalance(7)).isEqualTo("$1,234.50");
    }

    @Test
    void firms_listFirms_delegates() {
        when(firmService.listAllFirms(2, 5)).thenReturn(List.of(new Firm()));
        assertThat(api.firms().listFirms(2, 5)).hasSize(1);
    }

    @Test
    void firms_getPlayerFirms_delegates() {
        when(firmService.listOwnedOrMemberFirms(actor)).thenReturn(List.of(new Firm()));
        assertThat(api.firms().getPlayerFirms(actor)).hasSize(1);
    }

    @Test
    void firms_createFirm_delegates() {
        Firm f = new Firm();
        when(firmService.createFirm("Acme", actor)).thenReturn(f);
        assertThat(api.firms().createFirm("Acme", actor))
                .isEqualTo(new io.paradaux.business.model.Firm(null, null, null, null, null, null, null, null, null));
    }

    @Test
    void firms_disbandFirm_requiresProprietor_andNeverStartsTheDrain() {
        when(firmService.isProprietor(7, actor)).thenReturn(false);
        assertThatThrownBy(() -> api.firms().disbandFirm(7, actor))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Only the proprietor");
        verify(firmService, never()).disbandFirm(anyInt(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true}) // fresh disband, or a resumed partial one
    void firms_disbandFirm_completeDrain_returnsNormally(boolean resumed) {
        when(firmService.isProprietor(7, actor)).thenReturn(true);
        when(firmService.disbandFirm(7, actor)).thenReturn(new FirmService.DisbandResult(resumed, List.of()));
        assertThatCode(() -> api.firms().disbandFirm(7, actor)).doesNotThrowAnyException();
        verify(firmService).disbandFirm(7, actor);
    }

    @Test
    void firms_disbandFirm_partialDrain_isSurfacedNotReportedAsSuccess() {
        when(firmService.isProprietor(7, actor)).thenReturn(true);
        when(firmService.disbandFirm(7, actor)).thenReturn(new FirmService.DisbandResult(false, List.of(41, 42)));
        assertThatThrownBy(() -> api.firms().disbandFirm(7, actor))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2 account(s) could not be drained");
    }

    @Test
    void firms_setHq_requiresAdmin() {
        when(staffService.hasPermission(7, actor, RolePermission.PROFILE_HQ)).thenReturn(false);
        assertThatThrownBy(() -> api.firms().setHq(7, "plot", actor)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void firms_setHq_succeedsForAdmin() {
        when(staffService.hasPermission(7, actor, RolePermission.PROFILE_HQ)).thenReturn(true);
        api.firms().setHq(7, "plot", actor);
        verify(firmService).updateFirmHq(7, "plot", actor);
    }

    @Test
    void firms_setDiscord_requiresAdmin() {
        when(staffService.hasPermission(7, actor, RolePermission.PROFILE_DISCORD))
                .thenReturn(false);
        assertThatThrownBy(() -> api.firms().setDiscord(7, "url", actor)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void firms_setDiscord_succeedsForAdmin() {
        when(staffService.hasPermission(7, actor, RolePermission.PROFILE_DISCORD))
                .thenReturn(true);
        api.firms().setDiscord(7, "url", actor);
        verify(firmService).updateFirmDiscord(7, "url", actor);
    }

    @Test
    void firms_isProprietor_delegatesToTheActiveCheck() {
        when(firmService.isActiveProprietor(7, actor)).thenReturn(true);
        assertThat(api.firms().isProprietor(7, actor)).isTrue();
    }

    @Test
    void firms_getFirmByAccountId_unknown_returnsNull() {
        when(accountService.getFirmIdByAccountId(99)).thenReturn(null);
        assertThat(api.firms().getFirmByAccountId(99)).isNull();
    }

    @Test
    void firms_getFirmByAccountId_resolvesById() {
        Firm f = new Firm();
        when(accountService.getFirmIdByAccountId(99)).thenReturn(7);
        when(firmService.getAnyFirmById(7)).thenReturn(f);
        assertThat(api.firms().getFirmByAccountId(99))
                .isEqualTo(new io.paradaux.business.model.Firm(null, null, null, null, null, null, null, null, null));
    }

    @Test
    void firms_olderProviderReportsUnsupportedAccountListing() {
        var legacy = org.mockito.Mockito.mock(
                io.paradaux.business.api.FirmApi.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        assertThatThrownBy(() -> legacy.getAccountIds(7)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void firms_accountIdsIncludeAllLinksAndRoundTripToArchivedFirm() {
        Firm firm = new Firm();
        firm.setFirmId(7);
        firm.setArchived(true);
        when(accountService.listAccountIds(7)).thenReturn(List.of(41, 42));
        when(firmService.getAnyFirmById(7)).thenReturn(firm);
        for (int accountId : List.of(41, 42)) {
            when(accountService.getFirmIdByAccountId(accountId)).thenReturn(7);
        }

        assertThat(api.firms().getAccountIds(7)).containsExactlyInAnyOrder(41, 42);
        for (int accountId : api.firms().getAccountIds(7)) {
            assertThat(api.firms().getFirmIdByAccountId(accountId)).isEqualTo(7);
            assertThat(api.firms().getFirmByAccountId(accountId))
                    .extracting(
                            io.paradaux.business.model.Firm::getFirmId, io.paradaux.business.model.Firm::getArchived)
                    .containsExactly(7, true);
        }
    }

    @Test
    void firms_unknownOrUnlinkedAccountsHaveNoResolution() {
        when(accountService.listAccountIds(999)).thenReturn(List.of());
        assertThat(api.firms().getAccountIds(999)).isEmpty();
        assertThat(api.firms().getFirmIdByAccountId(999)).isNull();
        assertThat(api.firms().getDefaultAccountId(999)).isNull();
    }

    @Test
    void firms_defaultAccountUsesConfiguredValueWithoutFallback() {
        Firm firm = new Firm();
        firm.setDefaultAccountId(42);
        when(firmService.getAnyFirmById(7)).thenReturn(firm);
        assertThat(api.firms().getDefaultAccountId(7)).isEqualTo(42);
        firm.setDefaultAccountId(null);
        assertThat(api.firms().getDefaultAccountId(7)).isNull();
    }

    // ---- StaffApi delegate ----

    @Test
    void staff_getEmployees_delegates() {
        when(staffService.getCurrentEmployees(7)).thenReturn(List.of(new FirmEmployee()));
        assertThat(api.staff().getEmployees(7)).hasSize(1);
    }

    @Test
    void staff_getOnlineEmployees_delegates() {
        when(staffService.getOnlineEmployees(7)).thenReturn(List.of());
        assertThat(api.staff().getOnlineEmployees(7)).isEmpty();
    }

    @Test
    void staff_isEmployed_delegates() {
        when(staffService.isEmployedBy(7, target)).thenReturn(true);
        assertThat(api.staff().isEmployed(7, target)).isTrue();
    }

    @Test
    void staff_getRole_delegates() {
        when(staffService.getCurrentRole(7, target)).thenReturn("Manager");
        assertThat(api.staff().getRole(7, target)).isEqualTo("Manager");
    }

    @Test
    void staff_hasPermission_delegates() {
        when(staffService.hasPermission(7, target, RolePermission.PROFILE_HQ)).thenReturn(true);
        assertThat(api.staff().hasPermission(7, target, RolePermission.PROFILE_HQ))
                .isTrue();
    }

    @Test
    void staff_hire_delegates() {
        api.staff().hire(7, target, actor);
        verify(staffService).hireEmployee(7, target, actor);
    }

    @Test
    void staff_fire_delegates() {
        api.staff().fire(7, target, actor);
        verify(staffService).fireEmployee(7, target, actor);
    }

    @Test
    void staff_promote_delegates() {
        when(staffService.promoteEmployee(7, target, actor)).thenReturn("Manager");
        assertThat(api.staff().promote(7, target, actor)).isEqualTo("Manager");
    }

    @Test
    void staff_demote_delegates() {
        when(staffService.demoteEmployee(7, target, actor)).thenReturn("Employee");
        assertThat(api.staff().demote(7, target, actor)).isEqualTo("Employee");
    }

    @Test
    void staff_resign_delegates() {
        api.staff().resign(7, target);
        verify(staffService).resignFromFirm(7, target);
    }

    @Test
    void staff_hasPermissionForAccount_unknown_returnsFalse() {
        when(accountService.getFirmIdByAccountId(99)).thenReturn(null);
        assertThat(api.staff().hasPermissionForAccount(99, target, RolePermission.PROFILE_HQ))
                .isFalse();
    }

    @Test
    void staff_hasPermissionForAccount_resolvesAndChecks() {
        when(accountService.getFirmIdByAccountId(99)).thenReturn(7);
        when(staffService.hasPermission(7, target, RolePermission.PROFILE_HQ)).thenReturn(true);
        assertThat(api.staff().hasPermissionForAccount(99, target, RolePermission.PROFILE_HQ))
                .isTrue();
    }

    @Test
    void staff_hasPermissionForAccount_archivedFirm_proprietorKeepsAccessAndStaffDoNot() {
        UUID staffMember = UUID.randomUUID();
        when(accountService.getFirmIdByAccountId(99)).thenReturn(7);
        when(staffService.hasPermission(7, target, RolePermission.PROFILE_HQ)).thenReturn(false);
        when(staffService.hasPermission(7, staffMember, RolePermission.PROFILE_HQ))
                .thenReturn(false);
        when(firmService.isProprietor(7, target)).thenReturn(true);
        when(firmService.isProprietor(7, staffMember)).thenReturn(false);

        assertThat(api.staff().hasPermissionForAccount(99, target, RolePermission.PROFILE_HQ))
                .isTrue();
        assertThat(api.staff().hasPermissionForAccount(99, staffMember, RolePermission.PROFILE_HQ))
                .isFalse();
    }

    // ---- RoleApi delegate ----

    @Test
    void roles_getRoles_delegates() {
        when(roleService.getFirmRoles(7)).thenReturn(List.of(new FirmRole(7, "Lead", 1)));
        assertThat(api.roles().getRoles(7)).hasSize(1);
    }

    @Test
    void roles_getRolePermissions_delegates() {
        when(roleService.getFirmRolePermissions(7, "Lead"))
                .thenReturn(List.of(new FirmRolePermission(7, "Lead", RolePermission.PROFILE_HQ)));
        assertThat(api.roles().getRolePermissions(7, "Lead")).hasSize(1);
    }

    @Test
    void roles_createRole_delegates() {
        api.roles().createRole(7, "Lead", 3, actor);
        verify(roleService).createRole(7, "Lead", 3, actor);
    }

    @Test
    void roles_deleteRole_delegates() {
        api.roles().deleteRole(7, "Lead", actor);
        verify(roleService).deleteRole(7, "Lead", actor);
    }

    @Test
    void roles_addPermission_delegates() {
        api.roles().addPermission(7, "Lead", "ADMIN", actor);
        verify(roleService).addRolePermission(7, "Lead", "ADMIN", actor);
    }

    @Test
    void roles_removePermission_delegates() {
        api.roles().removePermission(7, "Lead", "ADMIN", actor);
        verify(roleService).removeRolePermission(7, "Lead", "ADMIN", actor);
    }

    // ---- RequestApi delegate ----

    @Test
    void requests_offerEmployment_delegates() {
        api.requests().offerEmployment(7, target, actor);
        verify(requestService).offerEmployment(7, target, actor);
    }

    @Test
    void requests_rescindOffer_delegates() {
        api.requests().rescindOffer(7, target, actor);
        verify(requestService).rescindEmploymentOffer(7, target, actor);
    }

    @Test
    void requests_acceptOffer_delegates() {
        api.requests().acceptOffer(7, target, actor);
        verify(requestService).acceptEmploymentOffer(7, target, actor);
    }

    @Test
    void requests_rejectOffer_delegates() {
        api.requests().rejectOffer(7, target, actor);
        verify(requestService).rejectEmploymentOffer(7, target, actor);
    }

    // ---- PlayerApi delegate ----

    @Test
    void players_findByUuid_delegates() {
        when(playerService.findByUuid(target)).thenReturn(Optional.of(new FirmPlayer()));
        assertThat(api.players().findByUuid(target)).isPresent();
    }

    @Test
    void players_findByName_delegates() {
        when(playerService.findByName("alice")).thenReturn(Optional.of(new FirmPlayer()));
        assertThat(api.players().findByName("alice")).isPresent();
    }

    @Test
    void players_searchByPrefix_delegates() {
        when(playerService.searchByPrefix("a", 5)).thenReturn(List.of(new FirmPlayer()));
        assertThat(api.players().searchByPrefix("a", 5)).hasSize(1);
    }

    @Test
    void everyFirmReadReturnsAnIndependentSnapshotWithTypedOwner() {
        var created = LocalDateTime.of(2026, 1, 2, 3, 4);
        var updated = created.plusDays(1);
        Firm row = new Firm();
        row.setFirmId(7);
        row.setDisplayName("Acme");
        row.setProprietorUuid(actor.toString());
        row.setDiscordUrl("https://discord.gg/acme");
        row.setHqRegion("hq-7");
        row.setDefaultAccountId(41);
        row.setArchived(false);
        row.setCreatedAt(created);
        row.setUpdatedAt(updated);
        var rows = new ArrayList<>(List.of(row));
        when(firmService.getAnyFirmByNameOrId("Acme")).thenReturn(row);
        when(firmService.getAnyFirmByName("Acme")).thenReturn(row);
        when(firmService.getAnyFirmById(7)).thenReturn(row);
        when(accountService.getFirmIdByAccountId(41)).thenReturn(7);
        when(firmService.createFirm("Acme", actor)).thenReturn(row);
        when(firmService.listAllFirms(1, 10)).thenReturn(rows);
        when(firmService.listOwnedOrMemberFirms(actor)).thenReturn(rows);
        var listed = api.firms().listFirms(1, 10);
        var owned = api.firms().getPlayerFirms(actor);
        var snapshots = List.of(
                api.firms().getFirm("Acme"),
                api.firms().getFirmByName("Acme"),
                api.firms().getFirmById(7),
                api.firms().getFirmByAccountId(41),
                api.firms().createFirm("Acme", actor),
                listed.getFirst(),
                owned.getFirst());
        row.setArchived(true);
        row.setProprietorUuid(target.toString());
        row.setDisplayName("Renamed");
        rows.clear();
        var expected = new io.paradaux.business.model.Firm(
                7, "Acme", actor, "https://discord.gg/acme", "hq-7", 41, false, created, updated);
        assertThat(snapshots).allSatisfy(snapshot -> assertThat(snapshot).isEqualTo(expected));
        assertThat(listed).containsExactly(expected);
        assertThat(owned).containsExactly(expected);
        assertThatThrownBy(listed::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(owned::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThat(api.firms().getFirmById(7).getDisplayName()).isEqualTo("Renamed");
        assertThat(api.firms().getFirm("missing")).isNull();
        assertThat(api.firms().getFirmByName("missing")).isNull();
        assertThat(api.firms().getFirmById(999)).isNull();
    }

    @Test
    void employeeSnapshotCopiesAuditIdsAndNullableHistory() {
        var joined = LocalDateTime.of(2026, 1, 2, 3, 4);
        var left = joined.plusDays(1);
        UUID remover = UUID.randomUUID();
        FirmEmployee row = new FirmEmployee(
                7, target.toString(), "Lead", joined, left, actor.toString(), remover.toString(), false);
        var rows = new ArrayList<>(List.of(row));
        when(staffService.getCurrentEmployees(7)).thenReturn(rows);
        var snapshots = api.staff().getEmployees(7);
        row.setRoleName("Other");
        row.setPlayerUuid(actor.toString());
        rows.clear();
        assertThat(snapshots)
                .containsExactly(new io.paradaux.business.model.FirmEmployee(
                        7, target, "Lead", joined, left, actor, remover, false));
        assertThatThrownBy(snapshots::clear).isInstanceOf(UnsupportedOperationException.class);
        when(staffService.getCurrentEmployees(7))
                .thenReturn(
                        List.of(new FirmEmployee(7, target.toString(), "Employee", joined, null, null, null, true)));
        assertThat(api.staff().getEmployees(7))
                .containsExactly(new io.paradaux.business.model.FirmEmployee(
                        7, target, "Employee", joined, null, null, null, true));
    }

    @Test
    void rolesAndPermissionsAreDetachedFromServiceState() {
        FirmRole role = new FirmRole(7, "Lead", 2);
        FirmRolePermission permission = new FirmRolePermission(7, "Lead", RolePermission.FINANCIAL);
        var roles = new ArrayList<>(List.of(role));
        var permissions = new ArrayList<>(List.of(permission));
        when(roleService.getFirmRoles(7)).thenReturn(roles);
        when(roleService.getFirmRolePermissions(7, "Lead")).thenReturn(permissions);
        var roleSnapshots = api.roles().getRoles(7);
        var permissionSnapshots = api.roles().getRolePermissions(7, "Lead");
        role.setRoleRankOrder(9);
        permission.setPermission(RolePermission.PROFILE_HQ);
        roles.clear();
        permissions.clear();
        assertThat(roleSnapshots).containsExactly(new io.paradaux.business.model.FirmRole(7, "Lead", 2));
        assertThat(permissionSnapshots)
                .containsExactly(
                        new io.paradaux.business.model.FirmRolePermission(7, "Lead", RolePermission.FINANCIAL));
        assertThatThrownBy(roleSnapshots::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(permissionSnapshots::clear).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void playerReadsCopyDirectoryStateAndPreserveMissingOrMalformedUuidContract() {
        var firstSeen = LocalDateTime.of(2026, 1, 2, 3, 4);
        var lastSeen = firstSeen.plusDays(1);
        FirmPlayer row = new FirmPlayer(target.toString(), "Alice", "alice", firstSeen, lastSeen);
        var rows = new ArrayList<>(List.of(row));
        when(playerService.findByUuid(target)).thenReturn(Optional.of(row));
        when(playerService.findByName("Alice")).thenReturn(Optional.of(row));
        when(playerService.searchByPrefix("a", 5)).thenReturn(rows);
        var byId = api.players().findByUuid(target).orElseThrow();
        var byName = api.players().findByName("Alice").orElseThrow();
        var searched = api.players().searchByPrefix("a", 5);
        row.setCurrentName("Renamed");
        row.setPlayerUuid("broken");
        rows.clear();
        var expected = new io.paradaux.business.model.FirmPlayer(target, "Alice", "alice", firstSeen, lastSeen);
        assertThat(byId).isEqualTo(expected);
        assertThat(byName).isEqualTo(expected);
        assertThat(searched).containsExactly(expected);
        assertThatThrownBy(searched::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThat(api.players().findByUuid(target).orElseThrow().getPlayerUuid())
                .isNull();
        assertThat(api.players().findByName("missing")).isEmpty();
    }

    @Test
    void accountAndOnlinePlayerListsCannotMutateServiceCollections() {
        var ids = new ArrayList<>(List.of(41, 42));
        Player player = org.mockito.Mockito.mock(Player.class);
        var online = new ArrayList<>(List.of(player));
        when(accountService.listAccountIds(7)).thenReturn(ids);
        when(staffService.getOnlineEmployees(7)).thenReturn(online);
        var accountSnapshot = api.firms().getAccountIds(7);
        var onlineSnapshot = api.staff().getOnlineEmployees(7);
        ids.clear();
        online.clear();
        assertThat(accountSnapshot).containsExactly(41, 42);
        assertThat(onlineSnapshot).containsExactly(player);
        assertThatThrownBy(accountSnapshot::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(onlineSnapshot::clear).isInstanceOf(UnsupportedOperationException.class);
    }
}
