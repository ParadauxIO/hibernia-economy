package io.paradaux.treasury.commands;

import static io.paradaux.treasury.commands.TreasuryCommandGateTableTest.Gate.NODE_ONLY;
import static io.paradaux.treasury.commands.TreasuryCommandGateTableTest.Gate.RELATIONSHIP_IN_COMMAND;
import static io.paradaux.treasury.commands.TreasuryCommandGateTableTest.Gate.RELATIONSHIP_IN_SERVICE;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Every {@code @Route} method of the Treasury commands has a recorded gate classification
 * (ADT-293). A new route fails this test until someone decides, and writes down, who may run it.
 *
 * <p>NODE_ONLY routes rely on the {@code plugin.yml} node (see {@link TreasuryPermissionDefaultsTest}).
 * RELATIONSHIP_IN_COMMAND routes check the sender's account membership or government role in the
 * command. RELATIONSHIP_IN_SERVICE routes act only on the sender's own accounts, or hand the
 * sender to a service that checks membership.
 */
class TreasuryCommandGateTableTest {
    enum Gate {
        NODE_ONLY,
        RELATIONSHIP_IN_COMMAND,
        RELATIONSHIP_IN_SERVICE
    }

    private static final Map<String, Gate> GATES = Map.ofEntries(
            entry("BalanceCommand: ", RELATIONSHIP_IN_SERVICE),
            entry("BalanceCommand: <target>", NODE_ONLY),
            entry("BalanceCommand: help", NODE_ONLY),
            entry("BaltopCommand: ", NODE_ONLY),
            entry("BaltopCommand: <page>", NODE_ONLY),
            entry("BaltopCommand: help", NODE_ONLY),
            entry("BaltopCommand: online", NODE_ONLY),
            entry("BaltopCommand: online <page>", NODE_ONLY),
            entry("EcoCommand: ", NODE_ONLY),
            entry("EcoCommand: give <target> <amount>", NODE_ONLY),
            entry("EcoCommand: help", NODE_ONLY),
            entry("EcoCommand: reset <target>", NODE_ONLY),
            entry("EcoCommand: reset <target> confirm", NODE_ONLY),
            entry("EcoCommand: set <target> <amount>", NODE_ONLY),
            entry("EcoCommand: set <target> <amount> confirm", NODE_ONLY),
            entry("EcoCommand: take <target> <amount>", NODE_ONLY),
            entry("EconomyCommand: ", NODE_ONLY),
            entry("EconomyCommand: help", NODE_ONLY),
            entry("FineCommand: ", NODE_ONLY),
            entry("FineCommand: account <account> <id> <amount> <reason>", RELATIONSHIP_IN_COMMAND),
            entry("FineCommand: firm <account> <firm> <amount> <reason>", RELATIONSHIP_IN_COMMAND),
            entry("FineCommand: help", NODE_ONLY),
            entry("FineCommand: info <id>", NODE_ONLY),
            entry("FineCommand: issue <account> <player> <amount> <reason>", RELATIONSHIP_IN_COMMAND),
            entry("FineCommand: list", NODE_ONLY),
            entry("FineCommand: list <player>", NODE_ONLY),
            entry("FineCommand: revoke <id>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: ", NODE_ONLY),
            entry("GovCommand: account archive <name>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account auth add <account> <player>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account auth addgroup <account> <group>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account auth list <account>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account auth remove <account> <player>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account auth removegroup <account> <group>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account balance <name>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account create <name>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account history <name>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account history <name> <page>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account list", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account member add <account> <player>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account member addgroup <account> <group>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account member list <account>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account member remove <account> <player>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account member removegroup <account> <group>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account transfer <from> <to> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account transfer <from> <to> <amount> <reason>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account viewer add <account> <player>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account viewer addgroup <account> <group>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account viewer list <account>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account viewer remove <account> <player>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: account viewer removegroup <account> <group>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: help", NODE_ONLY),
            entry("GovCommand: help <page>", NODE_ONLY),
            entry("GovCommand: pay <from> <to> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: pay <from> <to> <amount> <reason>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: payout <from> <to> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: payout <from> <to> <amount> <reason>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: payout-account <from> <id> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("GovCommand: payout-account <from> <id> <amount> <reason>", RELATIONSHIP_IN_COMMAND),
            entry("PayAccountCommand: ", RELATIONSHIP_IN_SERVICE),
            entry("PayAccountCommand: <type> <account> <amount>", RELATIONSHIP_IN_SERVICE),
            entry("PayAccountCommand: <type> <account> <amount> <memo>", RELATIONSHIP_IN_SERVICE),
            entry("PayCommand: ", RELATIONSHIP_IN_SERVICE),
            entry("PayCommand: <target> <amount>", RELATIONSHIP_IN_SERVICE),
            entry("PayCommand: <target> <amount> <memo>", RELATIONSHIP_IN_SERVICE),
            entry("PayCommand: help", RELATIONSHIP_IN_SERVICE),
            entry("SalesCommand: ", RELATIONSHIP_IN_SERVICE),
            entry("SalesCommand: <page>", RELATIONSHIP_IN_SERVICE),
            entry("SalesCommand: help", RELATIONSHIP_IN_SERVICE),
            entry("SalesCommand: summary", RELATIONSHIP_IN_SERVICE),
            entry("SalesCommand: summary <days>", RELATIONSHIP_IN_SERVICE),
            entry("TaxCommand: ", NODE_ONLY),
            entry("TaxCommand: help", NODE_ONLY),
            entry("TaxCommand: status", NODE_ONLY),
            entry("TaxCommand: trigger <cycle>", NODE_ONLY),
            entry("TaxCommand: trigger <cycle> confirm", NODE_ONLY),
            entry("TransactionsCommand: ", RELATIONSHIP_IN_SERVICE),
            entry("TransactionsCommand: <page>", RELATIONSHIP_IN_SERVICE),
            entry("TransactionsCommand: audit <target>", NODE_ONLY),
            entry("TransactionsCommand: audit <target> <page>", NODE_ONLY),
            entry("TransactionsCommand: auditaccount <accountId>", NODE_ONLY),
            entry("TransactionsCommand: auditaccount <accountId> <page>", NODE_ONLY),
            entry("TransactionsCommand: export", RELATIONSHIP_IN_SERVICE),
            entry("TransactionsCommand: export <accountId>", RELATIONSHIP_IN_SERVICE),
            entry("TransactionsCommand: help", RELATIONSHIP_IN_SERVICE),
            entry("TreasuryCommand: ", NODE_ONLY),
            entry("TreasuryCommand: admin balance <type> <id>", NODE_ONLY),
            entry("TreasuryCommand: admin info <type> <id>", NODE_ONLY),
            entry("TreasuryCommand: admin ingest <source>", NODE_ONLY),
            entry("TreasuryCommand: admin transfer <fromType> <from> <toType> <to> <amount>", NODE_ONLY),
            entry("TreasuryCommand: admin transfer <fromType> <from> <toType> <to> <amount> <reason>", NODE_ONLY),
            entry("TreasuryCommand: help", NODE_ONLY),
            entry("TreasuryCommand: help <page>", NODE_ONLY),
            entry("TreasuryCommand: reload", NODE_ONLY),
            entry("WrappedCommand: wrapped", RELATIONSHIP_IN_SERVICE));

    @Test
    void everyRouteIsClassified() {
        Set<String> actual = new TreeSet<>();
        CommandRoutes.all().forEach(r -> actual.add(r.key()));

        assertThat(actual)
                .as("routes without a classification (add them to GATES) or classifications for removed routes")
                .containsExactlyInAnyOrderElementsOf(GATES.keySet());
    }

    @Test
    void everyNodeOnlyRouteIsPlayerOpenOrBehindAnOperatorOrExplicitGrantNode() throws Exception {
        var declared = CommandRoutes.declaredPermissions();
        Set<String> openToAllPlayers = new TreeSet<>();
        for (var route : CommandRoutes.all()) {
            if (GATES.get(route.key()) != Gate.NODE_ONLY) continue;
            boolean open = java.util.stream.Stream.of(route.rootNode(), route.routeNode())
                    .filter(java.util.Objects::nonNull)
                    .allMatch(n -> declared.get(n).getDefault() == org.bukkit.permissions.PermissionDefault.TRUE);
            if (open) openToAllPlayers.add(route.key());
        }

        // Read-only help, public leaderboards and statistics: nothing here moves or reveals an account.
        assertThat(openToAllPlayers)
                .containsExactlyInAnyOrder(
                        "BalanceCommand: help",
                        "BaltopCommand: ",
                        "BaltopCommand: <page>",
                        "BaltopCommand: help",
                        "BaltopCommand: online",
                        "BaltopCommand: online <page>",
                        "EconomyCommand: ",
                        "EconomyCommand: help",
                        "TreasuryCommand: ",
                        "TreasuryCommand: help",
                        "TreasuryCommand: help <page>");
    }
}
