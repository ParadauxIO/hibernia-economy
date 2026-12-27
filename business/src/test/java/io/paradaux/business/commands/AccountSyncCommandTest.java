package io.paradaux.business.commands;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.business.threading.MainThreadAccess;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.util.UUID;
import java.util.function.Supplier;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** {@code account sync} checks the caller's relationship to the firm (ADT-293). */
class AccountSyncCommandTest {
    private final FirmService firms = mock(FirmService.class);
    private final FirmStaffService staff = mock(FirmStaffService.class);
    private final FirmAccountService accounts = mock(FirmAccountService.class);
    private final BusinessMessages message = mock(BusinessMessages.class);
    private final MainThreadAccess mainThread = mock(MainThreadAccess.class);
    private final FeatureFlagApi flags = mock(FeatureFlagApi.class);
    private final Player player = mock(Player.class);
    private final UUID actor = UUID.randomUUID();
    private final FirmName name = new FirmName("Acme");
    private final AccountCommands commands = new AccountCommands(
            accounts, firms, new FirmGate(firms, staff, message), null, null, message, null, null, mainThread, flags);

    @BeforeEach
    void setup() {
        Firm firm = new Firm();
        firm.setFirmId(12);
        firm.setDisplayName("Acme");
        when(firms.getFirmByNameOrId("Acme")).thenReturn(firm);
        when(player.getUniqueId()).thenReturn(actor);
        when(mainThread.read(any())).thenAnswer(call -> ((Supplier<?>) call.getArgument(0)).get());
    }

    @Test
    void outsiderIsRefusedAndNothingIsSynced() {
        commands.syncAccount(player, name, 42);

        verify(message).send(player, "business.general.no-permission");
        verifyNoInteractions(accounts);
    }

    @Test
    void employeeWithoutAccountManagementIsRefused() {
        when(staff.hasPermission(12, actor, RolePermission.MONEY_SPEND)).thenReturn(true);

        commands.syncAccount(player, name, 42);

        verify(message).send(player, "business.general.no-permission");
        verify(accounts, never()).syncAccountMembers(12, 42);
    }

    @Test
    void memberWithAccountManagementMaySync() {
        when(staff.hasPermission(12, actor, RolePermission.ACCOUNT_CREATE)).thenReturn(true);

        commands.syncAccount(player, name, 42);

        verify(accounts).syncAccountMembers(12, 42);
    }

    @Test
    void staffWithTheAdminNodeMaySyncAnyFirm() {
        when(player.hasPermission("business.admin.sync")).thenReturn(true);

        commands.syncAccount(player, name, 42);

        verify(accounts).syncAccountMembers(12, 42);
    }

    @Test
    void unknownFirmIsReported() {
        commands.syncAccount(player, new FirmName("Missing"), 42);

        verify(message).send(player, "business.general.firm-not-found");
        verifyNoInteractions(accounts);
    }

    @Test
    void legacyAdminRoleMaySyncWhenGranularPermissionsAreOff() {
        when(flags.isEnabled("business.permissions.enabled")).thenReturn(false);
        when(staff.hasPermission(12, actor, RolePermission.ADMIN)).thenReturn(true);

        commands.syncAccount(player, name, 42);

        verify(accounts).syncAccountMembers(12, 42);
    }

    @Test
    void adminRoleAloneIsNotEnoughWhenGranularPermissionsAreOn() {
        when(flags.isEnabled("business.permissions.enabled")).thenReturn(true);
        when(staff.hasPermission(12, actor, RolePermission.ADMIN)).thenReturn(true);

        commands.syncAccount(player, name, 42);

        verify(message).send(player, "business.general.no-permission");
        verify(accounts, never()).syncAccountMembers(12, 42);
    }
}
