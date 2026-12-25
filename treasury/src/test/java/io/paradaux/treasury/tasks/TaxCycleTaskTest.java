package io.paradaux.treasury.tasks;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.treasury.api.TaxApi;
import io.paradaux.treasury.model.tax.TaxCycleType;
import io.paradaux.treasury.services.TaxCycleRegistry;
import io.paradaux.treasury.services.TaxWebhookService;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;

class TaxCycleTaskTest {

    private final Plugin plugin = mock(Plugin.class);
    private final TaxApi taxApi = mock(TaxApi.class);
    private final TaxCycleRegistry registry = mock(TaxCycleRegistry.class);
    private final TaxWebhookService webhook = mock(TaxWebhookService.class);
    private final BukkitScheduler scheduler = mock(BukkitScheduler.class);

    @Test
    void nextRunIsScheduledWhenEndingTheSessionThrows() {
        when(registry.endSession()).thenThrow(new IllegalStateException("database unavailable"));
        when(scheduler.runTaskLaterAsynchronously(eq(plugin), any(Runnable.class), anyLong()))
                .thenReturn(mock(BukkitTask.class));

        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));

            TaxCycleTask task = TaxCycleTask.daily(plugin, taxApi, registry, webhook, 3);
            task.scheduleNext();

            assertThatCode(task::run).doesNotThrowAnyException();

            // once for the initial schedule, once for the run that failed
            verify(scheduler, times(2)).runTaskLaterAsynchronously(eq(plugin), any(Runnable.class), anyLong());
            verify(registry, times(2)).notifyNextFire(eq(TaxCycleType.DAILY), any());
        }
    }

    @Test
    void nextRunIsScheduledWhenAHandlerThrows() {
        when(scheduler.runTaskLaterAsynchronously(eq(plugin), any(Runnable.class), anyLong()))
                .thenReturn(mock(BukkitTask.class));
        PluginManager pm = mock(PluginManager.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("handler failed"))
                .when(pm)
                .callEvent(any());

        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getPluginManager).thenReturn(pm);

            TaxCycleTask task = TaxCycleTask.daily(plugin, taxApi, registry, webhook, 3);
            task.scheduleNext();

            assertThatCode(task::run).doesNotThrowAnyException();

            verify(scheduler, times(2)).runTaskLaterAsynchronously(eq(plugin), any(Runnable.class), anyLong());
            verify(registry).endSession();
        }
    }
}
