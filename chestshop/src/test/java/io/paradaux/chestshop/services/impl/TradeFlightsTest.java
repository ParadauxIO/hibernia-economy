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

    @BeforeEach
    void setUp() {
        scheduler = ManualTradeScheduler.manual();
        flights = new TradeFlights(scheduler);
    }

    @Test
    void aPlayerHasAtMostOneTradeInFlight() {
        assertThat(flights.tryBegin(alice, shopA)).isEqualTo(Admission.ADMITTED);

        assertThat(flights.tryBegin(alice, shopB)).isEqualTo(Admission.PLAYER_BUSY);
        assertThat(flights.inFlight()).isEqualTo(1);
    }

    @Test
    void aShopHasAtMostOneTradeInFlight() {
        assertThat(flights.tryBegin(alice, shopA)).isEqualTo(Admission.ADMITTED);

        assertThat(flights.tryBegin(bob, shopA)).isEqualTo(Admission.SHOP_BUSY);
        assertThat(flights.inFlight()).isEqualTo(1);
    }

    @Test
    void aRefusedClickDoesNotHoldThePlayerItWasRefusedFor() {
        flights.tryBegin(alice, shopA);
        flights.tryBegin(bob, shopA); // refused: shop busy

        // Bob was never admitted, so he is free to trade elsewhere.
        assertThat(flights.tryBegin(bob, shopB)).isEqualTo(Admission.ADMITTED);
    }

    @Test
    void differentPlayersAtDifferentShopsTradeInParallel() {
        assertThat(flights.tryBegin(alice, shopA)).isEqualTo(Admission.ADMITTED);
        assertThat(flights.tryBegin(bob, shopB)).isEqualTo(Admission.ADMITTED);
        assertThat(flights.inFlight()).isEqualTo(2);
    }

    @Test
    void endingATradeFreesItsPlayerAndItsShop() {
        flights.tryBegin(alice, shopA);
        flights.end(alice, shopA);

        assertThat(flights.inFlight()).isZero();
        assertThat(flights.tryBegin(bob, shopA)).isEqualTo(Admission.ADMITTED);
        assertThat(flights.tryBegin(alice, shopB)).isEqualTo(Admission.ADMITTED);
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
        flights.tryBegin(alice, shopA);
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
        flights.tryBegin(alice, shopA);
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
        flights.tryBegin(alice, shopA);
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

        assertThat(flights.tryBegin(alice, shopA)).isEqualTo(Admission.CLOSED);
        assertThat(flights.inFlight()).isZero();
    }

    @Test
    void drainGivesUpAndReportsATradeThatNeverFinishes() {
        flights.tryBegin(alice, shopA); // no stage will ever end it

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
        real.tryBegin(alice, shopA);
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
        assertThat(flights.tryBegin(bob, shopA)).isEqualTo(Admission.ADMITTED);
        assertThat(flights.inFlight()).isEqualTo(2);
    }

    @Test
    void aPlayerHasOneCheckOrTradeInFlightWhicheverComesFirst() {
        flights.tryBeginCheck(alice);
        assertThat(flights.tryBeginCheck(alice)).isEqualTo(Admission.PLAYER_BUSY);
        assertThat(flights.tryBegin(alice, shopA)).isEqualTo(Admission.PLAYER_BUSY);
        assertThat(flights.inFlight()).isEqualTo(1);

        flights.endCheck(alice);
        assertThat(flights.tryBegin(alice, shopA)).isEqualTo(Admission.ADMITTED);
        assertThat(flights.tryBeginCheck(alice)).isEqualTo(Admission.PLAYER_BUSY);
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
        real.tryBegin(alice, shopA);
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
        flights.tryBegin(alice, shopA);
        long start = System.nanoTime();

        boolean drained = flights.drain(200);

        assertThat(drained).isFalse();
        // Polling in whole milliseconds may end it a hair early; a mis-scaled budget would end it at once.
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(150L * 1_000_000L);
    }

    @Test
    void onceShutdownHasBegunMainThreadStagesNoLongerGoToTheScheduler() {
        flights.tryBegin(alice, shopA);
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
        flights.tryBegin(alice, shopA);
        flights.tryBegin(bob, shopB);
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
        flights.tryBegin(alice, shopA);
        flights.main(() -> {
            ran.add("once");
            flights.end(alice, shopA);
        });
        scheduler.runMain(); // the tick got there first

        assertThat(flights.drain(1_000)).isTrue();

        assertThat(ran).containsExactly("once");
    }
}
