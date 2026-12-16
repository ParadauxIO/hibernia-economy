package io.paradaux.business.internal.model;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.business.model.RolePermission;
import java.util.List;
import org.junit.jupiter.api.Test;

class FirmRoleDefaultsTest {

    @Test
    void defaultRolesAreOrderedByRank() {
        List<FirmRole> roles = FirmRoleDefaults.getDefaultRoles(7);

        assertThat(roles)
                .extracting(FirmRole::getRoleName)
                .containsExactly("Proprietor", "Co-Proprietor", "Manager", "Supervisor", "Employee");
        assertThat(roles).extracting(FirmRole::getRoleRankOrder).containsExactly(1, 2, 3, 4, 5);
        assertThat(roles).allSatisfy(r -> assertThat(r.getFirmId()).isEqualTo(7));
    }

    @Test
    void onlyOwnershipProvidesRoleEditingByDefault() {
        var grants = FirmRoleDefaults.getDefaultPermissions(7);
        assertThat(grants).allSatisfy(p -> assertThat(p.getFirmId()).isEqualTo(7));
        assertThat(grants)
                .extracting(FirmRolePermission::getPermission)
                .doesNotContain(RolePermission.ROLES_MANAGE, RolePermission.ADMIN, RolePermission.FINANCIAL);
        assertThat(grants)
                .filteredOn(p -> p.getRoleName().equals("Manager"))
                .extracting(FirmRolePermission::getPermission)
                .containsExactlyInAnyOrderElementsOf(RolePermission.FINANCIAL.actions());
        assertThat(grants)
                .filteredOn(p -> p.getRoleName().equals("Co-Proprietor"))
                .extracting(FirmRolePermission::getPermission)
                .contains(RolePermission.MONEY_AUTHORIZE, RolePermission.STAFF_INVITE)
                .doesNotContain(RolePermission.CHESTSHOP_STOCK);
    }

    @Test
    void supervisorHasChestshopPermission() {
        List<FirmRolePermission> perms = FirmRoleDefaults.getDefaultPermissions(1);
        assertThat(perms)
                .filteredOn(p -> p.getRoleName().equals("Supervisor"))
                .extracting(FirmRolePermission::getPermission)
                .containsExactlyInAnyOrderElementsOf(RolePermission.CHESTSHOP.actions());
    }

    @Test
    void employeeHasDefaultPermissionOnly() {
        List<FirmRolePermission> perms = FirmRoleDefaults.getDefaultPermissions(1);
        assertThat(perms)
                .filteredOn(p -> p.getRoleName().equals("Employee"))
                .singleElement()
                .extracting(FirmRolePermission::getPermission)
                .isEqualTo(RolePermission.DEFAULT);
    }
}
