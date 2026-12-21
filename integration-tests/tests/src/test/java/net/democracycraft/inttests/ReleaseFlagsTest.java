package net.democracycraft.inttests;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.regex.Pattern;
import net.democracycraft.inttests.support.ApiTokens;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.BusinessLedger;
import net.democracycraft.inttests.support.DevServer;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Ops;
import net.democracycraft.inttests.support.Perms;
import net.democracycraft.inttests.support.RestApi;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.Test;

/** Exercise both consumers of the disposable server's release flags through real player commands. */
class ReleaseFlagsTest {
    // Brigadier hides disabled branches before dispatch, including on legacy spellings.
    private static final String HIDDEN = "command.unknown.argument";
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @Test
    void directDebitRequiresConsentAndEnforcesTheCapAndCancellation() throws SQLException {
        String owner = Usernames.fresh("Own");
        String customer = Usernames.fresh("Pay");
        String firm = Usernames.fresh("Club");
        try (MockPlayer seller = MockPlayer.connectLocal(owner);
             MockPlayer payer = MockPlayer.connectLocal(customer)) {
            Ledger.waitForPersonalBalance(seller.getUuid(), TIMEOUT);
            BigDecimal start = Ledger.waitForPersonalBalance(payer.getUuid(), TIMEOUT);
            Ops.run(owner, () -> {
                seller.chatCommand("/business create " + firm);
                seller.awaitMessageContaining("Successfully created", TIMEOUT);
            });
            int firmId = BusinessLedger.waitForFirm(firm, TIMEOUT);
            BigDecimal opening = BusinessLedger.firmDefaultBalance(firmId).orElseThrow();
            command(payer, "/business debits", HIDDEN);
            try (var flag = enable("business.direct_debits")) {
                awaitSwitch(payer, "/business debits", HIDDEN, "No open direct debits");
                assertThat(seller.suggest("/business debit propose recurring " + firm + " "
                        + customer.substring(0, 5), TIMEOUT)).contains(customer);
                String propose = "/business debit propose ondemand " + firm + " " + customer + " monthly 20 Club dues";
                String declined = propose(seller, payer, propose);
                command(payer, "/business debit reject " + declined, "Declined direct debit #" + declined);
                command(seller, "/business debit charge " + firm + " " + declined + " 1", "isn't active");
                String id = propose(seller, payer, propose);
                assertThat(id).isNotEqualTo(declined);
                String charge = "/business debit charge " + firm + " " + id + " ";
                command(seller, charge + "20", "isn't active");
                command(payer, "/business debit accept " + id, "Approved direct debit #" + id);
                var staff = ApiTokens.mintServiceKey(seller.getUuid());
                String path = "/admin/direct-debits/" + id;
                String hold = """
                        {"expected":"ACTIVE","next":"HELD","reason":"Review"}
                        """;
                Await.untilEquals("staff hold", () -> RestApi.call("POST", path, staff.token(), hold,
                        seller.getUuid()).status(), 204, TIMEOUT);
                command(seller, charge + "1", "isn't active");
                String release = """
                        {"expected":"HELD","next":"ACTIVE","reason":"Resolved"}
                        """;
                assertThat(RestApi.call("POST", path, staff.token(), release, seller.getUuid()).status()).isEqualTo(204);
                command(seller, charge + "12 First visit", "Remaining this period");
                command(seller, charge + "8.01", "would exceed");
                command(seller, charge + "8", "Remaining this period");
                command(payer, "/business debit revoke " + id, "Cancelled direct debit #" + id);
                command(seller, charge + "1", "isn't active");
                assertThat(Ledger.personalBalance(payer.getUuid()).orElseThrow())
                        .isEqualByComparingTo(start.subtract(new BigDecimal("20")));
                assertThat(BusinessLedger.firmDefaultBalance(firmId).orElseThrow())
                        .isEqualByComparingTo(opening.add(new BigDecimal("20")));
            }
            awaitSwitch(payer, "/business debits", "No open direct debits", HIDDEN);
        }
    }

    @Test
    void governmentKeyRetainsAccountScopeAcrossRotationAndCanBeRevokedWhilePaused() throws SQLException {
        String issuer = Usernames.fresh("Iss");
        String name = Usernames.fresh("Dept");
        try (MockPlayer player = MockPlayer.connectLocal(issuer)) {
            BigDecimal start = Ledger.waitForPersonalBalance(player.getUuid(), TIMEOUT);
            int personal = Ledger.personalAccountId(player.getUuid()).orElseThrow();
            Ops.run(issuer, () -> {
                player.chatCommand("/gov account create " + name);
                Ledger.waitForGovernmentAccount(name, TIMEOUT);
                assertThat(Perms.check(issuer, "treasuryapi.government.issue")).contains("has=false");
            });
            int account = Ledger.governmentAccountId(name).orElseThrow();
            var funding = ApiTokens.issuePersonal(issuer, player);
            String deposit = "{\"toAccountId\":" + account + ",\"amount\":\"20.00\"}";
            assertThat(RestApi.postTransfer(funding.token(), deposit, null).status()).isEqualTo(200);
            Ledger.waitForGovernmentBalance(name, new BigDecimal("20"), TIMEOUT);
            String permission = "treasuryapi.government.issue";
            Perms.grant(issuer, permission);
            try {
                command(player, "/treasuryapi government issue " + account, HIDDEN);
                assertThat(ApiTokens.latestKeyFor(player.getUuid(), "GOVERNMENT")).isNull();
                ApiTokens.IssuedKey key;
                String rotated;
                try (var flag = enable("treasury.government_api_keys")) {
                    awaitSwitch(player, "/treasuryapi government issue " + personal, HIDDEN,
                            "Choose an active government account");
                    assertThat(ApiTokens.latestKeyFor(player.getUuid(), "GOVERNMENT")).isNull();
                    command(player, "/treasuryapi government issue " + account, "must be a member or authorizer");
                    assertThat(ApiTokens.latestKeyFor(player.getUuid(), "GOVERNMENT")).isNull();
                    Ops.run(issuer, () -> {
                        command(player, "/gov account member add " + name + " " + issuer, "Added");
                        Ledger.waitForMemberCount(account, 1, TIMEOUT);
                    });
                    key = ApiTokens.issueGovernment(player, account);
                    assertThat(key.accountId()).isEqualTo(account);
                    assertThat(key.firmId()).isNull();
                    Await.untilEquals("REST flag enabled",
                            () -> RestApi.getTransactions(key.token(), account, null, null).status(), 200, TIMEOUT);
                    assertThat(RestApi.getTransactions(key.token(), personal, null, null).status()).isEqualTo(403);
                    var staff = ApiTokens.mintServiceKey(player.getUuid());
                    String limits = """
                            {"revision":0,"payment":"7.00","daily":"7.00","reason":"Test ceiling"}
                            """;
                    String path = "/admin/api-keys/" + key.keyId() + "/limits";
                    assertThat(RestApi.call("POST", path, staff.token(), limits, player.getUuid()).status()).isEqualTo(204);
                    var replacement = ApiTokens.reissue(issuer, player, "government", key.keyId());
                    assertThat(replacement.accountId()).isEqualTo(account);
                    assertThat(RestApi.postRotate(key.token()).error()).isEqualTo("TOKEN_SUPERSEDED");
                    var response = RestApi.postRotate(replacement.token());
                    assertThat(response.status()).isEqualTo(200);
                    rotated = response.json().path("token").asText();
                    assertThat(RestApi.postRotate(replacement.token()).error()).isEqualTo("TOKEN_SUPERSEDED");
                    assertThat(RestApi.getTransactions(rotated, account, null, null).status()).isEqualTo(200);
                    assertThat(RestApi.getTransactions(rotated, personal, null, null).status()).isEqualTo(403);

                    String payout = "{\"toAccountId\":" + personal + ",\"amount\":\"7.00\"}";
                    var paid = RestApi.postTransfer(rotated, payout, name);
                    assertThat(paid.status()).isEqualTo(200);
                    assertThat(paid.json().path("fromAccountId").asInt()).isEqualTo(account);
                    assertThat(RestApi.postTransfer(rotated, payout, name).status()).isEqualTo(200);
                    var denied = RestApi.postTransfer(rotated, payout, name + "-over");
                    assertThat(denied.status()).isEqualTo(403);
                    assertThat(denied.error()).isEqualTo("SPENDING_LIMIT_EXCEEDED");
                    try (var db = DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
                         var query = db.prepareStatement("""
                                 SELECT k.last_used, p.txn_id, p.amount FROM government_key_policy k
                                 JOIN government_key_payment p USING (key_id) WHERE k.key_id=?
                                 """)) {
                        query.setLong(1, key.keyId());
                        try (var rows = query.executeQuery()) {
                            assertThat(rows.next()).isTrue();
                            assertThat(rows.getTimestamp(1)).isNotNull();
                            assertThat(rows.getLong(2)).isEqualTo(paid.json().required("txnId").asLong());
                            assertThat(rows.getBigDecimal(3)).isEqualByComparingTo("7.00");
                            assertThat(rows.next()).isFalse();
                        }
                    }
                    Ledger.waitForGovernmentBalance(name, new BigDecimal("13"), TIMEOUT);
                    Ledger.waitForPersonalBalance(player.getUuid(), start.subtract(new BigDecimal("13")), TIMEOUT);
                }
                Await.untilEquals("REST flag disabled",
                        () -> RestApi.getTransactions(rotated, account, null, null).error(), "FEATURE_DISABLED", TIMEOUT);
                assertThat(RestApi.postRotate(rotated).status()).isEqualTo(404);
                awaitSwitch(player, "/treasuryapi government issue " + personal,
                        "Choose an active government account", HIDDEN);
                command(player, "/treasuryapi government list", "Your Government API Keys");
                command(player, "/treasuryapi government revoke " + key.keyId(), "has been revoked");
                assertThat(ApiTokens.keyById(key.keyId()).revoked()).isTrue();
            } finally {
                Perms.revoke(issuer, permission);
            }
        }
    }

    private static String propose(MockPlayer seller, MockPlayer payer, String command) {
        String receipt = command(seller, command, "to approve direct debit #");
        var match = Pattern.compile("direct debit #(\\d+)").matcher(receipt);
        assertThat(match.find()).isTrue();
        String prompt = payer.awaitMessageContaining("Club dues", TIMEOUT);
        if (!prompt.contains("[Approve]")) prompt = payer.awaitMessageContaining("[Approve]", TIMEOUT);
        assertThat(prompt).contains("[Decline]");
        return match.group(1);
    }

    private static String command(MockPlayer player, String command, String reply) {
        return player.awaitMessageAfter(() -> player.chatCommand(command), line -> line.contains(reply), TIMEOUT);
    }

    // Poll with a harmless command, never replay a successful financial operation.
    private static void awaitSwitch(MockPlayer player, String command, String before, String after) {
        // Paper limits command bursts. Send at most one probe per second while its cache refreshes.
        long[] nextProbe = {System.nanoTime()};
        Await.untilTrue(command + " to reflect the flag", () -> {
            if (System.nanoTime() - nextProbe[0] < 0) return false;
            nextProbe[0] = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            // The refresh can land between Brigadier parsing and the async handler's second
            // flag check. A disabled-handler reply is transient. Only the requested final
            // state (including HIDDEN after shutdown) completes the probe.
            String reply = player.awaitMessageAfter(() -> player.chatCommand(command),
                    line -> line.contains(before) || line.contains(after)
                            || (after.equals(HIDDEN) && (line.contains("Direct debits aren't available yet")
                            || line.contains("Government API keys are currently unavailable"))), TIMEOUT);
            return reply.contains(after);
        }, TIMEOUT);
    }

    private record Flag(String name) implements AutoCloseable {
        void set(boolean enabled) throws SQLException {
            try (var db = DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
                 var update = db.prepareStatement("UPDATE feature_flags SET enabled=? WHERE name=? AND enabled=?")) {
                update.setBoolean(1, enabled);
                update.setString(2, name);
                update.setBoolean(3, !enabled);
                assertThat(update.executeUpdate()).as(name).isOne();
            }
        }

        public void close() throws SQLException {
            set(false);
        }
    }

    private static Flag enable(String name) throws SQLException {
        Flag flag = new Flag(name);
        flag.set(true);
        return flag;
    }
}
