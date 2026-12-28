package io.paradaux.treasuryrestapi.apps;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Two changes to one app made at once. A separate connection holds the app's row until both
 * requests are waiting for it, so each has already started its transaction.
 */
class AppConcurrencyIT extends AppIT {

    private List<Integer> together(
            TestApp app, Supplier<MockHttpServletResponse> first, Supplier<MockHttpServletResponse> second) {
        try (Connection blocker = dataSource.getConnection();
                ExecutorService threads = Executors.newFixedThreadPool(2)) {
            blocker.setAutoCommit(false);
            try (PreparedStatement lock =
                    blocker.prepareStatement("SELECT app_id FROM developer_app WHERE public_id = ? FOR UPDATE")) {
                lock.setString(1, app.id());
                lock.executeQuery();
            }
            var a = CompletableFuture.supplyAsync(() -> first.get().getStatus(), threads);
            var b = CompletableFuture.supplyAsync(() -> second.get().getStatus(), threads);
            Thread.sleep(1500);
            assertThat(a).isNotDone();
            assertThat(b).isNotDone();
            blocker.commit();
            return List.of(a.join(), b.join());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void twoApprovalsAtOnceLeaveOneGrant() {
        TestApp app = approvedApp("balance.read");

        together(
                app,
                () -> connect(app, CUSTOMER, CUSTOMER_ACCOUNT, null),
                () -> connect(app, CUSTOMER, CUSTOMER_ACCOUNT, null));

        assertThat(column("SELECT status FROM developer_app_grant ORDER BY status"))
                .containsExactly("ACTIVE", "REVOKED");
    }

    @Test
    void twoCapChangesAtOnceCannotRaiseACap() {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);
        String path = "/developer/grants/" + grant;

        List<Integer> statuses = together(
                app,
                () -> explorer("PATCH", path, CUSTOMER, Map.of("paymentLimit", "10", "dailyLimit", "200")),
                () -> explorer("PATCH", path, CUSTOMER, Map.of("paymentLimit", "50", "dailyLimit", "20")));

        // Whichever goes second would raise one of the two caps the first one set.
        assertThat(statuses).containsExactlyInAnyOrder(204, 409);
    }

    @Test
    void twoCredentialsAtOnceCannotPassTheLimit() {
        TestApp app = draftApp(ALL);
        String path = "/developer/apps/" + app.id() + "/credentials";

        together(app, () -> explorer("POST", path, DEVELOPER, null), () -> explorer("POST", path, DEVELOPER, null));

        assertThat(value("SELECT COUNT(*) FROM developer_app_credential WHERE revoked_at IS NULL"))
                .isEqualTo("2");
    }

    @Test
    void aVersionIsDecidedOnce() {
        TestApp app = draftApp(ALL);
        submit(app);

        List<Integer> statuses = together(app, () -> decide(app, "APPROVE", STAFF), () -> decide(app, "REJECT", PAYEE));

        assertThat(statuses).containsExactlyInAnyOrder(204, 409);
    }

    @Test
    void appCreationsAtOnceCannotPassTheLimit() {
        for (int i = 0; i < 9; i++) ok(explorer("POST", "/developer/apps", DEVELOPER, fields(ALL)));
        List<CompletableFuture<Integer>> attempts = java.util.stream.IntStream.range(0, 5)
                .mapToObj(i ->
                        CompletableFuture.supplyAsync(() -> explorer("POST", "/developer/apps", DEVELOPER, fields(ALL))
                                .getStatus()))
                .toList();

        assertThat(attempts.stream().map(CompletableFuture::join))
                .filteredOn(status -> status == 409)
                .hasSize(4);
        assertThat(value("SELECT COUNT(*) FROM developer_app")).isEqualTo("10");
    }
}
