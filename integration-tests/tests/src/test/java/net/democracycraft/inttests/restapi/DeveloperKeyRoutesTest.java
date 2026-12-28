package net.democracycraft.inttests.restapi;

import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.ApiTokens;
import net.democracycraft.inttests.support.DeveloperApps;
import net.democracycraft.inttests.support.ReleaseFlags;
import net.democracycraft.inttests.support.RestApi;
import net.democracycraft.inttests.support.RestApi.Response;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import static net.democracycraft.inttests.support.DeveloperApps.assertBalance;
import static net.democracycraft.inttests.support.DeveloperApps.assertRefused;
import static org.assertj.core.api.Assertions.assertThat;

/** Personal API keys managed through {@code /api/v1/admin/developer/keys}, then used to pay. */
class DeveloperKeyRoutesTest {

    @Test
    void anIssuedKeyPaysReissueReplacesItAndRevokeStopsIt() throws SQLException {
        try (ReleaseFlags.Flag flag = ReleaseFlags.enable(DeveloperApps.FLAG);
             MockPlayer owner = DeveloperApps.player("AIo");
             MockPlayer other = DeveloperApps.player("AIp")) {
            DeveloperApps.awaitRestGate(UUID.randomUUID(), true);
            int to = DeveloperApps.account(other);

            Response issued = DeveloperApps.developer(owner.getUuid(), "POST", "/keys",
                    Map.of("type", "PERSONAL", "label", "live suite"));
            assertThat(issued.status()).as(issued.body()).isEqualTo(200);
            int keyId = issued.json().path("keyId").asInt();
            String first = issued.json().path("token").asText();
            assertThat(ApiTokens.keyById(keyId).ownerUuid()).isEqualTo(owner.getUuid());
            assertThat(ApiTokens.keyById(keyId).accountId()).isEqualTo(DeveloperApps.account(owner));
            assertThat(pay(first, to).status()).isEqualTo(200);
            assertBalance(owner, "9999.00");

            // Someone else cannot manage it.
            assertRefused(DeveloperApps.developer(other.getUuid(), "POST", "/keys/" + keyId + "/reissue", null),
                    403, "FORBIDDEN");
            assertRefused(DeveloperApps.developer(other.getUuid(), "POST", "/keys/" + keyId + "/revoke", null),
                    403, "FORBIDDEN");

            Response reissued = DeveloperApps.developer(owner.getUuid(), "POST", "/keys/" + keyId + "/reissue", null);
            assertThat(reissued.status()).as(reissued.body()).isEqualTo(200);
            String second = reissued.json().path("token").asText();
            assertThat(second).isNotEqualTo(first);
            assertRefused(pay(first, to), 401, "TOKEN_SUPERSEDED");
            assertThat(pay(second, to).status()).isEqualTo(200);
            assertBalance(owner, "9998.00");

            Response revoked = DeveloperApps.developer(owner.getUuid(), "POST", "/keys/" + keyId + "/revoke", null);
            assertThat(revoked.status()).as(revoked.body()).isEqualTo(204);
            assertRefused(pay(second, to), 401, "TOKEN_REVOKED");
            assertThat(ApiTokens.keyById(keyId).revoked()).isTrue();
            assertBalance(owner, "9998.00");
            assertBalance(other, "10002.00");
        }
    }

    private static Response pay(String token, int to) {
        return RestApi.postTransfer(token, "{\"toAccountId\":" + to + ",\"amount\":\"1.00\"}", null);
    }
}
