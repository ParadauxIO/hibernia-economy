package net.democracycraft.inttests.restapi;

import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.ApiTokens;
import net.democracycraft.inttests.support.ApiTokens.IssuedKey;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.DeveloperApps;
import net.democracycraft.inttests.support.DeveloperApps.App;
import net.democracycraft.inttests.support.DeveloperApps.Credential;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.LedgerFaults;
import net.democracycraft.inttests.support.ReleaseFlags;
import net.democracycraft.inttests.support.RestApi;
import net.democracycraft.inttests.support.RestApi.Response;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static net.democracycraft.inttests.support.DeveloperApps.assertBalance;
import static org.assertj.core.api.Assertions.assertThat;

/** What {@code treasury.api_activity_log} records about payments made through the REST API. */
class ApiActivityLogTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String BY_TXN =
            "SELECT key_id, app_id, credential_id, grant_id, LOWER(HEX(authority_uuid_bin)), method, route, "
                    + "outcome, source_ip FROM api_activity WHERE txn_id = ?";

    @Test
    void paymentsAreRecordedInTheirLedgerTransactionOnlyWhileTheFlagIsOn() throws Exception {
        try (ReleaseFlags.Flag apps = ReleaseFlags.enable(DeveloperApps.FLAG);
             MockPlayer developer = DeveloperApps.player("AYd");
             MockPlayer customer = DeveloperApps.player("AYc");
             MockPlayer probe = DeveloperApps.player("AYp")) {
            DeveloperApps.awaitRestGate(UUID.randomUUID(), true);
            App app = DeveloperApps.approved(developer.getUuid(), DeveloperApps.reviewer(),
                    "Record " + developer.getUsername(), "payments.create");
            DeveloperApps.declare(app, DeveloperApps.DECLARED_RANGE);
            Credential credential = DeveloperApps.credential(app);
            String grant = DeveloperApps.connected(customer.getUuid(), app,
                    DeveloperApps.approval(app, DeveloperApps.account(customer), "10.00", "100.00"), "pending");
            DeveloperApps.confirm(customer, grant);
            IssuedKey key = ApiTokens.issuePersonal(customer.getUsername(), customer);
            int to = DeveloperApps.account(developer);

            long appTxn;
            try (var log = ReleaseFlags.enable("treasury.api_activity_log")) {
                awaitRecording(probe, true);

                appTxn = txn(DeveloperApps.pay(credential, grant, to, "3.00", "activity-1"));
                List<List<String>> rows = DeveloperApps.rows(BY_TXN, appTxn);
                assertThat(rows).containsExactly(java.util.Arrays.asList(
                        null,
                        id("SELECT app_id FROM developer_app WHERE public_id = ?", app.id()),
                        Long.toString(credential.id()),
                        id("SELECT grant_id FROM developer_app_grant WHERE public_id = ?", grant),
                        hex(customer.getUuid()),
                        "POST", "/api/v1/app/payments", "200", DeveloperApps.DECLARED));

                // A replay is the same payment: no second row, no second movement.
                assertThat(txn(DeveloperApps.pay(credential, grant, to, "3.00", "activity-1"))).isEqualTo(appTxn);
                assertThat(DeveloperApps.rows(BY_TXN, appTxn)).hasSize(1);

                long keyTxn = txn(RestApi.callWithHeaders("POST", "/transfers", key.token(),
                        "{\"toAccountId\":" + to + ",\"amount\":\"2.00\"}",
                        Map.of("X-Envoy-External-Address", DeveloperApps.UNDECLARED)));
                assertThat(DeveloperApps.rows(BY_TXN, keyTxn)).containsExactly(java.util.Arrays.asList(
                        Integer.toString(key.keyId()), null, null, null, hex(customer.getUuid()),
                        "POST", "/api/v1/transfers", "200", DeveloperApps.UNDECLARED));
                assertBalance(customer, "9995.00");

                // The row is part of the payment: if it cannot be written, no money moves.
                long checkpoint = Ledger.transactionCheckpoint();
                try (var fault = LedgerFaults.rejectApiActivity()) {
                    Response failed = DeveloperApps.pay(credential, grant, to, "4.00", "activity-2");
                    assertThat(failed.status()).as(failed.body()).isGreaterThanOrEqualTo(500);
                }
                assertThat(Ledger.initiatedTransactionCountAfter(customer.getUuid(), checkpoint)).isZero();
                assertBalance(customer, "9995.00");
                assertBalance(developer, "10005.00");
                long retried = txn(DeveloperApps.pay(credential, grant, to, "4.00", "activity-2"));
                assertThat(DeveloperApps.rows(BY_TXN, retried)).hasSize(1);
                assertBalance(customer, "9991.00");
            }

            awaitRecording(probe, false);
            long appOff = txn(DeveloperApps.pay(credential, grant, to, "1.00"));
            long keyOff = txn(RestApi.call("POST", "/transfers", key.token(),
                    "{\"toAccountId\":" + to + ",\"amount\":\"1.00\"}"));
            assertThat(DeveloperApps.rows(BY_TXN, appOff)).isEmpty();
            assertThat(DeveloperApps.rows(BY_TXN, keyOff)).isEmpty();
            assertBalance(customer, "9989.00");
            assertBalance(developer, "10011.00");
        }
    }

    /**
     * Waits until the REST API has read the activity flag, by paying a cent from a player no
     * assertion uses and looking for the payment's row, which is written before the answer.
     */
    private static void awaitRecording(MockPlayer probe, boolean on) {
        int from = DeveloperApps.account(probe);
        int to = Ledger.governmentAccountId("GovernmentFines").orElseThrow();
        Await.untilEquals("payments to " + (on ? "be" : "stop being") + " recorded", () -> {
            Response paid = RestApi.call("POST", "/admin/transfers", DeveloperApps.service(),
                    "{\"fromAccountId\":" + from + ",\"toAccountId\":" + to + ",\"amount\":\"0.01\"}");
            return !DeveloperApps.rows(BY_TXN, txn(paid)).isEmpty();
        }, on, TIMEOUT);
    }

    private static long txn(Response response) {
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        return response.json().path("txnId").asLong();
    }

    private static String id(String sql, String publicId) {
        return Long.toString(DeveloperApps.number(sql, publicId));
    }

    private static String hex(UUID uuid) {
        return uuid.toString().replace("-", "");
    }
}
