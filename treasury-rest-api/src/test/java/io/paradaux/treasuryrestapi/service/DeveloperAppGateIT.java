package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.when;

import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedMariaDb;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

class DeveloperAppGateIT extends EmbeddedDbIT {

    private final UUID player = UUID.randomUUID();

    @Autowired
    private DeveloperAppGate gate;

    @MockitoBean
    private FeatureFlagService flags;

    @BeforeEach
    void roles() {
        sql("INSERT INTO explorer_role_definition (role_key, name) VALUES ('player','Player'), ('tester','Tester')");
        sql("INSERT INTO explorer_group (group_id, name, luckperms_node) VALUES (1, 'testers', 'group.testers')");
    }

    private void sql(String statement) {
        exec(statement, ps -> {});
    }

    private void previewTo(String role) {
        sql("INSERT INTO explorer_role_permission (role_key, permission) VALUES ('" + role + "', 'apps.preview')");
    }

    private void member(String source, String syncedAt) {
        sql("INSERT INTO explorer_group_capability (group_id, capability) VALUES (1, 'tester')");
        exec(
                "INSERT INTO explorer_group_member (group_id, player_uuid_bin, source, synced_at) VALUES (1, ?, '"
                        + source + "', " + syncedAt + ")",
                ps -> ps.setBytes(1, EmbeddedMariaDb.uuidBytes(player)));
    }

    @Test
    void closedWithoutThePermission() {
        previewTo("tester");
        assertThat(gate.isAvailable(player)).isFalse();
        assertThat(gate.isAvailable(null)).isFalse();
        ApiException refused = catchThrowableOfType(ApiException.class, () -> gate.require(player));
        assertThat(refused.getStatus().value()).isEqualTo(404);
        assertThat(refused.getErrorCode()).isEqualTo("FEATURE_DISABLED");
    }

    @Test
    void openToEveryoneWhileTheFlagIsOn() {
        when(flags.isEnabled(DeveloperAppGate.FLAG)).thenReturn(true);
        assertThat(gate.isAvailable(player)).isTrue();
    }

    @Test
    void aDirectRoleCounts() {
        previewTo("tester");
        exec(
                "INSERT INTO explorer_role (player_uuid_bin, role) VALUES (?, 'tester')",
                ps -> ps.setBytes(1, EmbeddedMariaDb.uuidBytes(player)));
        assertThat(gate.isAvailable(player)).isTrue();
        assertThat(gate.isAvailable(UUID.randomUUID())).isFalse();
    }

    @Test
    void thePlayerBaselineCounts() {
        previewTo("player");
        assertThat(gate.isAvailable(player)).isTrue();
    }

    @Test
    void aManualGroupMembershipCounts() {
        previewTo("tester");
        member("manual", "NULL");
        assertThat(gate.isAvailable(player)).isTrue();
    }

    @Test
    void aFreshlySyncedGroupMembershipCounts() {
        previewTo("tester");
        member("luckperms", "CURRENT_TIMESTAMP");
        assertThat(gate.isAvailable(player)).isTrue();
    }

    @Test
    void aStaleGroupMembershipDoesNot() {
        previewTo("tester");
        member("luckperms", "CURRENT_TIMESTAMP - INTERVAL 2 HOUR");
        assertThat(gate.isAvailable(player)).isFalse();
    }
}
