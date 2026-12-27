package io.paradaux.business.commands;

import static io.paradaux.business.commands.BusinessCommandGateTableTest.Gate.NODE_ONLY;
import static io.paradaux.business.commands.BusinessCommandGateTableTest.Gate.RELATIONSHIP_IN_COMMAND;
import static io.paradaux.business.commands.BusinessCommandGateTableTest.Gate.RELATIONSHIP_IN_SERVICE;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Every {@code @Route} method of the Business commands has a recorded gate classification
 * (ADT-293). A new route fails this test until someone decides, and writes down, who may run it.
 *
 * <p>NODE_ONLY routes rely on the {@code plugin.yml} node alone: help, admin overrides
 * (operator-only nodes), and the public reads: a firm's roster, account list, account members and
 * authorizers, firm info and balance are readable by any player by decision (ADT-239).
 * RELATIONSHIP_IN_COMMAND routes resolve the sender's tie to the firm in the command
 * ({@link FirmGate} or an explicit check). RELATIONSHIP_IN_SERVICE routes pass the sender's UUID
 * to a service that enforces the tie.
 */
class BusinessCommandGateTableTest {
    enum Gate {
        NODE_ONLY,
        RELATIONSHIP_IN_COMMAND,
        RELATIONSHIP_IN_SERVICE
    }

    private static final Map<String, Gate> GATES = Map.ofEntries(
            entry("AccountCommands: account alias <firm> <accountId> <alias>", RELATIONSHIP_IN_SERVICE),
            entry("AccountCommands: account archive <firm> <accountId>", RELATIONSHIP_IN_SERVICE),
            entry("AccountCommands: account authorizers <firm> <accountId>", NODE_ONLY),
            entry("AccountCommands: account balance <firm> <accountId>", RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: account clearalias <firm> <accountId>", RELATIONSHIP_IN_SERVICE),
            entry("AccountCommands: account create <firm> <name>", RELATIONSHIP_IN_SERVICE),
            entry("AccountCommands: account deposit <firm> <accountId> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: account deposit <firm> <accountId> <amount> <memo>", RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: account list <firm>", NODE_ONLY),
            entry("AccountCommands: account members <firm> <accountId>", NODE_ONLY),
            entry(
                    "AccountCommands: account pay account <firm> <accountId> <targetId> <amount>",
                    RELATIONSHIP_IN_COMMAND),
            entry(
                    "AccountCommands: account pay account <firm> <accountId> <targetId> <amount> <memo>",
                    RELATIONSHIP_IN_COMMAND),
            entry(
                    "AccountCommands: account pay business <firm> <accountId> <target> <amount>",
                    RELATIONSHIP_IN_COMMAND),
            entry(
                    "AccountCommands: account pay business <firm> <accountId> <target> <amount> <memo>",
                    RELATIONSHIP_IN_COMMAND),
            entry(
                    "AccountCommands: account pay government <firm> <accountId> <name> <amount>",
                    RELATIONSHIP_IN_COMMAND),
            entry(
                    "AccountCommands: account pay government <firm> <accountId> <name> <amount> <memo>",
                    RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: account pay into <firm> <accountId> <amount>", RELATIONSHIP_IN_SERVICE),
            entry("AccountCommands: account pay into <firm> <accountId> <amount> <memo>", RELATIONSHIP_IN_SERVICE),
            entry("AccountCommands: account pay player <firm> <accountId> <player> <amount>", RELATIONSHIP_IN_COMMAND),
            entry(
                    "AccountCommands: account pay player <firm> <accountId> <player> <amount> <memo>",
                    RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: account setdefault <firm> <accountId>", RELATIONSHIP_IN_SERVICE),
            entry("AccountCommands: account sync <firm> <accountId>", NODE_ONLY),
            entry("AccountCommands: account transactions <firm> <accountId>", RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: account transactions <firm> <accountId> <page>", RELATIONSHIP_IN_COMMAND),
            entry(
                    "AccountCommands: account transfer <firm> <fromAccountId> <toAccountId> <amount>",
                    RELATIONSHIP_IN_COMMAND),
            entry(
                    "AccountCommands: account transfer <firm> <fromAccountId> <toAccountId> <amount> <memo>",
                    RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: account withdraw <firm> <accountId> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: account withdraw <firm> <accountId> <amount> <memo>", RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: pay account <firm> <targetId> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: pay account <firm> <targetId> <amount> <memo>", RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: pay government <firm> <name> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("AccountCommands: pay government <firm> <name> <amount> <memo>", RELATIONSHIP_IN_COMMAND),
            entry("ChatCommands: chat", RELATIONSHIP_IN_SERVICE),
            entry("ChatCommands: chat <firm>", RELATIONSHIP_IN_SERVICE),
            entry("ChatCommands: chat off", RELATIONSHIP_IN_SERVICE),
            entry("DirectDebitCommands: debit accept <id>", RELATIONSHIP_IN_SERVICE),
            entry("DirectDebitCommands: debit cancel <firm> <id>", RELATIONSHIP_IN_COMMAND),
            entry("DirectDebitCommands: debit charge <firm> <id> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("DirectDebitCommands: debit charge <firm> <id> <amount> <memo>", RELATIONSHIP_IN_COMMAND),
            entry("DirectDebitCommands: debit list <firm>", RELATIONSHIP_IN_COMMAND),
            entry(
                    "DirectDebitCommands: debit propose ondemand <firm> <player> <period> <cap> <reference>",
                    RELATIONSHIP_IN_COMMAND),
            entry(
                    "DirectDebitCommands: debit propose recurring <firm> <player> <period> <amount> <reference>",
                    RELATIONSHIP_IN_COMMAND),
            entry("DirectDebitCommands: debit reject <id>", RELATIONSHIP_IN_SERVICE),
            entry("DirectDebitCommands: debit resume <id>", RELATIONSHIP_IN_SERVICE),
            entry("DirectDebitCommands: debit revoke <id>", RELATIONSHIP_IN_SERVICE),
            entry("DirectDebitCommands: debits", RELATIONSHIP_IN_SERVICE),
            entry("FirmCommands: admin chatspy", NODE_ONLY),
            entry("FirmCommands: admin chatspy <firm>", NODE_ONLY),
            entry("FirmCommands: admin disband <firm>", NODE_ONLY),
            entry("FirmCommands: admin releasename <firmId>", NODE_ONLY),
            entry("FirmCommands: admin rename <firm> <newname>", NODE_ONLY),
            entry("FirmCommands: admin set discord <firm> <url>", NODE_ONLY),
            entry("FirmCommands: admin set hq <firm> <plot>", NODE_ONLY),
            entry("FirmCommands: admin set proprietor <firm> <player>", NODE_ONLY),
            entry("FirmCommands: attribute set discord <firm> <url>", RELATIONSHIP_IN_COMMAND),
            entry("FirmCommands: attribute set hq <firm> <plot>", RELATIONSHIP_IN_COMMAND),
            entry("FirmCommands: baltop", NODE_ONLY),
            entry("FirmCommands: baltop <page>", NODE_ONLY),
            entry("FirmCommands: create <firm>", RELATIONSHIP_IN_SERVICE),
            entry("FirmCommands: disband <firm>", RELATIONSHIP_IN_COMMAND),
            entry("FirmCommands: disband <firm> confirm", RELATIONSHIP_IN_COMMAND),
            entry("FirmCommands: info <firm>", NODE_ONLY),
            entry("FirmCommands: list", NODE_ONLY),
            entry("FirmCommands: list <user>", NODE_ONLY),
            entry("FirmCommands: list all", NODE_ONLY),
            entry("FirmCommands: list all <page>", NODE_ONLY),
            entry("HelpCommands: ", NODE_ONLY),
            entry("HelpCommands: help", NODE_ONLY),
            entry("HelpCommands: help <page>", NODE_ONLY),
            entry("MenuCommands: menu", RELATIONSHIP_IN_SERVICE),
            entry("MenuCommands: menu <firm>", NODE_ONLY),
            entry("MiscCommands: balance <firm>", NODE_ONLY),
            entry(
                    "MiscCommands: deposit <firm> <amount> <memo>|pay into <firm> <amount> <memo>",
                    RELATIONSHIP_IN_SERVICE),
            entry("MiscCommands: deposit <firm> <amount>|pay into <firm> <amount>", RELATIONSHIP_IN_SERVICE),
            entry("MiscCommands: pay business <firm> <target> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("MiscCommands: pay business <firm> <target> <amount> <memo>", RELATIONSHIP_IN_COMMAND),
            entry("MiscCommands: pay player <firm> <player> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("MiscCommands: pay player <firm> <player> <amount> <memo>", RELATIONSHIP_IN_COMMAND),
            entry("MiscCommands: send", RELATIONSHIP_IN_SERVICE),
            entry("MiscCommands: send <source> <target> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("MiscCommands: send <source> <target> <amount> <memo>", RELATIONSHIP_IN_COMMAND),
            entry("MiscCommands: transactions <firm>", RELATIONSHIP_IN_COMMAND),
            entry("MiscCommands: transactions <firm> <page>", RELATIONSHIP_IN_COMMAND),
            entry("MiscCommands: withdraw <firm> <amount>", RELATIONSHIP_IN_COMMAND),
            entry("MiscCommands: withdraw <firm> <amount> <memo>", RELATIONSHIP_IN_COMMAND),
            entry("ReloadCommand: reload", NODE_ONLY),
            entry("RequestCommands: offer <firm> <user>|hire <firm> <user>", RELATIONSHIP_IN_SERVICE),
            entry("RequestCommands: offer accept <firm>", RELATIONSHIP_IN_SERVICE),
            entry("RequestCommands: offer reject <firm>", RELATIONSHIP_IN_SERVICE),
            entry("RequestCommands: offer rescind <firm> <user>", RELATIONSHIP_IN_SERVICE),
            entry("RequestCommands: transfer begin <firm> <user>", RELATIONSHIP_IN_SERVICE),
            entry("RequestCommands: transfer cancel <firm> <user>", RELATIONSHIP_IN_SERVICE),
            entry("RequestCommands: transfer complete <firm> <user>", RELATIONSHIP_IN_SERVICE),
            entry("RequestCommands: transfer confirm <firm> <user> <code>", RELATIONSHIP_IN_SERVICE),
            entry("RequestCommands: transfer reject <firm> <user>", RELATIONSHIP_IN_SERVICE),
            entry("RoleCommands: staff role create <firm> <role> <order>", RELATIONSHIP_IN_SERVICE),
            entry("RoleCommands: staff role delete <firm> <role>", RELATIONSHIP_IN_SERVICE),
            entry("RoleCommands: staff role list <firm>", RELATIONSHIP_IN_SERVICE),
            entry("RoleCommands: staff role permission add <firm> <role> <permission>", RELATIONSHIP_IN_SERVICE),
            entry("RoleCommands: staff role permission list <firm> <role>", RELATIONSHIP_IN_SERVICE),
            entry("RoleCommands: staff role permission remove <firm> <role> <permission>", RELATIONSHIP_IN_SERVICE),
            entry("RoleCommands: staff role rename <firm> <role> <newname>", RELATIONSHIP_IN_SERVICE),
            entry("SalesCommands: sales <firm>", RELATIONSHIP_IN_COMMAND),
            entry("SalesCommands: sales <firm> <page>", RELATIONSHIP_IN_COMMAND),
            entry("SalesCommands: sales export <firm> <days>", RELATIONSHIP_IN_COMMAND),
            entry("SalesCommands: sales summary <firm>", RELATIONSHIP_IN_COMMAND),
            entry("SalesCommands: sales summary <firm> <days>", RELATIONSHIP_IN_COMMAND),
            entry("SalesCommands: sales toggle <firm>", RELATIONSHIP_IN_COMMAND),
            entry("StaffCommands: access <firm> <user> <action>", RELATIONSHIP_IN_SERVICE),
            entry("StaffCommands: assign <firm> <user> <role>", RELATIONSHIP_IN_SERVICE),
            entry("StaffCommands: fire <firm> <user>", RELATIONSHIP_IN_SERVICE),
            entry("StaffCommands: resign <firm>", RELATIONSHIP_IN_SERVICE),
            entry("StaffCommands: staff demote <firm> <user>", RELATIONSHIP_IN_SERVICE),
            entry("StaffCommands: staff list <firm>", NODE_ONLY),
            entry("StaffCommands: staff promote <firm> <user>", RELATIONSHIP_IN_SERVICE),
            entry("TaxCommands: tax exempt <firm> <exempt>", NODE_ONLY),
            entry("TaxCommands: tax info <firm>", NODE_ONLY),
            entry("WrappedCommands: wrapped", RELATIONSHIP_IN_SERVICE),
            entry("WrappedCommands: wrapped <firm>", RELATIONSHIP_IN_SERVICE));

    @Test
    void everyRouteIsClassified() {
        Set<String> actual = new TreeSet<>();
        CommandRoutes.all().forEach(r -> actual.add(r.key()));

        assertThat(actual)
                .as("routes without a classification (add them to GATES) or classifications for removed routes")
                .containsExactlyInAnyOrderElementsOf(GATES.keySet());
    }

    @Test
    void routesThatExposeFirmInternalsToAnyPlayerAreTheDocumentedReads() {
        // The public reads are a deliberate product decision (ADT-239); a new NODE_ONLY route must
        // be added here consciously, not by omission.
        Set<String> nodeOnlyNonAdmin = new TreeSet<>();
        GATES.forEach((key, gate) -> {
            if (gate == NODE_ONLY
                    && !key.startsWith("HelpCommands")
                    && !key.startsWith("FirmCommands: admin")
                    && !key.equals("ReloadCommand: reload")
                    && !key.startsWith("TaxCommands: tax exempt")) {
                nodeOnlyNonAdmin.add(key);
            }
        });

        assertThat(nodeOnlyNonAdmin)
                .containsExactlyInAnyOrder(
                        "AccountCommands: account authorizers <firm> <accountId>",
                        "AccountCommands: account list <firm>",
                        "AccountCommands: account members <firm> <accountId>",
                        "AccountCommands: account sync <firm> <accountId>",
                        "FirmCommands: baltop",
                        "FirmCommands: baltop <page>",
                        "FirmCommands: info <firm>",
                        "FirmCommands: list",
                        "FirmCommands: list <user>",
                        "FirmCommands: list all",
                        "FirmCommands: list all <page>",
                        "MenuCommands: menu <firm>",
                        "MiscCommands: balance <firm>",
                        "StaffCommands: staff list <firm>",
                        "TaxCommands: tax info <firm>");
    }
}
