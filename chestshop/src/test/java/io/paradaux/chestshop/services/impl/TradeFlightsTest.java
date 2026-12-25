package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.chestshop.services.impl.TradeFlights.Admission;
import io.paradaux.chestshop.services.impl.TradeFlights.ShopKey;
import io.paradaux.chestshop.support.ManualTradeScheduler;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The per-player / per-shop concurrency guard and the shutdown hand-over of main-thread stages. */
class TradeFlightsTest {

    private ManualTradeScheduler scheduler;
    private TradeFlights flights;
    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();
    private final ShopKey shopA = new ShopKey("world", 1, 64, 2);
    private final ShopKey shopB = new ShopKey("world", 5, 64, 2);
    private final ShopKey shopC = new ShopKey("world", 9, 64, 2);

    @BeforeEach
    void setUp() {
        scheduler = ManualTradeScheduler.manual();
        flights = new TradeFlights(scheduler);
    }

    /** Accept a click that does nothing when started; returns whether it was accepted. */
    private static Admission begin(TradeFlights f, UUID player, ShopKey shop) {
        return f.enqueue(player, shop, () -> {}, () -> {});
    }

    private final List<String> log = new ArrayList<>();

    private Admission click(UUID player, ShopKey shop, String name) {
        return flights.enqueue(player, shop, () -> log.add("start " + name), () -> log.add("cancel " + name));
    }

    @Test
    void aPlayersClicksRunOneAtATimeInClickOrderEvenAtDifferentShops() {
        assertThat(click(alice, shopA, "1")).isEqualTo(Admission.ADMITTED);
        assertThat(click(alice, shopB, "2")).isEqualTo(Admission.ADMITTED);
        assertThat(click(alice, shopA, "3")).isEqualTo(Admission.ADMITTED);

        assertThat(log).containsExactly("start 1");
        assertThat(flights.inFlight()).isEqualTo(1);
        flights.end(alice, shopA);
        assertThat(log).containsExactly("start 1", "start 2");
        flights.end(alice, shopB);
        assertThat(log).containsExactly("start 1", "start 2", "start 3");
        flights.end(alice, shopA);
        assertThat(flights.inFlight()).isZero();
    }

    @Test
    void playersAtOneShopRunOneAtATimeInClickOrder() {
        click(alice, shopA, "alice");
        click(bob, shopA, "bob");

        assertThat(log).containsExactly("start alice");
        flights.end(alice, shopA);
        assertThat(log).containsExactly("start alice", "start bob");
        assertThat(flights.inFlight()).isEqualTo(1);
    }

    @Test
    void aTradeWaitsForBothItsShopAndItsPlayerAheadOfIt() {
        UUID carol = UUID.randomUUID();
        click(alice, shopA, "a1");
        click(bob, shopB, "b1");
        click(bob, shopA, "b2"); // behind bob's own b1 and alice's a1
        click(carol, shopB, "c1"); // behind bob's b1 at shop B

        assertThat(log).containsExactly("start a1", "start b1");
        flights.end(alice, shopA); // shop A is free but bob is still trading at B
        assertThat(log).containsExactly("start a1", "start b1");
        flights.end(bob, shopB);
        assertThat(log).containsExactly("start a1", "start b1", "start b2", "start c1");
    }

    @Test
    void unrelatedPlayersAndShopsTradeInParallel() {
        click(alice, shopA, "a");
        click(bob, shopB, "b");

        assertThat(log).containsExactly("start a", "start b");
        assertThat(flights.inFlight()).isEqualTo(2);
    }

    @Test
    void aPlayerMayHaveEightTradesWaitingOrRunningAndTheNinthIsDropped() {
        for (int i = 0; i < TradeFlights.MAX_PER_PLAYER; i++) {
            assertThat(click(alice, shopA, "n" + i)).isEqualTo(Admission.ADMITTED);
        }
        assertThat(click(alice, shopA, "extra")).isEqualTo(Admission.QUEUE_FULL);
        assertThat(log).doesNotContain("start extra", "cancel extra");
        // Another player is not held to alice's allowance, and a finished trade makes room again.
        assertThat(click(bob, shopB, "bob")).isEqualTo(Admission.ADMITTED);
        flights.end(alice, shopA);
        assertThat(click(alice, shopA, "again")).isEqualTo(Admission.ADMITTED);
    }

    @Test
    void endingTheLastTradeFreesTheShopAndThePlayerCompletely() {
        click(alice, shopA, "a");
        flights.end(alice, shopA);

        assertThat(flights.inFlight()).isZero();
        assertThat(click(bob, shopA, "b")).isEqualTo(Admission.ADMITTED);
        assertThat(click(alice, shopB, "a2")).isEqualTo(Admission.ADMITTED);
        assertThat(log).containsExactly("start a", "start b", "start a2");
    }

    @Test
    void aQuitDropsTheWaitingTradesButNotTheRunningOneOrOtherPlayers() {
        click(alice, shopA, "a1");
        click(alice, shopA, "a2");
        click(alice, shopB, "a3");
        click(bob, shopA, "b1"); // behind alice's a1 and a2 at shop A

        flights.cancelQueued(alice);

        assertThat(log).containsExactly("start a1", "cancel a2", "cancel a3");
        flights.end(alice, shopA);
        assertThat(log).contains("start b1");
        assertThat(flights.inFlight()).isEqualTo(1);
    }

    @Test
    void aQuitStartsTheTradeThatWasWaitingBehindADroppedOne() {
        click(alice, shopA, "a1");
        click(alice, shopB, "a2"); // waits on alice's own a1
        click(bob, shopB, "b1"); // waits behind a2 at shop B

        flights.cancelQueued(alice);

        assertThat(log).containsExactly("start a1", "cancel a2", "start b1");
        assertThat(flights.inFlight()).isEqualTo(2);
        flights.end(bob, shopB);
        flights.end(alice, shopA);
        assertThat(flights.inFlight()).isZero();
        assertThat(click(bob, shopB, "b2")).isEqualTo(Admission.ADMITTED);
        assertThat(log).endsWith("start b2");
    }

    @Test
    void aQuitDoesNotStartAWaitingTradeThatIsStillBehindItsOwnPlayersRunningTrade() {
        click(alice, shopA, "a1");
        click(alice, shopB, "a2");
        click(bob, shopC, "b1");
        click(bob, shopB, "b2"); // behind bob's running b1 as well as a2

        flights.cancelQueued(alice);

        assertThat(log).containsExactly("start a1", "start b1", "cancel a2");
        flights.end(bob, shopC);
        assertThat(log).endsWith("start b2");
    }

    @Test
    void aQuitStartsTheTradeBehindADroppedOneAtTheHeadOfAShopWhileTheQuittersTradeRunsElsewhere() {
        click(alice, shopB, "a1"); // running at shop B
        click(alice, shopA, "a2"); // waits behind a1 on alice's queue; heads shop A's queue
        click(bob, shopA, "b1"); // waits behind a2 at shop A

        flights.cancelQueued(alice);

        assertThat(log).containsExactly("start a1", "cancel a2", "start b1");
        assertThat(flights.inFlight()).isEqualTo(2);
    }

    @Test
    void afterAnyMixOfClicksQuitsAndEndsNoWaitingTradeHeadsBothOfItsQueues() {
        java.util.Random random = new java.util.Random(7);
        UUID[] players = {alice, bob, UUID.randomUUID()};
        ShopKey[] shops = {shopA, shopB, shopC};
        java.util.Map<UUID, java.util.ArrayDeque<ShopKey>> running = new java.util.HashMap<>();
        List<String> started = new ArrayList<>();
        java.util.Set<String> admitted = new java.util.HashSet<>();
        java.util.Set<String> cancelled = new java.util.HashSet<>();
        for (int step = 0; step < 2000; step++) {
            UUID player = players[random.nextInt(players.length)];
            ShopKey shop = shops[random.nextInt(shops.length)];
            int action = random.nextInt(3);
            if (action == 0) {
                String id = player + "@" + shop + "#" + step;
                Admission admission = flights.enqueue(
                        player,
                        shop,
                        () -> {
                            started.add(id);
                            running.computeIfAbsent(player, p -> new java.util.ArrayDeque<>())
                                    .add(shop);
                        },
                        () -> cancelled.add(id));
                if (admission == Admission.ADMITTED) {
                    admitted.add(id);
                }
            } else if (action == 1) {
                flights.cancelQueued(player);
            } else {
                java.util.ArrayDeque<ShopKey> mine = running.get(player);
                if (mine != null && !mine.isEmpty()) {
                    flights.end(player, mine.poll());
                }
            }
            // At most one trade runs per player and per shop, and the number started-but-not-ended
            // matches the guard's own count; a stuck waiter would leave a shop idle with trades queued.
            long runningNow = running.values().stream()
                    .mapToLong(java.util.Collection::size)
                    .sum();
            assertThat(flights.inFlight()).isEqualTo((int) runningNow);
            for (java.util.ArrayDeque<ShopKey> perPlayer : running.values()) {
                assertThat(perPlayer.size()).isLessThanOrEqualTo(1);
            }
            assertThat(running.values().stream()
                            .flatMap(java.util.Collection::stream)
                            .distinct()
                            .count())
                    .isEqualTo(runningNow);
        }
        // Ending whatever still runs lets every waiter start: none is left behind a queue head that never moves.
        boolean more = true;
        while (more) {
            more = false;
            for (UUID player : players) {
                java.util.ArrayDeque<ShopKey> mine = running.get(player);
                if (mine != null && !mine.isEmpty()) {
                    flights.end(player, mine.poll());
                    more = true;
                }
            }
        }
        assertThat(flights.inFlight()).isZero();
        java.util.Set<String> neverRan = new java.util.HashSet<>(admitted);
        neverRan.removeAll(started);
        neverRan.removeAll(cancelled);
        assertThat(neverRan).isEmpty();
    }

    @Test
    void shutdownCancelsEveryTradeThatNeverStartedAndWaitsForTheRunningOnes() {
        click(alice, shopA, "a1");
        click(bob, shopA, "b1");
        click(alice, shopB, "a2");

        assertThat(flights.drain(20)).isFalse(); // a1 is still running

        assertThat(log).containsExactlyInAnyOrder("start a1", "cancel b1", "cancel a2");
        assertThat(flights.inFlight()).isEqualTo(1);
        assertThat(click(bob, shopA, "late")).isEqualTo(Admission.CLOSED);
        flights.end(alice, shopA);
        assertThat(log).doesNotContain("start b1", "start a2");
        assertThat(flights.drain(20)).isTrue();
    }

    @Test
    void aTradeThatEndsInsideItsOwnStartStartsTheNextOneWithoutRecursionTrouble() {
        List<String> order = new ArrayList<>();
        for (int i = 0; i < TradeFlights.MAX_PER_PLAYER; i++) {
            int n = i;
            flights.enqueue(
                    alice,
                    shopA,
                    () -> {
                        order.add("start " + n);
                        flights.end(alice, shopA); // a trade rejected at stage 1 ends at once
                    },
                    () -> {});
        }

        assertThat(order).hasSize(TradeFlights.MAX_PER_PLAYER).isSorted();
        assertThat(flights.inFlight()).isZero();
    }

    @Test
    void mainThreadStagesGoToTheSchedulerWhileTheServerIsRunning() {
        List<String> ran = new ArrayList<>();
        flights.main(() -> ran.add("tick"));

        assertThat(ran).isEmpty();
        assertThat(scheduler.runMain()).isTrue();
        assertThat(ran).containsExactly("tick");
    }

    @Test
    void drainRunsAPendingMainThreadStageItselfAndTheSchedulersLaterCopyIsANoOp() {
        List<String> ran = new ArrayList<>();
        begin(flights, alice, shopA);
        flights.main(() -> {
            ran.add("goods");
            flights.end(alice, shopA);
        });

        boolean drained = flights.drain(1_000);

        assertThat(drained).isTrue();
        assertThat(ran).containsExactly("goods");
        scheduler.runMain(); // the Bukkit task that was queued before shutdown fires after all
        assertThat(ran).containsExactly("goods");
    }

    @Test
    void whenTheSchedulerCannotReachTheMainThreadAStageWaitsForTheDrain() {
        List<String> ran = new ArrayList<>();
        scheduler.disableMain();
        begin(flights, alice, shopA);
        flights.main(() -> {
            ran.add("reaction");
            flights.end(alice, shopA);
        });
        assertThat(ran).isEmpty();

        assertThat(flights.drain(1_000)).isTrue();

        assertThat(ran).containsExactly("reaction");
    }

    @Test
    void drainRunsAChainOfStagesThatEachScheduleTheNext() {
        List<String> ran = new ArrayList<>();
        scheduler.disableMain();
        begin(flights, alice, shopA);
        flights.main(() -> {
            ran.add("first");
            flights.main(() -> {
                ran.add("second");
                flights.end(alice, shopA);
            });
        });

        assertThat(flights.drain(1_000)).isTrue();

        assertThat(ran).containsExactly("first", "second");
    }

    @Test
    void drainRefusesNewTradesFromTheMomentItStarts() {
        flights.drain(10);

        assertThat(begin(flights, alice, shopA)).isEqualTo(Admission.CLOSED);
        assertThat(flights.inFlight()).isZero();
    }

    @Test
    void drainGivesUpAndReportsATradeThatNeverFinishes() {
        begin(flights, alice, shopA); // no stage will ever end it

        assertThat(flights.drain(50)).isFalse();
        assertThat(flights.inFlight()).isEqualTo(1);
    }

    @Test
    void drainWithNothingInFlightReturnsAtOnce() {
        assertThat(flights.drain(10_000)).isTrue();
    }

    @Test
    void drainWaitsForARealWorkerThenRunsTheStageItHandsBack() {
        ManualTradeScheduler withWorker = ManualTradeScheduler.withWorker();
        TradeFlights real = new TradeFlights(withWorker);
        withWorker.disableMain();
        List<String> ran = new java.util.concurrent.CopyOnWriteArrayList<>();
        begin(real, alice, shopA);
        real.async(() -> {
            ran.add("ledger@" + (Thread.currentThread().getName().equals("test-trade-worker") ? "worker" : "other"));
            real.main(() -> {
                ran.add("reaction@drain");
                real.end(alice, shopA);
            });
        });

        assertThat(real.drain(10_000)).isTrue();

        assertThat(ran).containsExactly("ledger@worker", "reaction@drain");
        withWorker.close();
    }

    @Test
    void asyncFallsBackToTheCallingThreadOnceTheSchedulerIsClosed() {
        List<String> ran = new ArrayList<>();
        scheduler.close();

        flights.async(() -> ran.add("inline"));

        assertThat(ran).containsExactly("inline");
    }

    @Test
    void aCheckCountsAsInFlightButHoldsNoShop() {
        assertThat(flights.tryBeginCheck(alice)).isEqualTo(Admission.ADMITTED);

        assertThat(flights.inFlight()).isEqualTo(1);
        // Someone else can trade at, and check, the very shop alice is only looking at.
        assertThat(begin(flights, bob, shopA)).isEqualTo(Admission.ADMITTED);
        assertThat(flights.inFlight()).isEqualTo(2);
    }

    @Test
    void aPlayerHasOneCheckInFlightAndChecksAreIndependentOfQueuedTrades() {
        flights.tryBeginCheck(alice);
        assertThat(flights.tryBeginCheck(alice)).isEqualTo(Admission.PLAYER_BUSY);
        assertThat(begin(flights, alice, shopA)).isEqualTo(Admission.ADMITTED);
        assertThat(flights.inFlight()).isEqualTo(2);

        flights.endCheck(alice);
        assertThat(flights.tryBeginCheck(alice)).isEqualTo(Admission.ADMITTED);
    }

    @Test
    void endingACheckFreesItsPlayerAndTheCount() {
        flights.tryBeginCheck(alice);

        flights.endCheck(alice);

        assertThat(flights.inFlight()).isZero();
        assertThat(flights.tryBeginCheck(alice)).isEqualTo(Admission.ADMITTED);
    }

    @Test
    void checksAreRefusedOnceShutdownHasBegun() {
        flights.drain(10);

        assertThat(flights.tryBeginCheck(alice)).isEqualTo(Admission.CLOSED);
        assertThat(flights.inFlight()).isZero();
    }

    @Test
    void drainWaitsForACheckInFlightAndEndsWhenItFinishes() {
        flights.tryBeginCheck(alice);
        assertThat(flights.drain(30)).isFalse();

        flights.endCheck(alice);

        assertThat(flights.drain(30)).isTrue();
    }

    @Test
    void drainWaitsOutAWorkerThatIsStillBusyInsteadOfGivingUpAtOnce() throws Exception {
        ManualTradeScheduler withWorker = ManualTradeScheduler.withWorker();
        TradeFlights real = new TradeFlights(withWorker);
        withWorker.disableMain();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        List<String> ran = new java.util.concurrent.CopyOnWriteArrayList<>();
        begin(real, alice, shopA);
        real.async(() -> {
            try {
                release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            real.main(() -> {
                ran.add("reaction");
                real.end(alice, shopA);
            });
        });
        Thread later = new Thread(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            release.countDown();
        });
        later.start();

        // The worker only finishes after the drain has started waiting; a drain whose time budget is
        // mis-scaled would already have given up.
        assertThat(real.drain(20_000)).isTrue();

        assertThat(ran).containsExactly("reaction");
        later.join();
        withWorker.close();
    }

    @Test
    void drainReportsFailureAfterRoughlyTheTimeItWasGivenNotBefore() {
        begin(flights, alice, shopA);
        long start = System.nanoTime();

        boolean drained = flights.drain(200);

        assertThat(drained).isFalse();
        // Polling in whole milliseconds may end it a hair early; a mis-scaled budget would end it at once.
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(150L * 1_000_000L);
    }

    @Test
    void onceShutdownHasBegunMainThreadStagesNoLongerGoToTheScheduler() {
        begin(flights, alice, shopA);
        flights.drain(1); // times out, but from now on the scheduler is off limits
        List<String> ran = new ArrayList<>();

        flights.main(() -> {
            ran.add("late");
            flights.end(alice, shopA);
        });

        assertThat(scheduler.pendingMain()).isZero();
        assertThat(ran).isEmpty();
        assertThat(flights.drain(1_000)).isTrue();
        assertThat(ran).containsExactly("late");
    }

    @Test
    void aStageThatThrowsDoesNotStopTheDrainRunningTheOthers() {
        List<String> ran = new ArrayList<>();
        scheduler.disableMain();
        begin(flights, alice, shopA);
        begin(flights, bob, shopB);
        flights.main(() -> {
            throw new IllegalStateException("stage blew up");
        });
        flights.main(() -> {
            ran.add("second");
            flights.end(alice, shopA);
            flights.end(bob, shopB);
        });

        assertThat(flights.drain(1_000)).isTrue();

        assertThat(ran).containsExactly("second");
    }

    @Test
    void aStageThatWasAlreadyRunByTheTickIsNotRunAgainByTheDrain() {
        List<String> ran = new ArrayList<>();
        begin(flights, alice, shopA);
        flights.main(() -> {
            ran.add("once");
            flights.end(alice, shopA);
        });
        scheduler.runMain(); // the tick got there first

        assertThat(flights.drain(1_000)).isTrue();

        assertThat(ran).containsExactly("once");
    }

    @Test
    void anInterruptedDrainStopsWaitingReportsFailureAndKeepsTheInterruptFlag() {
        begin(flights, alice, shopA); // never ends
        Thread.currentThread().interrupt();
        try {
            assertThat(flights.drain(20_000)).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted(); // leave the test thread clean
        }
    }
}
