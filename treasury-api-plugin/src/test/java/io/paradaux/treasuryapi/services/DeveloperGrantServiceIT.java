package io.paradaux.treasuryapi.services;

import static io.paradaux.treasuryapi.model.apps.Decision.Outcome.ACCOUNT_UNAVAILABLE;
import static io.paradaux.treasuryapi.model.apps.Decision.Outcome.ALREADY_CONFIRMED;
import static io.paradaux.treasuryapi.model.apps.Decision.Outcome.ALREADY_DECLINED;
import static io.paradaux.treasuryapi.model.apps.Decision.Outcome.APP_UNAVAILABLE;
import static io.paradaux.treasuryapi.model.apps.Decision.Outcome.CLOSED;
import static io.paradaux.treasuryapi.model.apps.Decision.Outcome.CONFIRMED;
import static io.paradaux.treasuryapi.model.apps.Decision.Outcome.DECLINED;
import static io.paradaux.treasuryapi.model.apps.Decision.Outcome.EXPIRED;
import static io.paradaux.treasuryapi.model.apps.Decision.Outcome.NOT_FOUND;
import static io.paradaux.treasuryapi.model.apps.Decision.Outcome.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.util.Modules;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasuryapi.guice.DatabaseModule;
import io.paradaux.treasuryapi.model.apps.Decision;
import io.paradaux.treasuryapi.model.apps.PendingGrant;
import io.paradaux.treasuryapi.model.config.DatabaseConfiguration;
import io.paradaux.treasuryapi.services.impl.DeveloperGrantServiceImpl;
import io.paradaux.treasuryapi.testsupport.DeveloperAppFixtures;
import io.paradaux.treasuryapi.testsupport.IntegrationTestBase;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Confirmation through real transactions against the V79 schema (wiki/developer-apps.md). */
class DeveloperGrantServiceIT extends IntegrationTestBase {

    private volatile boolean flag = true;
    private DeveloperAppFixtures db;
    private DeveloperGrantService service;

    @BeforeEach
    void seed() {
        db = new DeveloperAppFixtures(dataSource).seed();
        service = service();
    }

    private DeveloperGrantService service() {
        return Guice.createInjector(Modules.override(new DatabaseModule(mock(DatabaseConfiguration.class)))
                        .with(new AbstractModule() {
                            @Override
                            protected void configure() {
                                bind(DataSource.class).toInstance(dataSource);
                                bind(FeatureFlagApi.class)
                                        .toInstance(key -> key.equals("treasury.developer_apps") && flag);
                            }
                        }))
                .getInstance(DeveloperGrantServiceImpl.class);
    }

    private String personalGrant() {
        return db.grant(db.player, 10, null);
    }

    private String firmGrant() {
        return db.grant(db.owner, 20, 1);
    }

    private void refused(UUID player, String grant, Decision.Outcome outcome) {
        assertThat(service.confirm(player, grant).outcome()).isEqualTo(outcome);
        assertThat(db.strings("SELECT event_id FROM developer_app_event")).isEmpty();
    }

    @Test
    void listsOnlyThePlayersOpenPendingGrants() {
        String mine = personalGrant();
        firmGrant();
        String old = personalGrant();
        db.execute("UPDATE developer_app_grant SET created_at = created_at - INTERVAL 25 HOUR WHERE public_id = '" + old
                + "'");
        String ended = personalGrant();
        db.execute("UPDATE developer_app_grant SET status = 'REVOKED' WHERE public_id = '" + ended + "'");

        List<PendingGrant> pending = service.pending(db.player);

        assertThat(pending).extracting(PendingGrant::getPublicId).containsExactly(mine);
        PendingGrant grant = pending.getFirst();
        assertThat(grant.getAppName()).isEqualTo("Shop Bot");
        assertThat(grant.getOwnerName()).isEqualTo("Devon");
        assertThat(grant.getAccountName()).isEqualTo("Paula");
        assertThat(grant.getPaymentLimit()).isEqualByComparingTo("100");
        assertThat(grant.getDailyLimit()).isEqualByComparingTo("2500.50");
        assertThat(service.waiting()).hasSize(2);
    }

    @Test
    void confirmsAPersonalGrantAndWritesTheContractEvent() {
        String grant = personalGrant();
        db.execute("UPDATE developer_app_grant SET expires_at = '2099-01-02 03:04:05'");
        Instant before = Instant.now().minusSeconds(5);

        Decision decision = service.confirm(db.player, grant);

        assertThat(decision).isEqualTo(new Decision(CONFIRMED, "Shop Bot"));
        assertThat(db.status(grant)).isEqualTo("ACTIVE");
        assertThat(db.strings("SELECT confirmed_at FROM developer_app_grant")).doesNotContainNull();
        assertThat(db.strings(
                        "SELECT CONCAT_WS('|', event_type, delivery_status, LOWER(bin_to_uuid(actor_uuid_bin)), app_id) "
                                + "FROM developer_app_event"))
                .containsExactly("grant.approved|NONE|" + db.player + "|1");

        String eventId = db.strings("SELECT public_id FROM developer_app_event").getFirst();
        JsonObject body = JsonParser.parseString(
                        db.strings("SELECT payload FROM developer_app_event").getFirst())
                .getAsJsonObject();
        assertThat(Instant.parse(body.remove("createdAt").getAsString())).isBetween(before, Instant.now());
        assertThat(body).isEqualTo(JsonParser.parseString("""
                {"id":"%s","type":"grant.approved","appId":"00000000-0000-0000-0000-0000000000a1",
                 "grant":{"id":"%s","status":"ACTIVE","playerUuid":"%s","playerName":"Paula",
                   "accountId":10,"accountName":"Paula","permissions":["balance.read","payments.create"],
                   "paymentLimit":"100.00","dailyLimit":"2500.50","expiresAt":"2099-01-02T03:04:05Z",
                   "customerRef":"cust-7"}}
                """.formatted(eventId, grant, db.player)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void queuesDeliveryOnlyForAnActiveWebhook(boolean active) {
        db.execute("INSERT INTO developer_app_webhook (app_id, target_url, secret, active) VALUES "
                + "(1, 'https://example.com', REPEAT('a', 64), " + active + ")");

        service.confirm(db.player, personalGrant());

        assertThat(db.strings("SELECT CONCAT(delivery_status, '|', next_attempt_at IS NULL) FROM developer_app_event"))
                .containsExactly(active ? "PENDING|0" : "NONE|1");
    }

    @Test
    void confirmsAFirmGrant() {
        assertThat(service.confirm(db.owner, firmGrant()).outcome()).isEqualTo(CONFIRMED);
    }

    @Test
    void endsTheEarlierActiveGrantForTheSameAppAndAccountOnly() {
        String earlier = personalGrant();
        service.confirm(db.player, earlier);
        String otherAccount = firmGrant();
        service.confirm(db.owner, otherAccount);
        db.execute("DELETE FROM developer_app_event");
        String newer = personalGrant();

        assertThat(service.confirm(db.player, newer).outcome()).isEqualTo(CONFIRMED);

        assertThat(db.status(earlier)).isEqualTo("REVOKED");
        assertThat(db.status(otherAccount)).isEqualTo("ACTIVE");
        assertThat(db.status(newer)).isEqualTo("ACTIVE");
        assertThat(db.strings("SELECT CONCAT_WS('|', event_type, JSON_VALUE(payload, '$.grant.id'), "
                        + "JSON_VALUE(payload, '$.grant.status')) FROM developer_app_event ORDER BY event_id"))
                .containsExactly("grant.revoked|" + earlier + "|REVOKED", "grant.approved|" + newer + "|ACTIVE");
        assertThat(db.strings(
                        "SELECT LOWER(bin_to_uuid(ended_by)) FROM developer_app_grant WHERE ended_at IS NOT NULL"))
                .containsExactly(db.player.toString());
    }

    @Test
    void declines() {
        String grant = personalGrant();

        assertThat(service.decline(db.player, grant)).isEqualTo(new Decision(DECLINED, "Shop Bot"));

        assertThat(db.status(grant)).isEqualTo("DECLINED");
        assertThat(db.strings("SELECT CONCAT(event_type, '|', JSON_VALUE(payload, '$.grant.status')) "
                        + "FROM developer_app_event"))
                .containsExactly("grant.declined|DECLINED");
        assertThat(service.decline(db.player, grant).outcome()).isEqualTo(ALREADY_DECLINED);
        assertThat(service.confirm(db.player, grant).outcome()).isEqualTo(ALREADY_DECLINED);
    }

    @Test
    void anotherPlayersGrantIsNotFound() {
        String grant = personalGrant();

        refused(db.owner, grant, NOT_FOUND);
        assertThat(service.decline(db.owner, grant).outcome()).isEqualTo(NOT_FOUND);
        refused(db.player, "not-a-grant", NOT_FOUND);
        refused(db.player, UUID.randomUUID().toString(), NOT_FOUND);
        assertThat(db.status(grant)).isEqualTo("PENDING");
    }

    @ParameterizedTest
    @ValueSource(strings = {"created_at = created_at - INTERVAL 25 HOUR", "expires_at = '2000-01-01'"})
    void expired(String change) {
        String grant = personalGrant();
        db.execute("UPDATE developer_app_grant SET " + change);

        refused(db.player, grant, EXPIRED);
        assertThat(service.decline(db.player, grant).outcome()).isEqualTo(EXPIRED);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE developer_app SET status = 'SUSPENDED'",
                "UPDATE developer_app SET status = 'DELETED'",
                "DELETE FROM explorer_identity",
                "UPDATE developer_app SET live_version_id = NULL"
            })
    void refusesWhenTheAppCannotBeUsed(String change) {
        String grant = personalGrant();
        db.execute(change);

        refused(db.player, grant, APP_UNAVAILABLE);
    }

    @Test
    void anUnapprovedAppWorksForItsResponsiblePlayerWithItsNewestName() {
        db.execute("UPDATE developer_app SET live_version_id = NULL");
        db.version(2, 1, "Newer Name", "DRAFT");
        db.execute("UPDATE accounts SET owner_uuid_bin = " + DeveloperAppFixtures.bin(db.developer)
                + " WHERE account_id = 10");

        assertThat(service.confirm(db.developer, db.grant(db.developer, 10, null)))
                .isEqualTo(new Decision(CONFIRMED, "Newer Name"));
    }

    @Test
    void aFirmAppNeedsItsResponsiblePlayerToStillBeProprietor() {
        db.execute("INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin) VALUES (2, 'Devs', "
                + DeveloperAppFixtures.bin(db.developer) + ")");
        db.execute("UPDATE developer_app SET owner_firm_id = 2");
        String grant = personalGrant();
        assertThat(service.pending(db.player))
                .extracting(PendingGrant::getOwnerName)
                .containsExactly("Devs");

        db.execute(
                "UPDATE firm SET proprietor_uuid_bin = " + DeveloperAppFixtures.bin(db.owner) + " WHERE firm_id = 2");
        refused(db.player, grant, APP_UNAVAILABLE);

        db.execute("UPDATE firm SET proprietor_uuid_bin = " + DeveloperAppFixtures.bin(db.developer)
                + ", is_archived = 1 WHERE firm_id = 2");
        refused(db.player, grant, APP_UNAVAILABLE);

        db.execute("UPDATE firm SET is_archived = 0 WHERE firm_id = 2");
        assertThat(service.confirm(db.player, grant).outcome()).isEqualTo(CONFIRMED);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE accounts SET is_archived = 1",
                "UPDATE accounts SET owner_uuid_bin = uuid_to_bin(UUID()) WHERE account_id = 10",
                "UPDATE accounts SET account_type = 'GOVERNMENT' WHERE account_id = 10"
            })
    void refusesAPersonalAccountNoLongerHeld(String change) {
        String grant = personalGrant();
        db.execute(change);

        refused(db.player, grant, ACCOUNT_UNAVAILABLE);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE firm SET proprietor_uuid_bin = uuid_to_bin(UUID())",
                "UPDATE firm SET is_archived = 1",
                "UPDATE accounts SET is_archived = 1 WHERE account_id = 20",
                "UPDATE accounts SET account_type = 'GOVERNMENT' WHERE account_id = 20",
                "UPDATE firm_accounts SET removed_at = CURRENT_TIMESTAMP",
                "DELETE FROM firm_accounts"
            })
    void refusesASoldOrDisbandedFirmsAccount(String change) {
        String grant = firmGrant();
        db.execute(change);

        refused(db.owner, grant, ACCOUNT_UNAVAILABLE);
    }

    @Test
    void withTheFlagOffANormalPlayerSeesNothingAndChangesNothing() {
        flag = false;
        String grant = personalGrant();

        assertThat(service.available(db.player)).isFalse();
        assertThat(service.pending(db.player)).isEmpty();
        refused(db.player, grant, UNAVAILABLE);
        assertThat(service.decline(db.player, grant).outcome()).isEqualTo(UNAVAILABLE);
        assertThat(db.status(grant)).isEqualTo("PENDING");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void withTheFlagOffPreviewIsNeededByBothPlayers(boolean throughGroup) {
        flag = false;
        String grant = personalGrant();
        preview(db.player, throughGroup);
        assertThat(service.pending(db.player)).hasSize(1);
        refused(db.player, grant, APP_UNAVAILABLE);

        preview(db.developer, throughGroup);
        assertThat(service.confirm(db.player, grant).outcome()).isEqualTo(CONFIRMED);
    }

    private void preview(UUID player, boolean throughGroup) {
        if (throughGroup) db.previewThroughGroup(player, "manual");
        else db.preview(player);
    }

    @Test
    void availabilityForManyPlayersAgreesWithTheSinglePlayerGate() {
        flag = false;
        db.preview(db.owner);
        db.previewThroughGroup(db.developer, "manual");
        db.previewThroughGroup(db.player, "luckperms"); // never synced: stale
        Set<UUID> everyone = Set.of(db.owner, db.developer, db.player);

        assertThat(service.availableAmong(everyone)).containsExactlyInAnyOrder(db.owner, db.developer);
        assertThat(service.available(db.player)).isFalse();

        db.execute("INSERT INTO explorer_role_permission (role_key, permission) VALUES ('player', 'apps.preview')");
        assertThat(service.availableAmong(everyone)).isEqualTo(everyone);
        assertThat(service.available(db.player)).isTrue();

        flag = true;
        db.execute("DELETE FROM explorer_role_permission WHERE role_key = 'player'");
        assertThat(service.availableAmong(everyone)).isEqualTo(everyone);
    }

    @Test
    void aFailedEventWriteLeavesTheGrantPending() {
        String grant = personalGrant();
        db.execute("CREATE TRIGGER reject_event BEFORE INSERT ON developer_app_event FOR EACH ROW "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'injected'");
        try {
            assertThatThrownBy(() -> service.confirm(db.player, grant)).hasStackTraceContaining("injected");
            assertThat(db.status(grant)).isEqualTo("PENDING");
        } finally {
            db.execute("DROP TRIGGER reject_event");
        }
    }

    @Test
    void confirmingTwiceAtOnceActivatesOnce() throws Exception {
        String grant = personalGrant();
        DeveloperGrantService second = service();

        List<Decision> results = behindTheRowLock(
                grant, null, () -> service.confirm(db.player, grant), () -> second.confirm(db.player, grant));

        assertThat(results).extracting(Decision::outcome).containsExactlyInAnyOrder(CONFIRMED, ALREADY_CONFIRMED);
        assertThat(db.strings("SELECT event_type FROM developer_app_event")).containsExactly("grant.approved");
    }

    @Test
    void confirmingWhileTheGrantIsRevokedDoesNotReviveIt() throws Exception {
        String grant = personalGrant();

        List<Decision> results = behindTheRowLock(
                grant,
                "UPDATE developer_app_grant SET status = 'REVOKED' WHERE public_id = '" + grant + "'",
                () -> service.confirm(db.player, grant));

        assertThat(results).extracting(Decision::outcome).containsExactly(CLOSED);
        assertThat(db.status(grant)).isEqualTo("REVOKED");
    }

    /** Holds the app and grant rows as the REST API does, waits for every call to queue, then changes the grant and commits. */
    @SafeVarargs
    private List<Decision> behindTheRowLock(String grant, String change, Callable<Decision>... calls) throws Exception {
        try (Connection holder = dataSource.getConnection();
                ExecutorService workers = Executors.newFixedThreadPool(calls.length)) {
            holder.setAutoCommit(false);
            try (var s = holder.createStatement()) {
                s.executeQuery("SELECT app_id FROM developer_app WHERE app_id = "
                        + "(SELECT app_id FROM developer_app_grant WHERE public_id = '" + grant + "') FOR UPDATE");
                s.executeQuery("SELECT grant_id FROM developer_app_grant WHERE public_id = '" + grant + "' FOR UPDATE");
                List<Future<Decision>> results =
                        java.util.Arrays.stream(calls).map(workers::submit).toList();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (queuedOnTheLock() < calls.length) {
                    assertThat(System.nanoTime())
                            .as("calls reached the row lock")
                            .isLessThan(deadline);
                    TimeUnit.MILLISECONDS.sleep(20);
                }
                if (change != null) s.executeUpdate(change);
                holder.commit();
                List<Decision> decisions = new java.util.ArrayList<>();
                for (Future<Decision> result : results) decisions.add(result.get(20, TimeUnit.SECONDS));
                return decisions;
            } finally {
                holder.rollback();
            }
        }
    }

    private int queuedOnTheLock() {
        return Integer.parseInt(db.strings("SELECT COUNT(*) FROM information_schema.PROCESSLIST "
                        + "WHERE INFO LIKE 'SELECT app_id FROM developer_app WHERE%FOR UPDATE'")
                .getFirst());
    }
}
