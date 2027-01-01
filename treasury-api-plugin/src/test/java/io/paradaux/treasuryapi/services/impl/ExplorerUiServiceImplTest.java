package io.paradaux.treasuryapi.services.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.exceptions.ConflictException;
import io.paradaux.hibernia.framework.exceptions.NotFoundException;
import io.paradaux.treasuryapi.TreasuryAPI;
import io.paradaux.treasuryapi.mappers.ExplorerUiMapper;
import io.paradaux.treasuryapi.services.ExplorerUiService;
import io.paradaux.treasuryapi.services.KeycloakAdminClient;
import io.paradaux.treasuryapi.services.PlayerGroupSync;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Covers the explorer-UI orchestration lifted out of {@code UiAccessHandler}
 * (structure/0001, plugin-architecture/0001): role validation, the atomic
 * single-use link-code claim (the {@code claimLinkCode} affected-row count is the
 * authoritative guard), the Keycloak-pending fallback, and the self-sync
 * LuckPerms guard resolved through an optional {@code PlayerGroupSync} (not the
 * Injector, plugin-architecture/0002).
 */
class ExplorerUiServiceImplTest {

    private ExplorerUiMapper mapper;
    private KeycloakAdminClient keycloak;
    private TreasuryAPI plugin;
    private PlayerGroupSync task;
    private ExplorerUiServiceImpl service;

    private final UUID playerId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        mapper = mock(ExplorerUiMapper.class);
        keycloak = mock(KeycloakAdminClient.class);
        plugin = mock(TreasuryAPI.class);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        task = mock(PlayerGroupSync.class);
        service = new ExplorerUiServiceImpl(mapper, keycloak, plugin, Optional.of(task));
    }

    // ---- Role grants ----

    @Test
    void grantRole_validRole_lowerCases_writesWithGranter_returnsNormalised() {
        UUID target = UUID.randomUUID();
        UUID by = UUID.randomUUID();

        when(mapper.roleExists("admin")).thenReturn(true);
        String granted = service.grantRole(target, "ADMIN", by);

        assertEquals("admin", granted);
        verify(mapper).addRole(target, "admin", by);
        verify(mapper).insertRoleAudit(by.toString(), by, "role.assign", target.toString(), "admin");
    }

    @Test
    void grantRole_fromConsole_auditsAsConsole() {
        when(mapper.roleExists("admin")).thenReturn(true);
        service.grantRole(playerId, "admin", null);
        verify(mapper).insertRoleAudit("CONSOLE", null, "role.assign", playerId.toString(), "admin");
    }

    @Test
    void grantRole_alreadyHeld_writesNeitherTheRoleNorAnAuditRow() {
        UUID target = UUID.randomUUID();
        when(mapper.roleExists("admin")).thenReturn(true);
        when(mapper.hasRole(target, "admin")).thenReturn(true);

        assertEquals("admin", service.grantRole(target, "admin", UUID.randomUUID()));

        verify(mapper, never()).addRole(any(), anyString(), any());
        verify(mapper, never()).insertRoleAudit(any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void roleChanges_runInOneTransaction() throws Exception {
        org.junit.jupiter.api.Assertions.assertTrue(ExplorerUiServiceImpl.class
                .getMethod("grantRole", UUID.class, String.class, UUID.class)
                .isAnnotationPresent(org.mybatis.guice.transactional.Transactional.class));
        org.junit.jupiter.api.Assertions.assertTrue(ExplorerUiServiceImpl.class
                .getMethod("revokeRole", UUID.class, String.class, UUID.class)
                .isAnnotationPresent(org.mybatis.guice.transactional.Transactional.class));
    }

    @Test
    void grantRole_customConfiguredRole_isAccepted() {
        when(mapper.roleExists("auditor")).thenReturn(true);
        assertEquals("auditor", service.grantRole(playerId, "auditor", null));
        verify(mapper).addRole(playerId, "auditor", null);
    }

    @Test
    void grantRole_invalidRole_throwsBadCommand_neverWrites() {
        BadCommandException ex =
                assertThrows(BadCommandException.class, () -> service.grantRole(UUID.randomUUID(), "wizard", null));
        assertEquals("treasuryapi.ui.user.invalid-role", ex.getMessage());
        verify(mapper, never()).addRole(any(), anyString(), any());
    }

    @Test
    void revokeRole_returnsTrueWhenRowRemoved() {
        UUID target = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        when(mapper.removeRole(target, "admin")).thenReturn(1);
        org.junit.jupiter.api.Assertions.assertTrue(service.revokeRole(target, "ADMIN", actor));
        verify(mapper).removeRole(target, "admin");
        verify(mapper).insertRoleAudit(actor.toString(), actor, "role.unassign", target.toString(), "admin");
    }

    @Test
    void revokeRole_returnsFalseWhenNoRow() {
        UUID target = UUID.randomUUID();
        when(mapper.removeRole(target, "admin")).thenReturn(0);
        org.junit.jupiter.api.Assertions.assertFalse(service.revokeRole(target, "admin", null));
        verify(mapper, never()).insertRoleAudit(any(), any(), anyString(), anyString(), anyString());
    }

    // ---- Link-code redemption (single-use guard) ----

    @Test
    void reviewHoldBlocksLinkBeforeKeycloakWrite() {
        when(mapper.findValidLinkSub("ABC123")).thenReturn("held");
        when(mapper.claimLinkCode("ABC123")).thenReturn(1);
        ConflictException ex =
                assertThrows(ConflictException.class, () -> service.redeemLinkCode("abc123", playerId, "Alice"));
        assertEquals("treasuryapi.ui.link.conflict", ex.getMessage());
        org.mockito.Mockito.verifyNoInteractions(keycloak);
    }

    @Test
    void redeemLinkCode_playerAlreadyLinked_isSentToRecovery() {
        refuseInsertAsDuplicate();
        when(mapper.findLinkedSubjects(playerId)).thenReturn(java.util.List.of("first-login"));

        ConflictException ex =
                assertThrows(ConflictException.class, () -> service.redeemLinkCode("abc123", playerId, "Alice"));

        assertEquals("treasuryapi.ui.link.already-linked", ex.getMessage());
        org.mockito.Mockito.verifyNoInteractions(keycloak);
    }

    @Test
    void redeemLinkCode_loginLinkedToAnotherPlayer_isSentToStaff() {
        refuseInsertAsDuplicate();
        when(mapper.findLinkedSubjects(playerId)).thenReturn(java.util.List.of());

        ConflictException ex =
                assertThrows(ConflictException.class, () -> service.redeemLinkCode("abc123", playerId, "Alice"));

        assertEquals("treasuryapi.ui.link.conflict", ex.getMessage());
        org.mockito.Mockito.verifyNoInteractions(keycloak);
    }

    /** A valid code whose identity row breaks one of the table's unique keys. */
    private void refuseInsertAsDuplicate() {
        when(mapper.findValidLinkSub("ABC123")).thenReturn("sub-1");
        when(mapper.claimLinkCode("ABC123")).thenReturn(1);
        when(mapper.insertIdentity(anyString(), any(), anyString(), anyString()))
                .thenThrow(new org.apache.ibatis.exceptions.PersistenceException(
                        new java.sql.SQLException("Duplicate entry", "23000", 1062)));
    }

    @Test
    void previewLinkCode_returnsStoredUsername_andChangesNothing() {
        when(mapper.findValidLinkSub("ABC123")).thenReturn("sub-1");
        when(mapper.findValidLinkWebUsername("ABC123")).thenReturn("webuser");

        assertEquals("webuser", service.previewLinkCode("abc123", "Alice").webUsername());

        verify(mapper, never()).claimLinkCode(anyString());
        verify(mapper, never()).insertIdentity(anyString(), any(), anyString(), anyString());
    }

    @Test
    void previewLinkCode_codeWithoutUsername_hasNoName() {
        when(mapper.findValidLinkSub("ABC123")).thenReturn("sub-1");

        assertEquals(null, service.previewLinkCode("abc123", "Alice").webUsername());
    }

    @Test
    void previewLinkCode_usernameIsReducedToPlainCharacters() {
        when(mapper.findValidLinkSub("ABC123")).thenReturn("sub-1");
        when(mapper.findValidLinkWebUsername("ABC123")).thenReturn("<red>bob");

        assertEquals("?red?bob", service.previewLinkCode("abc123", "Alice").webUsername());
    }

    @Test
    void previewLinkCode_codeStoredForAnotherPlayerName_isRefused() {
        when(mapper.findValidLinkSub("ABC123")).thenReturn("sub-1");
        when(mapper.findValidLinkMinecraftName("ABC123")).thenReturn("Bob");

        assertThrows(NotFoundException.class, () -> service.previewLinkCode("abc123", "Alice"));
    }

    @Test
    void redeemLinkCode_codeStoredForAnotherPlayerName_isRefusedBeforeClaiming() {
        when(mapper.findValidLinkSub("ABC123")).thenReturn("sub-1");
        when(mapper.findValidLinkMinecraftName("ABC123")).thenReturn("Bob");

        assertThrows(NotFoundException.class, () -> service.redeemLinkCode("abc123", playerId, "Alice"));

        verify(mapper, never()).claimLinkCode(anyString());
        verify(mapper, never()).insertIdentity(anyString(), any(), anyString(), anyString());
    }

    @Test
    void redeemLinkCode_storedNameMatchesIgnoringCase_links() {
        when(mapper.findValidLinkSub("ABC123")).thenReturn("sub-1");
        when(mapper.findValidLinkMinecraftName("ABC123")).thenReturn("alice");
        when(mapper.claimLinkCode("ABC123")).thenReturn(1);
        when(mapper.insertIdentity(anyString(), any(), anyString(), anyString()))
                .thenReturn(1);

        assertEquals(ExplorerUiService.LinkOutcome.LINKED, service.redeemLinkCode("abc123", playerId, "Alice"));
    }

    @Test
    void redeemLinkCode_winner_claimsRowThenInsertsIdentity_returnsLinked() {
        when(mapper.findValidLinkSub("ABC123")).thenReturn("sub-1");
        when(mapper.claimLinkCode("ABC123")).thenReturn(1);
        when(keycloak.isEnabled()).thenReturn(false);

        when(mapper.insertIdentity(anyString(), any(), anyString(), anyString()))
                .thenReturn(1);
        ExplorerUiService.LinkOutcome outcome = service.redeemLinkCode("abc123", playerId, "Alice");

        assertEquals(ExplorerUiService.LinkOutcome.LINKED, outcome);
        verify(mapper).claimLinkCode("ABC123");
        verify(mapper)
                .insertIdentity(
                        org.mockito.ArgumentMatchers.eq("sub-1"),
                        org.mockito.ArgumentMatchers.eq(playerId),
                        org.mockito.ArgumentMatchers.eq("Alice"),
                        anyString());
    }

    @Test
    void redeemLinkCode_loser_claimReturnsZero_throwsNotFound_neverInserts() {
        // Passed the SELECT (a concurrent winner had not yet deleted it), but this
        // caller's conditional DELETE claimed zero rows — it lost the race.
        when(mapper.findValidLinkSub("ABC123")).thenReturn("sub-1");
        when(mapper.claimLinkCode("ABC123")).thenReturn(0);

        assertThrows(NotFoundException.class, () -> service.redeemLinkCode("abc123", playerId, "Alice"));

        verify(mapper).claimLinkCode("ABC123");
        verify(mapper, never()).insertIdentity(anyString(), any(), anyString(), anyString());
        verify(keycloak, never()).isEnabled();
    }

    @Test
    void redeemLinkCode_unknownCode_selectReturnsNull_throwsNotFound_neverClaims() {
        when(mapper.findValidLinkSub("NOPE")).thenReturn(null);

        assertThrows(NotFoundException.class, () -> service.redeemLinkCode("nope", playerId, "Alice"));

        verify(mapper, never()).claimLinkCode(anyString());
        verify(mapper, never()).insertIdentity(anyString(), any(), anyString(), anyString());
    }

    @Test
    void redeemLinkCode_keycloakFails_returnsPendingAfterLocalLink() throws Exception {
        when(mapper.findValidLinkSub("ABC123")).thenReturn("sub-1");
        when(mapper.claimLinkCode("ABC123")).thenReturn(1);
        when(keycloak.isEnabled()).thenReturn(true);
        org.mockito.Mockito.doThrow(new RuntimeException("boom"))
                .when(keycloak)
                .setMinecraftAttributes(anyString(), any(), anyString());

        when(mapper.insertIdentity(anyString(), any(), anyString(), anyString()))
                .thenReturn(1);
        ExplorerUiService.LinkOutcome outcome = service.redeemLinkCode("abc123", playerId, "Alice");

        assertEquals(ExplorerUiService.LinkOutcome.LINKED_KEYCLOAK_PENDING, outcome);
        verify(mapper).insertIdentity(anyString(), any(), anyString(), anyString());
    }

    // ---- Self-sync (optional PlayerGroupSync, absent without LuckPerms) ----

    @Test
    void selfSync_luckPermsAbsent_throwsConflictUnavailable() {
        ExplorerUiServiceImpl withoutLuckPerms = new ExplorerUiServiceImpl(mapper, keycloak, plugin, Optional.empty());

        ConflictException ex = assertThrows(ConflictException.class, () -> withoutLuckPerms.selfSync(playerId));
        assertEquals("treasuryapi.ui.sync.unavailable", ex.getMessage());
    }

    @Test
    void selfSync_luckPermsPresent_reconcilesPlayer() {
        service.selfSync(playerId);
        verify(task).reconcilePlayer(playerId);
    }

    @Test
    void selfSync_reconcileThrows_wrappedAsConflictFailed() {
        org.mockito.Mockito.doThrow(new RuntimeException("kaboom")).when(task).reconcilePlayer(playerId);

        ConflictException ex = assertThrows(ConflictException.class, () -> service.selfSync(playerId));
        assertEquals("treasuryapi.ui.sync.failed", ex.getMessage());
    }

    @Test
    void browserRecovery_bindsSenderToLinkedSubject_hashesCode_andNeverResetsPassword() throws Exception {
        when(mapper.findLinkedSubjects(playerId)).thenReturn(java.util.List.of("own-sub"));
        when(mapper.approveRecovery(anyString(), anyString(), any())).thenReturn(1);
        service.approveRecovery(playerId, "abcdefghjk");
        verify(mapper)
                .approveRecovery(
                        "f57cbf1e3e471b25db4b8ad0844df41b2dae9c7d1944944d128e49294d412f66", "own-sub", playerId);
        org.mockito.Mockito.verifyNoInteractions(keycloak);
        assertThrows(ConflictException.class, () -> service.approveRecovery(playerId, "ABCDEFGHJK"));
    }

    @Test
    void browserRecovery_missingAndAmbiguousLinksNeverApprove() {
        when(mapper.findLinkedSubjects(playerId)).thenReturn(java.util.List.of());
        assertThrows(NotFoundException.class, () -> service.approveRecovery(playerId, "ABCDEFGHJK"));
        UUID other = UUID.randomUUID();
        when(mapper.findLinkedSubjects(other)).thenReturn(java.util.List.of("one", "two"));
        assertThrows(ConflictException.class, () -> service.approveRecovery(other, "ABCDEFGHJK"));
        verify(mapper, never()).approveRecovery(anyString(), anyString(), any());
    }

    @Test
    void browserRecovery_invalidExpiredAndReusedCodesFailClosed() {
        assertThrows(NotFoundException.class, () -> service.approveRecovery(playerId, "<invalid>"));
        // Invalid attempts are rate limited as well as successful approvals.
        assertThrows(ConflictException.class, () -> service.approveRecovery(playerId, "ABCDEFGHJK"));
        UUID other = UUID.randomUUID();
        when(mapper.findLinkedSubjects(other)).thenReturn(java.util.List.of("own-sub"));
        when(mapper.approveRecovery(anyString(), anyString(), any())).thenReturn(0);
        assertThrows(NotFoundException.class, () -> service.approveRecovery(other, "ABCDEFGHJK"));
    }
}
