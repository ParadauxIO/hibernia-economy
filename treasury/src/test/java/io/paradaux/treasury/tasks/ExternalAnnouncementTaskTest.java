package io.paradaux.treasury.tasks;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.treasury.services.impl.ExternalAnnouncementService;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;

class ExternalAnnouncementTaskTest {
    @Test
    void schedulesOffThreadAtTheConfiguredInterval() {
        var scheduler = mock(BukkitScheduler.class);
        var plugin = mock(Plugin.class);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTaskTimerAsynchronously(eq(plugin), any(Runnable.class), eq(200L), eq(200L)))
                    .thenReturn(mock(BukkitTask.class));
            new ExternalAnnouncementTask(mock(ExternalAnnouncementService.class)).schedule(plugin, 10);
            verify(scheduler).runTaskTimerAsynchronously(eq(plugin), any(Runnable.class), eq(200L), eq(200L));
        }
    }

    @Test
    void eachRunPassesOnce() {
        var service = mock(ExternalAnnouncementService.class);
        new ExternalAnnouncementTask(service).run();
        verify(service).runOnce();
    }
}
