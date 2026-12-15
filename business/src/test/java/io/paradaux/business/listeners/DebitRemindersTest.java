package io.paradaux.business.listeners;

import static org.mockito.Mockito.*;

import io.paradaux.business.commands.DirectDebitCommands;
import io.paradaux.business.internal.model.directdebit.DirectDebitMandate;
import io.paradaux.business.internal.model.directdebit.DirectDebitStatus;
import io.paradaux.business.mappers.DirectDebitMapper;
import io.paradaux.business.services.DirectDebitService;
import io.paradaux.business.services.OnlineRosterCache;
import io.paradaux.business.threading.BusinessMessages;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DebitRemindersTest {
    @Test
    void joinSkipsExpiredAndActiveAndPollDoesNotRepeat() {
        var service = mock(DirectDebitService.class);
        var mapper = mock(DirectDebitMapper.class);
        var messages = mock(BusinessMessages.class);
        var roster = mock(OnlineRosterCache.class);
        var player = UUID.randomUUID();
        var reminders = new DebitReminders(null, service, mapper, mock(DirectDebitCommands.class), messages, roster);
        when(roster.snapshot()).thenReturn(Set.of(player));
        reminders.remind(player);
        verifyNoInteractions(messages);
        when(service.isEnabled()).thenReturn(true);
        var pending = new DirectDebitMandate();
        pending.setPayerUuid(player.toString());
        pending.setMandateId(42L);
        pending.setStatus(DirectDebitStatus.PENDING);
        pending.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusDays(1));
        var expired = new DirectDebitMandate();
        expired.setStatus(DirectDebitStatus.PENDING);
        expired.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        var active = new DirectDebitMandate();
        active.setStatus(DirectDebitStatus.ACTIVE);
        when(service.listForPayer(player)).thenReturn(List.of(expired, active, pending));
        when(mapper.recentRequests(any(), any())).thenReturn(List.of(pending));
        reminders.remind(player);
        reminders.poll();
        verify(messages).send(player, "business.debit.pending", "count", 1);
        verify(messages).send(eq(player), eq("business.debit.propose.received"), any(Object[].class));
        verifyNoMoreInteractions(messages);
    }
}
