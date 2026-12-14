package io.paradaux.chestshop.services.impl;

import io.paradaux.chestshop.services.TradeScheduler;
import io.paradaux.chestshop.utils.LocationUtil;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Location;

/**
 * The trades currently between their first and last stage. Owns two things:
 *
 * <ul>
 *   <li>the concurrency guard: a player has at most one trade in flight, and a shop (sign
 *       location) at most one, so two clicks can never interleave their goods and money legs;
 *   <li>the hand-offs back to the main thread, tracked so that on shutdown, when the Bukkit
 *       scheduler can no longer be used, the disabling thread can run what is still pending
 *       itself ({@link #drain}).
 * </ul>
 *
 * Guard methods are called on the main thread; hand-offs arrive from workers.
 */
@Slf4j
final class TradeFlights {

    /** A shop's identity for the guard: its sign's world and block position. */
    record ShopKey(String world, int x, int y, int z) {
        static ShopKey of(Location sign) {
            return new ShopKey(LocationUtil.worldName(sign), sign.getBlockX(), sign.getBlockY(), sign.getBlockZ());
        }
    }

    enum Admission {
        ADMITTED,
        PLAYER_BUSY,
        SHOP_BUSY,
        CLOSED
    }

    /** A main-thread stage that runs exactly once, whether the scheduler or {@link #drain} gets to it first. */
    private final class Continuation {
        private final Runnable stage;
        private final AtomicBoolean ran = new AtomicBoolean();

        Continuation(Runnable stage) {
            this.stage = stage;
        }

        void run() {
            if (!ran.compareAndSet(false, true)) {
                return;
            }
            pending.remove(this);
            try {
                stage.run();
            } catch (Throwable failure) {
                // Stages catch their own failures; this only keeps one from stopping a drain.
                log.error("ChestShop trade stage failed unexpectedly", failure);
            }
        }
    }

    private final TradeScheduler scheduler;
    private final Set<UUID> players = ConcurrentHashMap.newKeySet();
    private final Set<ShopKey> shops = ConcurrentHashMap.newKeySet();
    private final Set<Continuation> pending = ConcurrentHashMap.newKeySet();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Object wakeup = new Object();
    private volatile boolean draining;

    TradeFlights(TradeScheduler scheduler) {
        this.scheduler = scheduler;
    }

    /** Admit a trade for {@code player} at {@code shop}, unless either is busy or shutdown has begun. */
    Admission tryBegin(UUID player, ShopKey shop) {
        if (draining) {
            return Admission.CLOSED;
        }
        if (!players.add(player)) {
            return Admission.PLAYER_BUSY;
        }
        if (!shops.add(shop)) {
            players.remove(player);
            return Admission.SHOP_BUSY;
        }
        inFlight.incrementAndGet();
        return Admission.ADMITTED;
    }

    /**
     * Admit a read-only check (a purchase preview) for {@code player}. It takes no shop, since it
     * moves nothing and must not hold a shop against someone who is trading there, but it counts as
     * in flight so shutdown waits for it, and a player has at most one check or trade in flight.
     */
    Admission tryBeginCheck(UUID player) {
        if (draining) {
            return Admission.CLOSED;
        }
        if (!players.add(player)) {
            return Admission.PLAYER_BUSY;
        }
        inFlight.incrementAndGet();
        return Admission.ADMITTED;
    }

    /** The check admitted by {@link #tryBeginCheck} has finished: release its player. */
    void endCheck(UUID player) {
        players.remove(player);
        inFlight.decrementAndGet();
        signal();
    }

    /** The trade has finished (settled, rejected or reversed): release its player and shop. */
    void end(UUID player, ShopKey shop) {
        players.remove(player);
        shops.remove(shop);
        inFlight.decrementAndGet();
        signal();
    }

    int inFlight() {
        return inFlight.get();
    }

    /** Run {@code stage} on a worker. If the workers are already shut down it runs on the calling thread. */
    void async(Runnable stage) {
        try {
            scheduler.async(stage);
        } catch (IllegalStateException closed) {
            stage.run();
        }
    }

    /**
     * Run {@code stage} on the main thread, later. After shutdown has begun (or if the scheduler can
     * no longer reach the main thread) the stage stays pending for {@link #drain}.
     */
    void main(Runnable stage) {
        Continuation continuation = new Continuation(stage);
        pending.add(continuation);
        if (!draining) {
            try {
                scheduler.main(continuation::run);
                return;
            } catch (IllegalStateException disabled) {
                // fall through: the drain picks it up
            }
        }
        signal();
    }

    /**
     * Shutdown, on the main thread: refuse new trades, then wait up to {@code timeoutMillis} for the
     * ones in flight, running their main-thread stages here since the scheduler may no longer.
     *
     * @return whether every trade finished in time
     */
    boolean drain(long timeoutMillis) {
        draining = true;
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (true) {
            boolean ranSomething = false;
            for (Continuation continuation : new ArrayList<>(pending)) {
                continuation.run();
                ranSomething = true;
            }
            if (inFlight.get() == 0) {
                return true;
            }
            long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            if (remaining <= 0) {
                return false;
            }
            if (ranSomething) {
                continue;
            }
            synchronized (wakeup) {
                if (pending.isEmpty()) {
                    try {
                        wakeup.wait(Math.min(remaining, 50));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
        }
    }

    private void signal() {
        synchronized (wakeup) {
            wakeup.notifyAll();
        }
    }
}
