package io.paradaux.treasury.tasks;

import io.paradaux.treasury.services.cache.AccountRedirectCache;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;

/**
 * Reloads {@code account_redirects} every 30 seconds so a redirect added, retargeted
 * or removed in the explorer back office applies without a server restart.
 *
 * <p>A failed read keeps the last loaded set: dropping it would send Vault calls for a
 * redirected UUID to a personal wallet, or refuse them as a name collision.
 */
@Slf4j
public class AccountRedirectRefreshTask extends BukkitRunnable {
    static final long PERIOD_TICKS = 30L * 20;

    private final AccountRedirectCache redirects;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile boolean failing;

    public AccountRedirectRefreshTask(AccountRedirectCache redirects) {
        this.redirects = redirects;
    }

    public void schedule(Plugin plugin) {
        runTaskTimerAsynchronously(plugin, PERIOD_TICKS, PERIOD_TICKS);
    }

    /** Async timer runs can overlap when a read outlasts the period; a second run would only queue behind it. */
    @Override
    public void run() {
        if (!running.compareAndSet(false, true)) return;
        try {
            redirects.reload();
            if (failing) log.info("Account redirect refresh recovered.");
            failing = false;
        } catch (RuntimeException failure) {
            // Once per outage: the same failure every 30 seconds would bury the log.
            if (!failing) {
                log.warn("Could not refresh account redirects; Vault keeps using the last loaded set", failure);
            }
            failing = true;
        } finally {
            running.set(false);
        }
    }
}
