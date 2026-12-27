package io.paradaux.treasury.tasks;

import io.paradaux.treasury.services.impl.ExternalAnnouncementService;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;

/** Runs {@link ExternalAnnouncementService} off the main thread at a fixed interval (ADT-310). */
public class ExternalAnnouncementTask extends BukkitRunnable {
    private final ExternalAnnouncementService service;

    public ExternalAnnouncementTask(ExternalAnnouncementService service) {
        this.service = service;
    }

    public void schedule(Plugin plugin, int intervalSeconds) {
        long periodTicks = Math.max(1, intervalSeconds) * 20L;
        runTaskTimerAsynchronously(plugin, periodTicks, periodTicks);
    }

    @Override
    public void run() {
        service.runOnce();
    }
}
