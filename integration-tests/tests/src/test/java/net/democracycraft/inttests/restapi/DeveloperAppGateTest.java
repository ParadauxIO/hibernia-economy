package net.democracycraft.inttests.restapi;

import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.DeveloperApps;
import net.democracycraft.inttests.support.DeveloperApps.App;
import net.democracycraft.inttests.support.DeveloperApps.Credential;
import net.democracycraft.inttests.support.ReleaseFlags;
import net.democracycraft.inttests.support.RestApi.Response;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static net.democracycraft.inttests.support.DeveloperApps.assertBalance;
import static net.democracycraft.inttests.support.DeveloperApps.assertRefused;
import static org.assertj.core.api.Assertions.assertThat;

/** While {@code treasury.developer_apps} is off the feature exists only for {@code apps.preview}. */
class DeveloperAppGateTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    void theFeatureIsHiddenWithoutPreviewUntilTheFlagOpensItAndClosingItStopsAGrant() throws SQLException {
        try (MockPlayer preview = DeveloperApps.player("AGv");
             MockPlayer customer = DeveloperApps.player("AGc")) {
            DeveloperApps.grantAdminRole(preview.getUuid());
            try {
                run(preview, customer);
            } finally {
                DeveloperApps.removeAdminRole(preview.getUuid());
            }
        }
    }

    /**
     * The contract: without the feature the command does not exist. It is neither completed nor
     * answered as a command the player lacks permission for.
     */
    @Test
    void withoutPreviewTheCommandIsNotOfferedAndAnswersAsUnknown() {
        try (MockPlayer customer = DeveloperApps.player("AGu")) {
            DeveloperApps.awaitRestGate(customer.getUuid(), false);
            DeveloperApps.awaitInGame(customer, false);
            Barrier.settle(customer);

            assertThat(customer.subcommands("treasuryapi")).contains("personal").doesNotContain("apps");

            customer.drainMessages();
            customer.chatCommand("/treasuryapi apps");
            String reply = customer.awaitMessage(DeveloperAppGateTest::refusal, TIMEOUT);
            assertThat(reply).contains("command.unknown");
        }
    }

    private static boolean refusal(String message) {
        String text = message.toLowerCase();
        return text.contains("permission") || text.contains("unknown");
    }

    private static void run(MockPlayer preview, MockPlayer customer) throws SQLException {
        DeveloperApps.awaitRestGate(UUID.randomUUID(), false);

        // A holder uses both the routes and the command; a second admin reviews.
        App app = DeveloperApps.approved(preview.getUuid(), DeveloperApps.reviewer(),
                "Preview " + preview.getUsername(), "balance.read", "payments.create");
        DeveloperApps.declare(app, DeveloperApps.DECLARED_RANGE);
        Credential credential = DeveloperApps.credential(app);
        String own = DeveloperApps.connected(preview.getUuid(), app,
                DeveloperApps.approval(app, DeveloperApps.account(preview), "5.00", "50.00"), "pending");
        DeveloperApps.confirm(preview, own);
        assertThat(DeveloperApps.get(credential, "/account", own).status()).isEqualTo(200);

        assertThat(preview.subcommands("treasuryapi")).contains("apps");

        // Everyone else finds nothing.
        assertRefused(DeveloperApps.developer(customer.getUuid(), "POST", "/apps",
                DeveloperApps.fields("Hidden", "balance.read")), 404, "FEATURE_DISABLED");
        Map<String, Object> approval =
                DeveloperApps.approval(app, DeveloperApps.account(customer), "5.00", "50.00");
        assertRefused(DeveloperApps.connect(customer.getUuid(), app, approval), 404, "FEATURE_DISABLED");
        DeveloperApps.awaitInGame(customer, false);
        // Refused in game: no request is listed and none can be decided.
        for (String command : List.of("/treasuryapi apps", "/treasuryapi apps confirm " + own)) {
            Barrier.settle(customer);
            customer.drainMessages();
            customer.chatCommand(command);
            customer.awaitMessage(DeveloperAppGateTest::refusal, TIMEOUT);
            Barrier.settle(customer);
            assertThat(customer.collectedMessages()).noneMatch(m -> m.contains("request"));
        }

        String grant;
        try (var flag = ReleaseFlags.enable(DeveloperApps.FLAG)) {
            DeveloperApps.awaitRestGate(customer.getUuid(), true);
            grant = DeveloperApps.connected(customer.getUuid(), app, approval, "pending");
            DeveloperApps.confirm(customer, grant);
            Response paid = DeveloperApps.pay(credential, grant, DeveloperApps.account(preview), "2.00");
            assertThat(paid.status()).as(paid.body()).isEqualTo(200);
            assertBalance(customer, "9998.00");
        }

        DeveloperApps.awaitRestGate(customer.getUuid(), false);
        assertRefused(DeveloperApps.pay(credential, grant, DeveloperApps.account(preview), "2.00"),
                404, "FEATURE_DISABLED");
        assertRefused(DeveloperApps.get(credential, "/account", grant), 404, "FEATURE_DISABLED");
        assertThat(DeveloperApps.get(credential, "/grants", null).json().path("grants").findValuesAsText("id"))
                .isEqualTo(List.of(own));
        assertBalance(customer, "9998.00");
        DeveloperApps.awaitInGame(customer, false);
        // The holder keeps both the command and their own grant.
        assertThat(DeveloperApps.get(credential, "/account", own).status()).isEqualTo(200);
        preview.drainMessages();
        preview.chatCommand("/treasuryapi apps");
        preview.awaitMessageContaining("No app requests are waiting for you.", TIMEOUT);
    }
}
