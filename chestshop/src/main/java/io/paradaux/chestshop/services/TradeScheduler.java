package io.paradaux.chestshop.services;

/**
 * Where the stages of a shop trade run. A trade alternates between the Bukkit main thread (anything
 * that touches the world: inventories, blocks, players, events) and an asynchronous worker
 * (anything that touches the database). The seam exists so the hand-offs can be driven
 * deterministically in tests and drained when the plugin shuts down.
 */
public interface TradeScheduler {

    /**
     * Run {@code task} off the main thread.
     *
     * @throws IllegalStateException if the scheduler has been closed
     */
    void async(Runnable task);

    /**
     * Run {@code task} on the main thread, on a later tick.
     *
     * @throws IllegalStateException if the main thread can no longer be scheduled (the plugin is
     *     disabled)
     */
    void main(Runnable task);

    /** Release the asynchronous workers. Idempotent. */
    default String queueSummary() {
        return "unavailable";
    }

    void close();
}
