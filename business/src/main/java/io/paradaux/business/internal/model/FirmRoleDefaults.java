package io.paradaux.business.internal.model;

import io.paradaux.business.model.RolePermission;
import java.util.List;

public class FirmRoleDefaults {

    public static List<FirmRole> getDefaultRoles(Integer firmId) {
        return List.of(
                new FirmRole(firmId, "Proprietor", 1),
                new FirmRole(firmId, "Co-Proprietor", 2),
                new FirmRole(firmId, "Manager", 3),
                new FirmRole(firmId, "Supervisor", 4),
                new FirmRole(firmId, "Employee", 5));
    }

    public static List<FirmRolePermission> legacyPermissions(Integer firmId) {
        return List.of(
                new FirmRolePermission(firmId, "Proprietor", RolePermission.ADMIN),
                new FirmRolePermission(firmId, "Co-Proprietor", RolePermission.ADMIN),
                new FirmRolePermission(firmId, "Manager", RolePermission.FINANCIAL),
                new FirmRolePermission(firmId, "Supervisor", RolePermission.CHESTSHOP),
                new FirmRolePermission(firmId, "Employee", RolePermission.DEFAULT));
    }

    public static List<FirmRolePermission> getDefaultPermissions(Integer firmId) {
        var grants = new java.util.ArrayList<FirmRolePermission>();
        for (var action : RolePermission.ADMIN.actions()) {
            if (action != RolePermission.ROLES_MANAGE) {
                grants.add(new FirmRolePermission(firmId, "Co-Proprietor", action));
            }
        }
        for (var action : RolePermission.FINANCIAL.actions()) {
            grants.add(new FirmRolePermission(firmId, "Manager", action));
        }
        for (var action : RolePermission.CHESTSHOP.actions())
            grants.add(new FirmRolePermission(firmId, "Supervisor", action));
        grants.add(new FirmRolePermission(firmId, "Employee", RolePermission.DEFAULT));
        return List.copyOf(grants);
    }
}
