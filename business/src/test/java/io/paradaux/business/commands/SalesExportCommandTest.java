package io.paradaux.business.commands;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.threading.BusinessMessages;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SalesExportCommandTest {
    private final FirmService firms = mock(FirmService.class);
    private final FirmStaffService staff = mock(FirmStaffService.class);
    private final FirmConfiguration config = mock(FirmConfiguration.class);
    private final BusinessMessages message = mock(BusinessMessages.class);
    private final Player player = mock(Player.class);
    private final UUID actor = UUID.randomUUID();
    private final SalesCommands commands =
            new SalesCommands(null, null, firms, staff, null, config, message, new FirmGate(firms, staff, message));

    @BeforeEach
    void setup() {
        Firm firm = new Firm();
        firm.setFirmId(12);
        firm.setDisplayName("Acme");
        when(firms.getFirmByNameOrId("Acme")).thenReturn(firm);
        when(player.getUniqueId()).thenReturn(actor);
        when(staff.hasPermission(12, actor, RolePermission.SALES_EXPORT)).thenReturn(true);
        when(config.hasSalesExplorerUrl()).thenReturn(true);
        when(config.getSalesExplorerUrl()).thenReturn("https://explorer.example");
    }

    @Test
    void daysAreBoundedWhenNoExportCapIsConfigured() {
        when(config.getMaxSalesExportDays()).thenReturn(0);

        commands.salesExport(player, new FirmName("Acme"), Integer.MAX_VALUE);

        verify(message).send(player, "business.sales.export.limit", "max", 3650);
        verify(message, never())
                .send(
                        org.mockito.ArgumentMatchers.eq(player),
                        org.mockito.ArgumentMatchers.eq("business.sales.export.link"),
                        org.mockito.ArgumentMatchers.<Object[]>any());
    }

    @Test
    void daysUpToTheBoundAreAllowedWhenNoExportCapIsConfigured() {
        when(config.getMaxSalesExportDays()).thenReturn(0);

        commands.salesExport(player, new FirmName("Acme"), 3650);

        verify(message)
                .send(
                        player,
                        "business.sales.export.link",
                        "firm",
                        "Acme",
                        "days",
                        3650,
                        "url",
                        "https://explorer.example/chestshop/firms/12?days=3650");
    }

    @Test
    void configuredCapAboveTheHardBoundIsClampedToIt() {
        when(config.getMaxSalesExportDays()).thenReturn(100_000);

        commands.salesExport(player, new FirmName("Acme"), 5000);

        verify(message).send(player, "business.sales.export.limit", "max", 3650);
    }
}
