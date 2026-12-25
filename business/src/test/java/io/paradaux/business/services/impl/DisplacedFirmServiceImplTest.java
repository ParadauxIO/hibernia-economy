package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.business.internal.model.DisplacedFirm;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmAccount;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.services.DisplacedFirmService;
import io.paradaux.business.services.FirmNotificationService;
import io.paradaux.business.services.FirmService;
import io.paradaux.common.flags.NameNamespaceFlags;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.Account;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * PAR-501: the decisions the displaced-firm sweep makes, one firm at a time, without a database.
 * {@code DisplacedFirmServiceIT} runs the same sweep against MariaDB and proves the SQL behind it.
 */
@ExtendWith(MockitoExtension.class)
class DisplacedFirmServiceImplTest {

    private static final String CLAIMS = NameNamespaceFlags.NAME_CLAIMS;
    private static final String NAMESPACE = NameNamespaceFlags.NAME_NAMESPACE;
    private static final String KEY = DisplacedFirmService.RENAMED_MESSAGE_KEY;
    private static final String PLAYER = "0b0e1bd4-6a7f-4c3a-9a51-3f2f0c1d7e10";

    @Mock
    FirmMapper firms;

    @Mock
    FirmAccountsMapper firmAccounts;

    @Mock
    FirmService firmService;

    @Mock
    FirmNotificationService notifications;

    @Mock
    TreasuryApi treasury;

    private final Set<String> flagsOn = new HashSet<>(Set.of(CLAIMS, NAMESPACE));
    private final Logger logger = Logger.getLogger(DisplacedFirmServiceImpl.class.getName());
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

    private DisplacedFirmServiceImpl service;

    @BeforeEach
    void setUp() {
        logger.addHandler(handler);
        service = new DisplacedFirmServiceImpl(
                flagsOn::contains, firms, firmAccounts, firmService, notifications, treasury);
    }

    @AfterEach
    void tearDown() {
        logger.removeHandler(handler);
    }

    // ---- with a flag off ----

    @ParameterizedTest
    @ValueSource(strings = {"", CLAIMS, NAMESPACE})
    void asksNobodyAnythingUnlessBothFlagsAreOn(String theOnlyFlagOn) {
        flagsOn.clear();
        if (!theOnlyFlagOn.isEmpty()) flagsOn.add(theOnlyFlagOn);

        service.sweep();
        List<DisplacedFirm> renamed = service.renamedFirmsOf(UUID.randomUUID());

        assertThat(renamed).isEmpty();
        verifyNoInteractions(firms, firmAccounts, firmService, notifications, treasury);
    }

    // ---- an active firm ----

    @Test
    void renamesAnActiveFirmAndTellsItsMembers() {
        worklist(active(7, "Tilly"));
        when(firms.renameFirmIfUnchanged(7, "Tilly", "Tilly-Firm")).thenReturn(1);

        service.sweep();

        verify(notifications).notifyFirm(7, KEY, "old", "Tilly", "new", "Tilly-Firm", "player", "Tilly");
        verify(firms, times(1)).renameFirmIfUnchanged(anyInt(), anyString(), anyString());
        assertThat(messages(Level.INFO)).singleElement().asString().contains("Renamed firm 7 'Tilly' to 'Tilly-Firm'");
        assertThat(messages(Level.WARNING)).isEmpty();
    }

    @Test
    void usesTheNameWithTheFirmIdWhenTheFirstReplacementIsHeld() {
        worklist(active(7, "Tilly"));
        when(firms.renameFirmIfUnchanged(7, "Tilly", "Tilly-Firm")).thenThrow(heldByAnother());
        when(firms.renameFirmIfUnchanged(7, "Tilly", "Tilly-Firm-7")).thenReturn(1);

        service.sweep();

        verify(notifications).notifyFirm(7, KEY, "old", "Tilly", "new", "Tilly-Firm-7", "player", "Tilly");
        assertThat(messages(Level.WARNING)).isEmpty();
    }

    @Test
    void leavesAFirmForStaffWhenBothReplacementsAreHeldAndSaysSoOnce() {
        worklist(active(7, "Tilly"));
        when(firms.renameFirmIfUnchanged(eq(7), eq("Tilly"), anyString())).thenThrow(heldByAnother());

        service.sweep();
        service.sweep();

        verify(firms, times(2)).renameFirmIfUnchanged(7, "Tilly", "Tilly-Firm");
        verify(firms, times(2)).renameFirmIfUnchanged(7, "Tilly", "Tilly-Firm-7");
        verifyNoInteractions(notifications);
        assertThat(messages(Level.WARNING))
                .singleElement()
                .asString()
                .contains("Could not rename firm 7 'Tilly'")
                .contains("Leaving it for staff");
    }

    @Test
    void asksForAReplacementThatIsExactlyAsLongAsANameMayBe() {
        String name = "A".repeat(27); // with "-Firm" it is 32 characters
        worklist(active(7, name));
        when(firms.renameFirmIfUnchanged(7, name, name + "-Firm")).thenReturn(1);

        service.sweep();

        verify(notifications).notifyFirm(7, KEY, "old", name, "new", name + "-Firm", "player", name);
    }

    @Test
    void neverAsksForAReplacementThatIsTooLong() {
        String name = "A".repeat(28); // with "-Firm" it is 33 characters
        worklist(active(7, name));

        service.sweep();

        verify(firms, never()).renameFirmIfUnchanged(anyInt(), anyString(), anyString());
        verifyNoInteractions(notifications);
        assertThat(messages(Level.WARNING)).singleElement().asString().contains("Could not rename firm 7");
    }

    @Test
    void skipsOnlyTheReplacementThatIsTooLong() {
        String name = "A".repeat(27); // "-Firm" fits, "-Firm-7" does not
        worklist(active(7, name));
        when(firms.renameFirmIfUnchanged(7, name, name + "-Firm")).thenThrow(heldByAnother());

        service.sweep();

        verify(firms, times(1)).renameFirmIfUnchanged(anyInt(), anyString(), anyString());
        verifyNoInteractions(notifications);
        assertThat(messages(Level.WARNING)).singleElement().asString().contains("Could not rename firm 7");
    }

    @Test
    void stopsWhenSomeoneElseRenamedOrDisbandedTheFirmFirst() {
        worklist(active(7, "Tilly"));
        when(firms.renameFirmIfUnchanged(7, "Tilly", "Tilly-Firm")).thenReturn(0);

        service.sweep();

        verify(firms, times(1)).renameFirmIfUnchanged(anyInt(), anyString(), anyString());
        verifyNoInteractions(notifications);
        assertThat(logged).isEmpty();
    }

    @Test
    void aFailureOnOneFirmIsLoggedAndTheRestOfThePassStillRuns() {
        worklist(active(1, "Alpha"), active(2, "Beta"));
        when(firms.renameFirmIfUnchanged(1, "Alpha", "Alpha-Firm")).thenThrow(new IllegalStateException("db down"));
        when(firms.renameFirmIfUnchanged(2, "Beta", "Beta-Firm")).thenReturn(1);

        service.sweep();

        // Only a held name moves on to the next replacement; any other failure ends that firm's turn.
        verify(firms, never()).renameFirmIfUnchanged(1, "Alpha", "Alpha-Firm-1");
        verify(notifications).notifyFirm(2, KEY, "old", "Beta", "new", "Beta-Firm", "player", "Beta");
        verify(firms).listFirmsWithStaleAccountLabels(CLAIMS, NAMESPACE);
        assertThat(messages(Level.WARNING)).singleElement().asString().contains("Could not handle displaced firm 1");
    }

    @Test
    void aWorklistThatCannotBeLoadedIsThrown() {
        when(firms.listDisplacedFirms(CLAIMS, NAMESPACE)).thenThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> service.sweep())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("db down");
    }

    // ---- a disbanded firm ----

    @Test
    void releasesTheNameOfACompletelyDisbandedFirm() {
        Firm firm = firm(9);
        worklist(disbanded(9, "Tilly"));
        when(firmService.getAnyFirmById(9)).thenReturn(firm);
        when(firmService.isDisbandIncomplete(firm)).thenReturn(false);
        when(firms.releaseFirmName(9)).thenReturn(1);

        service.sweep();

        verify(firms).releaseFirmName(9);
        verify(firms, never()).renameFirmIfUnchanged(anyInt(), anyString(), anyString());
        verifyNoInteractions(notifications);
        assertThat(messages(Level.INFO))
                .singleElement()
                .asString()
                .contains("Released the name of disbanded firm 9 'Tilly'");
    }

    @Test
    void saysNothingWhenTheNameWasAlreadyReleased() {
        Firm firm = firm(9);
        worklist(disbanded(9, "Tilly"));
        when(firmService.getAnyFirmById(9)).thenReturn(firm);
        when(firms.releaseFirmName(9)).thenReturn(0);

        service.sweep();

        assertThat(logged).isEmpty();
    }

    @Test
    void leavesAnIncompleteDisbandForStaffAndSaysSoOnce() {
        Firm firm = firm(9);
        worklist(disbanded(9, "Tilly"));
        when(firmService.getAnyFirmById(9)).thenReturn(firm);
        when(firmService.isDisbandIncomplete(firm)).thenReturn(true);

        service.sweep();
        service.sweep();

        verify(firms, never()).releaseFirmName(anyInt());
        assertThat(messages(Level.WARNING))
                .singleElement()
                .asString()
                .contains("Disbanded firm 9 'Tilly'")
                .contains("its disband is incomplete");
    }

    @Test
    void ignoresADisbandedFirmThatNoLongerExists() {
        worklist(disbanded(9, "Tilly"));
        when(firmService.getAnyFirmById(9)).thenReturn(null);

        service.sweep();

        verify(firmService, never()).isDisbandIncomplete(any());
        verify(firms, never()).releaseFirmName(anyInt());
        assertThat(logged).isEmpty();
    }

    // ---- corporate account labels ----

    @Test
    void bringsAStaleCorporateAccountLabelInLineWithTheFirmsNameNow() {
        when(firms.listFirmsWithStaleAccountLabels(CLAIMS, NAMESPACE))
                .thenReturn(List.of(stale(7, "Tilly-Firm", "Tilly")));
        when(firmAccounts.listAccountsByFirm(7)).thenReturn(List.of(new FirmAccount(7, 70, null)));
        when(treasury.getAccountById(70))
                .thenReturn(Account.builder()
                        .accountId(70)
                        .displayName("Tilly Corporate Account")
                        .build());

        service.sweep();

        verify(treasury).renameAccount(70, "Tilly-Firm Corporate Account");
        assertThat(messages(Level.INFO))
                .singleElement()
                .asString()
                .contains("Relabelled 1 corporate account(s) of firm 7 from 'Tilly' to 'Tilly-Firm'");
    }

    @Test
    void saysNothingAboutAFirmWhoseLabelsNeededNoChange() {
        when(firms.listFirmsWithStaleAccountLabels(CLAIMS, NAMESPACE))
                .thenReturn(List.of(stale(7, "Tilly-Firm", "Tilly")));
        when(firmAccounts.listAccountsByFirm(7)).thenReturn(List.of());

        service.sweep();

        verifyNoInteractions(treasury);
        assertThat(logged).isEmpty();
    }

    @Test
    void aFailedLookForStaleLabelsWaitsForTheNextPass() {
        when(firms.listFirmsWithStaleAccountLabels(CLAIMS, NAMESPACE)).thenThrow(new IllegalStateException("db down"));

        service.sweep();

        verifyNoInteractions(firmAccounts, treasury);
        assertThat(messages(Level.WARNING))
                .singleElement()
                .asString()
                .contains("Could not look for stale corporate account labels");
    }

    // ---- the proprietor notice ----

    @Test
    void listsAProprietorsRenamedFirms() {
        UUID proprietor = UUID.fromString("5f0f6f3e-8c1f-4f0a-9d53-1c2a7b9e4d11");
        List<DisplacedFirm> renamed = List.of(stale(7, "Tilly-Firm", "Tilly"));
        when(firms.listRenamedForProprietor("5f0f6f3e-8c1f-4f0a-9d53-1c2a7b9e4d11"))
                .thenReturn(renamed);

        assertThat(service.renamedFirmsOf(proprietor)).isEqualTo(renamed);
    }

    // ---- helpers ----

    private void worklist(DisplacedFirm... entries) {
        when(firms.listDisplacedFirms(CLAIMS, NAMESPACE)).thenReturn(List.of(entries));
    }

    private static DisplacedFirm active(int firmId, String name) {
        return new DisplacedFirm(firmId, name, false, false, PLAYER, name, null);
    }

    private static DisplacedFirm disbanded(int firmId, String name) {
        return new DisplacedFirm(firmId, name, true, false, PLAYER, name, null);
    }

    private static DisplacedFirm stale(int firmId, String nameNow, String nameWhenDisplaced) {
        return new DisplacedFirm(firmId, nameNow, false, false, null, null, nameWhenDisplaced);
    }

    private static Firm firm(int firmId) {
        Firm firm = new Firm();
        firm.setFirmId(firmId);
        return firm;
    }

    /** What the database raises when the name belongs to somebody else, wrapped as MyBatis wraps it. */
    private static RuntimeException heldByAnother() {
        return new RuntimeException(new SQLException("GLOBAL_NAME_CONFLICT: name held by PLAYER 0B0E", "45000", 1644));
    }

    private List<String> messages(Level level) {
        return logged.stream()
                .filter(record -> level.equals(record.getLevel()))
                .map(LogRecord::getMessage)
                .toList();
    }
}
