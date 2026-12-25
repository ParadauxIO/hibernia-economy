package io.paradaux.business.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.treasury.api.SalesQueryApi;
import io.paradaux.treasury.api.TreasuryApi;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SalesCommandsBoundsTest {
    private final FirmService firms = mock(FirmService.class);
    private final FirmStaffService staff = mock(FirmStaffService.class);
    private final SalesQueryApi sales = mock(SalesQueryApi.class);
    private final BusinessMessages message = mock(BusinessMessages.class);
    private final Player player = mock(Player.class);
    private final SalesCommands commands = new SalesCommands(
            sales,
            null,
            firms,
            staff,
            mock(TreasuryApi.class),
            mock(FirmConfiguration.class),
            message,
            new FirmGate(firms, staff, message));

    @BeforeEach
    void setUp() {
        UUID actor = UUID.randomUUID();
        Firm firm = new Firm();
        firm.setFirmId(12);
        firm.setDisplayName("Acme");
        when(player.getUniqueId()).thenReturn(actor);
        when(firms.getFirmByNameOrId("Acme")).thenReturn(firm);
        when(staff.hasPermission(12, actor, RolePermission.SALES_READ)).thenReturn(true);
        when(staff.hasPermission(12, actor, RolePermission.SALES_SUMMARY)).thenReturn(true);
    }

    @Test
    void hugeSalesPageUsesANonNegativeBoundedOffset() {
        commands.salesPage(player, new FirmName("Acme"), Integer.MAX_VALUE);

        var query = ArgumentCaptor.forClass(io.paradaux.treasury.api.market.SalesQuery.class);
        verify(sales).countSales(query.capture());
        assertThat(query.getValue().getOffset()).isEqualTo(999_990);
    }

    @Test
    void hugeSummaryWindowIsCapped() {
        when(sales.summarize(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(
                        io.paradaux.treasury.api.market.SalesSummary.builder().build());
        commands.salesSummaryDays(player, new FirmName("Acme"), Integer.MAX_VALUE);

        var query = ArgumentCaptor.forClass(io.paradaux.treasury.api.market.SalesQuery.class);
        verify(sales).summarize(query.capture(), org.mockito.ArgumentMatchers.anyInt());
        assertThat(query.getValue().getWindowDays()).isEqualTo(3650);
    }
}
