package net.democracycraft.inttests.restapi;

import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.DeveloperApps;
import net.democracycraft.inttests.support.DeveloperApps.App;
import net.democracycraft.inttests.support.DeveloperApps.Credential;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.ReleaseFlags;
import net.democracycraft.inttests.support.RestApi.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static net.democracycraft.inttests.support.DeveloperApps.assertBalance;
import static net.democracycraft.inttests.support.DeveloperApps.assertRefused;
import static org.assertj.core.api.Assertions.assertThat;

/** What limits an app's payments: the grant's caps and the app's declared addresses. */
class DeveloperAppSpendingTest {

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

    /** An approved paying app whose grant the customer has confirmed in game. */
    private record Paying(App app, Credential credential, String grant) {
        static Paying of(MockPlayer developer, MockPlayer customer, String paymentLimit, String dailyLimit) {
            App app = DeveloperApps.approved(developer.getUuid(), DeveloperApps.reviewer(),
                    "Spend " + developer.getUsername(), "balance.read", "payments.create");
            DeveloperApps.declare(app, DeveloperApps.DECLARED_RANGE);
            Credential credential = DeveloperApps.credential(app);
            String grant = DeveloperApps.connected(customer.getUuid(), app,
                    DeveloperApps.approval(app, DeveloperApps.account(customer), paymentLimit, dailyLimit), "pending");
            DeveloperApps.confirm(customer, grant);
            return new Paying(app, credential, grant);
        }
    }

    @Test
    void thePerPaymentAndDailyCapsHoldAndALoweredCapAppliesAtOnce() {
        try (MockPlayer developer = DeveloperApps.player("ACd");
             MockPlayer customer = DeveloperApps.player("ACc");
             MockPlayer payee = DeveloperApps.player("ACp")) {
            Paying paying = Paying.of(developer, customer, "10.00", "25.00");
            int to = DeveloperApps.account(payee);

            assertRefused(pay(paying, to, "10.01"), 403, "SPENDING_LIMIT_EXCEEDED");
            assertBalance(customer, "10000.00");

            paid(pay(paying, to, "10.00"));
            paid(pay(paying, to, "10.00"));
            assertRefused(pay(paying, to, "5.01"), 403, "SPENDING_LIMIT_EXCEEDED");
            assertBalance(customer, "9980.00");
            paid(pay(paying, to, "5.00"));
            assertRefused(pay(paying, to, "0.01"), 403, "SPENDING_LIMIT_EXCEEDED");
            assertBalance(customer, "9975.00");
            assertBalance(payee, "10025.00");

            assertRefused(limits(customer, paying, "11.00", "25.00"), 409, "LIMIT_RAISE");
            assertRefused(limits(customer, paying, "10.00", "26.00"), 409, "LIMIT_RAISE");
            // Lowering only the per-payment cap is allowed even when the day is used up.
            assertThat(limits(customer, paying, "2.00", "25.00").status()).isEqualTo(204);
            assertRefused(pay(paying, to, "2.01"), 403, "SPENDING_LIMIT_EXCEEDED");
            assertBalance(customer, "9975.00");
        }
    }

    @Test
    void aLoweredCapStopsAPaymentThatWasWithinTheOldOne() {
        try (MockPlayer developer = DeveloperApps.player("AWd");
             MockPlayer customer = DeveloperApps.player("AWc");
             MockPlayer payee = DeveloperApps.player("AWp")) {
            Paying paying = Paying.of(developer, customer, "10.00", "100.00");
            int to = DeveloperApps.account(payee);
            paid(pay(paying, to, "10.00"));

            assertThat(limits(customer, paying, "4.00", "15.00").status()).isEqualTo(204);

            assertRefused(pay(paying, to, "4.01"), 403, "SPENDING_LIMIT_EXCEEDED");
            paid(pay(paying, to, "4.00"));
            // 14.00 of the lowered 15.00 is used.
            assertRefused(pay(paying, to, "1.01"), 403, "SPENDING_LIMIT_EXCEEDED");
            paid(pay(paying, to, "1.00"));
            assertBalance(customer, "9985.00");
            assertBalance(payee, "10015.00");
        }
    }

    @Test
    void concurrentPaymentsNeverExceedTheDailyCap() throws Exception {
        try (MockPlayer developer = DeveloperApps.player("APd");
             MockPlayer customer = DeveloperApps.player("APc");
             MockPlayer payee = DeveloperApps.player("APp");
             ExecutorService pool = Executors.newFixedThreadPool(12)) {
            Paying paying = Paying.of(developer, customer, "10.00", "30.00");
            int to = DeveloperApps.account(payee);
            long checkpoint = Ledger.transactionCheckpoint();

            CountDownLatch start = new CountDownLatch(1);
            List<CompletableFuture<Response>> requests = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                requests.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    return pay(paying, to, "10.00");
                }, pool));
            }
            start.countDown();
            List<Response> responses = requests.stream().map(CompletableFuture::join).toList();

            assertThat(responses.stream().filter(r -> r.status() == 200)).hasSize(3);
            assertThat(responses.stream().filter(r -> r.status() != 200))
                    .hasSize(9)
                    .allSatisfy(r -> assertRefused(r, 403, "SPENDING_LIMIT_EXCEEDED"));
            assertBalance(customer, "9970.00");
            assertBalance(payee, "10030.00");
            assertThat(Ledger.initiatedTransactionCountAfter(customer.getUuid(), checkpoint)).isEqualTo(3);
        }
    }

    @Test
    void paymentsNeedADeclaredGatewayAddressUnlessStaffExemptTheApp() {
        try (MockPlayer developer = DeveloperApps.player("AAd");
             MockPlayer customer = DeveloperApps.player("AAc");
             MockPlayer payee = DeveloperApps.player("AAp")) {
            Paying paying = Paying.of(developer, customer, "10.00", "100.00");
            int to = DeveloperApps.account(payee);
            Map<String, String> undeclared = Map.of("X-Envoy-External-Address", DeveloperApps.UNDECLARED);

            assertRefused(pay(paying, to, undeclared), 403, "ADDRESS_NOT_DECLARED");
            assertRefused(pay(paying, to, undeclared), 403, "ADDRESS_NOT_DECLARED");
            // No gateway address at all.
            assertRefused(pay(paying, to, Map.of()), 403, "ADDRESS_NOT_DECLARED");
            // Only the gateway's header counts: a forwarding header neither grants nor overrides.
            assertRefused(pay(paying, to, Map.of("X-Forwarded-For", DeveloperApps.DECLARED)),
                    403, "ADDRESS_NOT_DECLARED");
            assertRefused(pay(paying, to, Map.of("X-Envoy-External-Address", DeveloperApps.UNDECLARED,
                    "X-Forwarded-For", DeveloperApps.DECLARED)), 403, "ADDRESS_NOT_DECLARED");
            assertBalance(customer, "10000.00");
            assertBalance(payee, "10000.00");

            Response read = DeveloperApps.app(paying.credential(), "GET", "/account", paying.grant(), null,
                    undeclared);
            assertThat(read.status()).as(read.body()).isEqualTo(200);
            // One event for the one undeclared address, however often it was used.
            assertThat(DeveloperApps.rows("SELECT JSON_VALUE(e.payload, '$.address') FROM developer_app_event e "
                    + "JOIN developer_app a ON a.app_id = e.app_id "
                    + "WHERE a.public_id = ? AND e.event_type = 'address.undeclared'", paying.app().id()))
                    .containsExactly(List.of(DeveloperApps.UNDECLARED));

            paid(pay(paying, to, Map.of("X-Envoy-External-Address", DeveloperApps.DECLARED)));
            assertBalance(customer, "9999.00");

            UUID staff = DeveloperApps.reviewer();
            assertThat(DeveloperApps.staff(staff, "PUT", paying.app(), "/address-exemption",
                    Map.of("reason", "integration test")).status()).isEqualTo(204);
            paid(pay(paying, to, undeclared));
            paid(pay(paying, to, Map.of()));
            assertBalance(customer, "9997.00");
            assertBalance(payee, "10003.00");

            assertThat(DeveloperApps.staff(staff, "DELETE", paying.app(), "/address-exemption",
                    Map.of("reason", "integration test done")).status()).isEqualTo(204);
            assertRefused(pay(paying, to, undeclared), 403, "ADDRESS_NOT_DECLARED");
            assertBalance(customer, "9997.00");
        }
    }

    private static Response pay(Paying paying, int to, String amount) {
        return DeveloperApps.pay(paying.credential(), paying.grant(), to, amount);
    }

    private static Response pay(Paying paying, int to, Map<String, String> addressHeaders) {
        return DeveloperApps.pay(paying.credential(), paying.grant(), to, "1.00", UUID.randomUUID().toString(),
                addressHeaders);
    }

    private static Response limits(MockPlayer customer, Paying paying, String payment, String daily) {
        return DeveloperApps.developer(customer.getUuid(), "PATCH", "/grants/" + paying.grant(),
                Map.of("paymentLimit", payment, "dailyLimit", daily));
    }

    private static void paid(Response response) {
        assertThat(response.status()).as(response.body()).isEqualTo(200);
    }
}
