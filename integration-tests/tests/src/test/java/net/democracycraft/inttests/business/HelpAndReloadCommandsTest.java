package net.democracycraft.inttests.business;

import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Ops;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /business} help and reload.
 *
 * <p>Help is no longer a set of hand-maintained topic pages
 * ({@code /business help firms|staff|requests|roles|accounts|misc}, PAR-262):
 * the framework's HelpGenerator renders one paginated listing straight from the
 * route index — header {@code /firm help (page N/M)}, then one
 * {@code /firm <route> — <description>} line per route. Each former topic is
 * therefore asserted by paging through {@code /business help <page>} and
 * checking that topic's routes are listed.
 */
class HelpAndReloadCommandsTest {

    /** Header of every generated help page; "firm" is the command's canonical root. */
    private static final Pattern HEADER = Pattern.compile("/firm help \\(page (\\d+)/(\\d+)\\)");

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /** Sends {@code /business help}, then every further page; returns all pages' text. */
    private static String fullHelp(MockPlayer p) {
        p.drainMessages();
        p.chatCommand("/business help");
        String first = p.awaitMessage(m -> HEADER.matcher(m).find(), TIMEOUT);
        Matcher header = HEADER.matcher(first);
        assertThat(header.find()).isTrue();
        assertThat(header.group(1)).as("bare help opens on page 1").isEqualTo("1");
        int pages = Integer.parseInt(header.group(2));

        StringBuilder all = new StringBuilder(first);
        for (int page = 2; page <= pages; page++) {
            p.chatCommand("/business help " + page);
            all.append('\n').append(
                    p.awaitMessageContaining("help (page " + page + "/" + pages + ")", TIMEOUT));
        }
        return all.toString();
    }

    private static void assertHelpLists(String tag, String... routes) {
        String name = Usernames.fresh(tag);
        try (MockPlayer p = MockPlayer.connectLocal(name)) {
            Ledger.waitForPersonalBalance(p.getUuid(), TIMEOUT);
            Ops.run(name, () -> assertThat(fullHelp(p)).contains(routes));
        }
    }

    @Test
    void rootHelpShowsHelpHeader() {
        String name = Usernames.fresh("Hr");
        try (MockPlayer p = MockPlayer.connectLocal(name)) {
            Ledger.waitForPersonalBalance(p.getUuid(), TIMEOUT);
            Ops.run(name, () -> {
                p.chatCommand("/business");
                String page = p.awaitMessage(m -> HEADER.matcher(m).find(), TIMEOUT);
                assertThat(page).contains("/firm help (page 1/");
                // The page body is the generated route listing, not just a header.
                assertThat(page).contains("\n/firm ");
            });
        }
    }

    @Test
    void helpPageArgumentSelectsThatPage() {
        String name = Usernames.fresh("Hp");
        try (MockPlayer p = MockPlayer.connectLocal(name)) {
            Ledger.waitForPersonalBalance(p.getUuid(), TIMEOUT);
            Ops.run(name, () -> {
                p.chatCommand("/business help 2");
                String page = p.awaitMessage(m -> HEADER.matcher(m).find(), TIMEOUT);
                assertThat(page).contains("/firm help (page 2/");
            });
        }
    }

    @Test
    void helpFirmsShowsFirmsHelp() {
        assertHelpLists("Hf", "/firm create <firm>", "/firm disband <firm>", "/firm info <firm>",
                "/firm set hq <firm> <plot>");
    }

    @Test
    void helpStaffShowsStaffHelp() {
        assertHelpLists("Hs", "/firm staff fire <firm> <user>", "/firm resign <firm>",
                "/firm staff promote <firm> <user>", "/firm staff demote <firm> <user>",
                "/firm staff list <firm>");
    }

    @Test
    void helpRequestsShowsRequestsHelp() {
        assertHelpLists("Hq", "/firm staff invite <firm> <user>", "/firm offer accept <firm>",
                "/firm owner begin <firm> <user>", "/firm owner cancel <firm> <user>");
    }

    @Test
    void helpRolesShowsRolesHelp() {
        assertHelpLists("Ho", "/firm role create <firm> <role> <order>",
                "/firm role delete <firm> <role>",
                "/firm role permission add <firm> <role> <permission>");
    }

    @Test
    void helpAccountsShowsAccountsHelp() {
        assertHelpLists("Ha", "/firm account create <firm> <name>",
                "/firm account default <firm> <accountId>",
                "/firm account members <firm> <accountId>");
    }

    @Test
    void helpMiscShowsMiscHelp() {
        assertHelpLists("Hm", "/firm balance <firm>", "/firm deposit <firm> <amount>",
                "/firm withdraw <firm> <amount>", "/firm pay player <firm> <player> <amount>",
                "/firm transactions <firm>");
    }

    @Test
    void reloadReportsSuccess() {
        String name = Usernames.fresh("Rl");
        try (MockPlayer p = MockPlayer.connectLocal(name)) {
            Ledger.waitForPersonalBalance(p.getUuid(), TIMEOUT);
            Ops.run(name, () -> {
                p.chatCommand("/business reload");
                p.awaitMessageContaining("Reloaded messages.properties", TIMEOUT);
            });
        }
    }
}
