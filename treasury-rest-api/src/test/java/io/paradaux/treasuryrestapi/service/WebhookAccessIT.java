package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedMariaDb;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/**
 * A webhook subscription is matched to new transactions, and its queued deliveries are
 * sent, only while the key that created it is not revoked and its owner still holds the
 * access creating it needed (ADT-236). The rule holds with {@code business.permissions.enabled}
 * off and on, so every scenario runs both ways.
 *
 * <p>Deliveries target a loopback URL, which the SSRF re-check rejects: a delivery that was
 * selected shows up as {@code attempts = 1}, one that was not stays at 0.
 */
@TestPropertySource(
        properties = {
            "treasury.webhook.enabled=true",
            "treasury.webhook.settlement-lag-seconds=0",
            "treasury.webhook.max-attempts=2",
            "treasury.webhook.failure-threshold=3",
            "treasury.webhook.retry-base-seconds=30",
            "treasury.webhook.retry-max-seconds=3600",
            "treasury.webhook.initial-delay-ms=600000",
            "treasury.webhook.poll-ms=600000",
        })
class WebhookAccessIT extends EmbeddedDbIT {

    @Autowired
    private WebhookDispatcherService dispatcher;

    @Autowired
    private AdminApiKeyService adminApiKeys;

    @Autowired
    private AdminAccountService adminAccounts;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private FeatureFlagService flags;

    private static final UUID OWNER = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OTHER = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID STAFF = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID CLERK = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID INITIATOR = UUID.fromString("99999999-9999-9999-9999-999999999999");
    private static final String URL = "https://127.0.0.1/hook"; // loopback: the SSRF re-check fails the send
    private static final String SECRET = "s".repeat(64);

    private static final int PERSONAL = 1;
    private static final int GOVERNMENT = 2;
    private static final int FIRM_ACCOUNT = 3;
    private static final int UNLINKED_BUSINESS = 4;
    private static final int SYSTEM = 5;
    private static final int FIRM = 10;

    private void setFlag(boolean on) {
        exec(
                "INSERT INTO feature_flags(name,description,enabled) VALUES('business.permissions.enabled','test',?) "
                        + "ON DUPLICATE KEY UPDATE enabled=VALUES(enabled)",
                ps -> ps.setInt(1, on ? 1 : 0));
        org.mockito.Mockito.when(flags.isEnabled("treasury.government_api_keys"))
                .thenReturn(true);
    }

    private void seedWorld() {
        insertAccount(PERSONAL, "PERSONAL", OWNER, "Personal");
        insertAccount(GOVERNMENT, "GOVERNMENT", OTHER, "Government");
        insertFirm(FIRM, "Acme", OWNER, null);
        insertAccount(FIRM_ACCOUNT, "BUSINESS", OWNER, "Acme Main");
        linkFirmAccount(FIRM, FIRM_ACCOUNT);
        insertFirmRole(1, FIRM, "Finance", 1, false, false, false);
        insertRolePermission(1, "FINANCIAL", false);
        insertEmployee(FIRM, STAFF, 1, false);
        exec(
                "INSERT INTO account_access (account_id, subject_uuid_bin, level, added_by_uuid_bin) "
                        + "VALUES (?, ?, 'MEMBER', ?)",
                ps -> {
                    ps.setInt(1, GOVERNMENT);
                    ps.setBytes(2, EmbeddedMariaDb.uuidBytes(OWNER));
                    ps.setBytes(3, EmbeddedMariaDb.uuidBytes(OTHER));
                });
    }

    /** A subscription created with an API key of the given type and scope. */
    private long keySubscription(int keyId, String keyType, UUID owner, Integer account, Integer firm) {
        insertApiKey(
                keyId,
                keyType,
                owner,
                UUID.randomUUID().toString(),
                false,
                LocalDateTime.now().plusDays(30));
        exec("UPDATE api_keys SET account_id = ?, firm_id = ? WHERE key_id = ?", ps -> {
            if (account == null) ps.setNull(1, java.sql.Types.INTEGER);
            else ps.setInt(1, account);
            if (firm == null) ps.setNull(2, java.sql.Types.INTEGER);
            else ps.setInt(2, firm);
            ps.setInt(3, keyId);
        });
        long sub = insertSubscription(owner, keyType, account, account == null ? firm : null, URL, SECRET, true, 0);
        exec("UPDATE webhook_subscription SET api_key_id = ? WHERE subscription_id = ?", ps -> {
            ps.setInt(1, keyId);
            ps.setLong(2, sub);
        });
        return sub;
    }

    private long explorerSubscription(UUID owner, String keyType, Integer account, Integer firm) {
        return insertSubscription(owner, keyType, account, firm, URL, SECRET, true, 0);
    }

    private void grantDirectly(int account, UUID subject, String level) {
        exec(
                "INSERT INTO account_access (account_id, subject_uuid_bin, level, added_by_uuid_bin) "
                        + "VALUES (?, ?, ?, ?)",
                ps -> {
                    ps.setInt(1, account);
                    ps.setBytes(2, EmbeddedMariaDb.uuidBytes(subject));
                    ps.setString(3, level);
                    ps.setBytes(4, EmbeddedMariaDb.uuidBytes(OTHER));
                });
    }

    private void grantGroup(int account, String group, String level) {
        exec(
                "INSERT INTO account_group_access (account_id, lp_group, level, added_by_uuid_bin) "
                        + "VALUES (?, ?, ?, ?)",
                ps -> {
                    ps.setInt(1, account);
                    ps.setString(2, group);
                    ps.setString(3, level);
                    ps.setBytes(4, EmbeddedMariaDb.uuidBytes(OTHER));
                });
    }

    private void addToGroup(String group, UUID player) {
        exec("INSERT INTO explorer_lp_group_member (lp_group, player_uuid_bin) VALUES (?, ?)", ps -> {
            ps.setString(1, group);
            ps.setBytes(2, EmbeddedMariaDb.uuidBytes(player));
        });
    }

    /** Queues a delivery for a past transaction, as an earlier dispatcher tick would have. */
    private long queue(long sub, int account) {
        long txn = insertSettledTxn(account, "10.00", "queued", INITIATOR);
        return insertDueDelivery(sub, txn, account, 0);
    }

    /** Subscription id → whether a new transaction on {@code account} is matched to it, then ticks once. */
    private boolean matchesNewTransaction(long sub, int account) {
        insertSettledTxn(account, "5.00", "new", INITIATOR);
        long before = deliveryCount(sub);
        dispatcher.tick();
        return deliveryCount(sub) > before;
    }

    private void assertDelivers(long sub, int account) {
        long queued = queue(sub, account);
        boolean matched = matchesNewTransaction(sub, account);
        assertThat(deliveryAttempts(queued))
                .as("queued delivery of subscription %d is selected", sub)
                .isEqualTo(1);
        assertThat(matched)
                .as("new transaction is matched to subscription %d", sub)
                .isTrue();
    }

    // ── positive controls: access unchanged → still matched and still delivered ─────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void everyKindOfSubscriptionStillDeliversWhenAccessIsUnchanged(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        long personalKey = keySubscription(101, "PERSONAL", OWNER, PERSONAL, null);
        long personalExplorer = explorerSubscription(OWNER, "PERSONAL", PERSONAL, null);
        long governmentKey = keySubscription(102, "GOVERNMENT", OTHER, GOVERNMENT, null);
        long governmentMember = explorerSubscription(OWNER, "GOVERNMENT", GOVERNMENT, null);
        long governmentOwner = explorerSubscription(OTHER, "GOVERNMENT", GOVERNMENT, null);
        long firmKey = keySubscription(103, "BUSINESS", OWNER, null, FIRM);
        long firmProprietor = explorerSubscription(OWNER, "BUSINESS", null, FIRM);
        long firmStaff = explorerSubscription(STAFF, "BUSINESS", null, FIRM);
        long firmAccountKey = keySubscription(104, "BUSINESS", OWNER, FIRM_ACCOUNT, null);
        long firmAccountExplorer = explorerSubscription(OWNER, "BUSINESS", FIRM_ACCOUNT, null);

        assertDelivers(personalKey, PERSONAL);
        assertDelivers(personalExplorer, PERSONAL);
        assertDelivers(governmentKey, GOVERNMENT);
        assertDelivers(governmentMember, GOVERNMENT);
        assertDelivers(governmentOwner, GOVERNMENT);
        assertDelivers(firmKey, FIRM_ACCOUNT);
        assertDelivers(firmProprietor, FIRM_ACCOUNT);
        assertDelivers(firmStaff, FIRM_ACCOUNT);
        assertDelivers(firmAccountKey, FIRM_ACCOUNT);
        assertDelivers(firmAccountExplorer, FIRM_ACCOUNT);
    }

    // ── a revoked key ──────────────────────────────────────────────────────────────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void aSubscriptionStopsWhenItsKeyIsRevoked(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        long account = keySubscription(101, "PERSONAL", OWNER, PERSONAL, null);
        long firm = keySubscription(103, "BUSINESS", OWNER, null, FIRM);
        long keep = keySubscription(105, "PERSONAL", OWNER, PERSONAL, null);
        long accountQueued = queue(account, PERSONAL);
        long firmQueued = queue(firm, FIRM_ACCOUNT);

        exec("UPDATE api_keys SET revoked = 1 WHERE key_id IN (101, 103)", ps -> {});
        insertSettledTxn(PERSONAL, "5.00", "new", INITIATOR);
        insertSettledTxn(FIRM_ACCOUNT, "5.00", "new", INITIATOR);
        dispatcher.tick();

        assertThat(deliveryAttempts(accountQueued)).isZero();
        assertThat(deliveryAttempts(firmQueued)).isZero();
        assertThat(deliveryCount(account)).isEqualTo(1);
        assertThat(deliveryCount(firm)).isEqualTo(1);
        assertDelivers(keep, PERSONAL);
    }

    // ── a changed account owner ────────────────────────────────────────────────────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void aPersonalAccountSubscriptionFollowsTheAccountsOwner(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        long viaKey = keySubscription(101, "PERSONAL", OWNER, PERSONAL, null);
        long viaExplorer = explorerSubscription(OWNER, "PERSONAL", PERSONAL, null);
        long keyQueued = queue(viaKey, PERSONAL);
        long explorerQueued = queue(viaExplorer, PERSONAL);

        // The key is left unrevoked on purpose: the owner change alone must stop delivery.
        exec("UPDATE accounts SET owner_uuid_bin = ? WHERE account_id = ?", ps -> {
            ps.setBytes(1, EmbeddedMariaDb.uuidBytes(OTHER));
            ps.setInt(2, PERSONAL);
        });
        insertSettledTxn(PERSONAL, "5.00", "new", INITIATOR);
        dispatcher.tick();

        assertThat(deliveryAttempts(keyQueued)).isZero();
        assertThat(deliveryAttempts(explorerQueued)).isZero();
        assertThat(deliveryCount(viaKey)).isEqualTo(1);
        assertThat(deliveryCount(viaExplorer)).isEqualTo(1);
    }

    // ── a changed proprietor ───────────────────────────────────────────────────────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void aFirmSubscriptionFollowsTheFirmsProprietor(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        long accountKey = keySubscription(104, "BUSINESS", OWNER, FIRM_ACCOUNT, null);
        long accountExplorer = explorerSubscription(OWNER, "BUSINESS", FIRM_ACCOUNT, null);
        long firmKey = keySubscription(103, "BUSINESS", OWNER, null, FIRM);
        long firmExplorer = explorerSubscription(OWNER, "BUSINESS", null, FIRM);
        long staff = explorerSubscription(STAFF, "BUSINESS", null, FIRM);
        long successor = keySubscription(106, "BUSINESS", OTHER, FIRM_ACCOUNT, null);
        long[] queued = {
            queue(accountKey, FIRM_ACCOUNT),
            queue(accountExplorer, FIRM_ACCOUNT),
            queue(firmKey, FIRM_ACCOUNT),
            queue(firmExplorer, FIRM_ACCOUNT)
        };

        // Keys left unrevoked on purpose: the transfer alone must stop delivery.
        exec("UPDATE firm SET proprietor_uuid_bin = ? WHERE firm_id = ?", ps -> {
            ps.setBytes(1, EmbeddedMariaDb.uuidBytes(OTHER));
            ps.setInt(2, FIRM);
        });
        exec("UPDATE accounts SET owner_uuid_bin = ? WHERE account_id = ?", ps -> {
            ps.setBytes(1, EmbeddedMariaDb.uuidBytes(OTHER));
            ps.setInt(2, FIRM_ACCOUNT);
        });
        insertSettledTxn(FIRM_ACCOUNT, "5.00", "new", INITIATOR);
        dispatcher.tick();

        for (long delivery : queued) {
            assertThat(deliveryAttempts(delivery)).isZero();
        }
        assertThat(deliveryCount(accountKey)).isEqualTo(1);
        assertThat(deliveryCount(accountExplorer)).isEqualTo(1);
        assertThat(deliveryCount(firmKey)).isEqualTo(1);
        assertThat(deliveryCount(firmExplorer)).isEqualTo(1);
        // Staff keep what their role grants, and the new proprietor's key is unaffected.
        assertThat(deliveryCount(staff)).isPositive();
        assertThat(deliveryCount(successor)).isPositive();
    }

    // ── ended employment ───────────────────────────────────────────────────────────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void aStaffMembersFirmSubscriptionFollowsTheirEmployment(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        long staff = explorerSubscription(STAFF, "BUSINESS", null, FIRM);
        long proprietor = explorerSubscription(OWNER, "BUSINESS", null, FIRM);
        assertDelivers(staff, FIRM_ACCOUNT);
        long queued = queue(staff, FIRM_ACCOUNT);

        exec(
                "UPDATE firm_employee SET left_at = NOW(), removed_by_uuid_bin = player_uuid_bin WHERE firm_id = ?",
                ps -> ps.setInt(1, FIRM));
        long deliveredBefore = deliveryCount(staff);
        insertSettledTxn(FIRM_ACCOUNT, "5.00", "new", INITIATOR);
        dispatcher.tick();

        assertThat(deliveryAttempts(queued)).isZero();
        assertThat(deliveryCount(staff)).isEqualTo(deliveredBefore);
        assertDelivers(proprietor, FIRM_ACCOUNT);
    }

    // ── an employee whose role carries no financial access ─────────────────────────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void anEmployeeWithoutFinancialAccessDoesNotReceiveTheFirmsTransactions(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        insertFirmRole(2, FIRM, "Shopkeeper", 2, false, false, false);
        insertRolePermission(2, "CHESTSHOP", false);
        insertEmployee(FIRM, CLERK, 2, false);
        long clerk = explorerSubscription(CLERK, "BUSINESS", null, FIRM);
        long finance = explorerSubscription(STAFF, "BUSINESS", null, FIRM);
        long queued = queue(clerk, FIRM_ACCOUNT);

        insertSettledTxn(FIRM_ACCOUNT, "5.00", "new", INITIATOR);
        dispatcher.tick();

        assertThat(deliveryAttempts(queued)).isZero();
        assertThat(deliveryCount(clerk)).isEqualTo(1);
        assertThat(deliveryCount(finance)).isPositive();
    }

    // ── a firm subscription made with a key ────────────────────────────────────────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void aFirmSubscriptionMadeWithAKeyNeedsTheProprietorEvenIfItsOwnerStaysOnAsStaff(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        long viaKey = keySubscription(103, "BUSINESS", OWNER, null, FIRM);
        long viaExplorer = explorerSubscription(OWNER, "BUSINESS", null, FIRM);
        long queued = queue(viaKey, FIRM_ACCOUNT);

        // The proprietor hands the firm over and stays on in the finance role.
        exec("UPDATE firm SET proprietor_uuid_bin = ? WHERE firm_id = ?", ps -> {
            ps.setBytes(1, EmbeddedMariaDb.uuidBytes(OTHER));
            ps.setInt(2, FIRM);
        });
        exec("UPDATE accounts SET owner_uuid_bin = ? WHERE account_id = ?", ps -> {
            ps.setBytes(1, EmbeddedMariaDb.uuidBytes(OTHER));
            ps.setInt(2, FIRM_ACCOUNT);
        });
        insertEmployee(FIRM, OWNER, 1, false);
        insertSettledTxn(FIRM_ACCOUNT, "5.00", "new", INITIATOR);
        dispatcher.tick();

        assertThat(deliveryAttempts(queued)).isZero();
        assertThat(deliveryCount(viaKey)).isEqualTo(1);
        // What the finance role allows in the Explorer is unaffected.
        assertThat(deliveryCount(viaExplorer)).isPositive();
    }

    // ── group and view-only access to a government account ─────────────────────────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void aGovernmentAccountSubscriptionFollowsItsOwnersGroupAccess(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        grantGroup(GOVERNMENT, "treasury-dept", "MEMBER");
        addToGroup("treasury-dept", CLERK);
        long viaGroup = explorerSubscription(CLERK, "GOVERNMENT", GOVERNMENT, null);
        assertDelivers(viaGroup, GOVERNMENT);
        long queued = queue(viaGroup, GOVERNMENT);

        exec("DELETE FROM explorer_lp_group_member WHERE lp_group = 'treasury-dept'", ps -> {});
        long deliveredBefore = deliveryCount(viaGroup);
        insertSettledTxn(GOVERNMENT, "5.00", "new", INITIATOR);
        dispatcher.tick();

        assertThat(deliveryAttempts(queued)).isZero();
        assertThat(deliveryCount(viaGroup)).isEqualTo(deliveredBefore);
    }

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void viewOnlyAccessToAGovernmentAccountIsNotEnough(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        grantDirectly(GOVERNMENT, STAFF, "VIEWER");
        grantGroup(GOVERNMENT, "auditors", "VIEWER");
        addToGroup("auditors", CLERK);
        long directViewer = explorerSubscription(STAFF, "GOVERNMENT", GOVERNMENT, null);
        long groupViewer = explorerSubscription(CLERK, "GOVERNMENT", GOVERNMENT, null);
        long member = explorerSubscription(OWNER, "GOVERNMENT", GOVERNMENT, null);
        long directQueued = queue(directViewer, GOVERNMENT);
        long groupQueued = queue(groupViewer, GOVERNMENT);

        assertDelivers(member, GOVERNMENT);

        assertThat(deliveryAttempts(directQueued)).isZero();
        assertThat(deliveryAttempts(groupQueued)).isZero();
        assertThat(deliveryCount(directViewer)).isEqualTo(1);
        assertThat(deliveryCount(groupViewer)).isEqualTo(1);
    }

    // ── a business account that no firm holds ──────────────────────────────────────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void aBusinessAccountThatNoFirmHoldsFollowsItsOwner(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        insertAccount(UNLINKED_BUSINESS, "BUSINESS", OWNER, "Unlinked");
        long owner = explorerSubscription(OWNER, "BUSINESS", UNLINKED_BUSINESS, null);
        long someoneElse = explorerSubscription(OTHER, "BUSINESS", UNLINKED_BUSINESS, null);
        long queued = queue(someoneElse, UNLINKED_BUSINESS);

        assertDelivers(owner, UNLINKED_BUSINESS);

        assertThat(deliveryAttempts(queued)).isZero();
        assertThat(deliveryCount(someoneElse)).isEqualTo(1);
    }

    // ── a system account ───────────────────────────────────────────────────────────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void aSystemAccountSubscriptionFollowsItsOwnerAndMembers(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        insertAccount(SYSTEM, "SYSTEM", OWNER, "Reserve");
        grantDirectly(SYSTEM, STAFF, "MEMBER");
        // The admin page stores PERSONAL as the key type of a system account's subscription.
        long owner = explorerSubscription(OWNER, "PERSONAL", SYSTEM, null);
        long member = explorerSubscription(STAFF, "PERSONAL", SYSTEM, null);
        long someoneElse = explorerSubscription(CLERK, "PERSONAL", SYSTEM, null);
        long queued = queue(someoneElse, SYSTEM);

        assertDelivers(owner, SYSTEM);
        assertDelivers(member, SYSTEM);

        assertThat(deliveryAttempts(queued)).isZero();
        assertThat(deliveryCount(someoneElse)).isEqualTo(1);
    }

    // ── a delivery queued before access ended ──────────────────────────────────────

    @ParameterizedTest(name = "permissions flag on = {0}")
    @ValueSource(booleans = {false, true})
    void aDeliveryQueuedBeforeAccessEndedIsNotSent(boolean flagOn) {
        seedWorld();
        setFlag(flagOn);
        long sub = keySubscription(101, "PERSONAL", OWNER, PERSONAL, null);
        long queued = queue(sub, PERSONAL);

        exec("UPDATE api_keys SET revoked = 1 WHERE key_id = 101", ps -> {});
        dispatcher.tick();

        assertThat(deliveryAttempts(queued)).isZero();
        assertThat(deliveryStatus(queued)).isEqualTo("PENDING");
    }

    // ── subscriptions are marked inactive where the revocation happens ─────────────

    @Test
    void revokingAKeyThroughTheAdminServiceDeactivatesItsSubscriptions() {
        seedWorld();
        long mine = keySubscription(101, "PERSONAL", OWNER, PERSONAL, null);
        long other = keySubscription(105, "PERSONAL", OWNER, PERSONAL, null);

        adminApiKeys.revoke(new VerifiedToken(1L, OWNER, "SERVICE", null, null), 101);

        assertThat(subscriptionActive(mine)).isFalse();
        assertThat(subscriptionActive(other)).isTrue();
    }

    @Test
    void changingAPersonalAccountsOwnerDeactivatesTheFormerOwnersSubscriptions() {
        seedWorld();
        long viaKey = keySubscription(101, "PERSONAL", OWNER, PERSONAL, null);
        long viaExplorer = explorerSubscription(OWNER, "PERSONAL", PERSONAL, null);
        long unrelated = explorerSubscription(OWNER, "BUSINESS", null, FIRM);
        insertPlayer(OTHER, "Other");

        adminAccounts.changeOwner(new VerifiedToken(1L, OWNER, "SERVICE", null, null), PERSONAL, OTHER.toString());

        assertThat(subscriptionActive(viaKey)).isFalse();
        assertThat(subscriptionActive(viaExplorer)).isFalse();
        assertThat(subscriptionActive(unrelated)).isTrue();
    }
}
