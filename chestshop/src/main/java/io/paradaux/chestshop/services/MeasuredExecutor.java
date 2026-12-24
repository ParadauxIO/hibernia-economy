package io.paradaux.chestshop.services;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Preserve FIFO submission and expose the oldest waiting job without traversing the queue. */
public final class MeasuredExecutor extends ThreadPoolExecutor {
    private record Job(Runnable body, long queued) implements Runnable {
        @Override
        public void run() {
            body.run();
        }
    }

    public MeasuredExecutor(int workers, String name) {
        super(
                workers,
                workers,
                30,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                Thread.ofPlatform().daemon().name(name, 1).factory());
    }

    @Override
    public void execute(Runnable job) {
        super.execute(new Job(java.util.Objects.requireNonNull(job), System.nanoTime()));
    }

    public String summary() {
        long age = getQueue().peek() instanceof Job job
                ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - job.queued())
                : 0;
        return getQueue().size() + " queued, oldest " + age + " ms, " + getActiveCount() + " active";
    }
}
