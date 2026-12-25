package io.paradaux.treasury.mappers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.paradaux.common.NameReservationErrors;
import io.paradaux.hibernia.testsupport.db.SkipLedgerInvariants;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * V69 (PAR-501): the shared namespace for player, firm and government account names,
 * driven through plain SQL writers the way the plugins, the REST API and an operator
 * at a SQL prompt reach it.
 *
 * <p>The first group is the merge-safety contract: with the flags as the migration
 * leaves them, no write behaves differently. The harness restores {@code feature_flags}
 * before every test, so each test starts with both flags off.
 */
@SkipLedgerInvariants("Name fixtures write no ledger rows")
class NameClaimsIT extends IntegrationTestBase {

    private static final String RECORD = "economy.name_claims";
    private static final String ENFORCE = "economy.name_namespace";

    /** Player UUIDs, as HEX(player_uuid_bin). */
    private static final String ALEX = "A1E00000000040008000000000000001";

    private static final String BLAKE = "B1A00000000040008000000000000002";
    private static final String OWNER = "0E000000000040008000000000000003";

    @Nested
    class WithTheFlagsOff {

        @Test
        void clashingWritesOfEveryKindSucceedAndNothingIsRecorded() throws Exception {
            player(ALEX, "Tilly");
            firm(1, "tilly");
            government(1, "TILLY");
            government(2, "Tilly");
            sql("UPDATE firm SET display_name = 'Marlow' WHERE firm_id = 1");
            player(BLAKE, "marlow");
            sql("UPDATE economy_players SET current_name = 'Tilly2' WHERE player_uuid_bin = UNHEX('" + ALEX + "')");
            sql("UPDATE economy_players SET current_name = 'TILLY' WHERE player_uuid_bin = UNHEX('" + ALEX + "')");
            sql("UPDATE accounts SET display_name = 'marlow' WHERE account_id = 2");
            sql("UPDATE firm SET is_archived = 1 WHERE firm_id = 1");
            sql("UPDATE firm SET name_released = 1 WHERE firm_id = 1");
            sql("UPDATE firm SET is_archived = 0, name_released = 0 WHERE firm_id = 1");
            // A wallet whose label is its owner's name changes owner (what broke under V41).
            account(3, "PERSONAL", OWNER, "Tilly");
            sql("UPDATE accounts SET owner_uuid_bin = UNHEX('" + BLAKE
                    + "'), display_name = 'marlow' WHERE account_id = 3");
            sql("DELETE FROM accounts WHERE account_id = 2");
            sql("DELETE FROM firm WHERE firm_id = 1");
            sql("DELETE FROM economy_players WHERE player_uuid_bin = UNHEX('" + BLAKE + "')");

            assertThat(number("SELECT COUNT(*) FROM name_claims")).isZero();
            assertThat(number("SELECT COUNT(*) FROM name_claim_events")).isZero();
            assertThat(text("SELECT current_name FROM economy_players WHERE player_uuid_bin = UNHEX('" + ALEX + "')"))
                    .isEqualTo("TILLY");
            assertThat(text("SELECT display_name FROM accounts WHERE account_id = 1"))
                    .isEqualTo("TILLY");
        }

        @Test
        void theEnforcementFlagAloneDoesNothing() throws Exception {
            flag(ENFORCE, true);
            player(ALEX, "Tilly");
            firm(1, "Tilly");
            government(1, "Tilly");
            sql("UPDATE firm SET display_name = 'Marlow' WHERE firm_id = 1");
            sql("UPDATE firm SET display_name = 'Tilly' WHERE firm_id = 1");

            assertThat(number("SELECT COUNT(*) FROM name_claims")).isZero();
            assertThat(number("SELECT COUNT(*) FROM name_claim_events")).isZero();
        }

        /**
         * A backup restored without its routines, or a table dropped by hand, must not stop
         * a player joining or a firm being created while the feature is off.
         */
        @Test
        void nameWritesDoNotDependOnTheProceduresOrTheClaimTables() throws Exception {
            try {
                sql("DROP PROCEDURE name_claim_take");
                sql("DROP PROCEDURE name_claim_drop");
                sql("RENAME TABLE name_claims TO name_claims_away, name_claim_events TO name_claim_events_away");

                player(ALEX, "Tilly");
                firm(1, "Tilly");
                government(1, "Tilly");
                sql("UPDATE economy_players SET current_name = 'Marlow' WHERE player_uuid_bin = UNHEX('" + ALEX + "')");
                sql("UPDATE firm SET display_name = 'Marlow' WHERE firm_id = 1");
                sql("UPDATE accounts SET display_name = 'Marlow' WHERE account_id = 1");
                sql("DELETE FROM firm WHERE firm_id = 1");
            } finally {
                sqlQuietly("RENAME TABLE name_claims_away TO name_claims");
                sqlQuietly("RENAME TABLE name_claim_events_away TO name_claim_events");
                // The script is written to be run again: it is how an operator puts the routines back.
                rerunMigration();
            }

            assertThat(number("SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = DATABASE()"
                            + " AND ROUTINE_NAME IN ('name_claim_take', 'name_claim_drop')"))
                    .isEqualTo(2);
            assertThat(number("SELECT COUNT(*) FROM feature_flags WHERE name IN ('" + RECORD + "', '" + ENFORCE
                            + "') AND enabled = 0"))
                    .isEqualTo(2);
            flag(RECORD, true);
            firm(2, "Quill");
            assertThat(claim("Quill")).isEqualTo("FIRM:2");
        }
    }

    @Nested
    class Recording {

        @Test
        void recordsWhoHoldsEachNewNameAndNothingOutsideTheNamespace() throws Exception {
            flag(RECORD, true);
            player(ALEX, "Tilly");
            firm(1, "Marlow");
            government(1, "Treasury Board");
            // Not names in the namespace.
            account(2, "PERSONAL", ALEX, "Wallet");
            account(3, "BUSINESS", OWNER, "Marlow Corporate Account");
            sql("INSERT INTO accounts (account_id, account_type, owner_uuid_bin, display_name, system_plugin_key)"
                    + " VALUES (4, 'SYSTEM', UNHEX('" + OWNER + "'), 'Plugin Wallet', 'nameclaims')");
            account(5, "GOVERNMENT", OWNER, null);
            government(6, "   ");
            player(BLAKE, BLAKE); // a placeholder: the name is the player's own UUID
            sql("INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin, is_archived, name_released)"
                    + " VALUES (2, 'Released', UNHEX('" + OWNER + "'), 1, 1)");

            assertThat(claims())
                    .containsExactly("Marlow=FIRM:1", "Tilly=PLAYER:" + ALEX, "Treasury Board=GOVERNMENT:1");
            assertThat(events()).isEmpty();
        }

        @Test
        void writesThatDoNotChangeANameRecordNothing() throws Exception {
            // Written before recording started, so nothing holds a claim yet.
            player(ALEX, "Tilly");
            firm(1, "Marlow");
            government(1, "Treasury Board");
            flag(RECORD, true);

            sql("UPDATE economy_players SET last_login_epoch = 42, last_seen = NOW() + INTERVAL 1 MINUTE");
            sql("UPDATE economy_players SET current_name = 'TILLY'"); // same name to the database
            sql("UPDATE firm SET hq_region = 'spawn', is_archived = 1 WHERE firm_id = 1");
            sql("UPDATE firm SET display_name = 'marlow ' WHERE firm_id = 1");
            sql("UPDATE accounts SET owner_uuid_bin = UNHEX('" + BLAKE + "'), is_archived = 1 WHERE account_id = 1");

            assertThat(claims()).isEmpty();
            assertThat(events()).isEmpty();
        }

        @ParameterizedTest(name = "{0} asks for a name a {1} holds (holder recorded: {2})")
        @CsvSource({
            "FIRM,PLAYER,true", "FIRM,PLAYER,false", "FIRM,GOVERNMENT,true", "FIRM,GOVERNMENT,false",
            "GOVERNMENT,PLAYER,true", "GOVERNMENT,PLAYER,false", "GOVERNMENT,FIRM,true", "GOVERNMENT,FIRM,false",
            "GOVERNMENT,GOVERNMENT,true", "GOVERNMENT,GOVERNMENT,false"
        })
        void logsWhatWouldBeRefusedAndRefusesNothing(String claimant, String holder, boolean holderRecorded)
                throws Exception {
            if (holderRecorded) flag(RECORD, true);
            String held = create(holder, 1, ALEX, "Tilly");
            flag(RECORD, true);

            String asked = create(claimant, 2, BLAKE, "tilly");

            assertThat(holdersOf("tilly")).containsExactlyInAnyOrder(held, asked);
            assertThat(claims()).hasSize(1);
            assertThat(claim("tilly")).isEqualTo(held);
            assertThat(events()).containsExactly("tilly WOULD_REFUSE " + asked + " <- " + held);

            // The claimant letting go of the name leaves the holder's claim alone.
            sql(rename(claimant, 2, "Elsewhere"));
            assertThat(claim("tilly")).isEqualTo(held);
            assertThat(claim("Elsewhere")).isEqualTo(asked);
        }

        @ParameterizedTest(name = "holder recorded: {0}, enforcing: {1}")
        @CsvSource({"true,false", "false,false", "true,true", "false,true"})
        void aPlayerTakesTheirNameFromAFirm(boolean holderRecorded, boolean enforcing) throws Exception {
            if (holderRecorded) flag(RECORD, true);
            firm(1, "Tilly");
            flag(RECORD, true);
            flag(ENFORCE, enforcing);

            player(ALEX, "tilly");

            assertThat(holdersOf("tilly")).containsExactlyInAnyOrder("FIRM:1", "PLAYER:" + ALEX);
            assertThat(claims()).hasSize(1);
            assertThat(claim("tilly")).isEqualTo("PLAYER:" + ALEX);
            assertThat(events()).containsExactly("tilly DISPLACED PLAYER:" + ALEX + " <- FIRM:1");
        }

        @ParameterizedTest(name = "holder recorded: {0}, enforcing: {1}")
        @CsvSource({"true,false", "false,false", "true,true", "false,true"})
        void aGovernmentAccountKeepsItsNameAgainstAPlayer(boolean holderRecorded, boolean enforcing) throws Exception {
            if (holderRecorded) flag(RECORD, true);
            government(1, "Sheriff");
            flag(RECORD, true);
            flag(ENFORCE, enforcing);

            player(ALEX, "sheriff");
            // The player renaming to it is the same question as arriving with it.
            player(BLAKE, "Deputy");
            sql("UPDATE economy_players SET current_name = 'SHERIFF2' WHERE player_uuid_bin = UNHEX('" + ALEX + "')");
            sql("UPDATE economy_players SET current_name = 'Sheriff' WHERE player_uuid_bin = UNHEX('" + BLAKE + "')");

            assertThat(claim("Sheriff")).isEqualTo("GOVERNMENT:1");
            assertThat(events())
                    .containsExactly(
                            "sheriff KEPT PLAYER:" + ALEX + " <- GOVERNMENT:1",
                            "Sheriff KEPT PLAYER:" + BLAKE + " <- GOVERNMENT:1");
        }

        @Test
        void aRenameMovesTheClaimAndASpellingChangeKeepsIt() throws Exception {
            flag(RECORD, true);
            player(ALEX, "Tilly");
            firm(1, "Marlow");
            government(1, "Customs");

            sql("UPDATE economy_players SET current_name = 'Tilly_2' WHERE player_uuid_bin = UNHEX('" + ALEX + "')");
            sql("UPDATE firm SET display_name = 'Marlow-Firm' WHERE firm_id = 1");
            sql("UPDATE accounts SET display_name = 'Customs Office' WHERE account_id = 1");
            assertThat(claims())
                    .containsExactly("Customs Office=GOVERNMENT:1", "Marlow-Firm=FIRM:1", "Tilly_2=PLAYER:" + ALEX);

            sql("UPDATE economy_players SET current_name = 'TILLY_2' WHERE player_uuid_bin = UNHEX('" + ALEX + "')");
            sql("UPDATE firm SET display_name = 'marlow-firm ' WHERE firm_id = 1");
            sql("UPDATE accounts SET display_name = 'CUSTOMS OFFICE' WHERE account_id = 1");
            assertThat(claims())
                    .containsExactly("Customs Office=GOVERNMENT:1", "Marlow-Firm=FIRM:1", "Tilly_2=PLAYER:" + ALEX);
            assertThat(events()).isEmpty();
        }

        @Test
        void aNameIsFreedByReleaseDeletionOrLeavingTheNamespace() throws Exception {
            flag(RECORD, true);
            flag(ENFORCE, true);
            firm(1, "Quill");
            sql("UPDATE firm SET is_archived = 1 WHERE firm_id = 1");
            assertThat(claim("Quill"))
                    .as("a disbanded firm keeps its name reserved")
                    .isEqualTo("FIRM:1");
            sql("UPDATE firm SET name_released = 1 WHERE firm_id = 1");
            assertThat(claim("Quill")).isNull();

            government(1, "Quill");
            assertThat(claim("Quill")).isEqualTo("GOVERNMENT:1");
            sql("UPDATE accounts SET is_archived = 1 WHERE account_id = 1");
            assertThat(claim("Quill"))
                    .as("an archived government account keeps its name")
                    .isEqualTo("GOVERNMENT:1");
            sql("DELETE FROM accounts WHERE account_id = 1");
            assertThat(claim("Quill")).isNull();

            player(ALEX, "Quill");
            sql("DELETE FROM economy_players WHERE player_uuid_bin = UNHEX('" + ALEX + "')");
            firm(2, "Quill");
            sql("DELETE FROM firm WHERE firm_id = 2");
            assertThat(claims()).isEmpty();
            assertThat(events()).isEmpty();
        }

        @Test
        void aClaimLeftBehindWhileRecordingWasOffIsTakenOver() throws Exception {
            flag(RECORD, true);
            firm(1, "Quill");
            firm(2, "Vale");
            player(ALEX, "Rook");
            player(BLAKE, "Wren");
            government(1, "Parks");
            government(2, "Docks");
            flag(RECORD, false);
            sql("UPDATE firm SET display_name = CONCAT(display_name, '-Firm')");
            sql("UPDATE economy_players SET current_name = CONCAT(current_name, '_2')");
            sql("UPDATE accounts SET display_name = CONCAT(display_name, ' Dept')");
            assertThat(claims())
                    .containsExactly(
                            "Docks=GOVERNMENT:2",
                            "Parks=GOVERNMENT:1",
                            "Quill=FIRM:1",
                            "Rook=PLAYER:" + ALEX,
                            "Vale=FIRM:2",
                            "Wren=PLAYER:" + BLAKE);

            flag(RECORD, true);
            flag(ENFORCE, true);
            // Each stale claim goes to a new holder: three of another kind, then three of the same kind.
            government(3, "quill");
            firm(3, "ROOK");
            firm(4, "parks");
            firm(5, "vale");
            player(OWNER, "WREN");
            government(4, "docks");

            assertThat(claims())
                    .containsExactly(
                            "Docks=GOVERNMENT:4",
                            "Parks=FIRM:4",
                            "Quill=GOVERNMENT:3",
                            "Rook=FIRM:3",
                            "Vale=FIRM:5",
                            "Wren=PLAYER:" + OWNER);
            assertThat(events()).isEmpty();
        }

        /**
         * The claim and its log entry are written inside the caller's statement. MyBatis reads the new
         * firm or account id from that statement, so it has to stay the caller's own.
         */
        @Test
        void theCallersGeneratedKeyAndRowCountAreItsOwn() throws Exception {
            flag(RECORD, true);
            player(ALEX, "Tilly");
            government(5000, "Harbour"); // the next account id is far from the next event id
            try (Connection c = dataSource.getConnection();
                    Statement st = c.createStatement()) {
                int inserted = st.executeUpdate(
                        "INSERT INTO accounts (account_type, owner_uuid_bin, display_name) VALUES ('GOVERNMENT', UNHEX('"
                                + OWNER + "'), 'tilly')",
                        Statement.RETURN_GENERATED_KEYS);
                long generatedKey;
                try (var keys = st.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    generatedKey = keys.getLong(1);
                }
                long lastInsertId;
                try (var rs = st.executeQuery("SELECT LAST_INSERT_ID()")) {
                    rs.next();
                    lastInsertId = rs.getLong(1);
                }
                long accountId = number("SELECT account_id FROM accounts WHERE display_name = 'tilly'");
                int renamed = st.executeUpdate(
                        "UPDATE accounts SET display_name = 'Tilly Board' WHERE account_id = " + accountId);

                assertThat(accountId).isGreaterThan(5000);
                assertThat(number("SELECT MAX(event_id) FROM name_claim_events"))
                        .isLessThan(5000);
                assertThat(inserted).isEqualTo(1);
                assertThat(generatedKey).isEqualTo(accountId);
                assertThat(lastInsertId).isEqualTo(accountId);
                assertThat(renamed).isEqualTo(1);
                assertThat(events())
                        .containsExactly("tilly WOULD_REFUSE GOVERNMENT:" + accountId + " <- PLAYER:" + ALEX);
                assertThat(claim("Tilly Board")).isEqualTo("GOVERNMENT:" + accountId);
            }
        }

        /** Record mode has to survive the worst data there is, which is what it will meet in production. */
        @Test
        void theDirtyDataSeedLoadsWithRecordingOn() throws Exception {
            flag(RECORD, true);
            for (String statement : statements(Files.readString(seedPath(), StandardCharsets.UTF_8))) sql(statement);

            assertThat(number("SELECT COUNT(*) FROM firm")).isEqualTo(12);
            assertThat(number("SELECT COUNT(*) FROM economy_players")).isEqualTo(13);
            assertThat(number("SELECT COUNT(*) FROM name_claim_events")).isPositive();
            // One claim per name, and every claim names a row that still holds it.
            assertThat(number("SELECT COUNT(*) FROM name_claims c WHERE NOT ("
                            + " (c.holder_kind = 'PLAYER' AND EXISTS (SELECT 1 FROM economy_players p"
                            + "   WHERE HEX(p.player_uuid_bin) = c.holder_ref AND p.current_name = c.name_key))"
                            + " OR (c.holder_kind = 'FIRM' AND EXISTS (SELECT 1 FROM firm f"
                            + "   WHERE f.firm_id = c.holder_ref AND f.reserved_display_name = c.name_key))"
                            + " OR (c.holder_kind = 'GOVERNMENT' AND EXISTS (SELECT 1 FROM accounts a"
                            + "   WHERE a.account_id = c.holder_ref AND a.account_type = 'GOVERNMENT'"
                            + "     AND a.display_name = c.name_key)))"))
                    .isZero();
        }
    }

    @Nested
    class Enforcing {

        @ParameterizedTest(name = "{0} asks for a name a {1} holds (holder recorded: {2})")
        @CsvSource({
            "FIRM,PLAYER,true", "FIRM,PLAYER,false", "FIRM,GOVERNMENT,true", "FIRM,GOVERNMENT,false",
            "GOVERNMENT,PLAYER,true", "GOVERNMENT,PLAYER,false", "GOVERNMENT,FIRM,true", "GOVERNMENT,FIRM,false",
            "GOVERNMENT,GOVERNMENT,true", "GOVERNMENT,GOVERNMENT,false"
        })
        void refusesAFirmOrGovernmentAccountThatTakesAHeldName(String claimant, String holder, boolean holderRecorded)
                throws Exception {
            if (holderRecorded) flag(RECORD, true);
            String held = create(holder, 1, ALEX, "Tilly");
            flag(RECORD, true);
            flag(ENFORCE, true);

            assertRefused(() -> create(claimant, 2, BLAKE, "tilly"), held);
            // Renaming to it is the same question as being created with it.
            String other = create(claimant, 3, BLAKE, "Marlow");
            assertRefused(() -> sql(rename(claimant, 3, "TILLY")), held);

            assertThat(holdersOf("tilly")).containsExactly(held);
            assertThat(holdersOf("Marlow")).containsExactly(other);
            assertThat(claim("Marlow"))
                    .as("the refused rename kept its old claim")
                    .isEqualTo(other);
            if (holderRecorded) assertThat(claim("Tilly")).isEqualTo(held);
            assertThat(events()).isEmpty();
        }

        @Test
        void comparesNamesTheWayTheTablesDo() throws Exception {
            flag(RECORD, true);
            flag(ENFORCE, true);
            player(ALEX, "Zoe");
            government(1, "Café");
            player(BLAKE, ".Bedrock");

            assertRefused(() -> firm(1, "ZOE"), "PLAYER:" + ALEX);
            assertRefused(() -> firm(1, "Zoë"), "PLAYER:" + ALEX);
            assertRefused(() -> firm(1, "zoe  "), "PLAYER:" + ALEX);
            assertRefused(() -> firm(1, "cafe"), "GOVERNMENT:1");
            // A leading space, punctuation and a Bedrock prefix all make a different name.
            firm(2, " Zoe");
            firm(3, "Zo-e");
            firm(4, "Bedrock");
            firm(5, "Cafe Bar");
            assertThat(number("SELECT COUNT(*) FROM firm")).isEqualTo(4);
        }

        @Test
        void neverStopsAHolderThatAlreadySharesAName() throws Exception {
            player(ALEX, "Tilly");
            firm(1, "Tilly");
            government(1, "Tilly");
            flag(RECORD, true);
            flag(ENFORCE, true);

            sql("UPDATE economy_players SET last_login_epoch = 42 WHERE player_uuid_bin = UNHEX('" + ALEX + "')");
            sql("UPDATE firm SET hq_region = 'spawn', discord_url = 'https://discord.gg/abc' WHERE firm_id = 1");
            sql("UPDATE accounts SET owner_uuid_bin = UNHEX('" + BLAKE
                    + "'), allow_overdraft = 1 WHERE account_id = 1");
            sql("UPDATE firm SET display_name = 'TILLY' WHERE firm_id = 1");
            sql("UPDATE firm SET is_archived = 1 WHERE firm_id = 1");
            sql("UPDATE firm SET is_archived = 0 WHERE firm_id = 1");
            // The fix itself: the firm moves to a free name.
            sql("UPDATE firm SET display_name = 'Tilly-Firm' WHERE firm_id = 1");

            assertThat(text("SELECT display_name FROM firm WHERE firm_id = 1")).isEqualTo("Tilly-Firm");
            assertThat(events()).isEmpty();
            // Taking the shared name back is gaining a held name.
            assertRefused(() -> sql("UPDATE firm SET display_name = 'Tilly' WHERE firm_id = 1"), "PLAYER:" + ALEX);
        }

        @Test
        void aRefusedWriteLeavesNothingBehindInItsTransaction() throws Exception {
            flag(RECORD, true);
            flag(ENFORCE, true);
            player(ALEX, "Tilly");
            try (Connection c = dataSource.getConnection();
                    Statement st = c.createStatement()) {
                c.setAutoCommit(false);
                st.executeUpdate(insertFirm(1, "Quill"));
                assertThatThrownBy(() -> st.executeUpdate(insertFirm(2, "Tilly")))
                        .isInstanceOf(SQLException.class);
                st.executeUpdate(insertFirm(3, "Rook"));
                c.rollback();
            }
            assertThat(number("SELECT COUNT(*) FROM firm")).isZero();
            assertThat(claims()).containsExactly("Tilly=PLAYER:" + ALEX);
        }

        /**
         * A transaction that read before it wrote works from a snapshot older than the
         * holder's commit. The check has to see the committed holder anyway.
         */
        @Test
        void aWriterWithAnOlderSnapshotStillMeetsTheCommittedHolder() throws Exception {
            flag(RECORD, true);
            flag(ENFORCE, true);
            try (Connection late = dataSource.getConnection();
                    Statement st = late.createStatement()) {
                late.setAutoCommit(false);
                late.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                try (var rs = st.executeQuery("SELECT COUNT(*) FROM firm")) {
                    rs.next();
                }
                government(1, "Quill"); // commits on another connection, after the snapshot

                assertThatThrownBy(() -> st.executeUpdate(insertFirm(1, "Quill")))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("GLOBAL_NAME_CONFLICT: name held by GOVERNMENT 1");
                late.rollback();
            }
            assertThat(holdersOf("Quill")).containsExactly("GOVERNMENT:1");
        }

        @ParameterizedTest(name = "{0} against {1}")
        @CsvSource({"FIRM,GOVERNMENT", "GOVERNMENT,GOVERNMENT", "FIRM,PLAYER", "GOVERNMENT,PLAYER"})
        void twoWritersRacingForOneNameNeverBothKeepItUnnoticed(String first, String second) throws Exception {
            flag(RECORD, true);
            flag(ENFORCE, true);
            int rounds = 20;
            try (var pool = Executors.newFixedThreadPool(2)) {
                for (int round = 0; round < rounds; round++) {
                    String name = "Race" + round;
                    String a = insert(first, 100 + round, uuid(0xA000 + round), name);
                    String b = insert(second, 200 + round, uuid(0xB000 + round), name.toUpperCase(Locale.ROOT));
                    var ready = new CountDownLatch(2);
                    var go = new CountDownLatch(1);
                    var one = pool.submit(() -> race(a, ready, go));
                    var two = pool.submit(() -> race(b, ready, go));
                    assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                    go.countDown();
                    int written = one.get(20, TimeUnit.SECONDS) + two.get(20, TimeUnit.SECONDS);

                    List<String> holders = holdersOf(name);
                    assertThat(holders).as("holders of %s", name).hasSize(written);
                    if (second.equals("PLAYER")) {
                        // The player always gets the name. A firm that got in first is logged as displaced;
                        // a government account that got in first keeps the name and that is logged too.
                        assertThat(holders).anyMatch(h -> h.startsWith("PLAYER:"));
                        if (written == 2) {
                            assertThat(number("SELECT COUNT(*) FROM name_claim_events WHERE name_key = '" + name + "'"))
                                    .as("both hold %s, so it must have been logged", name)
                                    .isEqualTo(1);
                        }
                    } else {
                        assertThat(written).as("writers of %s", name).isEqualTo(1);
                    }
                    assertThat(number("SELECT COUNT(*) FROM name_claims WHERE name_key = '" + name + "'"))
                            .isEqualTo(1);
                }
            }
        }

        /**
         * Business creates a firm and, before committing, has Treasury create the firm's
         * account in another transaction. A claim must not lock more than its own name.
         */
        @Test
        void anUncommittedClaimBlocksOnlyItsOwnName() throws Exception {
            firm(1, "Unrecorded"); // no claim, so its rename below finds nothing to delete
            flag(RECORD, true);
            flag(ENFORCE, true);
            try (Connection outer = dataSource.getConnection();
                    Statement held = outer.createStatement()) {
                outer.setAutoCommit(false);
                held.executeUpdate(insertFirm(2, "Mmm"));
                held.executeUpdate("UPDATE firm SET display_name = 'Mmo' WHERE firm_id = 1");
                try (Connection inner = dataSource.getConnection();
                        Statement st = inner.createStatement()) {
                    st.execute("SET innodb_lock_wait_timeout = 2");
                    st.executeUpdate(insert("BUSINESS", 10, OWNER, "Mmm Corporate Account"));
                    st.executeUpdate(insert("GOVERNMENT", 11, OWNER, "Mmn")); // sorts between the two held names
                    st.executeUpdate(insert("GOVERNMENT", 12, OWNER, "Aaa"));
                    st.executeUpdate(insert("GOVERNMENT", 13, OWNER, "Zzz"));
                    st.executeUpdate(insert("PLAYER", 0, ALEX, "Mml"));
                    st.executeUpdate("UPDATE accounts SET display_name = 'Mmp' WHERE account_id = 12");
                }
                outer.commit();
            }
            assertThat(claims())
                    .containsExactly(
                            "Mml=PLAYER:" + ALEX,
                            "Mmm=FIRM:2",
                            "Mmn=GOVERNMENT:11",
                            "Mmo=FIRM:1",
                            "Mmp=GOVERNMENT:12",
                            "Zzz=GOVERNMENT:13");
        }
    }

    // ---- fixtures ---------------------------------------------------------------------

    private void flag(String name, boolean on) throws SQLException {
        sql("UPDATE feature_flags SET enabled = " + (on ? 1 : 0) + " WHERE name = '" + name + "'");
        assertThat(number("SELECT enabled FROM feature_flags WHERE name = '" + name + "'"))
                .isEqualTo(on ? 1 : 0);
    }

    private void player(String uuid, String name) throws SQLException {
        sql(insert("PLAYER", 0, uuid, name));
    }

    private void firm(int id, String name) throws SQLException {
        sql(insertFirm(id, name));
    }

    private void government(int id, String name) throws SQLException {
        account(id, "GOVERNMENT", OWNER, name);
    }

    private void account(int id, String type, String owner, String name) throws SQLException {
        sql(insert(type, id, owner, name));
    }

    /** Creates a holder and returns it the way a claim names it, e.g. {@code FIRM:2}. */
    private String create(String kind, int id, String uuid, String name) throws SQLException {
        sql(insert(kind, id, uuid, name));
        return kind.equals("PLAYER") ? "PLAYER:" + uuid : kind + ":" + id;
    }

    private static String insertFirm(int id, String name) {
        return insert("FIRM", id, OWNER, name);
    }

    private static String insert(String kind, int id, String uuid, String name) {
        String quoted = name == null ? "NULL" : "'" + name + "'";
        return switch (kind) {
            case "PLAYER" ->
                "INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (UNHEX('" + uuid + "'), " + quoted
                        + ")";
            case "FIRM" ->
                "INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin) VALUES (" + id + ", " + quoted
                        + ", UNHEX('" + uuid + "'))";
            default ->
                "INSERT INTO accounts (account_id, account_type, owner_uuid_bin, display_name) VALUES (" + id + ", '"
                        + kind + "', UNHEX('" + uuid + "'), " + quoted + ")";
        };
    }

    private static String rename(String kind, int id, String name) {
        return kind.equals("FIRM")
                ? "UPDATE firm SET display_name = '" + name + "' WHERE firm_id = " + id
                : "UPDATE accounts SET display_name = '" + name + "' WHERE account_id = " + id;
    }

    private static String uuid(int n) {
        return String.format("%032X", n);
    }

    /** Every row that holds the name, however it is recorded: the source tables are the truth. */
    private List<String> holdersOf(String name) throws SQLException {
        return strings("SELECT CONCAT('PLAYER:', HEX(player_uuid_bin)) h FROM economy_players WHERE current_name = '"
                + name + "' UNION ALL SELECT CONCAT('FIRM:', firm_id) FROM firm WHERE reserved_display_name = '" + name
                + "' UNION ALL SELECT CONCAT('GOVERNMENT:', account_id) FROM accounts"
                + " WHERE account_type = 'GOVERNMENT' AND display_name = '" + name + "' ORDER BY h");
    }

    private String claim(String name) throws SQLException {
        List<String> rows =
                strings("SELECT CONCAT(holder_kind, ':', holder_ref) FROM name_claims WHERE name_key = '" + name + "'");
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private List<String> claims() throws SQLException {
        return strings("SELECT CONCAT(name_key, '=', holder_kind, ':', holder_ref) FROM name_claims ORDER BY name_key");
    }

    private List<String> events() throws SQLException {
        return strings("SELECT CONCAT(name_key, ' ', outcome, ' ', claimant_kind, ':', claimant_ref, ' <- ',"
                + " holder_kind, ':', holder_ref) FROM name_claim_events ORDER BY event_id");
    }

    private void assertRefused(SqlAction write, String holder) {
        assertThatThrownBy(write::run).isInstanceOfSatisfying(SQLException.class, e -> {
            assertThat(e.getSQLState()).isEqualTo("45000");
            assertThat(e.getErrorCode()).isEqualTo(1644);
            assertThat(e.getMessage()).contains("GLOBAL_NAME_CONFLICT: name held by " + holder.replace(':', ' '));
            // What the plugins and the REST API turn into "that name is reserved".
            assertThat(NameReservationErrors.isConflict(e)).isTrue();
        });
    }

    @FunctionalInterface
    private interface SqlAction {
        void run() throws Exception;
    }

    /** 1 if the write committed, 0 if the namespace refused it. Anything else, a deadlock included, fails the test. */
    private int race(String write, CountDownLatch ready, CountDownLatch go) throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement()) {
            ready.countDown();
            if (!go.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("race did not start");
            try {
                st.executeUpdate(write);
                return 1;
            } catch (SQLException e) {
                if (!NameReservationErrors.isConflict(e)) throw e;
                return 0;
            }
        }
    }

    private static Path seedPath() {
        Path fromModule = Path.of("..", "economy-flyway", "scripts", "fixtures", "dirty-data", "seed.sql");
        return Files.exists(fromModule)
                ? fromModule
                : Path.of("economy-flyway", "scripts", "fixtures", "dirty-data", "seed.sql");
    }

    /** Statements of a plain SQL script: comments dropped and split on semicolons, both outside quotes. */
    private static List<String> statements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < script.length(); i++) {
            char ch = script.charAt(i);
            if (quoted) {
                current.append(ch);
                if (ch == '\\') current.append(script.charAt(++i));
                else if (ch == '\'') quoted = false;
            } else if (startsComment(script, i)) {
                while (i < script.length() && script.charAt(i) != '\n') i++;
                current.append('\n');
            } else if (ch == ';') {
                if (!current.toString().isBlank()) out.add(current.toString().strip());
                current.setLength(0);
            } else {
                current.append(ch);
                quoted = ch == '\'';
            }
        }
        if (!current.toString().isBlank()) out.add(current.toString().strip());
        return out;
    }

    /** MariaDB reads {@code --} as a comment only when whitespace follows it. */
    private static boolean startsComment(String script, int at) {
        return script.startsWith("--", at)
                && (at + 2 >= script.length() || Character.isWhitespace(script.charAt(at + 2)));
    }

    /** Runs V69 again, as an operator would with the mariadb client, routine bodies kept whole. */
    private void rerunMigration() throws Exception {
        String source;
        try (var in = getClass().getClassLoader().getResourceAsStream("db/migration/V69__name_claims.sql")) {
            source = new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
        }
        int open = source.indexOf("DELIMITER $$");
        int close = source.indexOf("DELIMITER ;");
        for (String statement : statements(source.substring(0, open))) sql(statement);
        String programs = source.substring(open + "DELIMITER $$".length(), close);
        for (String program :
                Pattern.compile("$$", Pattern.LITERAL).splitAsStream(programs).toList()) {
            if (!program.isBlank()) sql(program.strip());
        }
    }

    private void sql(String statement) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement()) {
            st.executeUpdate(statement);
        }
    }

    private void sqlQuietly(String statement) {
        assertThatCode(() -> sql(statement)).doesNotThrowAnyException();
    }

    private long number(String query) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement();
                var rs = st.executeQuery(query)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private String text(String query) throws SQLException {
        return strings(query).getFirst();
    }

    private List<String> strings(String query) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement();
                var rs = st.executeQuery(query)) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }
}
