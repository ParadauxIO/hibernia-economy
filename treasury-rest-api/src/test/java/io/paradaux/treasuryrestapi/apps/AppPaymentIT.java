package io.paradaux.treasuryrestapi.apps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;

import io.paradaux.treasuryrestapi.service.ApiActivityRecorder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

class AppPaymentIT extends AppIT {

    @MockitoBean
    ApiActivityRecorder recorder;

    @Test
    void paysFromTheGrantedAccountWithTheApproverAsInitiator() {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);

        ok(pay(app, grant, "40", "k1"));

        assertThat(balance(CUSTOMER_ACCOUNT)).isEqualTo("960.00");
        assertThat(balance(PAYEE_ACCOUNT)).isEqualTo("40.00");
        assertThat(spent(grant)).isEqualTo("40.00");
        assertThat(value("SELECT COUNT(*) FROM ledger_txns WHERE initiator_uuid_bin = ?", CUSTOMER))
                .isEqualTo("1");
    }

    @Test
    void concurrentPaymentsCannotExceedTheDailyCap() throws Exception {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);

        List<Integer> statuses =
                together(8, i -> pay(app, grant, "100", "c" + i).getStatus());

        assertThat(statuses).filteredOn(s -> s == 200).hasSize(2);
        assertThat(statuses).filteredOn(s -> s == 403).hasSize(6);
        assertThat(balance(CUSTOMER_ACCOUNT)).isEqualTo("800.00");
        assertThat(spent(grant)).isEqualTo("200.00");
    }

    @Test
    void aReplayIsCountedOnceAndReturnsTheFirstTransaction() throws Exception {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);
        long first = ok(pay(app, grant, "100", "same")).get("txnId").asLong();

        List<Long> replays =
                together(4, i -> ok(pay(app, grant, "100", "same")).get("txnId").asLong());

        assertThat(replays).containsOnly(first);
        assertThat(spent(grant)).isEqualTo("100.00");
        assertThat(balance(CUSTOMER_ACCOUNT)).isEqualTo("900.00");
        refused(pay(app, grant, "99", "same"), 409, "IDEMPOTENCY_CONFLICT");
    }

    @Test
    void capsApplyPerPaymentAndCanOnlyBeLowered() {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);
        refused(pay(app, grant, "100.01", "big"), 403, "SPENDING_LIMIT_EXCEEDED");

        String path = "/developer/grants/" + grant;
        refused(
                explorer("PATCH", path, CUSTOMER, java.util.Map.of("paymentLimit", "101", "dailyLimit", "250")),
                409,
                "LIMIT_RAISE");
        ok(explorer("PATCH", path, CUSTOMER, java.util.Map.of("paymentLimit", "10", "dailyLimit", "250")));

        refused(pay(app, grant, "11", "after"), 403, "SPENDING_LIMIT_EXCEEDED");
        assertThat(balance(CUSTOMER_ACCOUNT)).isEqualTo("1000.00");
        assertThat(events("grant.changed")).hasSize(1);
        refused(
                explorer("PATCH", path, PAYEE, java.util.Map.of("paymentLimit", "1", "dailyLimit", "1")),
                404,
                "GRANT_NOT_FOUND");
    }

    @Test
    void theDailyCapStartsAgainOnANewDay() {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);
        sql("UPDATE developer_app_grant SET spent = 250, spent_day = UTC_DATE() WHERE public_id = ?", grant);
        refused(pay(app, grant, "1", "today"), 403, "SPENDING_LIMIT_EXCEEDED");

        sql("UPDATE developer_app_grant SET spent_day = UTC_DATE() - INTERVAL 1 DAY WHERE public_id = ?", grant);

        ok(pay(app, grant, "1", "tomorrow"));
        assertThat(spent(grant)).isEqualTo("1.00");
    }

    @Test
    void aFailedPaymentLeavesNothingSpent() {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);
        sql("UPDATE account_balances_mat SET balance = 5 WHERE account_id = ?", CUSTOMER_ACCOUNT);
        refused(pay(app, grant, "10", "poor"), 422, "INSUFFICIENT_FUNDS");

        // A failure after the cap has been counted and the postings written.
        doThrow(new DataAccessResourceFailureException("boom")).when(recorder).recordPayment(anyLong());
        assertThat(pay(app, grant, "5", "broken").getStatus()).isEqualTo(500);

        assertThat(spent(grant)).isEqualTo("0.00");
        assertThat(value("SELECT COUNT(*) FROM ledger_txns")).isEqualTo("0");
    }

    @Test
    void idempotencyKeysNeverCrossBetweenTheCustomerAndApps() {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);
        TestApp other = approvedApp(ALL);
        // The customer's own payment with the same key, account, payee and amount.
        sql("UPDATE api_keys SET owner_uuid_bin = ?, account_id = ? WHERE key_id = 9001", CUSTOMER, CUSTOMER_ACCOUNT);
        long ownTxn = ok(send(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/transfers")
                                .header("Authorization", "Bearer " + customersOwnToken())
                                .header("Idempotency-Key", "shared")
                                .contentType("application/json")
                                .content("{\"toAccountId\":3,\"amount\":\"10\"}")))
                .get("txnId")
                .asLong();

        long appTxn = ok(pay(app, grant, "10", "shared")).get("txnId").asLong();
        String otherGrant = activeGrant(other, CUSTOMER, CUSTOMER_ACCOUNT);
        long otherTxn = ok(pay(other, otherGrant, "10", "shared")).get("txnId").asLong();

        assertThat(List.of(ownTxn, appTxn, otherTxn)).doesNotHaveDuplicates();
        assertThat(balance(CUSTOMER_ACCOUNT)).isEqualTo("970.00");
    }

    private String customersOwnToken() {
        // A PERSONAL token for the customer's own account, on the seeded key row.
        java.time.Instant now = java.time.Instant.now();
        return io.jsonwebtoken.Jwts.builder()
                .header()
                .add("kid", "9001")
                .and()
                .id("test-tokens-jti-9001")
                .subject(CUSTOMER.toString())
                .claim("type", "PERSONAL")
                .claim("acc", (long) CUSTOMER_ACCOUNT)
                .expiration(java.util.Date.from(now.plusSeconds(600)))
                .signWith(signingKey, io.jsonwebtoken.Jwts.SIG.HS256)
                .compact();
    }

    @Test
    void aPendingGrantCannotPayAndTheActiveOneStaysUntilItIsConfirmed() {
        TestApp app = approvedApp(ALL);
        String first = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);
        var second = ok(connect(app, CUSTOMER, CUSTOMER_ACCOUNT, null));
        assertThat(second.get("status").asString()).isEqualTo("pending");
        String pending = second.get("grantId").asString();

        refused(pay(app, pending, "10", "p"), 403, "GRANT_NOT_ACTIVE");
        refused(get(app, "/account", pending), 403, "GRANT_NOT_ACTIVE");
        ok(pay(app, first, "10", "f"));
    }

    @Test
    void aFirmAccountPaysOnlyWhileTheApproverIsItsProprietor() {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, FIRM_ACCOUNT);
        ok(pay(app, grant, "10", "one"));

        sql("UPDATE firm SET proprietor_uuid_bin = ? WHERE firm_id = ?", PAYEE, FIRM);

        refused(pay(app, grant, "10", "two"), 403, "GRANT_NOT_ACTIVE");
        // The new proprietor can end what the old one approved.
        ok(explorer("POST", "/developer/grants/" + grant + "/revoke", PAYEE, null));
        assertThat(value("SELECT status FROM developer_app_grant WHERE public_id = ?", grant))
                .isEqualTo("REVOKED");
    }

    @Test
    void eachChangeOfStandingRefusesTheNextRequest() {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);
        ok(get(app, "/account", grant));

        developerApps(false);
        refused(pay(app, grant, "1", "off"), 404, "FEATURE_DISABLED");
        refused(get(app, "/account", grant), 404, "FEATURE_DISABLED");
        // Preview players only: both the developer and the approver need it.
        grantPreview(DEVELOPER);
        refused(pay(app, grant, "1", "half"), 404, "FEATURE_DISABLED");
        grantPreview(CUSTOMER);
        ok(pay(app, grant, "1", "preview"));
        developerApps(true);

        ok(explorer("POST", "/apps/" + app.id() + "/suspend", STAFF, java.util.Map.of("reason", "look")));
        refused(pay(app, grant, "1", "suspended"), 403, "APP_SUSPENDED");
        refused(get(app, "/account", grant), 403, "APP_SUSPENDED");
        assertThat(ok(get(app, "", null)).get("status").asString()).isEqualTo("SUSPENDED");
        ok(explorer("POST", "/apps/" + app.id() + "/resume", STAFF, java.util.Map.of("reason", "fine")));

        unlink(DEVELOPER);
        refused(pay(app, grant, "1", "unlinked"), 403, "APP_PAUSED");
        link(DEVELOPER);
        unlink(CUSTOMER);
        refused(pay(app, grant, "1", "unlinked2"), 403, "GRANT_NOT_ACTIVE");
        link(CUSTOMER);

        sql("UPDATE accounts SET is_archived = 1 WHERE account_id = ?", CUSTOMER_ACCOUNT);
        refused(pay(app, grant, "1", "archived"), 403, "GRANT_NOT_ACTIVE");
        sql("UPDATE accounts SET is_archived = 0 WHERE account_id = ?", CUSTOMER_ACCOUNT);

        ok(explorer("POST", "/developer/grants/" + grant + "/revoke", CUSTOMER, null));
        refused(pay(app, grant, "1", "revoked"), 403, "GRANT_NOT_ACTIVE");
        refused(get(app, "/account", grant), 403, "GRANT_NOT_ACTIVE");
        assertThat(balance(CUSTOMER_ACCOUNT)).isEqualTo("999.00");
    }

    @Test
    void aFirmsAppPausesWhenItsDeveloperStopsBeingProprietor() {
        sql("UPDATE firm SET proprietor_uuid_bin = ? WHERE firm_id = ?", DEVELOPER, FIRM);
        var request = fields(ALL);
        request.put("ownerFirmId", FIRM);
        String id = ok(explorer("POST", "/developer/apps", DEVELOPER, request))
                .get("appId")
                .asString();
        TestApp app = new TestApp(
                id,
                ok(explorer("POST", "/developer/apps/" + id + "/credentials", DEVELOPER, null))
                        .get("token")
                        .asString());
        ok(get(app, "/grants", null));

        sql("UPDATE firm SET proprietor_uuid_bin = ? WHERE firm_id = ?", PAYEE, FIRM);

        refused(get(app, "/grants", null), 403, "APP_PAUSED");
    }

    @Test
    void anotherAppsGrantDoesNotExist() {
        TestApp app = approvedApp(ALL);
        TestApp other = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);

        refused(get(other, "/account", grant), 404, "GRANT_NOT_FOUND");
        refused(get(other, "/grants/" + grant, null), 404, "GRANT_NOT_FOUND");
        refused(pay(other, grant, "1", "steal"), 404, "GRANT_NOT_FOUND");
        assertThat(ok(get(other, "/grants", null)).get("grants")).isEmpty();
        assertThat(ok(get(app, "/grants", null)).get("grants")).hasSize(1);
    }

    @Test
    void permissionsAreThoseOfTheGrantNotOfALaterVersion() {
        TestApp app = approvedApp("transactions.read");
        String grant = ok(connect(app, CUSTOMER, CUSTOMER_ACCOUNT, null))
                .get("grantId")
                .asString();
        ok(explorer("PUT", "/developer/apps/" + app.id() + "/draft", DEVELOPER, fields(ALL)));
        submit(app);

        // A version under review changes nothing.
        assertThat(ok(get(app, "", null)).get("permissions")).hasSize(1);
        ok(decide(app, "APPROVE", STAFF));
        assertThat(ok(get(app, "", null)).get("permissions")).hasSize(3);

        var account = ok(get(app, "/account", grant));
        assertThat(account.has("balance") && !account.get("balance").isNull()).isFalse();
        refused(pay(app, grant, "1", "wide"), 403, "PERMISSION_NOT_GRANTED");
        ok(get(app, "/transactions", grant));
    }

    @Test
    void undeclaredAndUnknownAddressesCanReadButNotPay() {
        TestApp app = approvedApp(ALL);
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);

        refused(pay(app, grant, "1", "a", "9.9.9.9"), 403, "ADDRESS_NOT_DECLARED");
        refused(pay(app, grant, "1", "b", "9.9.9.9"), 403, "ADDRESS_NOT_DECLARED");
        refused(pay(app, grant, "1", "c", null), 403, "ADDRESS_NOT_DECLARED");
        ok(send(asApp("GET", "/account", app, grant).header("X-Envoy-External-Address", "9.9.9.9")));
        assertThat(events("address.undeclared")).hasSize(1).allMatch(p -> p.contains("9.9.9.9"));
        refused(pay(app, grant, "1", "d", "9.9.9.10"), 403, "ADDRESS_NOT_DECLARED");
        assertThat(events("address.undeclared")).hasSize(2);
        assertThat(balance(CUSTOMER_ACCOUNT)).isEqualTo("1000.00");

        ok(explorer("PUT", "/apps/" + app.id() + "/address-exemption", STAFF, java.util.Map.of("reason", "cloud")));
        ok(pay(app, grant, "1", "e", "9.9.9.9"));
        ok(explorer("DELETE", "/apps/" + app.id() + "/address-exemption", STAFF, java.util.Map.of("reason", "no")));
        refused(pay(app, grant, "1", "f", "9.9.9.9"), 403, "ADDRESS_NOT_DECLARED");
    }

    interface Call<T> {
        T run(int index) throws Exception;
    }

    private static <T> List<T> together(int count, Call<T> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.run(index);
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) results.add(future.get());
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
