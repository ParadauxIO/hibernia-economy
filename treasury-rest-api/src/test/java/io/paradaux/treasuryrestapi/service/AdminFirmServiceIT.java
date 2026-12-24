package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.paradaux.treasuryrestapi.dto.FirmDisbandResponse;
import io.paradaux.treasuryrestapi.dto.FirmRenameResponse;
import io.paradaux.treasuryrestapi.dto.FirmResponse;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

/**
 * Integration tests for {@link AdminFirmService} (PAR-210) against the embedded
 * MariaDB: disband (balance sweep → archive accounts → soft-delete links → archive
 * firm), rename (name rules + uniqueness), and SERVICE-key gating. Drives the
 * service directly, exactly as {@link TransferToPlayerIT} does.
 */
class AdminFirmServiceIT extends EmbeddedDbIT {

    @Autowired
    private AdminFirmService adminFirmService;

    @Autowired
    private FirmService firmService;

    private static final UUID PROPRIETOR = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private VerifiedToken serviceToken() {
        return new VerifiedToken(1L, UUID.fromString("99999999-9999-9999-9999-999999999999"), "SERVICE", null, null);
    }

    private VerifiedToken personalToken() {
        return new VerifiedToken(2L, PROPRIETOR, "PERSONAL", 1L, null);
    }

    // ── disband ──────────────────────────────────────────────────────────────────

    @Test
    void disbandWaitsForOwnershipTransferAndRefundsTheOwnerAtArchive() throws Exception {
        UUID nextOwner = UUID.randomUUID();
        insertAccount(1, "PERSONAL", PROPRIETOR, "Old owner");
        insertAccount(4, "PERSONAL", nextOwner, "New owner");
        seedBalance(1, "0.00");
        seedBalance(4, "0.00");
        insertFirm(10, "Contended", PROPRIETOR, null);
        insertAccount(2, "BUSINESS", null, "Contended Main");
        linkFirmAccount(10, 2);
        seedBalance(2, "125.00");
        try (var ownerChange = dataSource.getConnection();
                var workers = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            ownerChange.setAutoCommit(false);
            try (var statement = ownerChange.prepareStatement(
                    "UPDATE firm SET proprietor_uuid_bin = uuid_to_bin(?) WHERE firm_id = 10")) {
                statement.setString(1, nextOwner.toString());
                statement.executeUpdate();
            }
            var disband = workers.submit(() -> adminFirmService.disband(serviceToken(), 10));
            try {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                boolean waiting = false;
                while (!waiting && System.nanoTime() < deadline) {
                    try (var c = dataSource.getConnection();
                            var st = c.createStatement();
                            var rows = st.executeQuery("SELECT COUNT(*) FROM information_schema.PROCESSLIST "
                                    + "WHERE ID <> CONNECTION_ID() AND (INFO LIKE '%UPDATE firm SET is_archived%' "
                                    + "OR (INFO LIKE '%SELECT%FROM firm WHERE firm_id%FOR UPDATE'))")) {
                        rows.next();
                        waiting = rows.getInt(1) > 0;
                    }
                    if (disband.isDone()) disband.get();
                    if (!waiting) java.util.concurrent.TimeUnit.MILLISECONDS.sleep(20);
                }
                assertThat(waiting)
                        .as("disband reached the firm lock held by ownership transfer")
                        .isTrue();
                ownerChange.commit();
                var response = disband.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(response.accounts())
                        .singleElement()
                        .satisfies(a -> assertThat(a.toAccountId()).isEqualTo(4L));
                assertThat(sumPostings(1)).isEqualByComparingTo("0.00");
                assertThat(sumPostings(4)).isEqualByComparingTo("125.00");
                assertThat(sumPostings(2)).isEqualByComparingTo("-125.00");
                assertThat(rowCount("ledger_txns")).isEqualTo(1);
                assertThat(rowCount("ledger_postings")).isEqualTo(2);
                assertThat(isFirmArchived(10)).isTrue();
            } finally {
                ownerChange.rollback();
            }
        }
    }

    @Test
    void disband_sweepsBalances_archivesAccounts_softDeletesLinks_archivesFirm() {
        // Proprietor's personal account (sweep destination)
        insertAccount(1, "PERSONAL", PROPRIETOR, "Prop");
        seedBalance(1, "0.00");
        // Firm + two firm accounts with balances
        insertFirm(10, "Acme", PROPRIETOR, null);
        insertAccount(2, "BUSINESS", null, "Acme Main");
        insertAccount(3, "BUSINESS", null, "Acme Reserve");
        linkFirmAccount(10, 2);
        linkFirmAccount(10, 3);
        seedBalance(2, "500.00");
        seedBalance(3, "250.00");

        FirmDisbandResponse resp = adminFirmService.disband(serviceToken(), 10);

        assertThat(resp.archived()).isTrue();
        assertThat(resp.accounts()).hasSize(2);
        // Balances swept to the proprietor's personal account
        assertThat(sumPostings(2)).isEqualByComparingTo("-500.00");
        assertThat(sumPostings(3)).isEqualByComparingTo("-250.00");
        assertThat(sumPostings(1)).isEqualByComparingTo("750.00");
        // Accounts archived, links soft-deleted, firm archived
        assertThat(isAccountArchived(2)).isTrue();
        assertThat(isAccountArchived(3)).isTrue();
        assertThat(liveFirmAccountLinks(10)).isZero();
        assertThat(isFirmArchived(10)).isTrue();
    }

    @Test
    void disband_zeroBalance_archivesWithoutTransfer() {
        insertFirm(10, "Empty", PROPRIETOR, null);
        insertAccount(2, "BUSINESS", null, "Empty Main");
        linkFirmAccount(10, 2);
        seedBalance(2, "0.00");

        FirmDisbandResponse resp = adminFirmService.disband(serviceToken(), 10);

        assertThat(resp.accounts()).hasSize(1);
        assertThat(resp.accounts().get(0).sweptAmount()).isNull();
        assertThat(rowCount("ledger_txns")).isZero(); // no money moved
        assertThat(isAccountArchived(2)).isTrue();
        assertThat(isFirmArchived(10)).isTrue();
    }

    @Test
    void disband_alreadyArchived_isIdempotentNoOp() {
        insertFirm(10, "Gone", PROPRIETOR, null);
        archiveFirm(10);

        FirmDisbandResponse resp = adminFirmService.disband(serviceToken(), 10);

        assertThat(resp.archived()).isTrue();
        assertThat(resp.accounts()).isEmpty();
    }

    @Test
    void disband_positiveBalanceButNoProprietorPersonalAccount_is422() {
        // Proprietor has NO personal account; firm account holds money.
        insertFirm(10, "Acme", PROPRIETOR, null);
        insertAccount(2, "BUSINESS", null, "Acme Main");
        linkFirmAccount(10, 2);
        seedBalance(2, "100.00");

        ApiException ex = catchThrowableOfType(() -> adminFirmService.disband(serviceToken(), 10), ApiException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(ex.getErrorCode()).isEqualTo("PROPRIETOR_NO_PERSONAL_ACCOUNT");
    }

    @Test
    void disband_requiresServiceKey() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        ApiException ex = catchThrowableOfType(() -> adminFirmService.disband(personalToken(), 10), ApiException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void disband_unknownFirm_is404() {
        ApiException ex = catchThrowableOfType(() -> adminFirmService.disband(serviceToken(), 999), ApiException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── rename ───────────────────────────────────────────────────────────────────

    @Test
    void disband_reservesNameUntilExplicitRelease_thenAllowsRenameAndCreate() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        insertFirm(11, "Beta", PROPRIETOR, null);
        adminFirmService.disband(serviceToken(), 10);
        ApiException taken =
                catchThrowableOfType(() -> adminFirmService.rename(serviceToken(), 11, "ACME"), ApiException.class);
        assertThat(taken).isNotNull();
        assertThat(taken.getErrorCode()).isEqualTo("NAME_TAKEN");
        // Simulate the plugin admin command's persisted release, not an API disband.
        exec("UPDATE firm SET name_released = 1 WHERE firm_id = ?", ps -> ps.setInt(1, 10));

        assertThat(adminFirmService.rename(serviceToken(), 11, "ACME").displayName())
                .isEqualTo("ACME");
        assertThat(firmService.getPublicFirm("acme").firmId()).isEqualTo(11);
        adminFirmService.disband(serviceToken(), 11);
        assertThat(firmService.getPublicFirm("Acme").firmId()).isEqualTo(11);

        exec("UPDATE firm SET name_released = 1 WHERE firm_id = ?", ps -> ps.setInt(1, 11));
        insertFirm(12, "Acme", PROPRIETOR, null);
        assertThat(firmService.getPublicFirm("ACME").firmId()).isEqualTo(12);
        assertThat(isFirmArchived(10)).isTrue();
        assertThat(isFirmArchived(11)).isTrue();
    }

    @Test
    void rename_updatesDisplayName() {
        insertFirm(10, "Acme", PROPRIETOR, null);

        FirmResponse resp = adminFirmService.rename(serviceToken(), 10, "Acme Corp");

        assertThat(resp.displayName()).isEqualTo("Acme Corp");
    }

    @Test
    void rename_allowsCaseOnlySelfRename() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        FirmResponse resp = adminFirmService.rename(serviceToken(), 10, "ACME");
        assertThat(resp.displayName()).isEqualTo("ACME");
    }

    @Test
    void rename_rejectsDuplicateNameCaseInsensitively() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        insertFirm(11, "Beta", PROPRIETOR, null);

        ApiException ex =
                catchThrowableOfType(() -> adminFirmService.rename(serviceToken(), 11, "acme"), ApiException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("NAME_TAKEN");
    }

    @Test
    void rename_rejectsLeadingDigit() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        assertBadName(10, "1Acme");
    }

    @Test
    void rename_rejectsInvalidCharacters() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        assertBadName(10, "Acme<script>");
    }

    @Test
    void rename_rejectsTooShort() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        assertBadName(10, "A");
    }

    @Test
    void rename_rejectedOnArchivedFirm() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        archiveFirm(10);
        ApiException ex = catchThrowableOfType(
                () -> adminFirmService.rename(serviceToken(), 10, "Acme Corp"), ApiException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("FIRM_ARCHIVED");
    }

    @Test
    void rename_requiresServiceKey() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        ApiException ex = catchThrowableOfType(
                () -> adminFirmService.rename(personalToken(), 10, "Acme Corp"), ApiException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── rename: corporate account labels (opt-in) ───────────────────────────────

    @Test
    void rename_withoutTheFlag_leavesAccountLabelsAlone() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        insertAccount(2, "BUSINESS", null, "Acme Corporate Account");
        linkFirmAccount(10, 2);

        FirmRenameResponse resp = adminFirmService.rename(serviceToken(), 10, "Acme-Firm", false);

        assertThat(resp.displayName()).isEqualTo("Acme-Firm");
        assertThat(resp.renamedAccountIds()).isNull();
        assertThat(accountLabel(2)).isEqualTo("Acme Corporate Account");
    }

    @Test
    void rename_withTheFlag_relabelsBothCorporateAccountForms() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        insertAccount(2, "BUSINESS", null, "Acme Corporate Account");
        insertAccount(3, "BUSINESS", null, "Acme Corporate Account (10)");
        linkFirmAccount(10, 2);
        linkFirmAccount(10, 3);

        FirmRenameResponse resp = adminFirmService.rename(serviceToken(), 10, "Acme-Firm", true);

        assertThat(resp.renamedAccountIds()).containsExactly(2L, 3L);
        assertThat(accountLabel(2)).isEqualTo("Acme-Firm Corporate Account");
        assertThat(accountLabel(3)).isEqualTo("Acme-Firm Corporate Account (10)");
    }

    @Test
    void rename_withTheFlag_leavesCustomLabelsAndOtherFirmsAccountsAlone() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        insertFirm(11, "Beta", PROPRIETOR, null);
        insertAccount(2, "BUSINESS", null, "Payroll");
        insertAccount(3, "BUSINESS", null, "Acme Corporate Account");
        insertAccount(4, "BUSINESS", null, "Acme Corporate Account (11)");
        insertAccount(5, "BUSINESS", null, "Acme Corporate Account Reserve");
        linkFirmAccount(10, 2);
        linkFirmAccount(11, 3); // the right label, but another firm's account
        linkFirmAccount(10, 4); // the id form with the wrong id
        linkFirmAccount(10, 5);

        FirmRenameResponse resp = adminFirmService.rename(serviceToken(), 10, "Acme-Firm", true);

        assertThat(resp.displayName()).isEqualTo("Acme-Firm");
        assertThat(resp.renamedAccountIds()).isEmpty();
        assertThat(accountLabel(2)).isEqualTo("Payroll");
        assertThat(accountLabel(3)).isEqualTo("Acme Corporate Account");
        assertThat(accountLabel(4)).isEqualTo("Acme Corporate Account (11)");
        assertThat(accountLabel(5)).isEqualTo("Acme Corporate Account Reserve");
    }

    @Test
    void rename_withTheFlag_leavesARemovedLinkAlone() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        insertAccount(2, "BUSINESS", null, "Acme Corporate Account");
        insertAccount(3, "BUSINESS", null, "Acme Corporate Account (10)");
        linkFirmAccount(10, 2);
        linkFirmAccount(10, 3);
        exec("UPDATE firm_accounts SET removed_at = CURRENT_TIMESTAMP WHERE account_id = 2", ps -> {});

        FirmRenameResponse resp = adminFirmService.rename(serviceToken(), 10, "Acme-Firm", true);

        assertThat(resp.renamedAccountIds()).containsExactly(3L);
        assertThat(accountLabel(2)).isEqualTo("Acme Corporate Account");
        assertThat(accountLabel(3)).isEqualTo("Acme-Firm Corporate Account (10)");
    }

    @Test
    void rename_withTheFlag_matchesTheOldLabelCaseInsensitivelyAndHandlesACaseOnlyRename() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        insertAccount(2, "BUSINESS", null, "ACME corporate account");
        insertAccount(3, "BUSINESS", null, "Acme Corporate Account (10)");
        linkFirmAccount(10, 2);
        linkFirmAccount(10, 3);

        FirmRenameResponse resp = adminFirmService.rename(serviceToken(), 10, "ACME", true);

        assertThat(resp.displayName()).isEqualTo("ACME");
        assertThat(resp.renamedAccountIds()).containsExactly(2L, 3L);
        assertThat(accountLabel(2)).isEqualTo("ACME Corporate Account");
        assertThat(accountLabel(3)).isEqualTo("ACME Corporate Account (10)");
    }

    @Test
    void rename_withTheFlag_nameCollisionIs409AndNothingIsRenamed() {
        insertFirm(10, "Acme", PROPRIETOR, null);
        insertFirm(11, "Taken", PROPRIETOR, null);
        insertAccount(2, "BUSINESS", null, "Acme Corporate Account");
        linkFirmAccount(10, 2);

        ApiException ex = catchThrowableOfType(
                () -> adminFirmService.rename(serviceToken(), 10, "taken", true), ApiException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("NAME_TAKEN");
        assertThat(accountLabel(2)).isEqualTo("Acme Corporate Account");
        assertThat(firmService.getPublicFirm("Acme").firmId()).isEqualTo(10);
    }

    private String accountLabel(int accountId) {
        try (var c = dataSource.getConnection();
                var st = c.prepareStatement("SELECT display_name FROM accounts WHERE account_id = ?")) {
            st.setInt(1, accountId);
            try (var rs = st.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertBadName(int firmId, String name) {
        ApiException ex =
                catchThrowableOfType(() -> adminFirmService.rename(serviceToken(), firmId, name), ApiException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(ex.getErrorCode()).isEqualTo("INVALID_BODY");
    }
}
