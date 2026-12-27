package net.democracycraft.inttests;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import net.democracycraft.inttests.support.ApiTokens;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.BusinessLedger;
import net.democracycraft.inttests.support.DevServer;
import net.democracycraft.inttests.support.Dialogs;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Ops;
import net.democracycraft.inttests.support.Perms;
import net.democracycraft.inttests.support.ReleaseFlags;
import net.democracycraft.inttests.support.RestApi;
import net.democracycraft.inttests.support.Usernames;
import org.cloudburstmc.nbt.NbtMap;
import org.junit.jupiter.api.Test;

/** Exercise every consumer of the disposable server's release flags through real player commands. */
class ReleaseFlagsTest {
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
            String disabled = "aren't available yet";
            command(payer, "/business debits", disabled);
            try (var flag = ReleaseFlags.enable("business.direct_debits")) {
                awaitSwitch(payer, "/business debits", disabled, "No open direct debits");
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
            awaitSwitch(payer, "/business debits", "No open direct debits", disabled);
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
                String disabled = "Government API keys are currently unavailable";
                command(player, "/treasuryapi government issue " + account, disabled);
                assertThat(ApiTokens.latestKeyFor(player.getUuid(), "GOVERNMENT")).isNull();
                ApiTokens.IssuedKey key;
                String rotated;
                try (var flag = ReleaseFlags.enable("treasury.government_api_keys")) {
                    awaitSwitch(player, "/treasuryapi government issue " + personal, disabled,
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
                        "Choose an active government account", disabled);
                command(player, "/treasuryapi government list", "Your Government API Keys");
                command(player, "/treasuryapi government revoke " + key.keyId(), "has been revoked");
                assertThat(ApiTokens.keyById(key.keyId()).revoked()).isTrue();
            } finally {
                Perms.revoke(issuer, permission);
            }
        }
    }

    /**
     * Treasury reads its own flag for /treasury wrapped. The recap is stored the way the operator
     * script stores it; the plugin only has to show it, mark it opened and remind its owner.
     */
    @Test
    void wrappedStaysOffUntilItsFlagIsEnabledThenShowsTheStoredRecap() throws SQLException {
        String returning = Usernames.fresh("Back");
        String disabled = "Wrapped isn't available right now";
        String none = "no Wrapped for you";
        UUID readerUuid = null;
        UUID returningUuid = null;
        try (MockPlayer reader = MockPlayer.connectLocal(Usernames.fresh("Wrap"))) {
            readerUuid = reader.getUuid();
            Ledger.waitForPersonalBalance(readerUuid, TIMEOUT);
            int account = Ledger.personalAccountId(readerUuid).orElseThrow();
            // Seeded before release, as it will be in production: nothing reads it while the flag is off.
            storeRecap(readerUuid, account, reader.getUsername());
            command(reader, "/treasury wrapped", disabled);
            assertThat(recapOpened(readerUuid)).isFalse();

            try (var flag = ReleaseFlags.enable("treasury.wrapped")) {
                // A player with no row answers in chat either way, so they show when Treasury has seen the switch.
                try (MockPlayer visitor = MockPlayer.connectLocal(returning)) {
                    // Bypass only GP's login cooldown for this fixture identity, which reconnects below.
                    Perms.grant(returning, "griefprevention.spam");
                    returningUuid = visitor.getUuid();
                    Ledger.waitForPersonalBalance(returningUuid, TIMEOUT);
                    awaitSwitch(visitor, "/treasury wrapped", disabled, none);
                    storeRecap(returningUuid, Ledger.personalAccountId(returningUuid).orElseThrow(), returning);
                }

                NbtMap first = Dialogs.await(reader, () -> reader.chatCommand("/treasury wrapped"), d -> true);
                assertThat(Dialogs.title(first)).isEqualTo("Your 2026 Wrapped");
                // The firm name is stored text and must arrive as text, not as a red word.
                assertThat(Dialogs.body(first)).containsExactly(
                        "Here is your season on the ledger, " + reader.getUsername() + ".",
                        "You paid the most to <red>Acme.",
                        "1 of 2");
                assertThat(Dialogs.labels(first)).containsExactly("Next");
                UUID opened = readerUuid;
                Await.untilTrue("the recap to be marked opened", () -> recapOpened(opened), TIMEOUT);

                NbtMap second = Dialogs.await(reader, () -> Dialogs.click(reader, first, "Next", Map.of()),
                        d -> Dialogs.title(d).equals("Model Employee"));
                assertThat(Dialogs.body(second)).containsExactly("Your 2026 persona", "Clocked in and paid on time.", "2 of 2");
                assertThat(Dialogs.labels(second)).containsExactly("Back");
                NbtMap again = Dialogs.await(reader, () -> Dialogs.click(reader, second, "Back", Map.of()),
                        d -> Dialogs.title(d).equals("Your 2026 Wrapped"));
                assertThat(Dialogs.labels(again)).containsExactly("Next");

                // The other player comes back to a recap they have not opened, and is told about it.
                Await.until("server observes disconnect", () -> Perms.check(returning, "treasury.pay"),
                        "offline"::equals, TIMEOUT);
                try (MockPlayer visitor = MockPlayer.connectLocal(returning)) {
                    assertThat(visitor.awaitMessageContaining("Wrapped is ready", TIMEOUT)).contains("2026", "/treasury wrapped");
                    assertThat(recapOpened(returningUuid)).isFalse();
                }

                // Without a row the command answers in chat again, which is what shows the flag going off.
                removeRecaps(readerUuid, returningUuid);
                command(reader, "/treasury wrapped", none);
            }
            awaitSwitch(reader, "/treasury wrapped", none, disabled);
        } finally {
            removeRecaps(readerUuid, returningUuid);
        }
    }

    /**
     * Business reads its own flag for /firm wrapped. The firm's recap is stored the way the operator
     * script stores it; the plugin only has to show it to the firm's people, mark it opened for the
     * reader and remind a member who has not opened it.
     */
    @Test
    void firmWrappedStaysOffUntilItsFlagIsEnabledThenShowsTheStoredRecap() throws SQLException {
        String owner = Usernames.fresh("Own");
        String outsider = Usernames.fresh("Out");
        String firm = Usernames.fresh("Wrap");
        String disabled = "Wrapped isn't available right now";
        String none = "no Wrapped you can open";
        int firmId;
        try (MockPlayer proprietor = MockPlayer.connectLocal(owner)) {
            Ledger.waitForPersonalBalance(proprietor.getUuid(), TIMEOUT);
            Ops.run(owner, () -> {
                proprietor.chatCommand("/firm create " + firm);
                proprietor.awaitMessageContaining("Successfully created", TIMEOUT);
            });
            firmId = BusinessLedger.waitForFirm(firm, TIMEOUT);
            // Seeded before release, as it will be in production: nothing reads it while the flag is off.
            storeFirmRecap(firmId, firm);
            command(proprietor, "/firm wrapped " + firm, disabled);
            assertThat(firmRecapOpenedBy(firmId, proprietor.getUuid())).isFalse();
        }
        try {
            // Bypass only GP's login cooldown for this fixture identity, which reconnects below.
            Perms.grant(owner, "griefprevention.spam");
            try (var flag = ReleaseFlags.enable("business.wrapped")) {
                // Someone outside the firm gets the same answer as for a firm with no recap.
                try (MockPlayer visitor = MockPlayer.connectLocal(outsider)) {
                    Ledger.waitForPersonalBalance(visitor.getUuid(), TIMEOUT);
                    awaitSwitch(visitor, "/firm wrapped " + firm, disabled, none);
                    assertThat(firmRecapOpenedBy(firmId, visitor.getUuid())).isFalse();
                }
                Await.until("server observes disconnect", () -> Perms.check(owner, "business.wrapped"),
                        "offline"::equals, TIMEOUT);

                // The proprietor comes back to a recap they have not opened, and is told about it.
                try (MockPlayer proprietor = MockPlayer.connectLocal(owner)) {
                    assertThat(proprietor.awaitMessageContaining("Wrapped for", TIMEOUT))
                            .contains("2026", firm, "/firm wrapped " + firmId);
                    assertThat(firmRecapOpenedBy(firmId, proprietor.getUuid())).isFalse();

                    NbtMap first = Dialogs.await(proprietor, () -> proprietor.chatCommand("/firm wrapped " + firm), d -> true);
                    assertThat(Dialogs.title(first)).isEqualTo(firm + " in 2026");
                    // The firm name is stored text and must arrive as text, not as a red word.
                    assertThat(Dialogs.body(first)).containsExactly("Here is <red>Acme's year.", "1 of 2");
                    assertThat(Dialogs.labels(first)).containsExactly("Next");
                    UUID reader = proprietor.getUuid();
                    Await.untilTrue("the recap to be marked opened", () -> firmRecapOpenedBy(firmId, reader), TIMEOUT);

                    NbtMap second = Dialogs.await(proprietor, () -> Dialogs.click(proprietor, first, "Next", Map.of()),
                            d -> Dialogs.title(d).equals("Closing lines"));
                    assertThat(Dialogs.body(second)).containsExactly("Thanks for a good year.", "2 of 2");
                    assertThat(Dialogs.labels(second)).containsExactly("Back");
                    NbtMap again = Dialogs.await(proprietor, () -> Dialogs.click(proprietor, second, "Back", Map.of()),
                            d -> Dialogs.title(d).equals(firm + " in 2026"));
                    assertThat(Dialogs.labels(again)).containsExactly("Next");

                    // Without a row the command answers in chat again, which is what shows the flag going off.
                    removeFirmRecaps(firmId);
                    command(proprietor, "/firm wrapped " + firm, none);
                }
            }
            try (MockPlayer proprietor = MockPlayer.connectLocal(owner)) {
                awaitSwitch(proprietor, "/firm wrapped " + firm, none, disabled);
            }
        } finally {
            removeFirmRecaps(firmId);
        }
    }

    /** One player's recap, in the format ops/wrapped writes: two screens of styled text segments. */
    private static void storeRecap(UUID player, int account, String name) throws SQLException {
        String recap = """
                {"v":1,"screens":[
                  {"title":"Your 2026 Wrapped","lines":[
                    [{"t":"Here is your season on the ledger, "},{"t":"%s","s":"hl"},{"t":"."}],
                    [{"t":"You paid the most to "},{"t":"<red>Acme","s":"hl"},{"t":"."}]]},
                  {"title":"Model Employee","lines":[
                    [{"t":"Your 2026 persona","s":"muted"}],
                    [{"t":"Clocked in and paid on time.","s":"strong"}]]}]}
                """.formatted(name);
        try (var db = DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
             var insert = db.prepareStatement("""
                     INSERT INTO treasury_wrapped (player_uuid_bin, edition, account_id, facts, recap)
                     VALUES (UNHEX(REPLACE(?, '-', '')), 2026, ?, '{}', ?)
                     """)) {
            insert.setString(1, player.toString());
            insert.setInt(2, account);
            insert.setString(3, recap);
            assertThat(insert.executeUpdate()).isOne();
        }
    }

    private static boolean recapOpened(UUID player) {
        try (var db = DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
             var query = db.prepareStatement(
                     "SELECT opened_at IS NOT NULL FROM treasury_wrapped WHERE player_uuid_bin = UNHEX(REPLACE(?, '-', ''))")) {
            query.setString(1, player.toString());
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).as("a stored recap for %s", player).isTrue();
                return rows.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void removeRecaps(UUID... players) throws SQLException {
        try (var db = DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
             var delete = db.prepareStatement(
                     "DELETE FROM treasury_wrapped WHERE player_uuid_bin = UNHEX(REPLACE(?, '-', ''))")) {
            for (UUID player : players) {
                if (player == null) continue;
                delete.setString(1, player.toString());
                delete.executeUpdate();
            }
        }
    }

    /** One firm's recap, in the format ops/wrapped writes: two screens of styled text segments. */
    private static void storeFirmRecap(int firmId, String firm) throws SQLException {
        String recap = """
                {"v":1,"screens":[
                  {"title":"%s in 2026","lines":[
                    [{"t":"Here is "},{"t":"<red>Acme","s":"hl"},{"t":"'s year."}]]},
                  {"title":"Closing lines","lines":[
                    [{"t":"Thanks for a good year.","s":"strong"}]]}]}
                """.formatted(firm);
        try (var db = DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
             var insert = db.prepareStatement("""
                     INSERT INTO business_wrapped (firm_id, edition, facts, recap)
                     VALUES (?, 2026, '{}', ?)
                     """)) {
            insert.setInt(1, firmId);
            insert.setString(2, recap);
            assertThat(insert.executeUpdate()).isOne();
        }
    }

    private static boolean firmRecapOpenedBy(int firmId, UUID player) {
        try (var db = DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
             var query = db.prepareStatement("""
                     SELECT COUNT(*) FROM business_wrapped_opened
                      WHERE firm_id = ? AND edition = 2026 AND player_uuid_bin = UNHEX(REPLACE(?, '-', ''))
                     """)) {
            query.setInt(1, firmId);
            query.setString(2, player.toString());
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getInt(1) > 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void removeFirmRecaps(int firmId) throws SQLException {
        try (var db = DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD)) {
            for (String table : new String[] {"business_wrapped_opened", "business_wrapped"}) {
                try (var delete = db.prepareStatement("DELETE FROM " + table + " WHERE firm_id = ?")) {
                    delete.setInt(1, firmId);
                    delete.executeUpdate();
                }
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
            return player.awaitMessageAfter(() -> player.chatCommand(command),
                    line -> line.contains(before) || line.contains(after), TIMEOUT).contains(after);
        }, TIMEOUT);
    }
}
