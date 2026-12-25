package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.testsupport.NameNamespaceTestBase;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountType;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * PAR-501: the two Business paths that give a firm a name, create and rename, with the flags off,
 * recording only and enforcing; and the corporate account label that follows a rename.
 */
class FirmNamePathsIT extends NameNamespaceTestBase {

    private static final String PLAYER_SENTENCE =
            "That name is a player's name. Choose another name or ask an administrator.";
    private static final String GOVERNMENT_SENTENCE =
            "That name is a government account's name. Choose another name or ask an administrator.";

    private final UUID proprietor = UUID.randomUUID();

    private Account extraAccount(Firm firm, String label) {
        Account account = treasury.createAccount(AccountType.BUSINESS, proprietor, label);
        firmAccountsMapper.insertFirmAccount(firm.getFirmId(), account.getAccountId());
        return account;
    }

    // ---- 4.3a: the label follows the rename ----

    @Test
    void bothLabelFormsFollowARenameWhenEnforcingAndOtherLabelsAreLeftAlone() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        Account withId = extraAccount(tilly, "Tilly Corporate Account (" + tilly.getFirmId() + ")");
        Account shouting = extraAccount(tilly, "TILLY CORPORATE ACCOUNT");
        Account savings = extraAccount(tilly, "Tilly Savings");
        Account other = extraAccount(tilly, "Tilly Corporate Account (999)");
        Account foreign = treasury.createAccount(AccountType.BUSINESS, proprietor, "Tilly Corporate Account");
        enforce();

        Firm renamed = firms.renameFirm("Tilly", "Marlow");

        assertThat(renamed.getDisplayName()).isEqualTo("Marlow");
        assertThat(firmName(tilly.getFirmId())).isEqualTo("Marlow");
        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Marlow Corporate Account");
        assertThat(accountLabel(withId.getAccountId()))
                .isEqualTo("Marlow Corporate Account (" + tilly.getFirmId() + ")");
        assertThat(accountLabel(shouting.getAccountId())).isEqualTo("Marlow Corporate Account");
        assertThat(accountLabel(savings.getAccountId())).isEqualTo("Tilly Savings");
        assertThat(accountLabel(other.getAccountId())).isEqualTo("Tilly Corporate Account (999)");
        // An account that is not linked to the firm is never touched, even with the same label.
        assertThat(accountLabel(foreign.getAccountId())).isEqualTo("Tilly Corporate Account");
    }

    @Test
    void theRenameIsCommittedBeforeTheLabelsAreTouched() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();
        List<String> nameSeenByAnotherConnection = new ArrayList<>();
        doAnswer(call -> {
                    // Another connection sees only committed rows, as Treasury's own connection does.
                    nameSeenByAnotherConnection.add(firmName(tilly.getFirmId()));
                    return call.callRealMethod();
                })
                .when(treasury)
                .renameAccount(anyInt(), anyString());

        firms.renameFirm("Tilly", "Marlow");

        assertThat(nameSeenByAnotherConnection).containsExactly("Marlow");
        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Marlow Corporate Account");
    }

    @Test
    void aRenameThatChangesNothingWritesNoLabel() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();

        firms.renameFirm("Tilly", "Tilly");

        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Tilly Corporate Account");
        verify(treasury, never()).renameAccount(anyInt(), anyString());
    }

    @Test
    void labelsStayAsTheyAreWhenTheFlagsAreOffOrOnlyRecording() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        off();
        firms.renameFirm("Tilly", "Marlow");
        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Tilly Corporate Account");

        record();
        firms.renameFirm("Marlow", "Quill");
        assertThat(firmName(tilly.getFirmId())).isEqualTo("Quill");
        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Tilly Corporate Account");
        verify(treasury, never()).renameAccount(anyInt(), anyString());
    }

    @Test
    void aFailedRelabelIsLoggedWithBothIdsAndDoesNotFailTheRename() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();
        doThrow(new IllegalStateException("treasury down")).when(treasury).renameAccount(anyInt(), anyString());
        List<String> warnings = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                warnings.add(record.getMessage());
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        Logger.getLogger("Business").addHandler(handler);
        try {
            Firm renamed = firms.renameFirm("Tilly", "Marlow");
            assertThat(renamed.getDisplayName()).isEqualTo("Marlow");
        } finally {
            Logger.getLogger("Business").removeHandler(handler);
        }

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Marlow");
        assertThat(warnings)
                .singleElement()
                .satisfies(line -> assertThat(line)
                        .contains("account " + tilly.getDefaultAccountId(), "firm " + tilly.getFirmId()));
    }

    @Test
    void aRejectedRenameRelabelsNothing() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        enforce();

        assertThatThrownBy(() -> firms.renameFirm("Tilly", "9 lives")).isInstanceOf(BadCommandException.class);
        assertThatThrownBy(() -> firms.renameFirm("Nobody", "Marlow")).isInstanceOf(BadCommandException.class);

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly");
        verify(treasury, never()).renameAccount(anyInt(), anyString());
    }

    // ---- 4.3d: a refused name reaches the player as the sentence ----

    @Test
    void creatingAFirmWithAPlayersNameIsRefusedWithTheSentenceAndLeavesNothingBehind() throws Exception {
        login("Tilly");
        enforce();
        long accountsBefore = number("SELECT COUNT(*) FROM accounts");

        assertThatThrownBy(() -> firm("Tilly", proprietor))
                .isInstanceOf(BadCommandException.class)
                .hasMessage(PLAYER_SENTENCE);

        assertThat(number("SELECT COUNT(*) FROM firm")).isZero();
        assertThat(number("SELECT COUNT(*) FROM accounts")).isEqualTo(accountsBefore);
        verify(treasury, never()).createAccount(any(), any(), anyString());
        assertThat(number("SELECT COUNT(*) FROM firm_creation_lock")).isZero();
    }

    @Test
    void creatingAFirmWithAGovernmentAccountsNameIsRefusedWithTheSentence() throws Exception {
        treasury.createAccount(AccountType.GOVERNMENT, UUID.randomUUID(), "Fisheries");
        enforce();

        assertThatThrownBy(() -> firm("fisheries", proprietor))
                .isInstanceOf(BadCommandException.class)
                .hasMessage(GOVERNMENT_SENTENCE);
        assertThat(number("SELECT COUNT(*) FROM firm")).isZero();
    }

    @Test
    void creatingAFirmWithAHeldNameStillWorksWhileOffOrRecording() throws Exception {
        login("Tilly");
        Firm off = firm("Tilly", proprietor);
        assertThat(off.getDefaultAccountId()).isNotNull();
        sql("DELETE FROM firm_accounts");
        sql("UPDATE firm SET default_account_id = NULL");
        sql("DELETE FROM firm");
        record();
        Firm recording = firm("Tilly", proprietor);
        assertThat(recording.getFirmId()).isPositive();
        assertThat(number("SELECT COUNT(*) FROM name_claim_events WHERE outcome = 'WOULD_REFUSE'"))
                .isEqualTo(1);
    }

    @Test
    void renamingToAHeldNameIsRefusedWithTheSentenceAndChangesNothing() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        login("Marlow");
        treasury.createAccount(AccountType.GOVERNMENT, UUID.randomUUID(), "Fisheries");
        enforce();

        assertThatThrownBy(() -> firms.renameFirm("Tilly", "Marlow"))
                .isInstanceOf(BadCommandException.class)
                .hasMessage(PLAYER_SENTENCE);
        assertThatThrownBy(() -> firms.renameFirm("Tilly", "Fisheries"))
                .isInstanceOf(BadCommandException.class)
                .hasMessage(GOVERNMENT_SENTENCE);

        assertThat(firmName(tilly.getFirmId())).isEqualTo("Tilly");
        assertThat(accountLabel(tilly.getDefaultAccountId())).isEqualTo("Tilly Corporate Account");
        verify(treasury, never()).renameAccount(eq(tilly.getDefaultAccountId()), anyString());
    }

    @Test
    void renamingToAHeldNameWorksWhileOffOrRecording() throws Exception {
        Firm tilly = firm("Tilly", proprietor);
        login("Marlow");
        firms.renameFirm("Tilly", "Marlow");
        assertThat(firmName(tilly.getFirmId())).isEqualTo("Marlow");
        record();
        firms.renameFirm("Marlow", "Marlow");
        firms.renameFirm("Marlow", "Quill");
        login("Quill");
        firms.renameFirm("Quill", "Marlow");
        assertThat(firmName(tilly.getFirmId())).isEqualTo("Marlow");
    }
}
