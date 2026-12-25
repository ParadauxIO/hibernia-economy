package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.threading.BusinessMessages;
import java.util.List;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class FirmNotificationServiceImplTest {

    @Mock
    FirmStaffService staff;

    @Mock
    BusinessMessages message;

    private FirmNotificationServiceImpl svc() {
        return new FirmNotificationServiceImpl(staff, message);
    }

    private static Player player(UUID id) {
        Player p = org.mockito.Mockito.mock(Player.class);
        lenient().when(p.getUniqueId()).thenReturn(id);
        return p;
    }

    @Test
    @SuppressWarnings("unchecked")
    void notifyFirm_sendsToAllOnlineMembers() {
        Player a = player(UUID.randomUUID());
        Player b = player(UUID.randomUUID());
        when(staff.getOnlineEmployees(1)).thenReturn(List.of(a, b));

        svc().notifyFirm(1, "business.notify.transfer.incoming", "amount", "$5");

        ArgumentCaptor<List<Player>> recipients = ArgumentCaptor.forClass(List.class);
        verify(message).send(recipients.capture(), eq("business.notify.transfer.incoming"), eq("amount"), eq("$5"));
        assertThat(recipients.getValue()).containsExactlyInAnyOrder(a, b);
    }

    @Test
    @SuppressWarnings("unchecked")
    void notifyFirmExcept_filtersOutTheActor() {
        UUID actor = UUID.randomUUID();
        Player actorPlayer = player(actor);
        Player other = player(UUID.randomUUID());
        when(staff.getOnlineEmployees(1)).thenReturn(List.of(actorPlayer, other));

        svc().notifyFirmExcept(1, actor, "business.notify.transfer.incoming");

        ArgumentCaptor<List<Player>> recipients = ArgumentCaptor.forClass(List.class);
        verify(message).send(recipients.capture(), eq("business.notify.transfer.incoming"));
        assertThat(recipients.getValue()).containsExactly(other);
    }

    @Test
    void noOnlineRecipients_doesNotSend() {
        when(staff.getOnlineEmployees(1)).thenReturn(List.of());
        svc().notifyFirm(1, "business.notify.transfer.incoming");
        verify(message, never()).send(any(List.class), any(), any());
    }

    @Test
    void allRecipientsExcluded_doesNotSend() {
        UUID actor = UUID.randomUUID();
        Player actorPlayer = player(actor);
        when(staff.getOnlineEmployees(1)).thenReturn(List.of(actorPlayer));
        svc().notifyFirmExcept(1, actor, "business.notify.transfer.incoming");
        verify(message, never()).send(any(List.class), any(), any());
    }

    @Test
    void deliveryIsBestEffort_swallowsExceptions() {
        // A resolution failure (e.g. firm vanished) must not propagate to the caller.
        when(staff.getOnlineEmployees(1)).thenThrow(new RuntimeException("boom"));
        svc().notifyFirm(1, "business.notify.transfer.incoming");
        verify(message, never()).send(any(List.class), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void notifyFirmWithPermission_sendsOnlyToMembersHoldingIt() {
        UUID allowedId = UUID.randomUUID();
        UUID deniedId = UUID.randomUUID();
        Player allowed = player(allowedId);
        Player denied = player(deniedId);
        when(staff.getOnlineEmployees(1)).thenReturn(List.of(allowed, denied));
        when(staff.hasPermission(1, allowedId, RolePermission.SALES_READ)).thenReturn(true);
        when(staff.hasPermission(1, deniedId, RolePermission.SALES_READ)).thenReturn(false);

        svc().notifyFirm(1, RolePermission.SALES_READ, "business.sales.notify.single.sold", "qty", 1);

        ArgumentCaptor<List<Player>> recipients = ArgumentCaptor.forClass(List.class);
        verify(message).send(recipients.capture(), eq("business.sales.notify.single.sold"), eq("qty"), eq(1));
        assertThat(recipients.getValue()).containsExactly(allowed);
    }

    @Test
    void notifyFirmWithPermission_noOneHoldsIt_doesNotSend() {
        UUID id = UUID.randomUUID();
        Player only = player(id);
        when(staff.getOnlineEmployees(1)).thenReturn(List.of(only));
        when(staff.hasPermission(1, id, RolePermission.FINANCE_READ)).thenReturn(false);

        svc().notifyFirm(1, RolePermission.FINANCE_READ, "business.debit.notify.accepted");

        verify(message, never()).send(any(List.class), any(), any());
    }
}
