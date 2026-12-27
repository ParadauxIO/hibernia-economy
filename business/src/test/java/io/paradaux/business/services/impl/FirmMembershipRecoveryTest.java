package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmAccount;
import io.paradaux.business.internal.model.FirmEmployee;
import io.paradaux.business.internal.model.FirmRolePermission;
import io.paradaux.business.mappers.*;
import io.paradaux.business.model.*;
import io.paradaux.business.services.FirmService;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountMember;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FirmMembershipRecoveryTest {
    private final TreasuryApi treasury = mock(TreasuryApi.class);
    private final FirmAccountsMapper links = mock(FirmAccountsMapper.class);
    private final FirmMapper firms = mock(FirmMapper.class);
    private final FirmStaffMapper staff = mock(FirmStaffMapper.class);
    private final FirmRoleMapper roles = mock(FirmRoleMapper.class);
    private final FirmService firmService = mock(FirmService.class);
    private final UUID owner = UUID.randomUUID();
    private final UUID hired = UUID.randomUUID();
    private final UUID fired = UUID.randomUUID();
    private final UUID demoted = UUID.randomUUID();
    private final Set<UUID> members = new HashSet<>();
    private final Set<UUID> authorizers = new HashSet<>();
    private String failedOperation;
    private final AtomicBoolean failOnce = new AtomicBoolean();
    private int writes;
    private Firm firm;
    private Account account;
    private List<FirmRolePermission> rolePermissions;
    private List<FirmEmployee> employees;
    private Firm storedFirm;

    private FirmAccountServiceImpl service() {
        return new FirmAccountServiceImpl(treasury, links, firms, staff, roles, firmService);
    }

    @BeforeEach
    void setup() {
        account = Account.builder().build();
        account = account.withOwnerUuid(owner);
        when(treasury.getAccountById(99)).thenAnswer(call -> account);
        doAnswer(call -> {
                    account = account.withOwnerUuid(call.getArgument(1));
                    afterWrite("reassignOwner");
                    return null;
                })
                .when(treasury)
                .reassignOwner(eq(99), any());
        firm = new Firm();
        firm.setFirmId(1);
        firm.setProprietorUuid(owner.toString());
        storedFirm = firm;
        when(firms.getFirmById(1)).thenAnswer(call -> storedFirm);
        when(links.isFirmAccount(1, 99)).thenReturn(true);
        when(links.listActiveAccountLinks()).thenReturn(List.of(link(99)));
        employees = List.of(employee(hired, "Admin"), employee(demoted, "Finance"));
        when(staff.listCurrentEmployeesByFirm(1)).thenAnswer(call -> employees);
        rolePermissions = List.of(
                new FirmRolePermission(1, "Admin", RolePermission.ADMIN),
                new FirmRolePermission(1, "Finance", RolePermission.FINANCIAL));
        when(roles.listFirmRolePermissionsByFirms(List.of(1))).thenAnswer(call -> rolePermissions);
        // The sweep's batch reads see the same modelled state as the per-link reads.
        when(firms.getFirmsByIds(anyList()))
                .thenAnswer(call ->
                        storedFirm != null && call.<List<Integer>>getArgument(0).contains(1)
                                ? List.of(storedFirm)
                                : List.of());
        when(staff.listCurrentEmployeesByFirms(List.of(1))).thenAnswer(call -> employees);
        when(treasury.getAccountsByIds(anyCollection()))
                .thenAnswer(call -> onlyAccount99(call.getArgument(0), account));
        when(treasury.getMembersByAccountIds(anyCollection()))
                .thenAnswer(call -> onlyAccount99(call.getArgument(0), rows(members)));
        when(treasury.getAuthorizersByAccountIds(anyCollection()))
                .thenAnswer(call -> onlyAccount99(call.getArgument(0), rows(authorizers)));
        members.addAll(Set.of(owner, fired, demoted));
        authorizers.addAll(members);
        when(treasury.getMembers(99)).thenAnswer(call -> rows(members));
        when(treasury.getAuthorizers(99)).thenAnswer(call -> rows(authorizers));
        // Model Treasury's committed state, including removeMember's authorizer
        // cascade. Each injected error occurs AFTER a write, as with a lost reply.
        doAnswer(call -> {
                    members.add(call.getArgument(1));
                    afterWrite("addMember");
                    return null;
                })
                .when(treasury)
                .addMember(eq(99), any(), any());
        doAnswer(call -> {
                    UUID id = call.getArgument(1);
                    members.remove(id);
                    authorizers.remove(id);
                    afterWrite("removeMember");
                    return null;
                })
                .when(treasury)
                .removeMember(eq(99), any());
        doAnswer(call -> {
                    UUID id = call.getArgument(1);
                    assertThat(members).contains(id);
                    authorizers.add(id);
                    afterWrite("addAuthorizer");
                    return null;
                })
                .when(treasury)
                .addAuthorizer(eq(99), any(), any());
        doAnswer(call -> {
                    authorizers.remove(call.getArgument(1));
                    afterWrite("removeAuthorizer");
                    return null;
                })
                .when(treasury)
                .removeAuthorizer(eq(99), any());
    }

    @Test
    void resolvesSharedRolesOncePerAccountSyncAndSeesLaterRevocations() {
        UUID colleague = UUID.randomUUID();
        employees = List.of(employee(hired, "Admin"), employee(colleague, "Admin"));
        FirmAccountServiceImpl svc = service();
        svc.syncAccountMembers(1, 99);
        assertThat(members).containsExactlyInAnyOrder(owner, hired, colleague);
        assertThat(authorizers).containsExactlyInAnyOrder(owner, hired, colleague);
        verify(roles, times(1)).listFirmRolePermissionsByFirms(List.of(1));
        verify(roles, never()).getFirmRolePermissions(anyInt(), any());

        rolePermissions = List.of();
        svc.syncAccountMembers(1, 99);
        assertThat(members).containsExactly(owner);
        assertThat(authorizers).containsExactly(owner);
        verify(roles, times(2)).listFirmRolePermissionsByFirms(List.of(1));
    }

    private void afterWrite(String operation) {
        writes++;
        if (operation.equals(failedOperation) && failOnce.getAndSet(false)) {
            throw new IllegalStateException("Treasury unavailable after " + operation);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"addMember", "removeMember", "addAuthorizer", "removeAuthorizer"})
    void restartRecoversEveryPartialWriteAndRepeatedPassDoesNotMutate(String operation) {
        failedOperation = operation;
        failOnce.set(true);
        assertThatThrownBy(() -> service().syncAccountMembers(1, 99)).isInstanceOf(IllegalStateException.class);

        // New service: no in-memory failure marker survives the restart.
        FirmAccountServiceImpl restarted = service();
        restarted.reconcileLinkedAccounts();
        assertThat(members).containsExactlyInAnyOrder(owner, hired, demoted);
        assertThat(authorizers).containsExactlyInAnyOrder(owner, hired);
        int completedWrites = writes;
        restarted.reconcileLinkedAccounts();
        assertThat(writes).isEqualTo(completedWrites);
    }

    @Test
    void shadowTimeoutStillRepairsMembership() {
        when(roles.shadowEnabled()).thenReturn(true);
        when(roles.shadowDifferences())
                .thenThrow(new org.apache.ibatis.exceptions.PersistenceException("query timeout"));
        service().reconcileLinkedAccounts();
        verify(roles).shadowDifferences();
        assertThat(members).containsExactlyInAnyOrder(owner, hired, demoted);
        assertThat(authorizers).containsExactlyInAnyOrder(owner, hired);
    }

    @Test
    void retryReadsCurrentRolesInsteadOfReplayingFailedGrants() {
        failedOperation = "addAuthorizer";
        failOnce.set(true);
        assertThatThrownBy(() -> service().syncAccountMembers(1, 99)).isInstanceOf(IllegalStateException.class);
        employees = List.of();
        service().reconcileLinkedAccounts();
        assertThat(members).containsExactly(owner);
        assertThat(authorizers).containsExactly(owner);
    }

    @Test
    void persistentFailureDoesNotStarveOtherAccountsAndIsRetriedNextPass() {
        when(links.listActiveAccountLinks()).thenReturn(List.of(link(98), link(99)));
        when(links.isFirmAccount(1, 98)).thenReturn(true);
        when(treasury.getAccountById(98)).thenThrow(new IllegalStateException("offline"));
        // Account 98 exists but is owned by someone else, so its link is repaired, and the repair fails.
        when(treasury.getAccountsByIds(anyCollection()))
                .thenAnswer(
                        call -> java.util.Map.of(98, account.withAccountId(98).withOwnerUuid(fired), 99, account));
        FirmAccountServiceImpl svc = service();
        svc.reconcileLinkedAccounts();
        svc.reconcileLinkedAccounts();
        verify(treasury, times(2)).getAccountById(98);
        assertThat(members).containsExactlyInAnyOrder(owner, hired, demoted);
        assertThat(authorizers).containsExactlyInAnyOrder(owner, hired);
    }

    @Test
    void removedLinkIsNotRecreatedFromWorklistSnapshot() {
        when(links.isFirmAccount(1, 99)).thenReturn(false);
        service().reconcileLinkedAccounts();
        // The lock-free drift check may read the stale link; only the locked re-check
        // decides whether to write, and it sees the link is gone.
        verify(links).isFirmAccount(1, 99);
        verify(treasury, never()).getMembers(anyInt());
        verifyNoWrites();
    }

    @Test
    void archivedFirmIsSkipped() {
        firm.setArchived(true);
        service().reconcileLinkedAccounts();
        verifyNoInteractions(treasury);
    }

    @Test
    void missingFirmIsSkipped() {
        storedFirm = null;
        service().reconcileLinkedAccounts();
        verifyNoInteractions(treasury);
    }

    @Test
    void restartRepairsOwnerLeftBehindByPartialTransfer() {
        account = account.withOwnerUuid(fired);
        service().reconcileLinkedAccounts();
        assertThat(account.getOwnerUuid()).isEqualTo(owner);
        assertThat(members).containsExactlyInAnyOrder(owner, hired, demoted);
        assertThat(authorizers).containsExactlyInAnyOrder(owner, hired);
        int completedWrites = writes;
        service().reconcileLinkedAccounts();
        assertThat(writes).isEqualTo(completedWrites);
    }

    @Test
    void ownerWriteWithLostReplyIsRecoveredOnNextPass() {
        account = account.withOwnerUuid(fired);
        failedOperation = "reassignOwner";
        failOnce.set(true);
        service().reconcileLinkedAccounts();
        service().reconcileLinkedAccounts();
        assertThat(account.getOwnerUuid()).isEqualTo(owner);
        assertThat(authorizers).containsExactlyInAnyOrder(owner, hired);
    }

    @Test
    void delayedTransferRetryUsesLatestProprietor() {
        account = account.withOwnerUuid(fired);
        when(links.listAccountsByFirm(1)).thenReturn(List.of(link(99)));
        service().reassignAccountsToNewProprietor(1, fired);
        assertThat(account.getOwnerUuid()).isEqualTo(owner);
        assertThat(authorizers).containsExactlyInAnyOrder(owner, hired);
    }

    @Test
    void inSyncPassUsesOnlyBatchReads() {
        FirmAccountServiceImpl svc = service();
        svc.reconcileLinkedAccounts();
        int completedWrites = writes;
        clearInvocations(treasury, links, firms, staff, roles);

        svc.reconcileLinkedAccounts();

        assertThat(writes).isEqualTo(completedWrites);
        verify(treasury, never()).getAccountById(anyInt());
        verify(treasury, never()).getMembers(anyInt());
        verify(treasury, never()).getAuthorizers(anyInt());
        verify(links, never()).isFirmAccount(anyInt(), anyInt());
        verify(firms, never()).getFirmById(anyInt());
        verify(staff, never()).listCurrentEmployeesByFirm(anyInt());
        verify(roles, never()).getFirmRolePermissions(anyInt(), any());
        verify(treasury, times(1)).getMembersByAccountIds(List.of(99));
        verify(treasury, times(1)).getAuthorizersByAccountIds(List.of(99));
        verify(treasury, times(1)).getAccountsByIds(List.of(99));
    }

    @Test
    void failedBatchReadFallsBackToCheckingEachLink() {
        when(treasury.getMembersByAccountIds(anyCollection())).thenThrow(new IllegalStateException("offline"));
        service().reconcileLinkedAccounts();
        assertThat(members).containsExactlyInAnyOrder(owner, hired, demoted);
        assertThat(authorizers).containsExactlyInAnyOrder(owner, hired);
    }

    @Test
    void linkToAMissingTreasuryAccountIsSkippedNotRetriedOnEveryPass() {
        when(treasury.getAccountsByIds(anyCollection())).thenReturn(java.util.Map.of());
        FirmAccountServiceImpl svc = service();

        svc.reconcileLinkedAccounts();
        svc.reconcileLinkedAccounts();

        verify(treasury, never()).getAccountById(anyInt());
        verify(treasury, never()).reassignOwner(anyInt(), any());
        verify(treasury, never()).addMember(anyInt(), any(), any());
    }

    @Test
    void sweepReadsInBoundedBatches() {
        List<FirmAccount> many = new ArrayList<>();
        many.add(link(99));
        for (int i = 1; i <= FirmAccountServiceImpl.SWEEP_BATCH; i++) many.add(link(100_000 + i));
        when(links.listActiveAccountLinks()).thenReturn(many);

        service().reconcileLinkedAccounts();

        verify(firms, times(2)).getFirmsByIds(anyList());
        verify(treasury, times(2)).getMembersByAccountIds(anyCollection());
        assertThat(authorizers).containsExactlyInAnyOrder(owner, hired);
    }

    private void verifyNoWrites() {
        verify(treasury, never()).addMember(anyInt(), any(), any());
        verify(treasury, never()).removeMember(anyInt(), any());
        verify(treasury, never()).addAuthorizer(anyInt(), any(), any());
        verify(treasury, never()).removeAuthorizer(anyInt(), any());
        verify(treasury, never()).reassignOwner(anyInt(), any());
    }

    private static <T> Map<Integer, T> onlyAccount99(Collection<Integer> ids, T value) {
        return ids.contains(99) ? Map.of(99, value) : Map.of();
    }

    private List<AccountMember> rows(Set<UUID> ids) {
        return ids.stream()
                .map(id -> new AccountMember(99, id, owner, Instant.EPOCH))
                .toList();
    }

    private FirmAccount link(int accountId) {
        return new FirmAccount(1, accountId, null);
    }

    private FirmEmployee employee(UUID id, String role) {
        FirmEmployee employee = new FirmEmployee();
        employee.setFirmId(1);
        employee.setPlayerUuid(id.toString());
        employee.setRoleName(role);
        return employee;
    }
}
