package io.paradaux.treasury.commands.resolvers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.cache.OnlinePlayerRoster;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link PayTargetResolver}. After PAR-0003 the resolver reads online
 * player names from {@link OnlinePlayerRoster} (never live Bukkit), so its suggestion
 * and bind paths are pure and testable without a server.
 */
class PayTargetResolverTest {

    private AccountService accountService;
    private OnlinePlayerRoster roster;
    private PayTargetResolver resolver;
    private final Queue<Runnable> pending = new ArrayDeque<>();
    private final Executor manual = pending::add;

    private void runPending() {
        Runnable r;
        while ((r = pending.poll()) != null) r.run();
    }

    private static Account gov(String name, boolean archived) {
        Account a = Account.builder().displayName(name).isArchived(archived).build();
        return a;
    }

    @BeforeEach
    void setUp() {
        accountService = mock(AccountService.class);
        roster = new OnlinePlayerRoster();
        resolver = new PayTargetResolver(accountService, roster, manual, System::currentTimeMillis);
        when(accountService.listGovernmentAccounts()).thenReturn(List.of());
    }

    @Test
    void resolve_wrapsTokenVerbatim_neverEmpty() {
        // The framework must not short-circuit; PayCommand owns validity.
        assertThat(resolver.resolve("Anybody", null)).isPresent().get().isEqualTo(new PayTarget("Anybody"));
    }

    @Test
    void type_isPayTarget() {
        assertThat(resolver.type()).isEqualTo(PayTarget.class);
    }

    @Test
    void suggestions_onlyOnlinePlayers_fromRoster_notLiveBukkit() {
        roster.add(UUID.randomUUID(), "Steve");
        roster.add(UUID.randomUUID(), "Alex");

        List<String> hits = resolver.suggestions("St", null);

        assertThat(hits).containsExactly("Steve");
    }

    @Test
    void suggestions_mergePlayersAndGovernmentNames() {
        roster.add(UUID.randomUUID(), "GovBanker");
        when(accountService.listGovernmentAccounts()).thenReturn(List.of(gov("GovReserve", false)));

        resolver.suggestions("Gov", null); // cold: only schedules the load
        runPending();
        List<String> hits = resolver.suggestions("Gov", null);

        assertThat(hits).containsExactlyInAnyOrder("GovBanker", "GovReserve");
    }

    @Test
    void suggestions_archivedGovernmentAccounts_areExcluded() {
        when(accountService.listGovernmentAccounts())
                .thenReturn(List.of(gov("GovOld", true), gov("GovReserve", false)));

        resolver.suggestions("Gov", null);
        runPending();
        List<String> hits = resolver.suggestions("Gov", null);

        assertThat(hits).containsExactly("GovReserve");
    }

    @Test
    void suggestions_isCappedAtTwenty() {
        for (int i = 0; i < 30; i++) {
            roster.add(UUID.randomUUID(), String.format("Player%02d", i));
        }
        assertThat(resolver.suggestions("Player", null)).hasSize(20);
    }

    @Test
    void suggestions_emptyPrefix_matchesEverything() {
        roster.add(UUID.randomUUID(), "Steve");
        when(accountService.listGovernmentAccounts()).thenReturn(List.of(gov("GovReserve", false)));

        resolver.suggestions("", null);
        runPending();
        assertThat(resolver.suggestions("", null)).containsExactlyInAnyOrder("Steve", "GovReserve");
    }

    @Test
    void suggestions_neverQueryTheServiceOnTheCallingThread_andRefreshIsSingleFlight() {
        org.mockito.Mockito.clearInvocations(accountService);

        for (int i = 0; i < 50; i++) resolver.suggestions("Gov", null);

        verifyNoInteractions(accountService);
        assertThat(pending).hasSize(1);

        runPending();
        verify(accountService, times(1)).listGovernmentAccounts();
    }

    @Test
    void suggestions_governmentNamesAreFilteredByPrefixIgnoringCase() {
        when(accountService.listGovernmentAccounts())
                .thenReturn(List.of(gov("GovReserve", false), gov("Treasury Board", false)));
        resolver.suggestions("", null);
        runPending();

        assertThat(resolver.suggestions("gov", null)).containsExactly("GovReserve");
        assertThat(resolver.suggestions("TREAS", null)).containsExactly("Treasury Board");
        assertThat(resolver.suggestions("zzz", null)).isEmpty();
    }

    @Test
    void suggestions_aGovernmentAccountWithoutADisplayNameIsSkippedNotAFailure() {
        when(accountService.listGovernmentAccounts()).thenReturn(List.of(gov(null, false), gov("GovReserve", false)));
        resolver.suggestions("", null);
        runPending();

        assertThat(resolver.suggestions("", null)).containsExactly("GovReserve");
    }

    @Test
    void suggestions_playersComeBeforeGovernmentNamesWhenTheCapCutsTheList() {
        for (int i = 0; i < 15; i++) roster.add(UUID.randomUUID(), String.format("Gov%02d", i));
        List<Account> govs = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) govs.add(gov(String.format("GovAccount%02d", i), false));
        when(accountService.listGovernmentAccounts()).thenReturn(govs);
        resolver.suggestions("Gov", null);
        runPending();

        List<String> hits = resolver.suggestions("Gov", null);

        assertThat(hits).hasSize(20);
        assertThat(hits.subList(0, 15)).allMatch(name -> name.matches("Gov\\d\\d"));
        assertThat(hits.subList(15, 20)).allMatch(name -> name.startsWith("GovAccount"));
    }

    @Test
    void suggestions_governmentNamesAreServedStaleWhileRefreshedAndRefreshedOnlyWhenOld() {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000);
        resolver = new PayTargetResolver(accountService, roster, manual, now::get);
        when(accountService.listGovernmentAccounts())
                .thenReturn(List.of(gov("GovOld", false)))
                .thenReturn(List.of(gov("GovNew", false)));
        resolver.suggestions("", null);
        runPending();

        now.addAndGet(59_999); // just inside the one-minute refresh interval
        assertThat(resolver.suggestions("Gov", null)).containsExactly("GovOld");
        assertThat(pending).isEmpty();
        verify(accountService, times(1)).listGovernmentAccounts();

        now.addAndGet(1); // exactly at it: still served, now refreshed in the background
        assertThat(resolver.suggestions("Gov", null)).containsExactly("GovOld");
        assertThat(pending).hasSize(1);
        runPending();
        assertThat(resolver.suggestions("Gov", null)).containsExactly("GovNew");
    }
}
