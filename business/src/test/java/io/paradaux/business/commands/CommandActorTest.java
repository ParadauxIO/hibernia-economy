package io.paradaux.business.commands;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.business.commands.resolvers.ExactFirmPlayer;
import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.internal.model.FirmEmployee;
import io.paradaux.business.internal.model.FirmPlayer;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmNotificationService;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.business.services.FirmRequestService;
import io.paradaux.business.services.FirmRoleService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.business.threading.MainThreadAccess;
import io.paradaux.business.utils.DateUtils;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

/**
 * The firm-role, staff and request commands hand the sender's own UUID to the service as the
 * acting player: the proprietor-only rules in those services key on it (ADT-293). Service refusals
 * reach the caller and no roster or role line is sent first.
 */
class CommandActorTest {
    private final UUID actor = UUID.randomUUID();
    private final UUID target = UUID.randomUUID();
    private final Player sender = mock(Player.class);
    private final OfflinePlayer targetPlayer = mock(OfflinePlayer.class);
    private final BusinessMessages message = mock(BusinessMessages.class);
    private final FirmRoleService roles = mock(FirmRoleService.class);
    private final FirmRequestService requests = mock(FirmRequestService.class);
    private final FirmStaffService staff = mock(FirmStaffService.class);
    private final FirmService firms = mock(FirmService.class);
    private final FirmPlayerService players = mock(FirmPlayerService.class);
    private final FirmNotificationService notifications = mock(FirmNotificationService.class);
    private final FeatureFlagApi flags = mock(FeatureFlagApi.class);
    private final MainThreadAccess mainThread = mock(MainThreadAccess.class);
    private final FirmName firm = new FirmName("Acme");

    private final RoleCommands roleCommands =
            new RoleCommands(roles, message, mock(FirmConfiguration.class), firms, flags);
    private final RequestCommands requestCommands =
            new RequestCommands(requests, staff, firms, notifications, message, mainThread);
    private final StaffCommands staffCommands = new StaffCommands(players, staff, firms, notifications, message, flags);

    CommandActorTest() {
        when(sender.getUniqueId()).thenReturn(actor);
        when(sender.getName()).thenReturn("Sender");
        when(targetPlayer.getUniqueId()).thenReturn(target);
        when(targetPlayer.getName()).thenReturn("Target");
        when(mainThread.read(any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(0)).get());
    }

    @Test
    void roleCommandsPassTheSenderAsActor() {
        roleCommands.createRole(sender, firm, "Clerk", 3);
        roleCommands.renameRole(sender, firm, "Clerk", "Teller");
        roleCommands.deleteRole(sender, firm, "Teller");
        roleCommands.addRolePermission(sender, firm, "Clerk", RolePermission.MONEY_SPEND);
        roleCommands.removeRolePermission(sender, firm, "Clerk", RolePermission.MONEY_SPEND);

        verify(roles).createRole("Acme", "Clerk", 3, actor);
        verify(roles).renameRole("Acme", "Clerk", "Teller", actor);
        verify(roles).deleteRole("Acme", "Teller", actor);
        verify(roles).addRolePermission("Acme", "Clerk", RolePermission.MONEY_SPEND.getNode(), actor);
        verify(roles).removeRolePermission("Acme", "Clerk", RolePermission.MONEY_SPEND.getNode(), actor);
    }

    @Test
    void requestCommandsPassTheSenderAsActor() {
        when(requests.beginTransferProprietorship("Acme", target, actor)).thenReturn("1234");
        when(requests.confirmTransferProprietorship("Acme", target, "1234", actor))
                .thenReturn(true);

        requestCommands.offer(sender, firm, targetPlayer);
        requestCommands.rescind(sender, firm, targetPlayer);
        requestCommands.accept(sender, firm);
        requestCommands.reject(sender, firm);
        requestCommands.beginTransfer(sender, firm, targetPlayer);
        requestCommands.confirmTransfer(sender, firm, targetPlayer, "1234");
        requestCommands.transferCancel(sender, firm, targetPlayer);

        verify(requests).offerEmployment("Acme", target, actor);
        verify(requests).rescindEmploymentOffer("Acme", target, actor);
        verify(requests).acceptEmploymentOffer("Acme", actor, actor);
        verify(requests).rejectEmploymentOffer("Acme", actor, actor);
        verify(requests).beginTransferProprietorship("Acme", target, actor);
        verify(requests).confirmTransferProprietorship("Acme", target, "1234", actor);
        verify(requests).cancelTransferProprietorship("Acme", target, actor);
    }

    @Test
    void transferCompletionAndRejectionAreByTheSender() {
        when(requests.completeTransferProprietorship("Acme", actor))
                .thenReturn(new FirmRequestService.TransferCompletion(UUID.randomUUID(), 0));
        when(requests.rejectTransferProprietorship("Acme", actor, actor)).thenReturn(UUID.randomUUID());

        requestCommands.transferComplete(sender, firm, targetPlayer);
        requestCommands.transferReject(sender, firm, targetPlayer);

        verify(requests).completeTransferProprietorship("Acme", actor);
        verify(requests).rejectTransferProprietorship("Acme", actor, actor);
    }

    @Test
    void staffCommandsPassTheSenderAsActor() {
        var player = new FirmPlayer(target.toString(), "Target", "target", null, null);
        var exact = new ExactFirmPlayer(player);
        when(staff.promoteEmployee("Acme", target, actor)).thenReturn("Manager");
        when(staff.demoteEmployee("Acme", target, actor)).thenReturn("Clerk");

        staffCommands.assign(sender, firm, exact, "Clerk");
        staffCommands.fire(sender, firm, exact);
        staffCommands.promote(sender, firm, exact);
        staffCommands.demote(sender, firm, exact);
        staffCommands.resign(sender, firm);

        verify(staff).assignRole("Acme", target, "Clerk", actor);
        verify(staff).fireEmployee("Acme", target, actor);
        verify(staff).promoteEmployee("Acme", target, actor);
        verify(staff).demoteEmployee("Acme", target, actor);
        verify(staff).resignFromFirm("Acme", actor);
    }

    @Test
    void roleListsAreRefusedWithoutSendingRoleLines() {
        when(roles.getFirmRoles("Acme", actor)).thenThrow(new NoPermissionException("no"));
        when(roles.getFirmRolePermissions("Acme", "Clerk", actor)).thenThrow(new NoPermissionException("no"));

        assertThatThrownBy(() -> roleCommands.listFirmRoles(sender, firm)).isInstanceOf(NoPermissionException.class);
        assertThatThrownBy(() -> roleCommands.listFirmRolePermissions(sender, firm, "Clerk"))
                .isInstanceOf(NoPermissionException.class);

        verifyNoInteractions(message);
    }

    @Test
    void roleListsAskTheServiceAsTheSender() {
        roleCommands.listFirmRoles(sender, firm);
        roleCommands.listFirmRolePermissions(sender, firm, "Clerk");

        verify(roles).getFirmRoles("Acme", actor);
        verify(roles).getFirmRolePermissions("Acme", "Clerk", actor);
    }

    /** ADT-239: the roster is deliberately readable in game by any player, so the command asks for no tie. */
    @Test
    void staffListIsReadableWithoutATieToTheFirm() {
        var employee = new FirmEmployee(
                1, target.toString(), "Clerk", LocalDateTime.of(2026, 1, 2, 3, 4), null, null, null, true);
        when(staff.getCurrentEmployees("Acme")).thenReturn(List.of(employee));
        when(players.findByUuid(target.toString()))
                .thenReturn(Optional.of(new FirmPlayer(target.toString(), "Target", "target", null, null)));

        staffCommands.listStaff(sender, firm);

        verify(message).send(sender, "business.staff.list.header", "firm", "Acme");
        verify(message)
                .send(
                        sender,
                        "business.staff.list.line",
                        "ordinal",
                        1,
                        "role",
                        "Clerk",
                        "date",
                        DateUtils.localDateToAmericanDateString(employee.getJoinedAt()),
                        "name",
                        "Target");
        verify(staff, never()).hasPermission(anyInt(), any(), any());
    }
}
