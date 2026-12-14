package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.services.TradeScheduler;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Runs trade stages on the Bukkit scheduler (main thread) and a small dedicated worker pool
 * (database stages). A dedicated pool, not the shared one, so a burst of trades cannot queue behind
 * unrelated work and the pool can be drained and shut down with the trades it carries. Prod peaks at
 * a handful of sales a second; each database stage is a few round-trips, so a few workers is plenty.
 */
@Singleton
public class BukkitTradeScheduler implements TradeScheduler {

    private static final int WORKERS = 4;

    private final JavaPlugin plugin;
    private final ThreadPoolExecutor workers;

    @Inject
    public BukkitTradeScheduler(JavaPlugin plugin) {
        this.plugin = plugin;
        AtomicInteger sequence = new AtomicInteger();
        this.workers = new ThreadPoolExecutor(
                WORKERS,
                WORKERS,
                30,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                task -> Thread.ofPlatform()
                        .daemon()
                        .name("ChestShop-trade-" + sequence.incrementAndGet())
                        .unstarted(task));
        this.workers.allowCoreThreadTimeOut(true);
    }

    @Override
    public void async(Runnable task) {
        try {
            workers.execute(task);
        } catch (RejectedExecutionException closed) {
            throw new IllegalStateException("ChestShop trade workers are shut down", closed);
        }
    }

    @Override
    public void main(Runnable task) {
        try {
            plugin.getServer().getScheduler().runTask(plugin, task);
        } catch (IllegalPluginAccessException disabled) {
            throw new IllegalStateException("ChestShop is disabled; the main thread cannot be scheduled", disabled);
        }
    }

    @Override
    public void close() {
        workers.shutdown();
    }
}
