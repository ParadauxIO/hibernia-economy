package io.paradaux.chestshop.support;

import io.paradaux.chestshop.services.TradeScheduler;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A {@link TradeScheduler} the test drives by hand: asynchronous and main-thread stages queue up
 * and run only when the test says so, on the test thread, so every interleaving of a trade is
 * deterministic and nothing sleeps. {@link #inline()} runs everything at once instead, for tests
 * that only want the trade's outcome.
 */
public final class ManualTradeScheduler implements TradeScheduler {

    private final Deque<Runnable> asyncTasks = new ArrayDeque<>();
    private final Deque<Runnable> mainTasks = new ArrayDeque<>();
    private final boolean inline;
    private final ExecutorService pool;
    private volatile boolean closed;
    private volatile boolean mainAvailable = true;

    private ManualTradeScheduler(boolean inline, ExecutorService pool) {
        this.inline = inline;
        this.pool = pool;
    }

    /** Stages queue until {@link #runAsync()} / {@link #runMain()} are called. */
    public static ManualTradeScheduler manual() {
        return new ManualTradeScheduler(false, null);
    }

    /**
     * Asynchronous stages run on one real worker thread, as in production; main-thread stages still
     * queue for the test to run. For the shutdown drain, whose job is to cope with a real worker.
     */
    public static ManualTradeScheduler withWorker() {
        return new ManualTradeScheduler(false, Executors.newSingleThreadExecutor(task -> {
            Thread worker = new Thread(task, "test-trade-worker");
            worker.setDaemon(true);
            return worker;
        }));
    }

    /** Every stage runs on the calling thread as soon as it is scheduled. */
    public static ManualTradeScheduler inline() {
        return new ManualTradeScheduler(true, null);
    }

    @Override
    public void async(Runnable task) {
        if (closed) {
            throw new IllegalStateException("closed");
        }
        if (inline) {
            task.run();
        } else if (pool != null) {
            pool.execute(task);
        } else {
            asyncTasks.add(task);
        }
    }

    @Override
    public void main(Runnable task) {
        if (!mainAvailable) {
            throw new IllegalStateException("main thread unavailable");
        }
        if (inline) {
            task.run();
        } else {
            synchronized (mainTasks) {
                mainTasks.add(task);
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        if (pool != null) {
            pool.shutdown();
        }
    }

    /** Simulate the plugin being disabled: the Bukkit scheduler refuses new main-thread work. */
    public void disableMain() {
        mainAvailable = false;
    }

    public boolean isClosed() {
        return closed;
    }

    public int pendingAsync() {
        return asyncTasks.size();
    }

    public int pendingMain() {
        synchronized (mainTasks) {
            return mainTasks.size();
        }
    }

    /** Run the oldest queued asynchronous stage; returns false if none was queued. */
    public boolean runAsync() {
        Runnable next = asyncTasks.poll();
        if (next == null) {
            return false;
        }
        next.run();
        return true;
    }

    /** Run the oldest queued main-thread stage; returns false if none was queued. */
    public boolean runMain() {
        Runnable next;
        synchronized (mainTasks) {
            next = mainTasks.poll();
        }
        if (next == null) {
            return false;
        }
        next.run();
        return true;
    }

    /** Run stages, main thread first, until none are left. */
    public void runAll() {
        while (runMain() || runAsync()) {
            // keep going
        }
    }
}
