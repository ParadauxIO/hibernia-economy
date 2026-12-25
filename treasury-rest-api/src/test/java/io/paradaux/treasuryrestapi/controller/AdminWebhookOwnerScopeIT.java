package io.paradaux.treasuryrestapi.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import io.paradaux.treasuryrestapi.testsupport.TestTokens;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The admin webhook mutators over HTTP (ADT-230): each names exactly one of {@code ownerUuid} or
 * {@code anyOwner=true}, an owner-scoped call changes only that owner's subscription, and a
 * subscription of another owner answers like a missing one.
 */
class AdminWebhookOwnerScopeIT extends EmbeddedDbIT {

    private static final UUID OWNER = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OTHER = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final String URL = "https://93.184.216.34/hook";
    private static final String NEW_URL = "https://93.184.216.34/changed";
    private static final String SECRET = "s".repeat(64);
    private static final String NEW_SECRET = "n".repeat(64);

    @Autowired
    private SecretKey signingKey;

    private TestTokens tokens;
    private long id;

    /** One mutator: builds the request for a subscription id and query string, and checks the row. */
    private enum Mutator {
        ACTIVE {
            MockHttpServletRequestBuilder request(long id, String query) {
                return patch("/api/v1/admin/webhooks/" + id + "/active" + query)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}");
            }

            boolean changed(AdminWebhookOwnerScopeIT t) {
                return !t.column("active").equals("1");
            }
        },
        URL_ {
            MockHttpServletRequestBuilder request(long id, String query) {
                return patch("/api/v1/admin/webhooks/" + id + "/url" + query)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"" + NEW_URL + "\"}");
            }

            boolean changed(AdminWebhookOwnerScopeIT t) {
                return t.column("target_url").equals(NEW_URL);
            }
        },
        SECRET_ {
            MockHttpServletRequestBuilder request(long id, String query) {
                return patch("/api/v1/admin/webhooks/" + id + "/secret" + query)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"secret\":\"" + NEW_SECRET + "\"}");
            }

            boolean changed(AdminWebhookOwnerScopeIT t) {
                return t.column("secret").equals(NEW_SECRET);
            }
        },
        DELETE_ {
            MockHttpServletRequestBuilder request(long id, String query) {
                return delete("/api/v1/admin/webhooks/" + id + query);
            }

            boolean changed(AdminWebhookOwnerScopeIT t) {
                return t.column("subscription_id") == null;
            }
        };

        abstract MockHttpServletRequestBuilder request(long id, String query);

        abstract boolean changed(AdminWebhookOwnerScopeIT t);
    }

    @BeforeEach
    void seed() {
        tokens = new TestTokens(signingKey, this::insertTestTokenKey);
        tokens.seedAll();
        id = insertSubscription(OWNER, "PERSONAL", 1, null, URL, SECRET, true, 0);
    }

    private ResultActions call(Mutator m, String query) throws Exception {
        return mvc.perform(m.request(id, query).header("Authorization", "Bearer " + tokens.service()));
    }

    /** The column's value, or null when the subscription no longer exists. */
    private String column(String name) {
        try (var c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT " + name + " FROM webhook_subscription WHERE subscription_id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void everyMutator_withTheOwnersUuid_changesTheSubscription() throws Exception {
        for (Mutator m : Mutator.values()) {
            id = insertSubscription(OWNER, "PERSONAL", 1, null, URL, SECRET, true, 0);
            call(m, "?ownerUuid=" + OWNER)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.affected").value(1));
            assertThat(m.changed(this)).as(m.name()).isTrue();
        }
    }

    @Test
    void everyMutator_withAnotherOwnersUuid_changesNothingAndMatchesAMissingRow() throws Exception {
        for (Mutator m : Mutator.values()) {
            id = insertSubscription(OWNER, "PERSONAL", 1, null, URL, SECRET, true, 0);
            call(m, "?ownerUuid=" + OTHER)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.affected").value(0));
            assertThat(m.changed(this)).as(m.name()).isFalse();
            assertThat(column("target_url")).isEqualTo(URL);
            assertThat(column("secret")).isEqualTo(SECRET);
            assertThat(column("active")).isEqualTo("1");

            long missing = id + 1000;
            mvc.perform(m.request(missing, "?ownerUuid=" + OTHER).header("Authorization", "Bearer " + tokens.service()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.affected").value(0));
        }
    }

    @Test
    void everyMutator_withAnyOwner_changesTheSubscriptionWhoeverOwnsIt() throws Exception {
        for (Mutator m : Mutator.values()) {
            id = insertSubscription(OWNER, "PERSONAL", 1, null, URL, SECRET, true, 0);
            call(m, "?anyOwner=true")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.affected").value(1));
            assertThat(m.changed(this)).as(m.name()).isTrue();
        }
    }

    @Test
    void everyMutator_withoutExactlyOneScope_isBadRequestAndChangesNothing() throws Exception {
        String[] queries = {
            "",
            "?anyOwner=false",
            "?ownerUuid=" + OWNER + "&anyOwner=true",
            "?ownerUuid=not-a-uuid",
            "?ownerUuid=",
            "?anyOwner=maybe"
        };
        for (Mutator m : Mutator.values()) {
            for (String query : queries) {
                call(m, query)
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error").exists());
                assertThat(m.changed(this)).as("%s %s", m.name(), query).isFalse();
            }
        }
        assertThat(column("target_url")).isEqualTo(URL);
        assertThat(column("secret")).isEqualTo(SECRET);
        assertThat(column("active")).isEqualTo("1");
    }

    @Test
    void anyOwnerFalseWithAnOwner_stillScopesToThatOwner() throws Exception {
        call(Mutator.DELETE_, "?ownerUuid=" + OTHER + "&anyOwner=false")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.affected").value(0));
        assertThat(column("subscription_id")).isNotNull();
    }
}
