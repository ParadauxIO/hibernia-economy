package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.chestshop.services.impl.TradeFlights.Admission;
import io.paradaux.chestshop.services.impl.TradeFlights.ShopKey;
import io.paradaux.chestshop.support.ManualTradeScheduler;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Test;

/**
 * The concurrency guard under real contention. Admission is called from the main thread in
 * production, but the guard is built from atomic sets so that a hand-off from a worker, a drain on the
 * disabling thread and the Bukkit tick can interleave freely; these tests release real threads
 * together and assert only what must hold for every interleaving, so none of them is timing-dependent.
 */
class TradeFlightsConcurrencyTest {

    private static final int THREADS = 32;
    private static final long WAIT_SECONDS = 20;

    private static void race(int count, IntConsumer body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            CountDownLatch ready = new CountDownLatch(count);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int index = i;
                done.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    body.accept(index);
                    return null;
                }));
            }
            assertThat(ready.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("threads started")
                    .isTrue();
            go.countDown();
            for (Future<?> f : done) {
                try {
                    f.get(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    throw new AssertionError("a racing thread failed", e.getCause());
                } catch (TimeoutException e) {
                    throw new AssertionError("a racing thread hung", e);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static ShopKey shop(int n) {
        return new ShopKey("world", n, 64, 0);
    }

    private static Admission begin(TradeFlights f, UUID player, ShopKey shop) {
        return f.enqueue(player, shop, () -> {}, () -> {});
    }

    @Test
    void ofManyClicksByOnePlayerOnlyTheAllowanceIsQueuedAndExactlyOneRuns() throws Exception {
        TradeFlights flights = new TradeFlights(ManualTradeScheduler.manual());
        UUID player = UUID.randomUUID();
        List<Admission> results = new CopyOnWriteArrayList<>();
        AtomicInteger started = new AtomicInteger();

        race(THREADS, i -> results.add(flights.enqueue(player, shop(i), started::incrementAndGet, () -> {})));

        assertThat(results).filteredOn(a -> a == Admission.ADMITTED).hasSize(TradeFlights.MAX_PER_PLAYER);
        assertThat(results).filteredOn(a -> a == Admission.QUEUE_FULL).hasSize(THREADS - TradeFlights.MAX_PER_PLAYER);
        assertThat(started.get()).as("only the head of the player's queue runs").isEqualTo(1);
        assertThat(flights.inFlight()).isEqualTo(1);
    }

    @Test
    void manyPlayersAtOneShopAllRunInTurnNeverTwoAtOnceAndEachExactlyOnce() throws Exception {
        TradeFlights flights = new TradeFlights(ManualTradeScheduler.manual());
        UUID[] players = new UUID[THREADS];
        for (int i = 0; i < THREADS; i++) players[i] = UUID.randomUUID();
        List<Integer> started = new CopyOnWriteArrayList<>();

        race(THREADS, i -> {
            Admission admission = flights.enqueue(players[i], shop(0), () -> started.add(i), () -> {});
            assertThat(admission).isEqualTo(Admission.ADMITTED);
        });

        // One runs; finishing it starts exactly one more, until every trade has run once.
        for (int finished = 0; finished < THREADS; finished++) {
            assertThat(started).as("exactly one trade is running").hasSize(finished + 1);
            assertThat(flights.inFlight()).isEqualTo(1);
            flights.end(players[started.get(finished)], shop(0));
        }
        assertThat(started).hasSize(THREADS).doesNotHaveDuplicates();
        assertThat(flights.inFlight()).isZero();
    }

    @Test
    void independentTradesAllAreAdmittedAndEveryOneReleasesItsPlayerAndShop() throws Exception {
        TradeFlights flights = new TradeFlights(ManualTradeScheduler.manual());
        UUID[] players = new UUID[THREADS];
        for (int i = 0; i < THREADS; i++) players[i] = UUID.randomUUID();
        AtomicInteger admitted = new AtomicInteger();

        race(THREADS, i -> {
            for (int round = 0; round < 200; round++) {
                if (begin(flights, players[i], shop(i)) == Admission.ADMITTED) {
                    admitted.incrementAndGet();
                    flights.end(players[i], shop(i));
                }
            }
        });

        assertThat(admitted.get())
                .as("no contention between distinct players and shops")
                .isEqualTo(THREADS * 200);
        assertThat(flights.inFlight()).isZero();
        for (int i = 0; i < THREADS; i++) {
            assertThat(begin(flights, players[i], shop(i))).isEqualTo(Admission.ADMITTED);
        }
    }

    @Test
    void aMainThreadStageRunsExactlyOnceWhenTheTickAndTheDrainRaceForIt() throws Exception {
        int stages = 200;
        ManualTradeScheduler scheduler = ManualTradeScheduler.manual();
        TradeFlights flights = new TradeFlights(scheduler);
        AtomicInteger[] runs = new AtomicInteger[stages];
        for (int i = 0; i < stages; i++) {
            runs[i] = new AtomicInteger();
            UUID player = UUID.randomUUID();
            ShopKey shop = shop(i);
            begin(flights, player, shop);
            AtomicInteger counter = runs[i];
            flights.main(() -> {
                counter.incrementAndGet();
                flights.end(player, shop);
            });
        }

        // Thread 0 is the Bukkit tick, running the queued tasks; thread 1 is the plugin disabling.
        AtomicInteger drained = new AtomicInteger();
        race(2, i -> {
            if (i == 0) {
                while (scheduler.runMain()) {
                    // keep ticking
                }
            } else {
                drained.set(flights.drain(WAIT_SECONDS * 1_000) ? 1 : 0);
            }
        });

        assertThat(drained.get()).as("every trade finished").isEqualTo(1);
        for (int i = 0; i < stages; i++) {
            assertThat(runs[i].get()).as("stage %d ran exactly once", i).isEqualTo(1);
        }
        assertThat(flights.inFlight()).isZero();
    }

    @Test
    void stagesHandedBackByARealWorkerWhileTheDrainWaitsAreAllRunByTheDrain() throws Exception {
        int trades = 50;
        ManualTradeScheduler scheduler = ManualTradeScheduler.withWorker();
        scheduler.disableMain(); // the plugin is disabled: only the drain can reach the main thread
        TradeFlights flights = new TradeFlights(scheduler);
        Thread drainThread = Thread.currentThread();
        List<String> ranOn = new CopyOnWriteArrayList<>();
        for (int i = 0; i < trades; i++) {
            UUID player = UUID.randomUUID();
            ShopKey shop = shop(i);
            begin(flights, player, shop);
            flights.async(() -> flights.main(() -> {
                ranOn.add(Thread.currentThread() == drainThread ? "drain" : "other");
                flights.end(player, shop);
            }));
        }

        assertThat(flights.drain(WAIT_SECONDS * 1_000)).isTrue();

        assertThat(ranOn).hasSize(trades).containsOnly("drain");
        assertThat(flights.inFlight()).isZero();
        scheduler.close();
    }

    @Test
    void everyTradeAdmittedBeforeShutdownClosesAdmissionIsCountedAndWaitedFor() throws Exception {
        TradeFlights flights = new TradeFlights(ManualTradeScheduler.manual());
        AtomicInteger admitted = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        UUID[] players = new UUID[THREADS];
        for (int i = 0; i < THREADS; i++) players[i] = UUID.randomUUID();

        Thread closing = new Thread(() -> {
            try {
                started.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            flights.drain(1); // refuses new trades from here on; the admitted ones never end
        });
        closing.start();

        race(THREADS, i -> {
            if (i == 0) started.countDown();
            for (int round = 0; round < 100; round++) {
                if (begin(flights, players[i], shop(i * 1_000 + round)) == Admission.ADMITTED) {
                    admitted.incrementAndGet();
                    // Never ended: it is still "in flight" when the plugin shuts down.
                    return;
                }
            }
        });
        closing.join(WAIT_SECONDS * 1_000);

        assertThat(flights.inFlight())
                .as("an admitted trade is never lost to the drain")
                .isEqualTo(admitted.get());
        assertThat(begin(flights, UUID.randomUUID(), shop(-1))).isEqualTo(Admission.CLOSED);
    }

    @Test
    void ofManyChecksByOnePlayerExactlyOneIsAdmitted() throws Exception {
        TradeFlights flights = new TradeFlights(ManualTradeScheduler.manual());
        UUID player = UUID.randomUUID();
        List<Admission> results = new CopyOnWriteArrayList<>();

        race(THREADS, i -> results.add(flights.tryBeginCheck(player)));

        assertThat(results).filteredOn(a -> a == Admission.ADMITTED).hasSize(1);
        assertThat(flights.inFlight()).isEqualTo(1);
    }
}
