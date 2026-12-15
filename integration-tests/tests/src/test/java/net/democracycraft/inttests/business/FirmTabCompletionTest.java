package net.democracycraft.inttests.business;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.time.Duration;
import java.util.List;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.BusinessLedger;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Ops;
import net.democracycraft.inttests.support.Perms;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.Test;

/**
 * Contextual suggestions use permission-scoped queries. General name completion (PAR-592) uses firm names from {@code FirmSuggestionCache}
 * (per-player pool, warmed on join, refreshed in the background every 30 s), player names from the
 * in-memory name index, and {@code /admin} firm names from the online roster. These tests send the
 * real suggestion packet a client sends while typing, and read the real answer.
 */
class FirmTabCompletionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    /** The pool's TTL is 30 s: a change becomes visible on the first refresh after it. */
    private static final Duration REFRESH_WINDOW = Duration.ofSeconds(60);
    private static final String FIRM_ARG = "/business account list ";

    @Test
    void contextualChoicesFollowFirmAccessAndPendingInvites() {
        String owner = Usernames.fresh("TabO"), invitee = Usernames.fresh("TabI");
        String firm = Usernames.fresh("TabF");
        try (MockPlayer o = MockPlayer.connectLocal(owner); MockPlayer i = MockPlayer.connectLocal(invitee)) {
            Ledger.waitForPersonalBalance(o.getUuid(), TIMEOUT);
            Ledger.waitForPersonalBalance(i.getUuid(), TIMEOUT);
            String other = Usernames.fresh("TabG");
            Perms.grant(invitee, "business.*");
            i.chatCommand("/firm create " + other);
            i.awaitMessageContaining("Successfully created", TIMEOUT);
            BusinessLedger.waitForFirm(other, TIMEOUT);
            Ops.run(owner, () -> {
                o.chatCommand("/firm create " + firm);
                o.awaitMessageContaining("Successfully created", TIMEOUT);
                int id = BusinessLedger.waitForFirm(firm, TIMEOUT);
                BusinessLedger.waitForFirmAccountCountAtLeast(id, 1, TIMEOUT);
                String account = Integer.toString(BusinessLedger.firmAccountIdAt(id, 0));
                String payment = "/firm account pay firm " + firm + " ";
                assertThat(o.suggest(payment, TIMEOUT)).contains(account);
                assertThat(o.suggest("/firm account default " + firm + " ", TIMEOUT)).contains(account);
                assertThat(o.suggest("/firm owner begin ", TIMEOUT)).contains(firm).doesNotContain(other);
                assertThat(o.suggest("/firm staff invite " + firm + " ", TIMEOUT)).contains(invitee).doesNotContain(owner);
                assertThat(o.suggest("/firm pay player " + firm + " " + invitee.substring(0, 5), TIMEOUT)).contains(invitee);
                // Paper can suppress empty replies. Give each player a positive result to check.
                assertThat(i.suggest("/firm account pay firm ", TIMEOUT)).contains(other).doesNotContain(firm);
                assertThat(o.suggest("/pay-account ", TIMEOUT)).contains("firm", "player", "gov", "account");
                o.chatCommand("/firm staff invite " + firm + " " + invitee);
                i.awaitMessageContaining("received a job offer", TIMEOUT);
                assertThat(o.suggest("/firm offer rescind " + firm + " ", TIMEOUT)).contains(invitee);
                assertThat(i.suggest("/business offer accept ", TIMEOUT)).contains(firm);
                i.chatCommand("/firm staff invite " + other + " " + owner);
                o.awaitMessageContaining("received a job offer", TIMEOUT);
                assertThat(o.suggest("/firm offer accept ", TIMEOUT)).contains(other).doesNotContain(firm);
            });
        }
    }

    @Test
    void firstRequestAfterAColdJoinAlreadyHoldsTheMembersFirmsAndNotOthers() throws Exception {
        String creator = Usernames.fresh("TcC"), member = Usernames.fresh("TcM"), outsider = Usernames.fresh("TcX");
        String firm = Usernames.fresh("TcF");
        try (MockPlayer c = MockPlayer.connectLocal(creator)) {
            Ledger.waitForPersonalBalance(c.getUuid(), TIMEOUT);
            Ops.run(creator, () -> {
                c.chatCommand("/business create " + firm);
                c.awaitMessageContaining("Successfully created", TIMEOUT);
                BusinessLedger.waitForFirm(firm, TIMEOUT);
            });
        }
        // Fixture: hand the firm to a player who has never joined this server run, so their pool is cold.
        java.util.UUID memberId = java.util.UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + member).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (var db = java.sql.DriverManager.getConnection(
                        net.democracycraft.inttests.support.DevServer.DB_URL,
                        net.democracycraft.inttests.support.DevServer.DB_USER,
                        net.democracycraft.inttests.support.DevServer.DB_PASSWORD);
                var update = db.prepareStatement(
                        "UPDATE firm SET proprietor_uuid_bin = UNHEX(REPLACE(?, '-', '')) WHERE display_name = ?")) {
            update.setString(1, memberId.toString());
            update.setString(2, firm);
            assertThat(update.executeUpdate()).isEqualTo(1);
        }

        try (MockPlayer m = MockPlayer.connectLocal(member); MockPlayer x = MockPlayer.connectLocal(outsider)) {
            assertThat(m.getUuid()).isEqualTo(memberId);
            Perms.grant(member, "business.*");
            Perms.grant(outsider, "business.*");
            // The join warmed the pool on the async scheduler; once that has finished, the first
            // keystroke already completes (a cold pool would answer with nothing but the hint).
            Barrier.settle(m, x);
            assertThat(m.suggest(FIRM_ARG, TIMEOUT)).as("first request after join").contains(firm);
            assertThat(m.suggest(FIRM_ARG + firm.substring(0, 6), TIMEOUT)).contains(firm);
            assertThat(m.suggest(FIRM_ARG + "zzzz", TIMEOUT)).doesNotContain(firm);
            assertThat(x.suggest(FIRM_ARG, TIMEOUT)).as("not a member").doesNotContain(firm);
        }
    }

    @Test
    void aFirmCreatedAfterJoinAppearsWithinTheRefreshWindow() {
        String owner = Usernames.fresh("TnO");
        String firm = Usernames.fresh("TnF");
        try (MockPlayer o = MockPlayer.connectLocal(owner)) {
            Ledger.waitForPersonalBalance(o.getUuid(), TIMEOUT);
            Ops.run(owner, () -> {
                Barrier.settle(o);
                assertThat(o.suggest(FIRM_ARG, TIMEOUT)).doesNotContain(firm);
                o.chatCommand("/business create " + firm);
                o.awaitMessageContaining("Successfully created", TIMEOUT);
                BusinessLedger.waitForFirm(firm, TIMEOUT);
                // Bounded: the entry is stale after its TTL, the next lookup serves the old pool and refreshes it.
                Await.until("the new firm in tab completion", () -> o.suggest(FIRM_ARG, TIMEOUT),
                        names -> names.contains(firm), REFRESH_WINDOW);
            });
        }
    }

    @Test
    void aDisbandedFirmStopsBeingSuggested() {
        String owner = Usernames.fresh("TdO");
        String firm = Usernames.fresh("TdF");
        try (MockPlayer o = MockPlayer.connectLocal(owner)) {
            Ledger.waitForPersonalBalance(o.getUuid(), TIMEOUT);
            Ops.run(owner, () -> {
                o.chatCommand("/business create " + firm);
                o.awaitMessageContaining("Successfully created", TIMEOUT);
                BusinessLedger.waitForFirm(firm, TIMEOUT);
                Await.until("the firm in tab completion", () -> o.suggest(FIRM_ARG, TIMEOUT),
                        names -> names.contains(firm), REFRESH_WINDOW);

                o.drainMessages();
                o.chatCommand("/business disband " + firm);
                o.awaitMessageContaining("is permanent", TIMEOUT);
                o.chatCommand("/business disband " + firm + " confirm");
                o.awaitMessageContaining("has been disbanded", TIMEOUT);
                assertThat(BusinessLedger.firmIsArchived(firm)).isTrue();

                Await.until("the disbanded firm to leave tab completion", () -> o.suggest(FIRM_ARG, TIMEOUT),
                        names -> !names.contains(firm), REFRESH_WINDOW);
            });
        }
    }

    @Test
    void adminFirmArgumentsSuggestFirmsOfOnlinePlayersAndPlayerArgumentsSuggestJoinedPlayers() {
        String owner = Usernames.fresh("TaO"), joiner = Usernames.fresh("TaJ");
        String firm = Usernames.fresh("TaF");
        try (MockPlayer o = MockPlayer.connectLocal(owner)) {
            Ledger.waitForPersonalBalance(o.getUuid(), TIMEOUT);
            Ops.run(owner, () -> {
                o.chatCommand("/business create " + firm);
                o.awaitMessageContaining("Successfully created", TIMEOUT);
                BusinessLedger.waitForFirm(firm, TIMEOUT);
                Perms.grant(owner, "business.admin.disband");
                Await.until("the online owner's firm in the admin completion",
                        () -> o.suggest("/business admin disband ", TIMEOUT), names -> names.contains(firm),
                        REFRESH_WINDOW);

                // A player who has just joined is in the name index at once (the overlay), before any reload.
                try (MockPlayer j = MockPlayer.connectLocal(joiner)) {
                    Ledger.waitForPersonalBalance(j.getUuid(), TIMEOUT);
                    Barrier.settle(o, j);
                    List<String> names = o.suggest("/business debit propose recurring " + firm + " "
                            + joiner.substring(0, 5), TIMEOUT);
                    assertThat(names).contains(joiner);
                }
            });
        }
    }
}
