package io.paradaux.business.commands;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.TreeSet;
import org.bukkit.permissions.PermissionDefault;
import org.junit.jupiter.api.Test;

/**
 * Pins the {@code plugin.yml} behind every {@code /business} route (ADT-293). A route is reachable
 * only when its own node passes, so each node must be declared, and a node that every player holds
 * by default must be listed here deliberately.
 */
class BusinessPermissionDefaultsTest {

    /**
     * Nodes every player holds by default. Adding an open node means editing this list on purpose;
     * the relationship check for each lives in the command or service (see
     * {@link BusinessCommandGateTableTest}).
     */
    private static final Set<String> OPEN_BY_DEFAULT = Set.of(
            "business.use",
            "business.menu",
            "business.wrapped",
            "business.help",
            "business.pay",
            "business.create",
            "business.disband",
            "business.info",
            "business.list",
            "business.baltop",
            "business.list.other",
            "business.list.all",
            "business.finance",
            "business.sales",
            "business.sales.export",
            "business.sales.toggle",
            "business.chat",
            "business.tax.info",
            "business.attribute.hq",
            "business.attribute.discord",
            "business.staff.fire",
            "business.staff.resign",
            "business.staff.promote",
            "business.staff.demote",
            "business.staff.list",
            "business.staff.offer",
            "business.staff.offer.rescind",
            "business.staff.offer.accept",
            "business.staff.offer.reject",
            "business.staff.role.create",
            "business.staff.role.delete",
            "business.staff.role.rename",
            "business.staff.role.list",
            "business.staff.role.permission.add",
            "business.staff.role.permission.remove",
            "business.staff.role.permission.list",
            "business.transfer.begin",
            "business.transfer.confirm",
            "business.transfer.cancel",
            "business.transfer.complete",
            "business.transfer.reject",
            "business.account.alias",
            "business.account.create",
            "business.account.list",
            "business.account.setdefault",
            "business.account.archive",
            "business.account.sync",
            "business.account.members",
            "business.account.authorizers",
            "business.account.finance");

    @Test
    void everyRoutePermissionIsDeclared() throws Exception {
        Set<String> used = new TreeSet<>();
        for (var route : CommandRoutes.all()) {
            if (route.rootNode() != null) used.add(route.rootNode());
            if (route.routeNode() != null) used.add(route.routeNode());
        }

        assertThat(CommandRoutes.declaredPermissions().keySet()).containsAll(used);
    }

    @Test
    void everyRouteHasAPermissionNode() {
        assertThat(CommandRoutes.all())
                .filteredOn(r -> r.rootNode() == null && r.routeNode() == null)
                .extracting(CommandRoutes.RouteMethod::key)
                .isEmpty();
    }

    @Test
    void openNodesAreExactlyTheAllowlist() throws Exception {
        Set<String> open = new TreeSet<>();
        for (var permission : CommandRoutes.declaredPermissions().values()) {
            if (permission.getDefault() == PermissionDefault.TRUE) open.add(permission.getName());
        }

        assertThat(open).containsExactlyInAnyOrderElementsOf(OPEN_BY_DEFAULT);
    }

    @Test
    void adminAndOverrideNodesAreOperatorOnly() throws Exception {
        var declared = CommandRoutes.declaredPermissions();

        for (var permission : declared.values()) {
            if (permission.getName().startsWith("business.admin.")
                    || permission.getName().equals("business.tax.exempt")) {
                assertThat(permission.getDefault())
                        .as("default for %s", permission.getName())
                        .isEqualTo(PermissionDefault.OP);
            }
        }
        assertThat(declared.keySet()).contains("business.admin.disband", "business.tax.exempt");
    }
}
