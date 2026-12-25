package io.paradaux.treasuryapi.mappers;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasuryapi.testsupport.IntegrationTestBase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises {@link ExplorerUiMapper} against real MariaDB: role add/remove/list
 * (through the BINARY(16) UUID type handler), the single-use {@code claimLinkCode}
 * conditional DELETE, expiry filtering, and identity insertion.
 */
class ExplorerUiMapperIT extends IntegrationTestBase {

    private ExplorerUiMapper mapper;

    @BeforeEach
    void setUp() {
        mapper = mapper(ExplorerUiMapper.class);
    }

    // ---- Roles (also the UuidBinaryTypeHandler round-trip) ----

    @Test
    void addRole_thenList_roundTripsThroughBinaryUuid() {
        UUID player = UUID.randomUUID();
        UUID granter = UUID.randomUUID();
        mapper.addRole(player, "admin", granter);
        mapper.addRole(player, "government", granter);

        // The list read matches on the same BINARY(16)-encoded UUID that was written —
        // proving the type handler encodes/decodes symmetrically (a byte-order bug
        // would make the WHERE never match). Ordered by role.
        assertThat(mapper.listRoles(player)).containsExactly("admin", "government");
        assertThat(mapper.listRoles(UUID.randomUUID())).isEmpty();
    }

    @Test
    void addRole_isIdempotent_andRemoveReportsAffectedRows() {
        UUID player = UUID.randomUUID();
        mapper.addRole(player, "admin", null);
        mapper.addRole(player, "admin", null); // INSERT IGNORE — still one row

        assertThat(mapper.listRoles(player)).containsExactly("admin");
        assertThat(mapper.removeRole(player, "admin")).isEqualTo(1); // removed
        assertThat(mapper.removeRole(player, "admin")).isZero(); // already gone
        assertThat(mapper.listRoles(player)).isEmpty();
    }

    @Test
    void addRole_regrant_refreshesGrantor() throws Exception {
        UUID player = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        mapper.addRole(player, "admin", first);
        mapper.addRole(player, "admin", second);

        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT BIN_TO_UUID(granted_by_uuid_bin) FROM explorer_role WHERE player_uuid_bin = UUID_TO_BIN(?)")) {
            ps.setString(1, player.toString());
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualToIgnoringCase(second.toString());
            }
        }
    }

    @Test
    void insertRoleAudit_writesAnExplorerAuditRow() throws Exception {
        UUID actor = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        mapper.insertRoleAudit(actor.toString(), actor, "role.assign", target.toString(), "admin");
        mapper.insertRoleAudit("CONSOLE", null, "role.unassign", target.toString(), "admin");

        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT actor_sub, action, target_type, target_id, outcome, JSON_VALUE(after_json, '$.role') "
                                + "FROM explorer_audit WHERE target_id = ? ORDER BY audit_id")) {
            ps.setString(1, target.toString());
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo(actor.toString());
                assertThat(rs.getString(2)).isEqualTo("role.assign");
                assertThat(rs.getString(3)).isEqualTo("player");
                assertThat(rs.getInt(5)).isEqualTo(200);
                assertThat(rs.getString(6)).isEqualTo("admin");
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("CONSOLE");
                assertThat(rs.getString(2)).isEqualTo("role.unassign");
                assertThat(rs.next()).isFalse();
            }
        }
    }

    // ---- Link-code single-use claim ----

    private void insertLinkCode(String code, String sub, int expiresInSeconds) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("INSERT INTO explorer_link_code (code, keycloak_sub, expires_at) "
                                + "VALUES (?, ?, NOW() + INTERVAL ? SECOND)")) {
            ps.setString(1, code);
            ps.setString(2, sub);
            ps.setInt(3, expiresInSeconds);
            ps.executeUpdate();
        }
    }

    @Test
    void findValidLinkSub_returnsSubForUnexpired_nullForExpiredOrMissing() throws Exception {
        insertLinkCode("VALID123", "sub-1", 3600);
        insertLinkCode("EXPIRED0", "sub-2", -60); // already expired

        assertThat(mapper.findValidLinkSub("VALID123")).isEqualTo("sub-1");
        assertThat(mapper.findValidLinkSub("EXPIRED0")).isNull();
        assertThat(mapper.findValidLinkSub("MISSING0")).isNull();
    }

    @Test
    void findValidLinkDetails_returnNamesForUnexpiredCode_nullWhenAbsent() throws Exception {
        insertLinkCode("PLAIN001", "sub-1", 3600);
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT INTO explorer_link_code "
                        + "(code, keycloak_sub, minecraft_name, web_username, expires_at) "
                        + "VALUES ('NAMED001', 'sub-2', 'Alice', 'webuser', NOW() + INTERVAL 1 HOUR)")) {
            ps.executeUpdate();
        }

        assertThat(mapper.findValidLinkMinecraftName("NAMED001")).isEqualTo("Alice");
        assertThat(mapper.findValidLinkWebUsername("NAMED001")).isEqualTo("webuser");
        assertThat(mapper.findValidLinkMinecraftName("PLAIN001")).isNull();
        assertThat(mapper.findValidLinkWebUsername("PLAIN001")).isNull();
    }

    @Test
    void claimLinkCode_isSingleUse_firstClaimWinsSecondGetsZero() throws Exception {
        insertLinkCode("ONCE0001", "sub-1", 3600);

        // The authoritative single-use guard: the conditional DELETE affects exactly
        // one row for the first caller, and zero thereafter — so two concurrent
        // redemptions can never both proceed.
        assertThat(mapper.claimLinkCode("ONCE0001")).isEqualTo(1);
        assertThat(mapper.claimLinkCode("ONCE0001")).isZero();
        // And the code is gone.
        assertThat(mapper.findValidLinkSub("ONCE0001")).isNull();
    }

    @Test
    void claimLinkCode_expiredCode_affectsZeroRows() throws Exception {
        insertLinkCode("STALE001", "sub-1", -60);
        assertThat(mapper.claimLinkCode("STALE001")).isZero();
    }

    // ---- Identity uniqueness ----

    @Test
    void insertIdentity_rejectsReassignment() throws Exception {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        mapper.insertIdentity("sub-x", first, "Alice", "in-game:Alice");
        assertThat(identityPlayer("sub-x")).isEqualTo(first);
        assertThat(identityName("sub-x")).isEqualTo("Alice");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> mapper.insertIdentity("sub-x", second, "Bob", "in-game:Bob"))
                .hasRootCauseInstanceOf(java.sql.SQLIntegrityConstraintViolationException.class);
        assertThat(identityPlayer("sub-x")).isEqualTo(first);
    }

    @Test
    void findLinkedSubjects_matchesOnlyOwner_andPreventsAmbiguousLinks() {
        UUID player = UUID.randomUUID();
        assertThat(mapper.findLinkedSubjects(player)).isEmpty();
        mapper.insertIdentity("owned-1", player, "Alice", "in-game:Alice");
        mapper.insertIdentity("unrelated", UUID.randomUUID(), "Bob", "in-game:Bob");
        assertThat(mapper.findLinkedSubjects(player)).containsExactly("owned-1");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> mapper.insertIdentity("owned-2", player, "Alice", "in-game:Alice"))
                .hasRootCauseInstanceOf(java.sql.SQLIntegrityConstraintViolationException.class);
        assertThat(mapper.findLinkedSubjects(player)).containsExactly("owned-1");
    }

    @Test
    void reviewHoldBlocksBothTheSubjectAndThePlayer() throws Exception {
        UUID player = UUID.randomUUID();
        try (Connection c = dataSource.getConnection();
                var ps = c.prepareStatement(
                        "INSERT INTO explorer_identity_review (keycloak_sub, player_uuid_bin) VALUES (?, UNHEX(?))")) {
            ps.setString(1, "held");
            ps.setString(2, player.toString().replace("-", ""));
            ps.executeUpdate();
        }
        assertThat(mapper.insertIdentity("held", UUID.randomUUID(), "Other", "in-game:Other"))
                .isZero();
        assertThat(mapper.insertIdentity("new", player, "Alice", "in-game:Alice"))
                .isZero();
        assertThat(mapper.findLinkedSubjects(player)).isEmpty();
    }

    private UUID identityPlayer(String sub) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT bin_to_uuid(player_uuid_bin) FROM explorer_identity WHERE keycloak_sub = ?")) {
            ps.setString(1, sub);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return UUID.fromString(rs.getString(1));
            }
        }
    }

    private String identityName(String sub) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT minecraft_name FROM explorer_identity WHERE keycloak_sub = ?")) {
            ps.setString(1, sub);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    @Test
    void recoveryApproval_isSingleUse_expiring_andUniquePerAccount() throws Exception {
        String hash = "a".repeat(64);
        String otherHash = "b".repeat(64);
        try (Connection c = dataSource.getConnection();
                var ps = c.prepareStatement(
                        "INSERT INTO explorer_password_recovery (browser_hash, code_hash, expires_at) "
                                + "VALUES (?, ?, NOW() + INTERVAL 5 MINUTE), (?, ?, NOW() + INTERVAL 5 MINUTE)")) {
            ps.setString(1, hash);
            ps.setString(2, hash);
            ps.setString(3, otherHash);
            ps.setString(4, otherHash);
            ps.executeUpdate();
        }
        UUID player = UUID.randomUUID();
        assertThat(mapper.approveRecovery(hash, "own-sub", player)).isEqualTo(1);
        assertThat(mapper.approveRecovery(hash, "attacker-sub", UUID.randomUUID()))
                .isZero();
        org.junit.jupiter.api.Assertions.assertThrows(
                org.apache.ibatis.exceptions.PersistenceException.class,
                () -> mapper.approveRecovery(otherHash, "own-sub", player));
        try (Connection c = dataSource.getConnection();
                var ps = c.prepareStatement(
                        "UPDATE explorer_password_recovery SET expires_at = NOW() - INTERVAL 1 SECOND WHERE code_hash = ?")) {
            ps.setString(1, otherHash);
            ps.executeUpdate();
        }
        assertThat(mapper.approveRecovery(otherHash, "other-sub", player)).isZero();
        try (Connection c = dataSource.getConnection();
                var ps = c.prepareStatement(
                        "SELECT keycloak_sub, HEX(player_uuid_bin) FROM explorer_password_recovery WHERE code_hash = ?")) {
            ps.setString(1, hash);
            try (var rows = ps.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("own-sub");
                assertThat(rows.getString(2))
                        .isEqualToIgnoringCase(player.toString().replace("-", ""));
            }
        }
    }
}
