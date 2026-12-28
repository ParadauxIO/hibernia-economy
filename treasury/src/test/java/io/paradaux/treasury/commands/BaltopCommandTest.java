package io.paradaux.treasury.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.model.Page;
import io.paradaux.treasury.model.economy.BalanceEntry;
import io.paradaux.treasury.services.AccountService;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

/** {@code /baltop online} (PAR-658). */
@ExtendWith(MockitoExtension.class)
class BaltopCommandTest {

    @Mock
    Treasury plugin;

    @Mock
    AccountService accountService;

    @Mock
    Message message;

    @Mock
    BukkitScheduler scheduler;

    private MockedStatic<Bukkit> bukkit;
    private BaltopCommand cmd;

    @BeforeEach
    void setUp() {
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
        cmd = new BaltopCommand(plugin, accountService, message);
    }

    @AfterEach
    void tearDown() {
        bukkit.close();
    }

    @Test
    void playersHiddenFromTheViewerAreLeftOffAndOnlineNamesAreShown() {
        Player viewer = player("Viewer");
        Player shown = player("Shown");
        Player vanished = player("Vanished");
        when(viewer.canSee(viewer)).thenReturn(true);
        when(viewer.canSee(shown)).thenReturn(true);
        when(viewer.canSee(vanished)).thenReturn(false);
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(viewer, shown, vanished));
        BalanceEntry entry = new BalanceEntry(7, shown.getUniqueId(), "stale-name", new BigDecimal("12.50"));
        when(accountService.getTopBalancesAmong(any(), eq(0), eq(10)))
                .thenReturn(new Page<>(List.of(entry), 11, 0, 10));
        when(accountService.formatAmount(new BigDecimal("12.50"))).thenReturn("$12.50");

        cmd.baltopOnline(viewer);
        // The roster is read before the lookup is handed off the main thread.
        verify(accountService, never()).getTopBalancesAmong(any(), anyInt(), anyInt());
        runAsyncTask();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<UUID>> owners = ArgumentCaptor.forClass(Collection.class);
        verify(accountService).getTopBalancesAmong(owners.capture(), eq(0), eq(10));
        assertThat(owners.getValue()).containsExactlyInAnyOrder(viewer.getUniqueId(), shown.getUniqueId());
        var order = inOrder(message);
        order.verify(message).send(viewer, "treasury.baltop.online.header", "page", "1", "pages", "2");
        order.verify(message)
                .send(viewer, "treasury.baltop.entry", "rank", "1", "player", "Shown", "balance", "$12.50");
        order.verify(message).send(viewer, "treasury.baltop.online.footer", "next", "2");
    }

    @Test
    void theConsoleSeesEveryOnlinePlayerAndRanksContinueOnLaterPages() {
        CommandSender console = mock(CommandSender.class);
        Player first = player("First");
        Player second = player("Second");
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(first, second));
        BalanceEntry entry = new BalanceEntry(3, second.getUniqueId(), "Second", new BigDecimal("1.00"));
        when(accountService.getTopBalancesAmong(any(), eq(10), eq(10)))
                .thenReturn(new Page<>(List.of(entry), 11, 10, 10));
        when(accountService.formatAmount(new BigDecimal("1.00"))).thenReturn("$1.00");

        cmd.baltopOnlinePage(console, 2);
        runAsyncTask();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<UUID>> owners = ArgumentCaptor.forClass(Collection.class);
        verify(accountService).getTopBalancesAmong(owners.capture(), eq(10), eq(10));
        assertThat(owners.getValue()).containsExactlyInAnyOrder(first.getUniqueId(), second.getUniqueId());
        verify(message).send(console, "treasury.baltop.entry", "rank", "11", "player", "Second", "balance", "$1.00");
        verify(message, never()).send(eq(console), eq("treasury.baltop.online.footer"), any(), any());
    }

    @Test
    void anEmptyPageAndAnOverflowingPageSayNobodyIsListed() {
        CommandSender console = mock(CommandSender.class);
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of());
        when(accountService.getTopBalancesAmong(any(), eq(0), eq(10))).thenReturn(new Page<>(List.of(), 0, 0, 10));

        cmd.baltopOnlinePage(console, -3);
        runAsyncTask();
        cmd.baltopOnlinePage(console, Integer.MAX_VALUE);
        runAsyncTask();

        verify(message, org.mockito.Mockito.times(2)).send(console, "treasury.baltop.online.empty");
        verify(accountService).getTopBalancesAmong(any(), eq(0), eq(10));
    }

    private Player player(String name) {
        // Lenient: a player hidden from the viewer is skipped before either is read.
        Player player = mock(Player.class);
        lenient().when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        lenient().when(player.getName()).thenReturn(name);
        return player;
    }

    private void runAsyncTask() {
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler, org.mockito.Mockito.atLeastOnce()).runTaskAsynchronously(eq(plugin), task.capture());
        task.getValue().run();
        org.mockito.Mockito.clearInvocations(scheduler);
    }
}
