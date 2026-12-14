package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.business.internal.model.FirmPlayer;
import io.paradaux.business.services.FirmPlayerService;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class FirmPlayerNameIndexImplTest {

    private static final class ManualExecutor implements Executor {
        final Queue<Runnable> queue = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            queue.add(command);
        }

        void runAll() {
            Runnable r;
            while ((r = queue.poll()) != null) r.run();
        }
    }

    @Mock
    FirmPlayerService players;

    private final ManualExecutor executor = new ManualExecutor();
    private final AtomicLong now = new AtomicLong(1_000L);

    private FirmPlayerNameIndexImpl index() {
        return new FirmPlayerNameIndexImpl(players, now::get, executor, e -> {});
    }

    private static FirmPlayer player(UUID id, String name, int daysAgo) {
        FirmPlayer p = new FirmPlayer();
        p.setPlayerUuid(id.toString());
        p.setCurrentName(name);
        p.setLastSeen(LocalDateTime.of(2026, 1, 31, 12, 0).minusDays(daysAgo));
        return p;
    }

    @Test
    void suggest_neverQueriesThePlayerServiceOnTheCallingThread() {
        FirmPlayerNameIndexImpl idx = index();

        assertThat(idx.suggest("al", 20)).isEmpty();
        assertThat(idx.suggest("", 20)).isEmpty();
        assertThat(idx.suggest("al", 20)).isEmpty();

        verifyNoInteractions(players);
    }

    @Test
    void burstOfSuggestions_triggersASingleBackgroundLoad() {
        when(players.listRecentPlayers(FirmPlayerNameIndexImpl.MAX_PLAYERS))
                .thenReturn(List.of(player(UUID.randomUUID(), "Alice", 0)));
        FirmPlayerNameIndexImpl idx = index();

        for (int i = 0; i < 100; i++) idx.suggest("a", 20);
        assertThat(executor.queue).hasSize(1);

        executor.runAll();
        verify(players, times(1)).listRecentPlayers(FirmPlayerNameIndexImpl.MAX_PLAYERS);
    }

    @Test
    void suggest_matchesPrefixCaseInsensitively_mostRecentlySeenFirst() {
        when(players.listRecentPlayers(FirmPlayerNameIndexImpl.MAX_PLAYERS))
                .thenReturn(List.of(
                        player(UUID.randomUUID(), "Alice", 5),
                        player(UUID.randomUUID(), "alan", 1),
                        player(UUID.randomUUID(), "Anna", 0),
                        player(UUID.randomUUID(), "Bob", 0)));
        FirmPlayerNameIndexImpl idx = index();
        idx.suggest("", 20);
        executor.runAll();

        assertThat(idx.suggest("AL", 20)).containsExactly("alan", "Alice");
        assertThat(idx.suggest("a", 20)).containsExactly("Anna", "alan", "Alice");
        assertThat(idx.suggest("zzz", 20)).isEmpty();
    }

    @Test
    void suggest_emptyPrefixReturnsMostRecentUpToLimit() {
        when(players.listRecentPlayers(FirmPlayerNameIndexImpl.MAX_PLAYERS))
                .thenReturn(List.of(
                        player(UUID.randomUUID(), "Old", 9),
                        player(UUID.randomUUID(), "Newest", 0),
                        player(UUID.randomUUID(), "Mid", 3)));
        FirmPlayerNameIndexImpl idx = index();
        idx.suggest("", 2);
        executor.runAll();

        assertThat(idx.suggest("", 2)).containsExactly("Newest", "Mid");
        assertThat(idx.suggest(null, 0)).isEmpty();
    }

    @Test
    void record_makesAJoinerCompletableBeforeAnyLoadLands() {
        FirmPlayerNameIndexImpl idx = index();

        idx.record(UUID.randomUUID(), "Newbie");

        assertThat(idx.suggest("new", 20)).containsExactly("Newbie");
        verifyNoInteractions(players);
    }

    @Test
    void record_nameChangeSupersedesTheSnapshotName() {
        UUID id = UUID.randomUUID();
        when(players.listRecentPlayers(FirmPlayerNameIndexImpl.MAX_PLAYERS))
                .thenReturn(List.of(player(id, "OldName", 2)));
        FirmPlayerNameIndexImpl idx = index();
        idx.suggest("", 20);
        executor.runAll();

        idx.record(id, "NewName");

        assertThat(idx.suggest("old", 20)).isEmpty();
        assertThat(idx.suggest("new", 20)).containsExactly("NewName");
    }

    @Test
    void record_ignoresNullsAndBlanks() {
        FirmPlayerNameIndexImpl idx = index();
        idx.record(null, "X");
        idx.record(UUID.randomUUID(), null);
        idx.record(UUID.randomUUID(), "  ");

        assertThat(idx.suggest("", 20)).isEmpty();
    }

    @Test
    void reloadAbsorbsEarlierRecordsButKeepsLaterOnes() {
        UUID early = UUID.randomUUID();
        UUID late = UUID.randomUUID();
        when(players.listRecentPlayers(FirmPlayerNameIndexImpl.MAX_PLAYERS))
                .thenReturn(List.of(player(early, "Early", 0)));
        FirmPlayerNameIndexImpl idx = index();

        idx.record(early, "Early"); // recorded at t=1000
        idx.suggest("", 20); // schedules the load
        now.set(3_000L);
        idx.record(late, "Late"); // recorded at t=3000
        now.set(2_000L); // the load starts at t=2000: after `early`, before `late`
        executor.runAll();

        // `early` is now part of the snapshot (overlay entry dropped); `late` survives in the overlay.
        assertThat(idx.suggest("e", 20)).containsExactly("Early");
        assertThat(idx.suggest("l", 20)).containsExactly("Late");
    }

    @Test
    void skipsRowsWithoutUsableUuidOrName() {
        FirmPlayer noUuid = new FirmPlayer();
        noUuid.setCurrentName("Ghost");
        FirmPlayer noName = player(UUID.randomUUID(), "x", 0);
        noName.setCurrentName(null);
        when(players.listRecentPlayers(FirmPlayerNameIndexImpl.MAX_PLAYERS))
                .thenReturn(List.of(noUuid, noName, player(UUID.randomUUID(), "Real", 0)));
        FirmPlayerNameIndexImpl idx = index();
        idx.suggest("", 20);
        executor.runAll();

        assertThat(idx.suggest("", 20)).containsExactly("Real");
    }

    @Test
    void staleSnapshotIsServedWhileRefreshing_andFailedRefreshKeepsIt() {
        when(players.listRecentPlayers(FirmPlayerNameIndexImpl.MAX_PLAYERS))
                .thenReturn(List.of(player(UUID.randomUUID(), "Alice", 0)))
                .thenThrow(new IllegalStateException("db down"));
        FirmPlayerNameIndexImpl idx = index();
        idx.suggest("", 20);
        executor.runAll();

        now.addAndGet(FirmPlayerNameIndexImpl.REFRESH_MS);
        assertThat(idx.suggest("a", 20)).containsExactly("Alice");
        assertThat(executor.queue).hasSize(1);
        executor.runAll(); // refresh fails

        assertThat(idx.suggest("a", 20)).containsExactly("Alice");
    }

    private FirmPlayerNameIndexImpl loaded(FirmPlayer... rows) {
        when(players.listRecentPlayers(FirmPlayerNameIndexImpl.MAX_PLAYERS)).thenReturn(List.of(rows));
        FirmPlayerNameIndexImpl idx = index();
        idx.suggest("", 1);
        executor.runAll();
        return idx;
    }

    @Test
    void suggest_aPrefixKeepsTheMostRecentlySeenMatchesWhenThereAreMoreThanTheLimit() {
        FirmPlayerNameIndexImpl idx = loaded(
                player(UUID.randomUUID(), "Ann", 5),
                player(UUID.randomUUID(), "Abe", 1),
                player(UUID.randomUUID(), "Amy", 3),
                player(UUID.randomUUID(), "Al", 0),
                player(UUID.randomUUID(), "Bea", 0));

        assertThat(idx.suggest("a", 2)).containsExactly("Al", "Abe");
        assertThat(idx.suggest("a", 3)).containsExactly("Al", "Abe", "Amy");
        assertThat(idx.suggest("a", 10)).containsExactly("Al", "Abe", "Amy", "Ann");
    }

    @Test
    void suggest_aJoinerOutranksEveryoneInTheSnapshotWhenTheLimitIsTight() {
        FirmPlayerNameIndexImpl idx =
                loaded(player(UUID.randomUUID(), "Alice", 0), player(UUID.randomUUID(), "Alan", 1));

        idx.record(UUID.randomUUID(), "Aaron");

        assertThat(idx.suggest("a", 1)).containsExactly("Aaron");
        assertThat(idx.suggest("", 2)).containsExactly("Aaron", "Alice");
    }

    @Test
    void suggest_aRenamedPlayerAppearsOnlyUnderTheirNewNameEvenWithTheEmptyPrefix() {
        UUID renamed = UUID.randomUUID();
        FirmPlayerNameIndexImpl idx = loaded(
                player(renamed, "Before", 0),
                player(UUID.randomUUID(), "Other", 1),
                player(UUID.randomUUID(), "Third", 2));

        idx.record(renamed, "After");

        // The overlay entry replaces the snapshot's one without eating into the limit.
        assertThat(idx.suggest("", 3)).containsExactly("After", "Other", "Third");
        assertThat(idx.suggest("be", 5)).isEmpty();
    }

    @Test
    void suggest_aPlayerWithNoLastSeenIsStillSuggestedButRanksLast() {
        FirmPlayer unseen = player(UUID.randomUUID(), "Unseen", 0);
        unseen.setLastSeen(null);
        FirmPlayerNameIndexImpl idx = loaded(unseen, player(UUID.randomUUID(), "Seen", 400));

        assertThat(idx.suggest("", 5)).containsExactly("Seen", "Unseen");
        assertThat(idx.suggest("un", 5)).containsExactly("Unseen");
    }

    @Test
    void suggest_twoSnapshotPlayersWhoseNamesDifferOnlyByCaseSuggestTheMoreRecentOneByPrefix() {
        FirmPlayerNameIndexImpl idx =
                loaded(player(UUID.randomUUID(), "steve", 1), player(UUID.randomUUID(), "Steve", 4));

        assertThat(idx.suggest("ste", 5)).containsExactly("steve");
    }

    @Test
    void record_theOverlayIsBoundedAndStartsAgainOnceItIsFull() {
        FirmPlayerNameIndexImpl idx = index();
        for (int i = 0; i < FirmPlayerNameIndexImpl.MAX_OVERLAY; i++) {
            idx.record(UUID.randomUUID(), "Joiner" + i);
        }
        assertThat(idx.suggest("joiner", 10_000)).hasSize(FirmPlayerNameIndexImpl.MAX_OVERLAY);

        idx.record(UUID.randomUUID(), "OneMore");

        assertThat(idx.suggest("", 10_000)).containsExactly("OneMore");
    }

    @Test
    void reload_aRecordMadeInTheSameInstantTheLoadStartedIsReflectedInTheSnapshot() {
        UUID id = UUID.randomUUID();
        when(players.listRecentPlayers(FirmPlayerNameIndexImpl.MAX_PLAYERS))
                .thenReturn(List.of(player(id, "Snapshot", 0)));
        FirmPlayerNameIndexImpl idx = index();
        idx.suggest("", 1); // schedules the load
        now.set(2_000L);
        idx.record(id, "Overlay"); // recorded at the very instant the load starts
        executor.runAll();

        assertThat(idx.suggest("", 5)).containsExactly("Snapshot");
    }

    @Test
    void theSnapshotIsDroppedAfterItsHardTtlButJoinersAreStillSuggested() {
        FirmPlayerNameIndexImpl idx = loaded(player(UUID.randomUUID(), "Alice", 0));
        now.addAndGet(FirmPlayerNameIndexImpl.HARD_TTL_MS);
        idx.record(UUID.randomUUID(), "Aaron");

        assertThat(idx.suggest("a", 5)).containsExactly("Aaron");
        assertThat(executor.queue).hasSize(1); // a reload is on its way
    }
}
