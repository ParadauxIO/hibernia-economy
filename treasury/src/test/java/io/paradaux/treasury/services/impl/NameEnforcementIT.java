package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.paradaux.common.NameReservationErrors;
import io.paradaux.hibernia.framework.exceptions.ConflictException;
import io.paradaux.treasury.internal.api.TaxApiImpl;
import io.paradaux.treasury.mappers.AccountMapper;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountType;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.GovService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.services.PlayerDirectoryService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import io.paradaux.treasury.testsupport.TestFeatureFlags;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * PAR-501: the Treasury paths that give a GOVERNMENT account a name, the narrow rename, the
 * business label lookup, the login that must never be refused and the login of a legacy account
 * linked to its government account, each with the flags off, recording only and enforcing.
 */
class NameEnforcementIT extends IntegrationTestBase {

    private static final UUID OWNER = UUID.fromString("00000000-0000-4000-8000-00000000000e");

    private AccountServiceImpl accounts;
    private TestFeatureFlags flags;

    @BeforeEach
    void wire() {
        accounts = (AccountServiceImpl) injector.getInstance(AccountService.class);
        flags = injector.getInstance(TestFeatureFlags.class);
    }

    // ---- 4.2a renameAccount ----

    @Nested
    class RenameAccount {
        @Test
        void changesOnlyTheDisplayName() throws Exception {
            Account created = accounts.createAccount(AccountType.BUSINESS, OWNER, "Old label");
            sql("UPDATE accounts SET requires_authorization = 1, allow_overdraft = 1, credit_limit = 250.00"
                    + " WHERE account_id = " + created.getAccountId());
            Account before = accounts.getAccountById(created.getAccountId());

            accounts.renameAccount(created.getAccountId(), "  New label ");

            Account after = accounts.getAccountById(created.getAccountId());
            assertThat(after.getDisplayName()).isEqualTo("New label");
            assertThat(after.withDisplayName(before.getDisplayName())).isEqualTo(before);
        }

        @Test
        void doesNotUndoAConcurrentArchive() {
            Account created = accounts.createAccount(AccountType.BUSINESS, OWNER, "Racing");
            accounts.archiveAccount(created.getAccountId());

            accounts.renameAccount(created.getAccountId(), "Racing renamed");

            Account after = accounts.getAccountById(created.getAccountId());
            assertThat(after.getDisplayName()).isEqualTo("Racing renamed");
            assertThat(after.isArchived()).isTrue();
        }

        @Test
        void renamingToTheSameNameOrAnUnknownAccount() {
            Account created = accounts.createAccount(AccountType.BUSINESS, OWNER, "Same");
            assertThatCode(() -> accounts.renameAccount(created.getAccountId(), "Same"))
                    .doesNotThrowAnyException();
            assertThatThrownBy(() -> accounts.renameAccount(987_654, "Nobody"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void aRefusedGovernmentNameIsAConflictWithTheJdbcCauseKept() throws Exception {
            Account gov = accounts.createAccount(AccountType.GOVERNMENT, OWNER, "Fisheries");
            sql("INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin) VALUES (7, 'Tilly', UNHEX('"
                    + "0E000000000040008000000000000003'))");

            accounts.renameAccount(gov.getAccountId(), "Tilly"); // flags off: allowed, as today
            accounts.renameAccount(gov.getAccountId(), "Fisheries");
            flags.record(dataSource);
            accounts.renameAccount(gov.getAccountId(), "Tilly"); // recording only: allowed, logged
            accounts.renameAccount(gov.getAccountId(), "Fisheries");
            flags.enforce(dataSource);

            assertThatThrownBy(() -> accounts.renameAccount(gov.getAccountId(), "TILLY"))
                    .isInstanceOfSatisfying(ConflictException.class, e -> {
                        assertThat(e.getMessage())
                                .isEqualTo("That name is a firm's name. Choose another name or ask an administrator.");
                        assertThat(NameReservationErrors.isConflict(e)).isTrue();
                        assertThat(e.getCause()).isInstanceOf(Exception.class);
                    });
            assertThat(accounts.getAccountById(gov.getAccountId()).getDisplayName())
                    .isEqualTo("Fisheries");
        }
    }

    // ---- 4.2b bootstrap ----

    @Nested
    class Bootstrap {
        @Test
        void aRefusedPrimitiveNameFailsWithASentenceNamingTheAccount() throws Exception {
            sql("INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (UNHEX('"
                    + "A1E00000000040008000000000000001'), 'GovernmentFines')");
            flags.enforce(dataSource);

            LedgerService ledger = injector.getInstance(LedgerService.class);
            assertThatThrownBy(ledger::bootstrapGovernmentAccounts)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Cannot create government account 'GovernmentFines': "
                            + "That name is a player's name. Change the configured account name or rename the holder.")
                    .hasCauseInstanceOf(Exception.class)
                    .satisfies(
                            e -> assertThat(NameReservationErrors.isConflict(e)).isTrue());
        }

        @Test
        void theSameHolderIsHarmlessWhileNotEnforcing() throws Exception {
            sql("INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (UNHEX('"
                    + "A1E00000000040008000000000000001'), 'GovernmentFines')");
            LedgerService ledger = injector.getInstance(LedgerService.class);

            ledger.bootstrapGovernmentAccounts();
            assertThat(number("SELECT COUNT(*) FROM accounts WHERE display_name = 'GovernmentFines'"))
                    .isEqualTo(1);

            flags.record(dataSource);
            sql("DELETE FROM accounts");
            ledger.bootstrapGovernmentAccounts();
            assertThat(number("SELECT COUNT(*) FROM accounts WHERE display_name = 'GovernmentFines'"))
                    .isEqualTo(1);
        }

        @Test
        void aRefusedOnDemandTaxAccountReadsTheSameWay() throws Exception {
            sql("INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (UNHEX('"
                    + "A1E00000000040008000000000000001'), 'DCGovernment')");
            flags.enforce(dataSource);

            TaxApiImpl tax = injector.getInstance(TaxApiImpl.class);
            assertThatThrownBy(tax::getDefaultTaxAccountId)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith(
                            "Cannot create government account 'DCGovernment': That name is a player's name.");
        }
    }

    // ---- 4.2c every other path that gives a GOVERNMENT account a name ----

    @Nested
    class GovernmentNamePaths {
        @Test
        void createDepartmentAccountReportsTheHolderKind() throws Exception {
            sql("INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin) VALUES (7, 'Tilly', UNHEX('"
                    + "0E000000000040008000000000000003'))");
            GovService gov = injector.getInstance(GovService.class);

            gov.createDepartmentAccount("Tilly", OWNER); // flags off: shares the name, as today
            sql("DELETE FROM accounts WHERE display_name = 'Tilly'");
            flags.record(dataSource);
            gov.createDepartmentAccount("Tilly", OWNER);
            sql("DELETE FROM accounts WHERE display_name = 'Tilly'");

            flags.enforce(dataSource);
            assertThatThrownBy(() -> gov.createDepartmentAccount("Tilly", OWNER))
                    .isInstanceOf(ConflictException.class)
                    .hasMessage("That name is a firm's name. Choose another name or ask an administrator.")
                    .hasRootCauseInstanceOf(SQLException.class);
            assertThat(number("SELECT COUNT(*) FROM accounts WHERE display_name = 'Tilly'"))
                    .isZero();
        }

        @Test
        void createDepartmentAccountAmongGovernmentAccountsAndPlayersKeepsItsOwnChecks() {
            GovService gov = injector.getInstance(GovService.class);
            gov.createDepartmentAccount("Justice", OWNER);
            injector.getInstance(PlayerDirectoryService.class).recordLogin(UUID.randomUUID(), "Marlow", 1L);
            assertThatThrownBy(() -> gov.createDepartmentAccount("Justice", OWNER))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> gov.createDepartmentAccount("Marlow", OWNER))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void unarchivingAnAccountThatAlreadySharesANameIsNotRefused() throws Exception {
            Account gov = accounts.createAccount(AccountType.GOVERNMENT, OWNER, "Tilly");
            flags.setNameFlags(dataSource, false, false);
            sql("INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (UNHEX('"
                    + "A1E00000000040008000000000000001'), 'Tilly')");
            accounts.archiveAccount(gov.getAccountId());
            flags.enforce(dataSource);

            accounts.unarchiveAccount(gov.getAccountId());

            assertThat(accounts.getAccountById(gov.getAccountId()).isArchived()).isFalse();
        }
    }

    // ---- 4.2d label lookup ----

    @Nested
    class ResolveBusinessAccountByToken {
        @Test
        void aUniqueLabelResolvesWhetherOrNotEnforcing() throws Exception {
            Account only = accounts.createAccount(AccountType.BUSINESS, OWNER, "Tilly");
            Account corporate = accounts.createAccount(AccountType.BUSINESS, OWNER, "Marlow Corporate Account");

            for (int mode = 0; mode < 3; mode++) {
                setMode(mode);
                assertThat(accounts.resolveBusinessAccountByToken("Tilly").getAccountId())
                        .isEqualTo(only.getAccountId());
                assertThat(accounts.resolveBusinessAccountByToken("Marlow").getAccountId())
                        .isEqualTo(corporate.getAccountId());
                assertThat(accounts.resolveBusinessAccountByToken("Nobody")).isNull();
            }
        }

        @Test
        void duplicateLabelsResolveNothingWhenEnforcingAndTodaysResultOtherwise() throws Exception {
            accounts.createAccount(AccountType.BUSINESS, OWNER, "Tilly");
            accounts.createAccount(AccountType.BUSINESS, OWNER, "Tilly");
            accounts.createAccount(AccountType.BUSINESS, OWNER, "Marlow Corporate Account");
            accounts.createAccount(AccountType.BUSINESS, OWNER, "Marlow Corporate Account");

            for (int mode = 0; mode < 2; mode++) {
                setMode(mode);
                assertThat(accounts.resolveBusinessAccountByToken("Tilly")).isNotNull();
                assertThat(accounts.resolveBusinessAccountByToken("Marlow")).isNotNull();
            }
            setMode(2);
            assertThat(accounts.resolveBusinessAccountByToken("Tilly")).isNull();
            assertThat(accounts.resolveBusinessAccountByToken("Marlow")).isNull();
            setMode(1);
            assertThat(accounts.resolveBusinessAccountByToken("Tilly")).isNotNull();
        }

        @Test
        void anArchivedDuplicateDoesNotMakeALabelAmbiguous() throws Exception {
            Account live = accounts.createAccount(AccountType.BUSINESS, OWNER, "Tilly");
            Account gone = accounts.createAccount(AccountType.BUSINESS, OWNER, "Tilly");
            accounts.archiveAccount(gone.getAccountId());
            setMode(2);
            assertThat(accounts.resolveBusinessAccountByToken("Tilly").getAccountId())
                    .isEqualTo(live.getAccountId());
        }

        @Test
        void aPlainLabelIsNotGuessedFromACorporateOneWhenItIsAmbiguous() throws Exception {
            accounts.createAccount(AccountType.BUSINESS, OWNER, "Tilly");
            accounts.createAccount(AccountType.BUSINESS, OWNER, "Tilly");
            accounts.createAccount(AccountType.BUSINESS, OWNER, "Tilly Corporate Account");
            setMode(2);
            assertThat(accounts.resolveBusinessAccountByToken("Tilly")).isNull();
        }

        @Test
        void theFirmLookupComesFirstAndIsUnchanged() throws Exception {
            Account dup1 = accounts.createAccount(AccountType.BUSINESS, OWNER, "Tilly");
            accounts.createAccount(AccountType.BUSINESS, OWNER, "Tilly");
            Account archived = accounts.createAccount(AccountType.BUSINESS, OWNER, "Elsewhere");
            accounts.archiveAccount(archived.getAccountId());
            var viaFirm =
                    new AccountServiceImpl(
                            injector.getInstance(AccountMapper.class),
                            injector.getInstance(io.paradaux.treasury.mappers.MembershipMapper.class),
                            injector.getInstance(io.paradaux.treasury.services.cache.AccountRedirectCache.class),
                            injector.getInstance(io.paradaux.treasury.services.cache.PersonalAccountCache.class),
                            injector.getInstance(io.paradaux.treasury.internal.model.config.EconomyConfiguration.class),
                            injector.getInstance(
                                    io.paradaux.treasury.internal.model.config.CommandLimitsConfiguration.class),
                            flags) {
                        @Override
                        public java.util.OptionalInt findFirmDefaultAccountId(String token) {
                            return switch (token) {
                                case "Tilly" -> java.util.OptionalInt.of(dup1.getAccountId());
                                case "Elsewhere" -> java.util.OptionalInt.of(archived.getAccountId());
                                default -> java.util.OptionalInt.empty();
                            };
                        }
                    };
            for (int mode = 0; mode < 3; mode++) {
                setMode(mode);
                assertThat(viaFirm.resolveBusinessAccountByToken("Tilly").getAccountId())
                        .isEqualTo(dup1.getAccountId());
                assertThat(viaFirm.resolveBusinessAccountByToken("Elsewhere")).isNull();
            }
        }
    }

    // ---- 4.2e login ----

    @Nested
    class Login {
        @Test
        void aPlayerWithAFirmsNameIsNeverRefusedAndTheFirmIsLoggedAsDisplaced() throws Exception {
            sql("INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin) VALUES (7, 'Tilly', UNHEX('"
                    + "0E000000000040008000000000000003'))");
            PlayerDirectoryService directory = injector.getInstance(PlayerDirectoryService.class);
            flags.enforce(dataSource);
            UUID player = UUID.randomUUID();

            directory.recordLogin(player, "Tilly", 1_000L);
            directory.recordLogin(player, "Tilly", 2_000L);

            assertThat(directory.resolveUuidByName("Tilly")).contains(player);
            assertThat(strings("SELECT CONCAT(outcome, ' ', claimant_kind, ':', claimant_ref, ' <- ', holder_kind, ':',"
                            + " holder_ref, ' ', name_key) FROM name_claim_events"))
                    .containsExactly("DISPLACED PLAYER:"
                            + player.toString().replace("-", "").toUpperCase(java.util.Locale.ROOT)
                            + " <- FIRM:7 Tilly");
            assertThat(strings("SELECT display_name FROM firm WHERE firm_id = 7"))
                    .containsExactly("Tilly");
        }

        @Test
        void withTheFlagsOffOrRecordingOnlyTheLoginBehavesAsBefore() throws Exception {
            sql("INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin) VALUES (7, 'Tilly', UNHEX('"
                    + "0E000000000040008000000000000003'))");
            PlayerDirectoryService directory = injector.getInstance(PlayerDirectoryService.class);

            directory.recordLogin(UUID.randomUUID(), "Tilly", 1_000L);
            assertThat(number("SELECT COUNT(*) FROM name_claim_events")).isZero();
            sql("DELETE FROM economy_players");
            flags.record(dataSource);
            directory.recordLogin(UUID.randomUUID(), "Tilly", 1_000L);
            assertThat(number("SELECT COUNT(*) FROM name_claim_events WHERE outcome = 'DISPLACED'"))
                    .isEqualTo(1);
        }
    }

    // ---- the legacy Minecraft account behind a government account ----

    @Nested
    class LinkedLegacyAccount {
        private PlayerDirectoryService directory;
        private final UUID legacy = UUID.randomUUID();

        @BeforeEach
        void link() throws Exception {
            directory = injector.getInstance(PlayerDirectoryService.class);
            Account customs = accounts.createAccount(AccountType.GOVERNMENT, OWNER, "Customs");
            redirect(legacy, customs.getAccountId());
        }

        @Test
        void neverTakesItsGovernmentAccountsNameWhenEnforcing() throws Exception {
            flags.enforce(dataSource);

            assertThat(directory.recordLogin(legacy, "Customs", 1_000L)).isNull();
            // The login is still recorded: the next one gets this one's time for the balance tax.
            assertThat(directory.recordLogin(legacy, "Customs", 2_000L)).isEqualTo(1_000L);

            assertThat(directory.resolveUuidByName("Customs")).isEmpty();
            assertThat(directory.resolveNameByUuid(legacy)).isEmpty();
            // The name was never asked for, so the database has nothing to log.
            assertThat(number("SELECT COUNT(*) FROM name_claim_events")).isZero();
        }

        @Test
        void aRetiredNameStaysRetiredWhenEnforcing() throws Exception {
            directory.recordLogin(legacy, "Customs", 1_000L); // flags off: the account takes the name, as today
            assertThat(directory.resolveUuidByName("Customs")).contains(legacy);
            retire(legacy);
            flags.enforce(dataSource);

            assertThat(directory.recordLogin(legacy, "customs", 2_000L)).isEqualTo(1_000L);

            assertThat(directory.resolveUuidByName("Customs")).isEmpty();
        }

        @Test
        void aRetiredNameComesBackAtTheNextLoginWithTheFlagsOffOrOnlyRecording() throws Exception {
            for (int mode = 0; mode <= 1; mode++) {
                setMode(mode);
                directory.recordLogin(legacy, "Customs", 1_000L);
                retire(legacy);

                directory.recordLogin(legacy, "Customs", 2_000L);

                assertThat(directory.resolveUuidByName("Customs")).contains(legacy);
            }
        }

        @Test
        void keepsANameItAlreadyHasUntilStaffRetireIt() throws Exception {
            directory.recordLogin(legacy, "Customs", 1_000L);
            flags.enforce(dataSource);

            assertThat(directory.recordLogin(legacy, "Customs", 2_000L)).isEqualTo(1_000L);

            assertThat(directory.resolveUuidByName("Customs")).contains(legacy);
            assertThat(number("SELECT last_login_epoch FROM economy_players WHERE player_uuid_bin = UNHEX('"
                            + hex(legacy) + "')"))
                    .isEqualTo(2_000L);
        }

        @Test
        void givesUpANameItNoLongerHasRatherThanTakingTheGovernmentName() throws Exception {
            directory.recordLogin(legacy, "OldName", 1_000L);
            flags.enforce(dataSource);

            directory.recordLogin(legacy, "Customs", 2_000L);

            assertThat(directory.resolveNameByUuid(legacy)).isEmpty();
            // The old name is free for the player who has it in Minecraft now.
            UUID newcomer = UUID.randomUUID();
            directory.recordLogin(newcomer, "OldName", 3_000L);
            assertThat(directory.resolveUuidByName("OldName")).contains(newcomer);
        }

        @Test
        void takesAnyOtherNameAsUsual() throws Exception {
            flags.enforce(dataSource);

            directory.recordLogin(legacy, "Harbourmaster", 1_000L);

            assertThat(directory.resolveUuidByName("Harbourmaster")).contains(legacy);
        }

        @Test
        void onlyARedirectToTheGovernmentAccountOfThatNameCounts() throws Exception {
            // A player with no redirect, and one whose redirect goes to a business account of the same name.
            UUID stranger = UUID.randomUUID();
            UUID trader = UUID.randomUUID();
            Account depot = accounts.createAccount(AccountType.BUSINESS, OWNER, "Depot");
            redirect(trader, depot.getAccountId());
            flags.enforce(dataSource);

            directory.recordLogin(stranger, "Customs", 1_000L);
            directory.recordLogin(trader, "Depot", 1_000L);

            // The stranger gets the name as before this rule. The account keeps the claim, and staff decide.
            assertThat(directory.resolveUuidByName("Customs")).contains(stranger);
            assertThat(strings("SELECT outcome FROM name_claim_events")).containsExactly("KEPT");
            assertThat(directory.resolveUuidByName("Depot")).contains(trader);
        }
    }

    // ---- helpers ----

    private void redirect(UUID player, int accountId) throws SQLException {
        sql("INSERT INTO account_redirects (redirect_uuid_bin, account_id) VALUES (UNHEX('" + hex(player) + "'), "
                + accountId + ")");
    }

    /** What the admin tool does when staff retire a linked player's name. */
    private void retire(UUID player) throws SQLException {
        sql("UPDATE economy_players SET current_name = HEX(player_uuid_bin) WHERE player_uuid_bin = UNHEX('"
                + hex(player) + "')");
    }

    private static String hex(UUID uuid) {
        return uuid.toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
    }

    /** 0 off, 1 recording only, 2 enforcing. */
    private void setMode(int mode) throws SQLException {
        flags.setNameFlags(dataSource, mode >= 1, mode == 2);
    }

    private void sql(String statement) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute(statement);
        }
    }

    private long number(String query) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(query)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private List<String> strings(String query) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(query)) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }
}
