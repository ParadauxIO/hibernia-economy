package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.business.internal.model.FirmAccount;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.Account;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** PAR-501: which account labels follow a firm to its new name, and that one failure never stops the rest. */
@ExtendWith(MockitoExtension.class)
class CorporateAccountLabelsTest {

    private static final int FIRM = 7;

    @Mock
    FirmAccountsMapper firmAccounts;

    @Mock
    TreasuryApi treasury;

    private final Logger logger = Logger.getLogger("Business");
    private final List<LogRecord> warnings = new ArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            if (Level.WARNING.equals(record.getLevel())) warnings.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };

    private CorporateAccountLabels labels;

    @BeforeEach
    void setUp() {
        logger.addHandler(handler);
        labels = new CorporateAccountLabels(firmAccounts, treasury);
    }

    @AfterEach
    void tearDown() {
        logger.removeHandler(handler);
    }

    private void linked(int... accountIds) {
        when(firmAccounts.listAccountsByFirm(FIRM))
                .thenReturn(IntStream.of(accountIds)
                        .mapToObj(id -> new FirmAccount(FIRM, id, null))
                        .toList());
    }

    private void labelled(int accountId, String label) {
        when(treasury.getAccountById(accountId))
                .thenReturn(Account.builder()
                        .accountId(accountId)
                        .displayName(label)
                        .build());
    }

    @Test
    void relabelsTheLabelFirmCreationGives() {
        linked(70);
        labelled(70, "Tilly Corporate Account");

        assertThat(labels.relabel(FIRM, "Tilly", "Tilly-Firm")).isEqualTo(1);

        verify(treasury).renameAccount(70, "Tilly-Firm Corporate Account");
    }

    @Test
    void relabelsTheLabelThatCarriesTheFirmIdAndKeepsTheId() {
        linked(70);
        labelled(70, "Tilly Corporate Account (7)");

        assertThat(labels.relabel(FIRM, "Tilly", "Tilly-Firm")).isEqualTo(1);

        verify(treasury).renameAccount(70, "Tilly-Firm Corporate Account (7)");
    }

    @Test
    void matchesTheOldNameWhateverItsCase() {
        linked(70, 71);
        labelled(70, "TILLY corporate account");
        labelled(71, "tilly CORPORATE ACCOUNT (7)");

        assertThat(labels.relabel(FIRM, "Tilly", "Tilly-Firm")).isEqualTo(2);

        verify(treasury).renameAccount(70, "Tilly-Firm Corporate Account");
        verify(treasury).renameAccount(71, "Tilly-Firm Corporate Account (7)");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Savings", // a label the proprietor chose
                "Tilly", // the bare name
                "Tilly Corporate Account 2", // nearly the creation label
                "Tilly Corporate Account (8)", // another firm's id
                "Tillys Corporate Account", // another firm's name
                "Tilly-Firm Corporate Account" // the new label already
            })
    void leavesEveryOtherLabelAlone(String label) {
        linked(70);
        labelled(70, label);

        assertThat(labels.relabel(FIRM, "Tilly", "Tilly-Firm")).isZero();

        verify(treasury, never()).renameAccount(anyInt(), anyString());
        // Most labels are somebody's own choice, so passing one over is not worth a line in the log.
        assertThat(warnings).isEmpty();
    }

    @Test
    void aRenameThatOnlyChangesCaseRewritesTheLabelInTheNewCase() {
        linked(70, 71);
        labelled(70, "tilly Corporate Account");
        // This one already reads as the new name, so writing it again would change nothing.
        labelled(71, "Tilly Corporate Account (7)");

        assertThat(labels.relabel(FIRM, "tilly", "Tilly")).isEqualTo(1);

        verify(treasury).renameAccount(70, "Tilly Corporate Account");
        verify(treasury, times(1)).renameAccount(anyInt(), anyString());
    }

    @Test
    void skipsAnAccountThatIsGoneOrHasNoLabel() {
        linked(70, 71, 72);
        when(treasury.getAccountById(70)).thenReturn(null);
        when(treasury.getAccountById(71))
                .thenReturn(Account.builder().accountId(71).build());
        labelled(72, "Tilly Corporate Account");

        assertThat(labels.relabel(FIRM, "Tilly", "Tilly-Firm")).isEqualTo(1);

        verify(treasury).renameAccount(72, "Tilly-Firm Corporate Account");
        verify(treasury, times(1)).renameAccount(anyInt(), anyString());
        assertThat(warnings).isEmpty();
    }

    @Test
    void oneAccountFailingDoesNotStopTheOthersAndIsNotCounted() {
        linked(70, 71, 72);
        labelled(70, "Tilly Corporate Account");
        when(treasury.getAccountById(71)).thenThrow(new IllegalStateException("treasury down"));
        labelled(72, "Tilly Corporate Account (7)");
        doThrow(new IllegalStateException("refused")).when(treasury).renameAccount(70, "Tilly-Firm Corporate Account");

        assertThat(labels.relabel(FIRM, "Tilly", "Tilly-Firm")).isEqualTo(1);

        verify(treasury).renameAccount(72, "Tilly-Firm Corporate Account (7)");
        assertThat(warnings)
                .extracting(LogRecord::getMessage)
                .satisfiesExactly(
                        first -> assertThat(first).contains("Could not relabel account 70 of firm 7"),
                        second -> assertThat(second).contains("Could not relabel account 71 of firm 7"));
    }

    @Test
    void aFirmWhoseAccountsCannotBeListedIsLeftAlone() {
        when(firmAccounts.listAccountsByFirm(FIRM)).thenThrow(new IllegalStateException("db down"));

        assertThat(labels.relabel(FIRM, "Tilly", "Tilly-Firm")).isZero();

        verifyNoInteractions(treasury);
        assertThat(warnings)
                .extracting(LogRecord::getMessage)
                .singleElement()
                .asString()
                .contains("Could not list the accounts of firm 7");
    }
}
