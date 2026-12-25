package io.paradaux.chestshop.services.impl;

import io.paradaux.chestshop.services.TradeScheduler;
import io.paradaux.chestshop.utils.LocationUtil;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
 *   <li>the ordering guard: each accepted click is a queued trade, run strictly in click order per
 *       player and per shop (sign location), so two clicks can never interleave their goods and money
 *       legs and each validates against the state its predecessors left;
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
        QUEUE_FULL,
        CLOSED
    }

    /** Most trades one player may have waiting or running; a click beyond it is dropped like a throttled click. */
    static final int MAX_PER_PLAYER = 8;

    /** One accepted click: runs {@code start} when it reaches the head of its shop's and its player's queue. */
    private static final class Ticket {
        final UUID player;
        final ShopKey shop;
        final Runnable start;
        final Runnable cancel;
        boolean started;

        Ticket(UUID player, ShopKey shop, Runnable start, Runnable cancel) {
            this.player = player;
            this.shop = shop;
            this.start = start;
            this.cancel = cancel;
        }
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
    private final Set<UUID> checking = ConcurrentHashMap.newKeySet();
    private final Object lock = new Object();
    private final Map<UUID, ArrayDeque<Ticket>> byPlayer = new HashMap<>();
    private final Map<ShopKey, ArrayDeque<Ticket>> byShop = new HashMap<>();
    private final Set<Continuation> pending = ConcurrentHashMap.newKeySet();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Object wakeup = new Object();
    private volatile boolean draining;

    TradeFlights(TradeScheduler scheduler) {
        this.scheduler = scheduler;
    }

    /**
     * Accept a click for {@code player} at {@code shop} and queue it. Trades run strictly in click order
     * per shop and per player: {@code start} runs (on the calling thread if it is already at the head of
     * both queues, else on whichever thread ends the trade ahead of it) only once every earlier trade of
     * that player and of that shop has ended, so it sees the state they left. Unrelated shops and players
     * are not held up. {@code cancel} runs instead if the trade is dropped before it starts (shutdown,
     * quit). Refused with {@link Admission#QUEUE_FULL} when the player already has
     * {@link #MAX_PER_PLAYER} waiting or running, and with {@link Admission#CLOSED} once shutdown has begun.
     */
    Admission enqueue(UUID player, ShopKey shop, Runnable start, Runnable cancel) {
        Ticket ticket = new Ticket(player, shop, start, cancel);
        List<Ticket> ready;
        synchronized (lock) {
            if (draining) {
                return Admission.CLOSED;
            }
            ArrayDeque<Ticket> mine = byPlayer.computeIfAbsent(player, k -> new ArrayDeque<>());
            if (mine.size() >= MAX_PER_PLAYER) {
                return Admission.QUEUE_FULL;
            }
            mine.add(ticket);
            byShop.computeIfAbsent(shop, k -> new ArrayDeque<>()).add(ticket);
            ready = takeReady(ticket);
        }
        startAll(ready);
        return Admission.ADMITTED;
    }

    /** Whichever of {@code candidates} is now at the head of both its queues and not yet started; call under the lock. */
    private List<Ticket> takeReady(Ticket... candidates) {
        List<Ticket> ready = new ArrayList<>(2);
        for (Ticket t : candidates) {
            if (t == null || t.started) {
                continue;
            }
            if (byPlayer.get(t.player).peekFirst() == t && byShop.get(t.shop).peekFirst() == t) {
                t.started = true;
                inFlight.incrementAndGet();
                ready.add(t);
            }
        }
        return ready;
    }

    private void startAll(List<Ticket> ready) {
        for (Ticket t : ready) {
            try {
                t.start.run();
            } catch (Throwable failure) {
                log.error("ChestShop trade could not start", failure);
            }
        }
    }

    /** The running trade of {@code player} at {@code shop} has finished: release it and start whoever was waiting on it. */
    void end(UUID player, ShopKey shop) {
        List<Ticket> ready;
        synchronized (lock) {
            ArrayDeque<Ticket> mine = byPlayer.get(player);
            ArrayDeque<Ticket> theirs = byShop.get(shop);
            Ticket done = mine == null ? null : mine.peekFirst();
            if (done != null && done.started) {
                mine.pollFirst();
                if (theirs != null) {
                    theirs.remove(done);
                }
                inFlight.decrementAndGet();
            }
            if (mine != null && mine.isEmpty()) {
                byPlayer.remove(player);
                mine = null;
            }
            if (theirs != null && theirs.isEmpty()) {
                byShop.remove(shop);
                theirs = null;
            }
            ready = takeReady(mine == null ? null : mine.peekFirst(), theirs == null ? null : theirs.peekFirst());
        }
        signal();
        startAll(ready);
    }

    /**
     * Drop {@code player}'s trades that have not started (they quit); the running one is left to finish.
     * A trade waiting behind a dropped one may now be at the head of both its queues, so it is started
     * here, outside the lock, as {@link #end} does.
     */
    void cancelQueued(UUID player) {
        List<Ticket> dropped = new ArrayList<>();
        List<Ticket> ready = new ArrayList<>();
        synchronized (lock) {
            ArrayDeque<Ticket> mine = byPlayer.get(player);
            if (mine != null) {
                Set<ShopKey> touched = new LinkedHashSet<>();
                dropUnstarted(mine, dropped, touched);
                if (mine.isEmpty()) {
                    byPlayer.remove(player);
                }
                for (ShopKey shop : touched) {
                    ArrayDeque<Ticket> theirs = byShop.get(shop);
                    if (theirs != null) {
                        ready.addAll(takeReady(theirs.peekFirst()));
                    }
                }
            }
        }
        cancelAll(dropped);
        startAll(ready);
    }

    private void cancelEveryQueued() {
        List<Ticket> dropped = new ArrayList<>();
        synchronized (lock) {
            for (Iterator<ArrayDeque<Ticket>> it = byPlayer.values().iterator(); it.hasNext(); ) {
                ArrayDeque<Ticket> mine = it.next();
                // Every unstarted trade goes, so nothing is left that could become ready.
                dropUnstarted(mine, dropped, new HashSet<>());
                if (mine.isEmpty()) {
                    it.remove();
                }
            }
        }
        cancelAll(dropped);
    }

    /** Remove the unstarted tickets of one player, adding each affected shop to {@code touched}. */
    private void dropUnstarted(ArrayDeque<Ticket> mine, List<Ticket> dropped, Set<ShopKey> touched) {
        for (Iterator<Ticket> it = mine.iterator(); it.hasNext(); ) {
            Ticket t = it.next();
            if (!t.started) {
                it.remove();
                ArrayDeque<Ticket> theirs = byShop.get(t.shop);
                theirs.remove(t);
                if (theirs.isEmpty()) {
                    byShop.remove(t.shop);
                }
                touched.add(t.shop);
                dropped.add(t);
            }
        }
    }

    private void cancelAll(List<Ticket> dropped) {
        for (Ticket t : dropped) {
            try {
                t.cancel.run();
            } catch (Throwable failure) {
                log.error("ChestShop could not cancel a queued trade", failure);
            }
        }
    }

    /**
     * Admit a read-only check (a purchase preview) for {@code player}. It takes no shop, since it
     * moves nothing and must not hold a shop against someone who is trading there, but it counts as
     * in flight so shutdown waits for it, and a player has at most one check in flight (checks and queued trades are independent).
     */
    Admission tryBeginCheck(UUID player) {
        if (draining) {
            return Admission.CLOSED;
        }
        if (!checking.add(player)) {
            return Admission.PLAYER_BUSY;
        }
        inFlight.incrementAndGet();
        return Admission.ADMITTED;
    }

    /** The check admitted by {@link #tryBeginCheck} has finished: release its player. */
    void endCheck(UUID player) {
        checking.remove(player);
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
        cancelEveryQueued(); // trades that never started have moved nothing: drop them, in-flight ones drain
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
