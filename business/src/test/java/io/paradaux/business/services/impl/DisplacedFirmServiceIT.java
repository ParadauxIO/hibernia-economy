package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.jobs.DisplacedFirmSweepJob;
import io.paradaux.business.services.DisplacedFirmService;
import io.paradaux.business.services.FirmNotificationService;
import io.paradaux.business.testsupport.NameNamespaceTestBase;
import io.paradaux.common.flags.NameNamespaceFlags;
import io.paradaux.treasury.model.economy.AccountType;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** PAR-501: the sweep that moves a firm out of the way of a player who took its name. */
class DisplacedFirmServiceIT extends NameNamespaceTestBase {

    private static final String KEY = DisplacedFirmService.RENAMED_MESSAGE_KEY;

    private final FirmNotificationService notifications = mock(FirmNotificationService.class);
    private final List<LogRecord> logged = new ArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logged.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };

    private DisplacedFirmServiceImpl job;
    private final UUID proprietor = UUID.randomUUID();

    @BeforeEach
    void wireJob() {
        job = new DisplacedFirmServiceImpl(flags, firmMapper, firmAccountsMapper, firms, notifications, treasury);
        Logger.getLogger(DisplacedFirmServiceImpl.class.getName()).addHandler(handler);
    }

    @AfterEach
    void unhook() {
        Logger.getLogger(DisplacedFirmServiceImpl.class.getName()).removeHandler(handler);
    }

    private List<String> warnings() {
        return logged.stream()
                .filter(r -> r.getLevel().intValue() >= Level.WARNING.intValue())
                .map(LogRecord::getMessage)
                .toList();
    }

    private List<String> infos() {
        return logged.stream()
                .filter(r -> r.getLevel() == Level.INFO)
                .map(LogRecord::getMessage)
                .toList();
    }

    // ---- the rename ----

    @Test
    void renamesToTheSuffixedNameRelabelsTheAccountAndTellsTheFirm() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();
        UUID player = login("Tilly");

        job.sweep();

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly-Firm");
        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Tilly-Firm Corporate Account");
        // The old name no longer resolves to the firm's account through the label lookup.
        assertThat(treasuryAccounts.resolveBusinessAccountByToken("Tilly")).isNull();
        assertThat(treasuryAccounts.resolveBusinessAccountByToken("Tilly-Firm").getAccountId())
                .isEqualTo(tilly.getDefaultAccountId());
        verify(notifications)
                .notifyFirm(tilly.getFirmId(), KEY, "old", "Tilly", "new", "Tilly-Firm", "player", "Tilly");
        assertThat(infos())
                .anySatisfy(line -> assertThat(line)
                        .contains("firm " + tilly.getFirmId(), "'Tilly'", "'Tilly-Firm'", "player Tilly")
                        .containsIgnoringCase(player.toString()));
        // The player kept the name.
        assertThat(directory.resolveUuidByName("Tilly")).contains(player);
    }

    @Test
    void theIdFormOfTheAccountLabelFollowsTheRename() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        treasury.renameAccount(tilly.getDefaultAccountId(), "Tilly Corporate Account (" + tilly.getFirmId() + ")");
        enforce();
        login("Tilly");

        job.sweep();

        assertThat(accountLabel(tilly.getDefaultAccountId()))
                .isEqualTo("Tilly-Firm Corporate Account (" + tilly.getFirmId() + ")");
    }

    @Test
    void fallsBackToTheIdNameWhenTheSuffixedNameIsHeldByAnotherFirm() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        firm("Tilly-Firm", UUID.randomUUID());
        enforce();
        login("Tilly");

        job.sweep();

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly-Firm-" + tilly.getFirmId());
        assertThat(accountLabel(tilly.getDefaultAccountId()))
                .isEqualTo("Tilly-Firm-" + tilly.getFirmId() + " Corporate Account");
    }

    @Test
    void fallsBackToTheIdNameWhenTheSuffixedNameIsHeldByAGovernmentAccount() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        treasury.createAccount(AccountType.GOVERNMENT, UUID.randomUUID(), "Tilly-Firm");
        enforce();
        login("Tilly");

        job.sweep();

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly-Firm-" + tilly.getFirmId());
    }

    @Test
    void leavesTheFirmAloneAndWarnsOnceWhenBothNamesAreHeld() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        firm("Tilly-Firm", UUID.randomUUID());
        treasury.createAccount(AccountType.GOVERNMENT, UUID.randomUUID(), "Tilly-Firm-" + tilly.getFirmId());
        enforce();
        login("Tilly");

        job.sweep();
        job.sweep();

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly");
        assertThat(warnings()).hasSize(1).first().asString().contains("firm " + tilly.getFirmId(), "staff");
        verify(notifications, never()).notifyFirm(anyInt(), anyString(), any(Object[].class));
    }

    @Test
    void leavesAFirmWhoseReplacementNamesWouldBeTooLongAndWarnsOnce() throws Exception {
        // 30 characters: both replacement names pass the 32 that a firm name may have.
        String longName = "Abcdefghijklmnopqrstuvwxyz0123";
        Firm firm = firm(longName, proprietor);
        enforce();
        login(longName);

        job.sweep();
        job.sweep();

        assertThat(firmName(firm.getFirmId())).isEqualTo(longName);
        assertThat(warnings()).hasSize(1).first().asString().contains("firm " + firm.getFirmId(), "too long");
        verify(firmMapper, never()).renameFirmIfUnchanged(anyInt(), anyString(), anyString());
    }

    @Test
    void aFirmTheSweepCouldNotRenameTakesNoPlaceInTheLabelStep() throws Exception {
        // The label step reads 50 firms a run, so a firm with nothing to repair must not be one of them.
        String longName = "Abcdefghijklmnopqrstuvwxyz0123";
        firm(longName, proprietor);
        enforce();
        login(longName);

        job.sweep();

        assertThat(firmMapper.listFirmsWithStaleAccountLabels(
                        NameNamespaceFlags.NAME_CLAIMS, NameNamespaceFlags.NAME_NAMESPACE))
                .isEmpty();
    }

    @Test
    void usesTheLongestNameThatStillFits() throws Exception {
        // 27 characters: "-Firm" brings it to exactly 32.
        String name = "Abcdefghijklmnopqrstuvwxyz0";
        Firm firm = firm(name, proprietor);
        enforce();
        login(name);

        job.sweep();

        assertThat(firmName(firm.getFirmId())).isEqualTo(name + "-Firm").hasSize(32);
    }

    // ---- disbanded firms ----

    @Test
    void releasesTheNameOfACompletelyDisbandedFirm() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        firms.adminDisbandFirm("Tilly", UUID.randomUUID());
        enforce();
        login("Tilly");
        assertThat(number("SELECT name_released FROM firm WHERE firm_id = " + tilly.getFirmId()))
                .isZero();

        job.sweep();

        assertThat(number("SELECT name_released FROM firm WHERE firm_id = " + tilly.getFirmId()))
                .isEqualTo(1);
        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly");
        assertThat(infos()).anySatisfy(line -> assertThat(line).contains("Released", "firm " + tilly.getFirmId()));
        verify(notifications, never()).notifyFirm(anyInt(), anyString(), any(Object[].class));
    }

    @Test
    void leavesAnIncompletelyDisbandedFirmAndWarnsOnce() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        // Archived, but its account is still linked: the drain did not finish.
        sql("UPDATE firm SET is_archived = 1 WHERE firm_id = " + tilly.getFirmId());
        enforce();
        login("Tilly");

        job.sweep();
        job.sweep();

        assertThat(number("SELECT name_released FROM firm WHERE firm_id = " + tilly.getFirmId()))
                .isZero();
        assertThat(warnings()).hasSize(1).first().asString().contains("firm " + tilly.getFirmId(), "incomplete");
    }

    // ---- the gate ----

    @Test
    void doesNothingAndAsksTheDatabaseNothingWithEitherFlagOff() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        record();
        login("Tilly");
        assertThat(number("SELECT COUNT(*) FROM name_claim_events WHERE outcome = 'DISPLACED'"))
                .isEqualTo(1);
        flags.off(dataSource);
        flags.set("economy.name_claims", true); // claims on, namespace off, as recording

        job.sweep();
        flags.set("economy.name_claims", false);
        job.sweep();
        flags.set("economy.name_namespace", true); // namespace on without claims
        job.sweep();

        verifyNoInteractions(firmMapper);
        verifyNoInteractions(notifications);
        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly");
    }

    @Test
    void ignoresADisplacementThatPredatesTheSwitchOn() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        record();
        login("Tilly");
        enforce();
        switchedOn("1 MINUTE");
        sql("UPDATE name_claim_events SET created_at = NOW() - INTERVAL 2 HOUR");

        job.sweep();

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly");
        verifyNoInteractions(notifications);
    }

    @Test
    void ignoresADisplacementOlderThanThirtyDays() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();
        switchedOn("90 DAY");
        login("Tilly");
        sql("UPDATE name_claim_events SET created_at = NOW() - INTERVAL 31 DAY");

        job.sweep();

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly");

        sql("UPDATE name_claim_events SET created_at = NOW() - INTERVAL 29 DAY");
        job.sweep();
        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly-Firm");
    }

    @Test
    void ignoresAFirmWhosePlayerHasMovedOn() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();
        UUID player = login("Tilly");
        sql("UPDATE economy_players SET current_name = 'Elsewhere' WHERE player_uuid_bin = uuid_to_bin('" + player
                + "')");

        job.sweep();

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly");
    }

    // ---- races, retries, failures ----

    @Test
    void skipsAFirmThatWasRenamedInTheMeantime() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();
        login("Tilly");
        doAnswer(call -> {
                    Object worklist = realFirmMapper.listDisplacedFirms(call.getArgument(0), call.getArgument(1));
                    sql("UPDATE firm SET display_name = 'Renamed By Staff' WHERE firm_id = " + tilly.getFirmId());
                    return worklist;
                })
                .when(firmMapper)
                .listDisplacedFirms(anyString(), anyString());

        job.sweep();

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Renamed By Staff");
        // Not renamed by the sweep, so nobody is told; the label repair brings the label along.
        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Renamed By Staff Corporate Account");
        verify(firmMapper, never()).releaseFirmName(anyInt());
        verifyNoInteractions(notifications);
    }

    @Test
    void aSecondRunChangesNothing() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();
        login("Tilly");

        job.sweep();
        job.sweep();

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly-Firm");
        verify(firmMapper, times(1)).renameFirmIfUnchanged(anyInt(), anyString(), anyString());
        verify(notifications, times(1)).notifyFirm(anyInt(), anyString(), any(Object[].class));
        verify(treasury, times(1)).renameAccount(anyInt(), anyString());
    }

    @Test
    void oneFailingFirmDoesNotStopTheOthers() throws Exception {
        Firm first = firm("Tilly", proprietor);
        Firm second = firm("Marlow", UUID.randomUUID());
        enforce();
        login("Tilly");
        login("Marlow");
        doThrow(new IllegalStateException("database hiccup"))
                .when(firmMapper)
                .renameFirmIfUnchanged(eq(first.getFirmId()), anyString(), anyString());

        job.sweep();

        assertThat(firmName(first.getFirmId())).isEqualTo("Tilly");
        assertThat(firmName(second.getFirmId())).isEqualTo("Marlow-Firm");
        assertThat(warnings()).anySatisfy(line -> assertThat(line).contains("firm " + first.getFirmId()));
    }

    @Test
    void runNeverLetsAnExceptionEscapeAndKeepsGoingNextTime() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();
        login("Tilly");
        doThrow(new IllegalStateException("down")).when(firmMapper).listDisplacedFirms(anyString(), anyString());

        var timer = new DisplacedFirmSweepJob(null, job);
        timer.run();
        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly");

        // The database is back: the same timer does the work on its next run.
        doAnswer(call -> realFirmMapper.listDisplacedFirms(call.getArgument(0), call.getArgument(1)))
                .when(firmMapper)
                .listDisplacedFirms(anyString(), anyString());
        timer.run();
        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly-Firm");
    }

    // ---- label repair ----

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void relabelsAfterACrashBetweenTheRenameAndTheRelabel(boolean idForm) throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        if (idForm) {
            treasury.renameAccount(tilly.getDefaultAccountId(), "Tilly Corporate Account (" + tilly.getFirmId() + ")");
        }
        enforce();
        login("Tilly");
        // The rename committed, the process died before the relabel.
        sql("UPDATE firm SET display_name = 'Tilly-Firm' WHERE firm_id = " + tilly.getFirmId());

        job.sweep();

        assertThat(accountLabel(tilly.getDefaultAccountId()))
                .isEqualTo(
                        idForm
                                ? "Tilly-Firm Corporate Account (" + tilly.getFirmId() + ")"
                                : "Tilly-Firm Corporate Account");
        job.sweep();
        verify(treasury, times(idForm ? 2 : 1)).renameAccount(anyInt(), anyString());
        verify(notifications, never()).notifyFirm(anyInt(), anyString(), any(Object[].class));
    }

    @Test
    void repairLeavesLabelsAProprietorChoseAlone() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        treasury.renameAccount(tilly.getDefaultAccountId(), "Tilly savings");
        enforce();
        login("Tilly");
        sql("UPDATE firm SET display_name = 'Tilly-Firm' WHERE firm_id = " + tilly.getFirmId());

        job.sweep();

        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Tilly savings");
    }

    @Test
    void leavesTheLabelsOfAFirmDisplacedBeforeTheSwitchOn() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        record();
        login("Tilly");
        // Staff renamed the firm themselves while the namespace was only recording.
        sql("UPDATE firm SET display_name = 'Tilly Traders' WHERE firm_id = " + tilly.getFirmId());
        enforce();
        switchedOn("1 MINUTE");
        sql("UPDATE name_claim_events SET created_at = NOW() - INTERVAL 2 HOUR");

        job.sweep();

        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Tilly Corporate Account");
        verify(treasury, never()).renameAccount(anyInt(), anyString());
    }

    @Test
    void stopsRepairingALabelOnceTheDisplacementIsOlderThanThirtyDays() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();
        switchedOn("90 DAY");
        login("Tilly");
        // Renamed at the time, and the relabel has failed ever since.
        sql("UPDATE firm SET display_name = 'Tilly-Firm' WHERE firm_id = " + tilly.getFirmId());
        sql("UPDATE name_claim_events SET created_at = NOW() - INTERVAL 31 DAY");

        job.sweep();

        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Tilly Corporate Account");
        verify(treasury, never()).renameAccount(anyInt(), anyString());
    }
}
