package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasury.services.WrappedService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import io.paradaux.treasury.testsupport.TestFeatureFlags;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The recap rules against a real MariaDB: edition choice, flag gate, opened_at and the reminder window. */
class WrappedServiceIT extends IntegrationTestBase {

    private static final String RECAP =
            "{\"v\":1,\"screens\":[{\"title\":\"Your recap\",\"lines\":[[{\"t\":\"hello\"}]]}]}";

    private WrappedService wrapped;
    private TestFeatureFlags flags;
    private final UUID player = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        wrapped = injector.getInstance(WrappedService.class);
        flags = injector.getInstance(TestFeatureFlags.class);
        flags.set("treasury.wrapped", true);
    }

    @Test
    void opensTheCurrentEditionAndReturnsItsScreens() throws SQLException {
        insert(player, 2026, RECAP, "CURRENT_TIMESTAMP(3)");

        var edition = wrapped.open(player).orElseThrow();

        assertThat(edition.edition()).isEqualTo(2026);
        assertThat(edition.recap().screens().get(0).title()).isEqualTo("Your recap");
    }

    @Test
    void currentEditionIsTheNewestYearInTheTable() throws SQLException {
        insert(player, 2025, RECAP, "CURRENT_TIMESTAMP(3)");
        insert(player, 2026, RECAP, "CURRENT_TIMESTAMP(3)");

        assertThat(wrapped.open(player).orElseThrow().edition()).isEqualTo(2026);
        // Only the edition read is marked.
        assertThat(isOpened(player, 2026)).isTrue();
        assertThat(isOpened(player, 2025)).isFalse();
    }

    @Test
    void playerWithOnlyAnOlderEditionGetsNothingWhileOthersHaveTheNewOne() throws SQLException {
        insert(player, 2025, RECAP, "CURRENT_TIMESTAMP(3)");
        insert(UUID.randomUUID(), 2026, RECAP, "CURRENT_TIMESTAMP(3)");

        assertThat(wrapped.open(player)).isEmpty();
        assertThat(wrapped.pendingReminder(player)).isEmpty();
        assertThat(isOpened(player, 2025)).isFalse();
    }

    @Test
    void playerWithoutARowGetsNothing() throws SQLException {
        insert(UUID.randomUUID(), 2026, RECAP, "CURRENT_TIMESTAMP(3)");

        assertThat(wrapped.open(player)).isEmpty();
    }

    @Test
    void flagOffReturnsNothingAndLeavesTheRowUntouched() throws SQLException {
        insert(player, 2026, RECAP, "CURRENT_TIMESTAMP(3)");
        flags.set("treasury.wrapped", false);

        assertThat(wrapped.open(player)).isEmpty();
        assertThat(wrapped.pendingReminder(player)).isEmpty();

        assertThat(isOpened(player, 2026)).isFalse();
    }

    @Test
    void openedAtIsSetOnceAndNeverOverwritten() throws SQLException {
        insert(player, 2026, RECAP, "CURRENT_TIMESTAMP(3)");

        wrapped.open(player);
        Timestamp first = openedAt(player, 2026);
        assertThat(first).isNotNull();

        // Move opened_at into the past so a rewrite would be visible.
        execute("UPDATE treasury_wrapped SET opened_at = TIMESTAMP '2026-01-02 03:04:05.678'");
        wrapped.open(player);

        assertThat(openedAt(player, 2026)).isEqualTo(Timestamp.valueOf("2026-01-02 03:04:05.678"));
    }

    @Test
    void unusableRecapIsAbsentAndNotMarkedOpened() throws SQLException {
        insert(player, 2026, "{\"v\":2,\"screens\":[]}", "CURRENT_TIMESTAMP(3)");

        assertThat(wrapped.open(player)).isEmpty();
        assertThat(wrapped.pendingReminder(player)).isEmpty();
        assertThat(isOpened(player, 2026)).isFalse();
    }

    @Test
    void reminderIsDueForAnUnopenedRecapBuiltRecently() throws SQLException {
        insert(player, 2026, RECAP, "CURRENT_TIMESTAMP(3) - INTERVAL 13 DAY");

        assertThat(wrapped.pendingReminder(player)).hasValue(2026);
        // Asking about the reminder does not open the recap.
        assertThat(isOpened(player, 2026)).isFalse();
    }

    @Test
    void reminderStopsOnceTheRecapHasBeenOpened() throws SQLException {
        insert(player, 2026, RECAP, "CURRENT_TIMESTAMP(3)");

        wrapped.open(player);

        assertThat(wrapped.pendingReminder(player)).isEmpty();
    }

    @Test
    void reminderStopsWhenTheRecapWasBuiltMoreThanFourteenDaysAgo() throws SQLException {
        insert(player, 2026, RECAP, "CURRENT_TIMESTAMP(3) - INTERVAL 15 DAY");

        assertThat(wrapped.pendingReminder(player)).isEmpty();
        // The command still works for an old recap.
        assertThat(wrapped.open(player)).isPresent();
    }

    private void insert(UUID uuid, int edition, String recap, String builtAtSql) throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT INTO treasury_wrapped "
                        + "(player_uuid_bin, edition, account_id, facts, recap, built_at) "
                        + "VALUES (?, ?, 1, '{}', ?, " + builtAtSql + ")")) {
            ps.setBytes(1, bytes(uuid));
            ps.setInt(2, edition);
            ps.setString(3, recap);
            ps.executeUpdate();
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.executeUpdate();
        }
    }

    private Timestamp openedAt(UUID uuid, int edition) throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT opened_at FROM treasury_wrapped WHERE player_uuid_bin = ? AND edition = ?")) {
            ps.setBytes(1, bytes(uuid));
            ps.setInt(2, edition);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getTimestamp(1);
            }
        }
    }

    private boolean isOpened(UUID uuid, int edition) throws SQLException {
        return openedAt(uuid, edition) != null;
    }

    private static byte[] bytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }
}
