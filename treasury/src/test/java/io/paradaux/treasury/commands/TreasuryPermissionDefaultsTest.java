package io.paradaux.treasury.commands;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.TreeSet;
import org.bukkit.permissions.PermissionDefault;
import org.junit.jupiter.api.Test;

/**
 * Pins the {@code plugin.yml} behind every Treasury command route (ADT-293), in the manner of
 * {@code TreasuryApiPermissionDefaultsTest}. A route is reachable only when its root node and its
 * own node both pass, so they are checked together.
 */
class TreasuryPermissionDefaultsTest {

    /** Routes any player may reach by default: both nodes default to {@code true}. */
    private static final Set<String> PLAYER_OPEN_NODES = Set.of(
            "treasury.command",
            "treasury.command.wrapped",
            "treasury.pay",
            "treasury.balance",
            "treasury.baltop",
            "treasury.economy",
            "treasury.sales",
            "treasury.transactions",
            "treasury.transactions.export");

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
    void openNodesAreExactlyThePlayerCommands() throws Exception {
        Set<String> open = new TreeSet<>();
        for (var permission : CommandRoutes.declaredPermissions().values()) {
            if (permission.getDefault() == PermissionDefault.TRUE) open.add(permission.getName());
        }

        assertThat(open).containsExactlyInAnyOrderElementsOf(PLAYER_OPEN_NODES);
    }

    @Test
    void ecoAndAdminNodesAreOperatorOnly() throws Exception {
        var declared = CommandRoutes.declaredPermissions();
        Set<String> checked = new TreeSet<>();

        for (var permission : declared.values()) {
            String name = permission.getName();
            if (name.equals("treasury.eco") || name.startsWith("treasury.eco.") || name.startsWith("treasury.admin.")) {
                assertThat(permission.getDefault()).as("default for %s", name).isEqualTo(PermissionDefault.OP);
                checked.add(name);
            }
        }

        assertThat(checked)
                .contains(
                        "treasury.eco",
                        "treasury.eco.give",
                        "treasury.eco.take",
                        "treasury.eco.set",
                        "treasury.eco.reset",
                        "treasury.admin.tax",
                        "treasury.admin.ingest",
                        "treasury.admin.transfer",
                        "treasury.admin.inspect",
                        "treasury.admin.reload");
    }

    @Test
    void noGovernmentNodeIsOpenToEveryPlayer() throws Exception {
        for (var permission : CommandRoutes.declaredPermissions().values()) {
            if (permission.getName().startsWith("treasury.gov")) {
                assertThat(permission.getDefault())
                        .as("default for %s", permission.getName())
                        .isNotEqualTo(PermissionDefault.TRUE);
            }
        }
    }

    @Test
    void ecoTaxAndAdminRoutesRequireOperatorNodes() throws Exception {
        var declared = CommandRoutes.declaredPermissions();
        int checked = 0;
        for (var route : CommandRoutes.all()) {
            boolean privileged = route.type() == EcoCommand.class
                    || route.type() == TaxCommand.class
                    || route.key().startsWith("TreasuryCommand: admin ")
                    || route.key().equals("TreasuryCommand: reload");
            if (!privileged) continue;
            String node = route.routeNode() != null ? route.routeNode() : route.rootNode();
            assertThat(declared.get(node).getDefault())
                    .as("effective node %s for %s", node, route.key())
                    .isEqualTo(PermissionDefault.OP);
            checked++;
        }
        assertThat(checked).isGreaterThan(10);
    }
}
