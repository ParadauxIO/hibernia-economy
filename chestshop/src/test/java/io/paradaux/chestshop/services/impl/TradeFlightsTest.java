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
}
