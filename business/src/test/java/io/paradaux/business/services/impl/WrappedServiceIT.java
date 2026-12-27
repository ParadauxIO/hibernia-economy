package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmRole;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.mappers.FirmRoleMapper;
import io.paradaux.business.mappers.FirmStaffMapper;
import io.paradaux.business.mappers.WrappedMapper;
import io.paradaux.business.services.WrappedService;
import io.paradaux.business.testsupport.IntegrationTestBase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The firm recap rules against a real MariaDB: edition choice, who may read a firm's recap, the
 * flag gate, the once-only opened row per reader and the reminder window.
 */
class WrappedServiceIT extends IntegrationTestBase {

    private static final String RECAP =
            "{\"v\":1,\"screens\":[{\"title\":\"Acme year\",\"lines\":[[{\"t\":\"hello\"}]]}]}";
    private static final String NOW = "CURRENT_TIMESTAMP(3)";

    private final AtomicBoolean flag = new AtomicBoolean(true);
    private final UUID proprietor = UUID.randomUUID();
    private final UUID employee = UUID.randomUUID();
    private final UUID stranger = UUID.randomUUID();
    private WrappedService wrapped;
    private FirmStaffMapper staff;
    private FirmMapper firms;
    private int firmId;

    @BeforeEach
    void setUp() {
        wrapped = new WrappedServiceImpl(
                mapper(WrappedMapper.class), key -> "business.wrapped".equals(key) && flag.get());
        staff = mapper(FirmStaffMapper.class);
        firms = mapper(FirmMapper.class);
        firmId = firm("Acme", proprietor);
        mapper(FirmRoleMapper.class).insertRole(new FirmRole(firmId, "Worker", 5));
        staff.insertEmployment(firmId, employee.toString(), "Worker", proprietor.toString());
    }

    private int firm(String name, UUID owner) {
        Firm f = new Firm();
        f.setDisplayName(name);
        f.setProprietorUuid(owner.toString());
        firms.createFirm(f);
        return f.getFirmId();
    }

    @Test
    void theProprietorOpensTheCurrentEditionEvenWithoutAnEmployeeRow() throws SQLException {
        insert(firmId, 2026, RECAP, NOW);

        var recap = wrapped.open(proprietor, firmId).orElseThrow();

        assertThat(recap.firmName()).isEqualTo("Acme");
        assertThat(recap.edition().edition()).isEqualTo(2026);
        assertThat(recap.edition().recap().screens().get(0).title()).isEqualTo("Acme year");
    }

    @Test
    void aCurrentEmployeeOpensItAndAFormerEmployeeDoesNot() throws SQLException {
        insert(firmId, 2026, RECAP, NOW);
        assertThat(wrapped.open(employee, firmId)).isPresent();

        staff.endCurrentEmployment(firmId, employee.toString(), proprietor.toString());

        assertThat(wrapped.open(employee, firmId)).isEmpty();
        assertThat(wrapped.available(employee)).isEmpty();
        assertThat(wrapped.pendingReminders(employee)).isEmpty();
    }

    @Test
    void aStrangerGetsExactlyWhatAFirmWithoutARecapGives() throws SQLException {
        int bare = firm("Bare", proprietor);
        insert(firmId, 2026, RECAP, NOW);

        assertThat(wrapped.open(stranger, firmId)).isEmpty();
        assertThat(wrapped.open(proprietor, bare)).isEmpty();
        assertThat(wrapped.available(stranger)).isEmpty();
        assertThat(wrapped.pendingReminders(stranger)).isEmpty();
        assertThat(openedRows()).isZero();
    }

    @Test
    void currentEditionIsTheNewestYearInTheTable() throws SQLException {
        insert(firmId, 2025, RECAP, NOW);
        insert(firmId, 2026, RECAP, NOW);

        assertThat(wrapped.open(proprietor, firmId).orElseThrow().edition().edition())
                .isEqualTo(2026);
        assertThat(isOpened(firmId, 2026, proprietor)).isTrue();
        assertThat(isOpened(firmId, 2025, proprietor)).isFalse();
    }

    @Test
    void aFirmWithOnlyAnOlderEditionGetsNothingWhileAnotherFirmHasTheNewOne() throws SQLException {
        int other = firm("Other", UUID.randomUUID());
        insert(firmId, 2025, RECAP, NOW);
        insert(other, 2026, RECAP, NOW);

        assertThat(wrapped.open(proprietor, firmId)).isEmpty();
        assertThat(wrapped.available(proprietor)).isEmpty();
        assertThat(wrapped.pendingReminders(proprietor)).isEmpty();
        assertThat(openedRows()).isZero();
    }

    @Test
    void flagOffReturnsNothingAndWritesNothing() throws SQLException {
        insert(firmId, 2026, RECAP, NOW);
        flag.set(false);

        assertThat(wrapped.open(proprietor, firmId)).isEmpty();
        assertThat(wrapped.available(proprietor)).isEmpty();
        assertThat(wrapped.pendingReminders(proprietor)).isEmpty();
        assertThat(openedRows()).isZero();
    }

    @Test
    void eachReaderHasTheirOwnOpenedRowAndItIsWrittenOnce() throws SQLException {
        insert(firmId, 2026, RECAP, NOW);

        wrapped.open(proprietor, firmId);
        long first = openedAtMillis(firmId, 2026, proprietor);
        execute("UPDATE business_wrapped_opened SET opened_at = TIMESTAMP '2026-01-02 03:04:05.678'");
        wrapped.open(proprietor, firmId);

        assertThat(openedRows()).isEqualTo(1);
        assertThat(openedAtMillis(firmId, 2026, proprietor)).isNotEqualTo(first);
        assertThat(java.sql.Timestamp.valueOf("2026-01-02 03:04:05.678").getTime())
                .isEqualTo(openedAtMillis(firmId, 2026, proprietor));
        // The proprietor having opened it does not open it for a colleague.
        assertThat(isOpened(firmId, 2026, employee)).isFalse();
        assertThat(wrapped.pendingReminders(employee)).hasSize(1);
        assertThat(wrapped.pendingReminders(proprietor)).isEmpty();
    }

    @Test
    void unusableRecapIsAbsentAndNotMarkedOpened() throws SQLException {
        insert(firmId, 2026, "{\"v\":2,\"screens\":[]}", NOW);

        assertThat(wrapped.open(proprietor, firmId)).isEmpty();
        assertThat(wrapped.available(proprietor)).isEmpty();
        assertThat(wrapped.pendingReminders(proprietor)).isEmpty();
        assertThat(openedRows()).isZero();
    }

    @Test
    void reminderIsDueForAnUnopenedRecapBuiltRecentlyAndDoesNotOpenIt() throws SQLException {
        insert(firmId, 2026, RECAP, "CURRENT_TIMESTAMP(3) - INTERVAL 13 DAY");

        assertThat(wrapped.pendingReminders(proprietor)).extracting("firmId").containsExactly(firmId);
        assertThat(wrapped.pendingReminders(employee)).hasSize(1);
        assertThat(openedRows()).isZero();
    }

    @Test
    void reminderStopsWhenTheRecapWasBuiltMoreThanFourteenDaysAgoButTheCommandStillWorks() throws SQLException {
        insert(firmId, 2026, RECAP, "CURRENT_TIMESTAMP(3) - INTERVAL 15 DAY");

        assertThat(wrapped.pendingReminders(proprietor)).isEmpty();
        assertThat(wrapped.available(proprietor)).hasSize(1);
        assertThat(wrapped.open(proprietor, firmId)).isPresent();
    }

    @Test
    void aPlayerInTwoFirmsSeesBothByNameAndOnlyTheOnesWithARecap() throws SQLException {
        int zed = firm("Zed", UUID.randomUUID());
        mapper(FirmRoleMapper.class).insertRole(new FirmRole(zed, "Worker", 5));
        staff.insertEmployment(zed, proprietor.toString(), "Worker", employee.toString());
        int bare = firm("Bare", proprietor);
        insert(firmId, 2026, RECAP, NOW);
        insert(zed, 2026, RECAP, NOW);

        assertThat(wrapped.available(proprietor)).extracting("firmName").containsExactly("Acme", "Zed");
        assertThat(wrapped.pendingReminders(proprietor)).hasSize(2);
        assertThat(wrapped.open(proprietor, bare)).isEmpty();
    }

    @Test
    void aDisbandedFirmHasNoRecapToOpen() throws SQLException {
        insert(firmId, 2026, RECAP, NOW);
        execute("UPDATE firm SET is_archived = 1 WHERE firm_id = " + firmId);

        assertThat(wrapped.open(proprietor, firmId)).isEmpty();
        assertThat(wrapped.available(proprietor)).isEmpty();
    }

    private void insert(int firm, int edition, String recap, String builtAtSql) throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT INTO business_wrapped "
                        + "(firm_id, edition, facts, recap, built_at) VALUES (?, ?, '{}', ?, " + builtAtSql + ")")) {
            ps.setInt(1, firm);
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

    private int openedRows() throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM business_wrapped_opened");
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private long openedAtMillis(int firm, int edition, UUID player) throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT opened_at FROM business_wrapped_opened "
                        + "WHERE firm_id = ? AND edition = ? AND player_uuid_bin = uuid_to_bin(?)")) {
            ps.setInt(1, firm);
            ps.setInt(2, edition);
            ps.setString(3, player.toString());
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getTimestamp(1).getTime();
            }
        }
    }

    private boolean isOpened(int firm, int edition, UUID player) throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM business_wrapped_opened "
                        + "WHERE firm_id = ? AND edition = ? AND player_uuid_bin = uuid_to_bin(?)")) {
            ps.setInt(1, firm);
            ps.setInt(2, edition);
            ps.setString(3, player.toString());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1) > 0;
            }
        }
    }
}
