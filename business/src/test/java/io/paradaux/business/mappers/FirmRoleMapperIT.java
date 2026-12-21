package io.paradaux.business.mappers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmRole;
import io.paradaux.business.internal.model.FirmRolePermission;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.testsupport.IntegrationTestBase;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.exceptions.PersistenceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FirmRoleMapperIT extends IntegrationTestBase {

    private FirmRoleMapper mapper;
    private FirmMapper firms;
    private int firmId;
    private final String owner = UUID.randomUUID().toString();

    @BeforeEach
    void openSession() {
        mapper = mapper(FirmRoleMapper.class);
        firms = mapper(FirmMapper.class);

        Firm firm = new Firm();
        firm.setDisplayName("Acme");
        firm.setProprietorUuid(owner);
        firms.createFirm(firm);
        firmId = firm.getFirmId();
    }

    @Test
    void insertAndListRoles_orderedByRank() {
        mapper.insertRole(new FirmRole(firmId, "Boss", 1));
        mapper.insertRole(new FirmRole(firmId, "Manager", 3));
        mapper.insertRole(new FirmRole(firmId, "Worker", 5));

        List<FirmRole> roles = mapper.listRolesByFirm(firmId);
        assertThat(roles).extracting(FirmRole::getRoleName).containsExactly("Boss", "Manager", "Worker");
    }

    @Test
    void deleteRole_returnsRowCount() {
        mapper.insertRole(new FirmRole(firmId, "Lead", 2));
        assertThat(mapper.deleteRole(firmId, "Lead")).isEqualTo(1);
        assertThat(mapper.deleteRole(firmId, "Lead")).isZero();
    }

    @Test
    void renameRole_persistsNewName() {
        mapper.insertRole(new FirmRole(firmId, "Lead", 2));
        assertThat(mapper.renameRole(firmId, "Lead", "Leader")).isEqualTo(1);
        assertThat(mapper.listRolesByFirm(firmId))
                .extracting(FirmRole::getRoleName)
                .containsExactly("Leader");
    }

    @Test
    void updateRoleRank_changesOrder() {
        mapper.insertRole(new FirmRole(firmId, "A", 1));
        mapper.insertRole(new FirmRole(firmId, "B", 2));
        mapper.updateRoleRank(firmId, "A", 3);
        // A is now rank 3, but B is rank 2 -> the unique uq_role_rank constraint is satisfied
        assertThat(mapper.getRank(firmId, "A")).isEqualTo(3);
        assertThat(mapper.getRank(firmId, "B")).isEqualTo(2);
    }

    @Test
    void findProprietorRoleName_returnsLowestRank() {
        mapper.insertRole(new FirmRole(firmId, "Boss", 1));
        mapper.insertRole(new FirmRole(firmId, "Worker", 5));
        assertThat(mapper.findProprietorRoleName(firmId)).isEqualTo("Boss");
    }

    @Test
    void findMinAndLowestRoleHelpers() {
        mapper.insertRole(new FirmRole(firmId, "Boss", 1));
        mapper.insertRole(new FirmRole(firmId, "Worker", 5));
        assertThat(mapper.findMinRankOrder(firmId)).isEqualTo(1);
        assertThat(mapper.findLowestRole(firmId)).isEqualTo("Worker");
    }

    @Test
    void findRoleAboveAndBelow() {
        mapper.insertRole(new FirmRole(firmId, "Boss", 1));
        mapper.insertRole(new FirmRole(firmId, "Manager", 3));
        mapper.insertRole(new FirmRole(firmId, "Worker", 5));

        assertThat(mapper.findRoleBelow(firmId, 3)).isEqualTo("Worker");
        assertThat(mapper.findRoleBelow(firmId, 5)).isNull(); // already lowest
        assertThat(mapper.findRoleAbove(firmId, 5)).isEqualTo("Manager");
        // findRoleAbove excludes the proprietor role (lowest rank), so from rank 3 it's null:
        assertThat(mapper.findRoleAbove(firmId, 3)).isNull();
    }

    @Test
    void insertRole_rankClash_failsInsteadOfTouchingTheOtherRole() {
        mapper.insertRole(new FirmRole(firmId, "Manager", 3));

        assertThatThrownBy(() -> mapper.insertRole(new FirmRole(firmId, "ConstructionSec", 3)))
                .isInstanceOf(PersistenceException.class);
        assertThat(mapper.listRolesByFirm(firmId))
                .extracting(FirmRole::getRoleName)
                .containsExactly("Manager");
    }

    @Test
    void reviveRole_restoresOnlyADeletedRoleOfThatName() {
        mapper.insertRole(new FirmRole(firmId, "HealthSec", 6));
        assertThat(mapper.reviveRole(new FirmRole(firmId, "HealthSec", 7))).isZero();

        mapper.deleteRole(firmId, "HealthSec");
        assertThat(mapper.reviveRole(new FirmRole(firmId, "HealthSec", 7))).isEqualTo(1);
        assertThat(mapper.getRank(firmId, "HealthSec")).isEqualTo(7);
    }

    @Test
    void releaseDeletedRank_letsANewRoleTakeADeletedRolesRank() {
        mapper.insertRole(new FirmRole(firmId, "HealthSec", 6));
        mapper.insertRole(new FirmRole(firmId, "Live", 7));
        mapper.deleteRole(firmId, "HealthSec");

        assertThat(mapper.releaseDeletedRank(firmId, 6)).isEqualTo(1);
        // A live role's rank is never released.
        assertThat(mapper.releaseDeletedRank(firmId, 7)).isZero();

        mapper.insertRole(new FirmRole(firmId, "ConstructionSec", 6));
        assertThat(mapper.listRolesByFirm(firmId))
                .extracting(FirmRole::getRoleName)
                .containsExactly("ConstructionSec", "Live");
        // The parked role can still come back under its own name.
        assertThat(mapper.reviveRole(new FirmRole(firmId, "HealthSec", 8))).isEqualTo(1);
    }

    @Test
    void roleExists_returnsTrueWhenPresent() {
        mapper.insertRole(new FirmRole(firmId, "Boss", 1));
        assertThat(mapper.roleExists(firmId, "Boss")).isEqualTo(1);
        assertThat(mapper.roleExists(firmId, "Ghost")).isNull();
    }

    @Test
    void addAndListRolePermissions() {
        mapper.insertRole(new FirmRole(firmId, "Lead", 2));
        mapper.addRolePermission(new FirmRolePermission(firmId, "Lead", RolePermission.ADMIN));
        mapper.addRolePermission(new FirmRolePermission(firmId, "Lead", RolePermission.FINANCIAL));

        List<FirmRolePermission> perms = mapper.listPermissionsByRole(firmId, "Lead");
        assertThat(perms)
                .extracting(FirmRolePermission::getPermission)
                .containsExactlyInAnyOrder(RolePermission.ADMIN, RolePermission.FINANCIAL);
    }

    @Test
    void deleteRolePermission_returnsRowCount() {
        mapper.insertRole(new FirmRole(firmId, "Lead", 2));
        mapper.addRolePermission(new FirmRolePermission(firmId, "Lead", RolePermission.ADMIN));

        assertThat(mapper.deleteRolePermission(firmId, "Lead", RolePermission.ADMIN))
                .isEqualTo(1);
        assertThat(mapper.deleteRolePermission(firmId, "Lead", RolePermission.ADMIN))
                .isZero();
    }

    @Test
    void getFirmRolesAndPermissions_aliases() {
        mapper.insertRole(new FirmRole(firmId, "Lead", 2));
        mapper.addRolePermission(new FirmRolePermission(firmId, "Lead", RolePermission.ADMIN));

        assertThat(mapper.getFirmRoles(firmId)).hasSize(1);
        assertThat(mapper.getFirmRolePermissions(firmId, "Lead"))
                .extracting(FirmRolePermission::getPermission)
                .containsExactly(RolePermission.ADMIN);
    }

    @Test
    void commandNodesAndLegacyBundlesMatchTheMigration() throws Exception {
        var expected = java.util.EnumSet.allOf(RolePermission.class);
        expected.removeAll(List.of(
                RolePermission.DEFAULT, RolePermission.ADMIN, RolePermission.FINANCIAL, RolePermission.CHESTSHOP));
        try (var statement = sqlSession.getConnection().createStatement();
                var rows = statement.executeQuery(
                        "SELECT permission,legacy_admin,legacy_financial,legacy_shop FROM firm_action")) {
            while (rows.next()) {
                String node = rows.getString(1);
                var action = RolePermission.fromString(node);
                assertThat(action.getNode()).isEqualTo(node);
                assertThat(expected.remove(action)).as(node).isTrue();
                assertThat(RolePermission.ADMIN.actions().contains(action))
                        .as(node)
                        .isEqualTo(rows.getBoolean(2));
                assertThat(RolePermission.FINANCIAL.actions().contains(action))
                        .as(node)
                        .isEqualTo(rows.getBoolean(3));
                assertThat(RolePermission.CHESTSHOP.actions().contains(action))
                        .as(node)
                        .isEqualTo(rows.getBoolean(4));
            }
        }
        assertThat(expected).isEmpty();
    }

    @Test
    void legacyCommandsMirrorEveryBundleBeforeEnforcement() {
        mapper.insertRole(new FirmRole(firmId, "Owner", 1));
        mapper.changeRole(firmId, owner, "CREATE", "Lead", null, 2, "");
        for (var bundle : List.of(RolePermission.ADMIN, RolePermission.FINANCIAL, RolePermission.CHESTSHOP)) {
            var actions = bundle.actions().stream()
                    .map(RolePermission::getNode)
                    .sorted()
                    .collect(java.util.stream.Collectors.joining(","));
            mapper.changeRole(firmId, owner, "ADD", "Lead", null, null, actions);
            assertThat(mapper.listPermissionsByRole(firmId, "Lead"))
                    .extracting(FirmRolePermission::getPermission)
                    .containsExactlyInAnyOrder(RolePermission.DEFAULT, bundle);
            assertThat(mapper.shadowDifferences()).isZero();
            mapper.changeRole(firmId, owner, "REMOVE", "Lead", null, null, actions);
            assertThat(mapper.shadowDifferences()).isZero();
        }
    }

    @Test
    void recreatedRoleStartsWithoutTheOldActions() throws Exception {
        try (var statement = sqlSession.getConnection().createStatement()) {
            statement.executeUpdate(
                    "UPDATE feature_flags SET enabled=1 WHERE name IN ('business.role_edits','business.permissions.enabled')");
        }
        mapper.insertRole(new FirmRole(firmId, "Owner", 1));
        mapper.changeRole(firmId, owner, "CREATE", "Lead", null, 2, "money.spend");
        assertThat(mapper.listPermissionsByRole(firmId, "Lead"))
                .extracting(FirmRolePermission::getPermission)
                .containsExactly(RolePermission.MONEY_SPEND);
        mapper.changeRole(firmId, owner, "DELETE", "Lead", null, null, "");
        mapper.changeRole(firmId, owner, "CREATE", "Lead", null, 2, "");
        assertThat(mapper.listPermissionsByRole(firmId, "Lead"))
                .extracting(FirmRolePermission::getPermission)
                .isEmpty();
    }

    @Test
    void granularGrantsNeedEnforcementAndRecordTheCutover() throws Exception {
        mapper.insertRole(new FirmRole(firmId, "Lead", 2));
        try (var statement = sqlSession.getConnection().createStatement()) {
            String grant = "INSERT INTO firm_node_grant(role_id,source,permission)"
                    + " SELECT role_id,'DIRECT','money.spend' FROM firm_role WHERE firm_id=" + firmId
                    + " AND name='Lead'";
            String rows = "SELECT COUNT(*) FROM firm_node_grant g JOIN firm_role r ON r.role_id=g.role_id"
                    + " WHERE r.firm_id=" + firmId + " AND g.source='DIRECT'";
            String cutover = "SELECT COUNT(*) FROM firm_access_cutover WHERE version=2";

            assertThatThrownBy(() -> statement.executeUpdate(grant))
                    .hasMessageContaining("Granular permissions are disabled");
            assertThat(count(statement, rows)).isZero();
            assertThat(count(statement, cutover)).isZero();

            statement.executeUpdate("UPDATE feature_flags SET enabled=1 WHERE name='business.permissions.enabled'");
            statement.executeUpdate(grant);
            assertThat(count(statement, rows)).isOne();
            assertThat(count(statement, cutover)).isOne();
        }
    }

    private static long count(java.sql.Statement statement, String sql) throws java.sql.SQLException {
        try (var result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }
}
