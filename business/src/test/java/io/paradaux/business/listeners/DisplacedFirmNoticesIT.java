package io.paradaux.business.listeners;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.services.DisplacedFirmService;
import io.paradaux.business.services.FirmNotificationService;
import io.paradaux.business.services.OnlineRosterCache;
import io.paradaux.business.services.impl.DisplacedFirmServiceImpl;
import io.paradaux.business.testsupport.NameNamespaceTestBase;
import io.paradaux.business.threading.BusinessMessages;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** PAR-501: the notice a proprietor gets on joining after the sweep renamed their firm. */
class DisplacedFirmNoticesIT extends NameNamespaceTestBase {

    private static final String KEY = DisplacedFirmService.RENAMED_MESSAGE_KEY;

    private final BusinessMessages messages = mock(BusinessMessages.class);
    private final OnlineRosterCache roster = mock(OnlineRosterCache.class);
    private final UUID proprietor = UUID.randomUUID();
    private DisplacedFirmServiceImpl displaced;
    private DisplacedFirmNotices notices;
    private Firm tilly;

    @BeforeEach
    void wire() throws Exception {
        displaced = new DisplacedFirmServiceImpl(
                flags, firmMapper, firmAccountsMapper, firms, mock(FirmNotificationService.class), treasury);
        notices = new DisplacedFirmNotices(null, displaced, messages, roster);
        when(roster.snapshot()).thenReturn(Set.of(proprietor));
        tilly = firm("Tilly", proprietor);
        enforce();
        login("Tilly");
        new DisplacedFirmServiceImpl(
                        flags, realFirmMapper, firmAccountsMapper, firms, mock(FirmNotificationService.class), treasury)
                .sweep();
        org.junit.jupiter.api.Assertions.assertEquals("Tilly-Firm", firmName(tilly.getFirmId()));
    }

    @Test
    void theProprietorIsToldOncePerFirmWithBothNamesAndThePlayer() {
        notices.notice(proprietor);

        verify(messages).send(proprietor, KEY, "old", "Tilly", "new", "Tilly-Firm", "player", "Tilly");
        org.mockito.Mockito.verifyNoMoreInteractions(messages);
    }

    @Test
    void aProprietorWithTwoDisplacedFirmsGetsOneMessageEach() throws Exception {
        firm("Marlow", proprietor);
        login("Marlow");
        new DisplacedFirmServiceImpl(
                        flags, realFirmMapper, firmAccountsMapper, firms, mock(FirmNotificationService.class), treasury)
                .sweep();

        notices.notice(proprietor);

        verify(messages).send(proprietor, KEY, "old", "Tilly", "new", "Tilly-Firm", "player", "Tilly");
        verify(messages).send(proprietor, KEY, "old", "Marlow", "new", "Marlow-Firm", "player", "Marlow");
    }

    @Test
    void thePlayerIsNamedAsTheyWereWhenTheyTookTheName() throws Exception {
        sql("UPDATE economy_players SET current_name = 'SomeoneElse' WHERE current_name = 'Tilly'");

        notices.notice(proprietor);

        verify(messages).send(proprietor, KEY, "old", "Tilly", "new", "Tilly-Firm", "player", "Tilly");
    }

    @Test
    void anotherPlayerIsToldNothing() {
        UUID stranger = UUID.randomUUID();
        when(roster.snapshot()).thenReturn(Set.of(stranger));

        notices.notice(stranger);

        verifyNoInteractions(messages);
    }

    @Test
    void aDisplacementOlderThanSevenDaysIsNotMentioned() throws Exception {
        sql("UPDATE name_claim_events SET created_at = NOW() - INTERVAL 8 DAY");

        notices.notice(proprietor);

        verifyNoInteractions(messages);
    }

    @Test
    void aFirmThatWasNotRenamedIsNotMentioned() throws Exception {
        off(); // a firm can only be given a player's name while the namespace is not enforced
        sql("UPDATE firm SET display_name = 'Tilly' WHERE firm_id = " + tilly.getFirmId());
        enforce();

        notices.notice(proprietor);

        verifyNoInteractions(messages);
    }

    @Test
    void aDisbandedFirmIsNotMentioned() throws Exception {
        sql("UPDATE firm SET is_archived = 1 WHERE firm_id = " + tilly.getFirmId());

        notices.notice(proprietor);

        verifyNoInteractions(messages);
    }

    @Test
    void nothingIsSentAndNothingIsAskedWhileOffOrOnlyRecording() throws Exception {
        record();
        notices.notice(proprietor);
        off();
        notices.notice(proprietor);

        verifyNoInteractions(messages);
        verify(firmMapper, never()).listRenamedForProprietor(anyString());
        verify(messages, never()).send(any(UUID.class), anyString(), any(Object[].class));
    }

    @Test
    void aProprietorWhoIsNotOnlineIsSkipped() {
        when(roster.snapshot()).thenReturn(Set.of());

        notices.notice(proprietor);

        verifyNoInteractions(messages);
        verify(firmMapper, never()).listRenamedForProprietor(anyString());
    }
}
