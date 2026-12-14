package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.services.FirmService;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class FirmSuggestionCacheImplTest {

    /** Holds refreshes until {@link #runAll()}, so the "caller thread" never runs the loader. */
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
    FirmService firms;

    private final AtomicLong now = new AtomicLong(0L);
    private final LongSupplier clock = now::get;
    private final ManualExecutor executor = new ManualExecutor();

    private FirmSuggestionCacheImpl cache() {
        return new FirmSuggestionCacheImpl(firms, clock, executor, e -> {});
    }

    private static Firm firm(String displayName) {
        Firm f = new Firm();
        f.setDisplayName(displayName);
        return f;
    }

    private static Firm archivedFirm(String displayName) {
        Firm f = firm(displayName);
        f.setArchived(true);
        return f;
    }

    // ---- never queries on the caller thread ------------------------------------

    @Test
    void lookups_neverQueryTheServiceUntilTheExecutorRuns() {
        UUID player = UUID.randomUUID();
        FirmSuggestionCacheImpl c = cache();

        assertThat(c.playerFirmNames(player)).isEmpty();
        assertThat(c.activeFirmNames()).isEmpty();
        c.warm(UUID.randomUUID());

        verifyNoInteractions(firms);
    }

    @Test
    void burstOfLookups_schedulesOneRefreshPerKey() {
        UUID player = UUID.randomUUID();
        when(firms.listOwnedOrMemberFirms(player)).thenReturn(List.of(firm("Acme")));
        when(firms.listAllActiveFirms()).thenReturn(List.of(firm("Acme")));
        FirmSuggestionCacheImpl c = cache();

        for (int i = 0; i < 100; i++) {
            c.playerFirmNames(player);
            c.activeFirmNames();
        }
        assertThat(executor.queue).hasSize(2);

        executor.runAll();
        verify(firms, times(1)).listOwnedOrMemberFirms(player);
        verify(firms, times(1)).listAllActiveFirms();
    }

    // ---- playerFirmNames: caching + TTL ----------------------------------------

    @Test
    void playerFirmNames_returnsDisplayNamesOnceLoaded() {
        UUID player = UUID.randomUUID();
        when(firms.listOwnedOrMemberFirms(player)).thenReturn(List.of(firm("Acme"), firm("Globex")));
        FirmSuggestionCacheImpl c = cache();

        assertThat(c.playerFirmNames(player)).isEmpty();
        executor.runAll();

        assertThat(c.playerFirmNames(player)).containsExactlyInAnyOrder("Acme", "Globex");
    }

    @Test
    void playerFirmNames_servesCacheWithinTtl_thenServesStaleWhileRefreshing() {
        UUID player = UUID.randomUUID();
        when(firms.listOwnedOrMemberFirms(player))
                .thenReturn(List.of(firm("Acme")))
                .thenReturn(List.of(firm("Acme"), firm("Globex")));
        FirmSuggestionCacheImpl c = cache();

        c.playerFirmNames(player);
        executor.runAll();
        assertThat(c.playerFirmNames(player)).containsExactly("Acme");

        // Within TTL: served from memory, nothing scheduled.
        now.set(FirmSuggestionCacheImpl.TTL_MS - 1);
        assertThat(c.playerFirmNames(player)).containsExactly("Acme");
        assertThat(executor.queue).isEmpty();
        verify(firms, times(1)).listOwnedOrMemberFirms(player);

        // Past TTL: the old names are still served, and a refresh is scheduled off-thread.
        now.set(FirmSuggestionCacheImpl.TTL_MS);
        assertThat(c.playerFirmNames(player)).containsExactly("Acme");
        assertThat(executor.queue).hasSize(1);
        verify(firms, times(1)).listOwnedOrMemberFirms(player);

        executor.runAll();
        assertThat(c.playerFirmNames(player)).containsExactlyInAnyOrder("Acme", "Globex");
        verify(firms, times(2)).listOwnedOrMemberFirms(player);
    }

    @Test
    void playerFirmNames_notServedPastHardTtl() {
        UUID player = UUID.randomUUID();
        when(firms.listOwnedOrMemberFirms(player)).thenReturn(List.of(firm("Acme")));
        FirmSuggestionCacheImpl c = cache();
        c.playerFirmNames(player);
        executor.runAll();

        now.set(FirmSuggestionCacheImpl.HARD_TTL_MS);

        assertThat(c.playerFirmNames(player)).isEmpty();
    }

    @Test
    void playerFirmNames_dropsNullDisplayNames() {
        UUID player = UUID.randomUUID();
        when(firms.listOwnedOrMemberFirms(player)).thenReturn(List.of(firm("Acme"), firm(null)));
        FirmSuggestionCacheImpl c = cache();
        c.playerFirmNames(player);
        executor.runAll();

        assertThat(c.playerFirmNames(player)).containsExactly("Acme");
    }

    @Test
    void playerFirmNames_dropsDisbandedFirms() {
        UUID player = UUID.randomUUID();
        // A firm the player used to belong to but is now disbanded must not be suggested,
        // since it no longer resolves on command paths.
        when(firms.listOwnedOrMemberFirms(player)).thenReturn(List.of(firm("Acme"), archivedFirm("OldCorp")));
        FirmSuggestionCacheImpl c = cache();
        c.playerFirmNames(player);
        executor.runAll();

        assertThat(c.playerFirmNames(player)).containsExactly("Acme");
    }

    @Test
    void playerFirmNames_failedLoadKeepsServingEmptyWithoutThrowing() {
        UUID player = UUID.randomUUID();
        when(firms.listOwnedOrMemberFirms(player)).thenThrow(new IllegalStateException("db down"));
        FirmSuggestionCacheImpl c = cache();

        assertThat(c.playerFirmNames(player)).isEmpty();
        executor.runAll();
        assertThat(c.playerFirmNames(player)).isEmpty();
    }

    // ---- activeFirmNames: caching + TTL ----------------------------------------

    @Test
    void activeFirmNames_servesStaleWhileRefreshing() {
        when(firms.listAllActiveFirms())
                .thenReturn(List.of(firm("Acme")))
                .thenReturn(List.of(firm("Acme"), firm("Initech")));
        FirmSuggestionCacheImpl c = cache();

        assertThat(c.activeFirmNames()).isEmpty();
        executor.runAll();
        assertThat(c.activeFirmNames()).containsExactly("Acme");

        now.set(FirmSuggestionCacheImpl.TTL_MS - 1);
        assertThat(c.activeFirmNames()).containsExactly("Acme");
        verify(firms, times(1)).listAllActiveFirms();

        now.set(FirmSuggestionCacheImpl.TTL_MS);
        assertThat(c.activeFirmNames()).containsExactly("Acme");
        executor.runAll();
        assertThat(c.activeFirmNames()).containsExactlyInAnyOrder("Acme", "Initech");
        verify(firms, times(2)).listAllActiveFirms();
    }

    @Test
    void activeFirmNames_neverQueriesPlayerFirms() {
        when(firms.listAllActiveFirms()).thenReturn(List.of(firm("Acme")));
        FirmSuggestionCacheImpl c = cache();
        c.activeFirmNames();
        executor.runAll();

        verify(firms, never()).listOwnedOrMemberFirms(org.mockito.ArgumentMatchers.any());
    }
}
