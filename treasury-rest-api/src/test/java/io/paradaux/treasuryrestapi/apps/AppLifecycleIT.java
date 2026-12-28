package io.paradaux.treasuryrestapi.apps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import io.paradaux.treasuryrestapi.service.AppDomainFetcher;
import io.paradaux.treasuryrestapi.service.AppExpiryService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@ExtendWith(OutputCaptureExtension.class)
class AppLifecycleIT extends AppIT {

    @Autowired
    AppExpiryService expiry;

    @MockitoBean
    AppDomainFetcher fetcher;

    @Test
    void anUnapprovedAppConnectsOnlyToItsDeveloper() {
        TestApp app = draftApp(ALL);

        refused(connect(app, CUSTOMER, CUSTOMER_ACCOUNT, null), 404, "APP_NOT_FOUND");
        refused(connect(app, DEVELOPER, CUSTOMER_ACCOUNT, null), 403, "ACCOUNT_NOT_ALLOWED");
        String grant = activeGrant(app, DEVELOPER, DEVELOPER_ACCOUNT);
        ok(pay(app, grant, "1", "own"));
        assertThat(ok(get(app, "", null)).get("approved").asBoolean()).isFalse();
    }

    @Test
    void aPendingVersionLeavesTheLiveOneInForce() {
        TestApp app = approvedApp("balance.read");
        var changed = fields("balance.read");
        changed.put("name", "Renamed");
        ok(explorer("PUT", "/developer/apps/" + app.id() + "/draft", DEVELOPER, changed));
        submit(app);

        assertThat(ok(get(app, "", null)).get("name").asString()).isEqualTo("Shop bot");
        refused(
                explorer("PUT", "/developer/apps/" + app.id() + "/draft", DEVELOPER, changed),
                409,
                "VERSION_IN_REVIEW");
        ok(decide(app, "APPROVE", STAFF));
        assertThat(ok(get(app, "", null)).get("name").asString()).isEqualTo("Renamed");
        assertThat(column("SELECT state FROM developer_app_version ORDER BY version_id"))
                .containsExactly("SUPERSEDED", "APPROVED");
    }

    @Test
    void reviewRefusesTheDevelopersOwnAppAndUnsubmittedVersions() {
        TestApp app = draftApp(ALL);
        refused(decide(app, "APPROVE", STAFF), 409, "VERSION_NOT_SUBMITTED");
        refused(
                explorer("POST", "/developer/apps/" + app.id() + "/submit", DEVELOPER, Map.of("termsVersion", 2)),
                409,
                "TERMS_OUTDATED");
        submit(app);
        refused(decide(app, "APPROVE", DEVELOPER), 403, "OWN_APP");
        ok(decide(app, "REQUEST_CHANGES", STAFF));
        assertThat(events("app.changes_requested")).hasSize(1);
        assertThat(value("SELECT COUNT(*) FROM developer_terms_acceptance")).isEqualTo("1");
    }

    @Test
    void onlyTheResponsiblePlayerManagesAnApp() {
        TestApp app = draftApp(ALL);
        String base = "/developer/apps/" + app.id();

        refused(explorer("POST", base + "/credentials", CUSTOMER, null), 404, "APP_NOT_FOUND");
        refused(explorer("DELETE", base, CUSTOMER, null), 404, "APP_NOT_FOUND");
        refused(explorer("PUT", base + "/draft", CUSTOMER, fields(ALL)), 404, "APP_NOT_FOUND");
    }

    @Test
    void managementNeedsTheGate() {
        developerApps(false);
        refused(explorer("POST", "/developer/apps", DEVELOPER, fields(ALL)), 404, "FEATURE_DISABLED");
        grantPreview(DEVELOPER);
        ok(explorer("POST", "/developer/apps", DEVELOPER, fields(ALL)));
    }

    @Test
    void aCustomerLinkWorksOnceEvenWhenRaced() {
        TestApp app = approvedApp(ALL);
        String link = ok(send(asApp("POST", "/links", app, null)
                        .contentType("application/json")
                        .content("{\"customerRef\":\"order-7\"}")))
                .get("token")
                .asString();

        List<CompletableFuture<Integer>> attempts = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            attempts.add(CompletableFuture.supplyAsync(
                    () -> connect(app, CUSTOMER, CUSTOMER_ACCOUNT, link).getStatus()));
        }
        List<Integer> statuses = attempts.stream().map(CompletableFuture::join).toList();

        assertThat(statuses).filteredOn(s -> s == 200).hasSize(1);
        assertThat(statuses).filteredOn(s -> s == 409).hasSize(5);
        assertThat(value("SELECT customer_ref FROM developer_app_grant")).isEqualTo("order-7");
        assertThat(events("grant.pending")).hasSize(1).allMatch(p -> p.contains("order-7"));
    }

    @Test
    void anExpiredLinkAndAnotherAppsLinkAreRefused() {
        TestApp app = approvedApp(ALL);
        TestApp other = approvedApp(ALL);
        String link = ok(send(asApp("POST", "/links", app, null)
                        .contentType("application/json")
                        .content("{\"customerRef\":\"x\"}")))
                .get("token")
                .asString();

        refused(connect(other, CUSTOMER, CUSTOMER_ACCOUNT, link), 409, "LINK_INVALID");
        sql("UPDATE developer_app_link SET expires_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND");
        refused(connect(app, CUSTOMER, CUSTOMER_ACCOUNT, link), 409, "LINK_INVALID");
    }

    @Test
    void grantsThatRanOutAreRefusedAtOnceAndRecordedByTheTick() {
        TestApp app = approvedApp(ALL);
        String active = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);
        String pending =
                ok(connect(app, CUSTOMER, FIRM_ACCOUNT, null)).get("grantId").asString();
        sql(
                "UPDATE developer_app_grant SET expires_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE public_id = ?",
                active);
        sql(
                "UPDATE developer_app_grant SET created_at = CURRENT_TIMESTAMP(3) - INTERVAL 25 HOUR WHERE public_id = ?",
                pending);

        refused(pay(app, active, "1", "late"), 403, "GRANT_NOT_ACTIVE");
        assertThat(ok(get(app, "/grants/" + pending, null)).get("status").asString())
                .isEqualTo("EXPIRED");
        expiry.expire();
        expiry.expire();

        assertThat(column("SELECT status FROM developer_app_grant")).containsOnly("EXPIRED");
        assertThat(events("grant.expired")).hasSize(2);
    }

    @Test
    void credentialsAreLimitedRevocableAndCheckedInFull() {
        TestApp app = draftApp(ALL);
        String base = "/developer/apps/" + app.id() + "/credentials";
        var second = ok(explorer("POST", base, DEVELOPER, null));
        refused(explorer("POST", base, DEVELOPER, null), 409, "CREDENTIAL_LIMIT");

        String[] parts = app.token().split("_", 3);
        String wrongSecret = "hbapp_" + parts[1] + "_" + "A".repeat(43);
        refused(get(new TestApp(app.id(), wrongSecret), "", null), 401, "INVALID_TOKEN");
        // Another credential's secret under this credential's id.
        String swapped =
                "hbapp_" + parts[1] + "_" + second.get("token").asString().split("_", 3)[2];
        refused(get(new TestApp(app.id(), swapped), "", null), 401, "INVALID_TOKEN");

        ok(explorer("DELETE", base + "/" + parts[1], DEVELOPER, null));
        refused(get(app, "", null), 401, "TOKEN_REVOKED");
    }

    @Test
    void deletingAnAppEndsItsGrantsAndCredentials() {
        TestApp app = approvedApp(ALL);
        activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);

        ok(explorer("DELETE", "/developer/apps/" + app.id(), DEVELOPER, null));

        refused(get(app, "", null), 401, "TOKEN_REVOKED");
        assertThat(column("SELECT status FROM developer_app_grant")).containsOnly("REVOKED");
        assertThat(events("grant.revoked")).hasSize(1);
    }

    @Test
    void onlySmallPublicRangesCanBeDeclared() {
        TestApp app = draftApp(ALL);
        String path = "/developer/apps/" + app.id() + "/addresses";
        for (String bad : List.of("8.8.0.0/23", "10.0.0.1", "127.0.0.1", "::1", "fd00::/48", "example.com")) {
            refused(explorer("POST", path, DEVELOPER, Map.of("cidr", bad)), 400, "INVALID_ADDRESS");
        }
        var added = ok(explorer("POST", path, DEVELOPER, Map.of("cidr", "1.1.1.200/24")));
        assertThat(added.get("cidr").asString()).isEqualTo("1.1.1.0/24");
        var again = ok(explorer("POST", path, DEVELOPER, Map.of("cidr", "1.1.1.7/24")));
        assertThat(again.get("addressId").asLong())
                .isEqualTo(added.get("addressId").asLong());
        assertThat(events("address.added")).hasSize(2);
    }

    @Test
    void aDomainIsVerifiedOnlyByItsOwnCode() {
        TestApp app = draftApp(ALL);
        String base = "/developer/apps/" + app.id() + "/domains";
        String code = ok(explorer("POST", base, DEVELOPER, Map.of("host", "Example.com")))
                .get("code")
                .asString();
        when(fetcher.fetch(anyString())).thenReturn("something else\n");
        assertThat(ok(explorer("POST", base + "/example.com/verify", DEVELOPER, null))
                        .get("verified")
                        .asBoolean())
                .isFalse();
        when(fetcher.fetch("example.com")).thenReturn("other\r\n" + code + "\r\n");
        assertThat(ok(explorer("POST", base + "/example.com/verify", DEVELOPER, null))
                        .get("verified")
                        .asBoolean())
                .isTrue();
        refused(explorer("POST", base, DEVELOPER, Map.of("host", "169.254.169.254")), 400, "INVALID_BODY");
    }

    @Test
    void secretsAreShownOnceAndAppearNowhereElse(CapturedOutput output) {
        TestApp app = approvedApp(ALL);
        String base = "/developer/apps/" + app.id() + "/webhook";
        var hook = Map.of("targetUrl", "https://1.1.1.1/hook", "active", true);
        String webhookSecret =
                ok(explorer("PUT", base, DEVELOPER, hook)).get("secret").asString();
        assertThat(ok(explorer("PUT", base, DEVELOPER, hook)).has("secret")).isFalse();
        String rotated = ok(explorer("POST", base + "/secret", DEVELOPER, null))
                .get("secret")
                .asString();
        assertThat(rotated).hasSize(64).isNotEqualTo(webhookSecret);
        String link = ok(send(asApp("POST", "/links", app, null)
                        .contentType("application/json")
                        .content("{\"customerRef\":\"x\"}")))
                .get("token")
                .asString();
        var connected = ok(connect(app, CUSTOMER, CUSTOMER_ACCOUNT, link));
        String grant = connected.get("grantId").asString();
        confirm(grant);
        String credential = app.token().split("_", 3)[2];

        List<String> seen = new ArrayList<>();
        seen.add(connected.toString());
        for (String path : List.of("", "/grants", "/grants/" + grant, "/account", "/transactions")) {
            seen.add(ok(get(app, path, grant)).toString());
        }
        seen.add(ok(pay(app, grant, "1", "k")).toString());
        seen.addAll(column("SELECT payload FROM developer_app_event"));
        seen.add(output.getAll());

        var secrets = Map.of("webhook", webhookSecret, "rotated", rotated, "link", link, "credential", credential);
        secrets.forEach((name, secret) -> seen.forEach(text -> {
            int at = text.indexOf(secret);
            assertThat(at)
                    .withFailMessage(() -> name + " secret found near: "
                            + text.substring(Math.max(0, at - 300), at).replace(secret, "<secret>"))
                    .isNegative();
        }));
    }

    @Test
    void anAppHasItsOwnRateLimit() {
        TestApp app = approvedApp(ALL);
        TestApp other = approvedApp(ALL);
        int status = 200;
        for (int i = 0; i < 122 && status == 200; i++)
            status = get(app, "", null).getStatus();

        assertThat(status).isEqualTo(429);
        ok(get(other, "", null));
    }

    @Test
    void aDecisionOnAnOutdatedVersionIsRefusedAndTheLinkSurvives() {
        TestApp app = approvedApp("balance.read");
        long shown = versionInForce(app);
        String link = ok(send(asApp("POST", "/links", app, null)
                        .contentType("application/json")
                        .content("{\"customerRef\":\"x\"}")))
                .get("token")
                .asString();
        ok(explorer("PUT", "/developer/apps/" + app.id() + "/draft", DEVELOPER, fields(ALL)));
        submit(app);
        ok(decide(app, "APPROVE", STAFF));
        String path = "/developer/connect/" + app.id();
        var request = new java.util.HashMap<String, Object>(
                Map.of("accountId", CUSTOMER_ACCOUNT, "paymentLimit", "1", "dailyLimit", "1", "linkToken", link));

        for (String decision : List.of("approve", "decline")) {
            request.put("decision", decision);
            request.remove("versionId");
            refused(explorer("POST", path, CUSTOMER, request), 400, "INVALID_BODY");
            request.put("versionId", shown);
            refused(explorer("POST", path, CUSTOMER, request), 409, "VERSION_CHANGED");
        }
        assertThat(value("SELECT COUNT(*) FROM developer_app_grant")).isEqualTo("0");
        assertThat(events("grant.declined")).isEmpty();

        request.put("versionId", versionInForce(app));
        assertThat(ok(explorer("POST", path, CUSTOMER, request)).get("status").asString())
                .isEqualTo("declined");
        assertThat(events("grant.declined")).hasSize(1);
    }

    @Test
    void aPlayerHasAtMostTenLiveApps() {
        TestApp first = draftApp(ALL);
        for (int i = 0; i < 9; i++) ok(explorer("POST", "/developer/apps", DEVELOPER, fields(ALL)));
        refused(explorer("POST", "/developer/apps", DEVELOPER, fields(ALL)), 409, "APP_LIMIT");

        ok(explorer("DELETE", "/developer/apps/" + first.id(), DEVELOPER, null));
        ok(explorer("POST", "/developer/apps", DEVELOPER, fields(ALL)));
    }

    @Test
    void textShownToPeopleRefusesHiddenCharacters() {
        for (String field : List.of("name", "supportContact", "discordHandle", "backupContact", "hostingProvider")) {
            for (String bad : List.of("a\u202Eb", "a\u200Bb", "a\nb", "a\u0007b")) {
                var fields = fields(ALL);
                fields.put(field, bad);
                refused(explorer("POST", "/developer/apps", DEVELOPER, fields), 400, "INVALID_BODY");
            }
        }
        var fields = fields(ALL);
        fields.put("description", "one\r\ntwo");
        fields.put("permissionReason", "one\ntwo");
        ok(explorer("POST", "/developer/apps", DEVELOPER, fields));
        fields.put("description", "a\u2066b");
        refused(explorer("POST", "/developer/apps", DEVELOPER, fields), 400, "INVALID_BODY");

        TestApp app = approvedApp(ALL);
        refused(
                explorer(
                        "POST",
                        "/developer/apps/" + app.id() + "/addresses",
                        DEVELOPER,
                        Map.of("cidr", "1.1.1.1", "label", "a\u200Db")),
                400,
                "INVALID_BODY");
        refused(
                send(asApp("POST", "/links", app, null)
                        .contentType("application/json")
                        .content("{\"customerRef\":\"a\\u202eb\"}")),
                400,
                "INVALID_BODY");
    }

    @Test
    void readsUnderAGrantRecordItsUseAtMostOnceAMinute() {
        TestApp app = approvedApp("balance.read", "transactions.read");
        String grant = activeGrant(app, CUSTOMER, CUSTOMER_ACCOUNT);
        String used = "SELECT last_used_at FROM developer_app_grant";
        assertThat(value(used)).isNull();

        ok(get(app, "/account", grant));
        String first = value(used);
        assertThat(first).isNotNull();
        ok(get(app, "/transactions", grant));
        assertThat(value(used)).isEqualTo(first);

        sql("UPDATE developer_app_grant SET last_used_at = last_used_at - INTERVAL 2 MINUTE");
        String old = value(used);
        ok(get(app, "/transactions", grant));
        assertThat(value(used)).isNotEqualTo(old);
    }
}
