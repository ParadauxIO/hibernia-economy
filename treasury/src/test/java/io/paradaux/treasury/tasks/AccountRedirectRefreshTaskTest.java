package io.paradaux.treasury.tasks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.treasury.internal.model.economy.AccountRedirect;
import io.paradaux.treasury.mappers.AccountRedirectMapper;
import io.paradaux.treasury.services.cache.AccountRedirectCache;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;

class AccountRedirectRefreshTaskTest {
    private static final UUID LEGACY = UUID.fromString("a3521f89-b5d0-4860-a0a0-5467f82e3233");
    private static final UUID OTHER = UUID.fromString("234f99e3-4449-49e3-9b8a-ce9a48bd2307");

    private final AccountRedirectMapper mapper = mock(AccountRedirectMapper.class);
    private final AccountRedirectCache cache = new AccountRedirectCache(mapper);
    private final AccountRedirectRefreshTask task = new AccountRedirectRefreshTask(cache);

    private static AccountRedirect redirect(UUID uuid, int accountId) {
        AccountRedirect row = new AccountRedirect();
        row.setRedirectUuid(uuid);
        row.setAccountId(accountId);
        return row;
    }

    @Test
    void schedulesOffThreadEveryThirtySeconds() {
        var scheduler = mock(BukkitScheduler.class);
        var plugin = mock(Plugin.class);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTaskTimerAsynchronously(eq(plugin), any(Runnable.class), eq(600L), eq(600L)))
                    .thenReturn(mock(BukkitTask.class));
            task.schedule(plugin);
            verify(scheduler).runTaskTimerAsynchronously(eq(plugin), any(Runnable.class), eq(600L), eq(600L));
        }
    }

    @Test
    void aRunAppliesAddedRetargetedAndRemovedRedirects() {
        when(mapper.findAllRedirects()).thenReturn(List.of(redirect(LEGACY, 3400)));
        assertThat(cache.get(LEGACY)).isEqualTo(3400);
        assertThat(cache.get(OTHER)).isNull();

        when(mapper.findAllRedirects()).thenReturn(List.of(redirect(LEGACY, 10316), redirect(OTHER, 27107)));
        task.run();
        assertThat(cache.get(LEGACY)).isEqualTo(10316);
        assertThat(cache.get(OTHER)).isEqualTo(27107);

        when(mapper.findAllRedirects()).thenReturn(List.of(redirect(OTHER, 27107)));
        task.run();
        assertThat(cache.get(LEGACY)).isNull();
        assertThat(cache.get(OTHER)).isEqualTo(27107);
    }

    @Test
    void aFailedReadKeepsTheLoadedRedirectsAndLaterRunsRecover() {
        when(mapper.findAllRedirects()).thenReturn(List.of(redirect(LEGACY, 3400)));
        assertThat(cache.get(LEGACY)).isEqualTo(3400);

        when(mapper.findAllRedirects()).thenThrow(new IllegalStateException("database unavailable"));
        assertThatCode(task::run).doesNotThrowAnyException();
        assertThatCode(task::run).doesNotThrowAnyException();
        assertThat(cache.get(LEGACY)).isEqualTo(3400);

        doAnswer(call -> List.of(redirect(LEGACY, 10316))).when(mapper).findAllRedirects();
        task.run();
        assertThat(cache.get(LEGACY)).isEqualTo(10316);
    }

    @Test
    void anOverlappingRunDoesNotStartASecondRead() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(mapper.findAllRedirects()).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return List.of(redirect(LEGACY, 3400));
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var slow = executor.submit(task);
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                task.run();
                verify(mapper, times(1)).findAllRedirects();
            } finally {
                release.countDown();
            }
            slow.get(5, TimeUnit.SECONDS);
        }
        assertThat(cache.get(LEGACY)).isEqualTo(3400);
    }
}
