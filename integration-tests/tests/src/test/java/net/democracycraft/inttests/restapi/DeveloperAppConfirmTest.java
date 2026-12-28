package net.democracycraft.inttests.restapi;

import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.DeveloperApps;
import net.democracycraft.inttests.support.DeveloperApps.App;
import net.democracycraft.inttests.support.DeveloperApps.Credential;
import net.democracycraft.inttests.support.ReleaseFlags;
import net.democracycraft.inttests.support.RestApi.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;

import static net.democracycraft.inttests.support.DeveloperApps.assertBalance;
import static net.democracycraft.inttests.support.DeveloperApps.assertRefused;
import static org.assertj.core.api.Assertions.assertThat;

/** Deciding grant requests with {@code /treasuryapi apps confirm|decline}. */
class DeveloperAppConfirmTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private static ReleaseFlags.Flag flag;

    @BeforeAll
    static void open() throws SQLException {
        flag = ReleaseFlags.enable(DeveloperApps.FLAG);
        DeveloperApps.awaitRestGate(UUID.randomUUID(), true);
    }

    @AfterAll
    static void restore() throws SQLException {
        if (flag != null) flag.close();
    }

    @Test
    void onlyTheApproverDecidesARequestAndOnlyOnce() {
        try (MockPlayer developer = DeveloperApps.player("AFd");
             MockPlayer customer = DeveloperApps.player("AFc");
             MockPlayer stranger = DeveloperApps.player("AFs")) {
            App app = DeveloperApps.approved(developer.getUuid(), DeveloperApps.reviewer(),
                    "Decide " + developer.getUsername(), "balance.read", "payments.create");
            DeveloperApps.declare(app, DeveloperApps.DECLARED_RANGE);
            Credential credential = DeveloperApps.credential(app);
            String grant = DeveloperApps.connected(customer.getUuid(), app,
                    DeveloperApps.approval(app, DeveloperApps.account(customer), "5.00", "5.00"), "pending");

            DeveloperApps.awaitInGame(stranger, true);
            reply(stranger, "/treasuryapi apps confirm " + grant, "App request not found");
            reply(stranger, "/treasuryapi apps decline " + grant, "App request not found");
            assertThat(DeveloperApps.grantStatus(grant)).isEqualTo("PENDING");

            DeveloperApps.awaitInGame(customer, true);
            reply(customer, "/treasuryapi apps decline " + grant, "Declined the request from");
            assertThat(DeveloperApps.grantStatus(grant)).isEqualTo("DECLINED");
            reply(customer, "/treasuryapi apps confirm " + grant, "already declined");
            assertThat(DeveloperApps.grantStatus(grant)).isEqualTo("DECLINED");
            assertRefused(DeveloperApps.pay(credential, grant, DeveloperApps.account(developer), "1.00"),
                    403, "GRANT_NOT_ACTIVE");
            reply(customer, "/treasuryapi apps", "No app requests are waiting for you.");

            String next = DeveloperApps.connected(customer.getUuid(), app,
                    DeveloperApps.approval(app, DeveloperApps.account(customer), "5.00", "5.00"), "pending");
            DeveloperApps.confirm(customer, next);
            reply(customer, "/treasuryapi apps confirm " + next, "already confirmed");
            reply(customer, "/treasuryapi apps decline " + next, "already confirmed");
            assertThat(DeveloperApps.grantStatus(next)).isEqualTo("ACTIVE");
            assertThat(DeveloperApps.eventTypes(app).stream().filter("grant.approved"::equals)).hasSize(1);
            assertBalance(customer, "10000.00");
        }
    }

    @Test
    void aNewerApprovalReplacesTheActiveGrantOnlyOnceConfirmed() {
        try (MockPlayer developer = DeveloperApps.player("ARd");
             MockPlayer customer = DeveloperApps.player("ARc")) {
            App app = DeveloperApps.approved(developer.getUuid(), DeveloperApps.reviewer(),
                    "Replace " + developer.getUsername(), "balance.read", "payments.create");
            DeveloperApps.declare(app, DeveloperApps.DECLARED_RANGE);
            Credential credential = DeveloperApps.credential(app);
            int from = DeveloperApps.account(customer);
            int to = DeveloperApps.account(developer);
            String old = DeveloperApps.connected(customer.getUuid(), app,
                    DeveloperApps.approval(app, from, "1.00", "10.00"), "pending");
            DeveloperApps.confirm(customer, old);

            String newer = DeveloperApps.connected(customer.getUuid(), app,
                    DeveloperApps.approval(app, from, "3.00", "10.00"), "pending");
            assertThat(DeveloperApps.grantStatus(old)).isEqualTo("ACTIVE");
            paid(DeveloperApps.pay(credential, old, to, "1.00"));
            assertRefused(DeveloperApps.pay(credential, newer, to, "3.00"), 403, "GRANT_NOT_ACTIVE");
            assertBalance(customer, "9999.00");

            DeveloperApps.confirm(customer, newer);
            assertThat(DeveloperApps.grantStatus(old)).isEqualTo("REVOKED");
            assertThat(DeveloperApps.grantStatus(newer)).isEqualTo("ACTIVE");
            assertRefused(DeveloperApps.pay(credential, old, to, "1.00"), 403, "GRANT_NOT_ACTIVE");
            paid(DeveloperApps.pay(credential, newer, to, "3.00"));
            assertBalance(customer, "9996.00");
            assertBalance(developer, "10004.00");
        }
    }

    private static void reply(MockPlayer player, String command, String expected) {
        Barrier.settle(player);
        player.drainMessages();
        player.chatCommand(command);
        player.awaitMessageContaining(expected, TIMEOUT);
        Barrier.settle(player);
    }

    private static void paid(Response response) {
        assertThat(response.status()).as(response.body()).isEqualTo(200);
    }
}
