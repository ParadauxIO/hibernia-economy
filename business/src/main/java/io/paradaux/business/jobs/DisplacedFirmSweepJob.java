package io.paradaux.business.jobs;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.Business;
import io.paradaux.business.services.DisplacedFirmService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;

/**
 * Every minute, renames firms that a player's name displaced, once the name namespace is enforced
 * (PAR-501). The work, and the flag check, are in {@link DisplacedFirmService}.
 */
@Singleton
public class DisplacedFirmSweepJob implements Runnable {

    private static final Logger LOG = Logger.getLogger(DisplacedFirmSweepJob.class.getName());
    private static final long INTERVAL_TICKS = 60L * 20L;

    private final Business business;
    private final DisplacedFirmService displaced;
    private final AtomicBoolean running = new AtomicBoolean();

    @Inject
    public DisplacedFirmSweepJob(Business business, DisplacedFirmService displaced) {
        this.business = business;
        this.displaced = displaced;
    }

    @Override
    public void run() {
        // Prevent overlapping sweeps if a database outage takes longer than the interval.
        // The SQL guards coordinate with other servers.
        if (!running.compareAndSet(false, true)) return;
        try {
            displaced.sweep();
        } catch (RuntimeException e) {
            // Includes failure to load the worklist itself; keep the timer alive.
            LOG.log(Level.WARNING, "Displaced firm sweep failed; will retry next minute.", e);
        } finally {
            running.set(false);
        }
    }

    public void schedule() {
        Bukkit.getScheduler().runTaskTimerAsynchronously(business, this, 0, INTERVAL_TICKS);
    }
}
