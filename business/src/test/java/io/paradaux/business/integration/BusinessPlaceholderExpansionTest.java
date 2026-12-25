package io.paradaux.business.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.paradaux.business.api.BusinessApi;
import io.paradaux.business.api.FirmApi;
import io.paradaux.business.model.Firm;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.logging.Logger;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BusinessPlaceholderExpansionTest {
    private final BusinessApi api = mock(BusinessApi.class);
    private final FirmApi firms = mock(FirmApi.class);
    private final Queue<Runnable> queued = new ArrayDeque<>();
    private final Executor executor = queued::add;
    private final Logger logger = mock(Logger.class);
    private boolean mainThread = false;
    private long now = 1_000_000L;
    private final BusinessPlaceholderExpansion expansion =
            new BusinessPlaceholderExpansion(api, "2.3.0", executor, () -> mainThread, logger, () -> now);

    @BeforeEach
    void setUp() {
        when(api.firms()).thenReturn(firms);
    }

    private void runQueued() {
        Runnable r;
        while ((r = queued.poll()) != null) {
            r.run();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Acme", "Acme_Holdings", "Acme Holdings", "Acme.Co-UK"})
    void resolvesTheWholeNameAndUsesThePublicAggregate(String name) {
        when(firms.getFirmByName(name)).thenReturn(firm(false));
        when(firms.getTotalBalance(42)).thenReturn(new BigDecimal("1234567.89"));

        assertThat(expansion.onRequest(null, "firm_balance_" + name)).isEqualTo("1234567.89");
        verify(firms).getTotalBalance(42);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "0.00", "-10.25", "1E+9"})
    void returnsPlainDecimalForOnlineAndOfflineContexts(String balance) {
        when(firms.getFirmByName("Acme")).thenReturn(firm(false));
        when(firms.getTotalBalance(42)).thenReturn(new BigDecimal(balance));
        assertThat(expansion.onRequest(mock(OfflinePlayer.class), "firm_balance_Acme"))
                .isEqualTo(new BigDecimal(balance).toPlainString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "firm_balance_", "firm_balance", "firm_name_Acme", "balance_Acme"})
    void unknownOrIncompletePlaceholdersDoNotQueryTheApi(String params) {
        assertThat(expansion.onRequest(null, params)).isNull();
        verifyNoInteractions(firms);
        assertThat(queued).isEmpty();
    }

    @Test
    void missingAndArchivedFirmsStayUnresolvedRatherThanDisplayingZero() {
        assertThat(expansion.onRequest(null, "firm_balance_missing")).isNull();
        when(firms.getFirmByName("archived")).thenReturn(firm(true));
        assertThat(expansion.onRequest(null, "firm_balance_archived")).isNull();
        verify(firms, never()).getTotalBalance(anyInt());
    }

    @Test
    void mainThreadMissSchedulesALoadAndReturnsEmptyWithoutTouchingTheDatabase() {
        mainThread = true;
        when(firms.getFirmByName("Acme")).thenReturn(firm(false));
        when(firms.getTotalBalance(42)).thenReturn(BigDecimal.TEN);

        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEmpty();
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEmpty();
        verifyNoInteractions(firms);
        assertThat(queued).hasSize(1);

        runQueued();
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("10");
        verify(firms, times(1)).getFirmByName("Acme");
    }

    @Test
    void differentSpellingsOfOneNameShareOneCacheEntry() {
        when(firms.getFirmByName("Acme")).thenReturn(firm(false));
        when(firms.getTotalBalance(42)).thenReturn(BigDecimal.ONE, BigDecimal.TEN);

        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("1");
        assertThat(expansion.onRequest(null, "firm_balance_ACME")).isEqualTo("1");
        assertThat(expansion.onRequest(null, "firm_balance_acme")).isEqualTo("1");
        verify(firms, times(1)).getTotalBalance(42);
    }

    @Test
    void offThreadMissLoadsInlineAndCaches() {
        when(firms.getFirmByName("Acme")).thenReturn(firm(false));
        when(firms.getTotalBalance(42)).thenReturn(BigDecimal.ONE, BigDecimal.TEN);

        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("1");
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("1");
        assertThat(queued).isEmpty();
        verify(firms, times(1)).getTotalBalance(42);
    }

    @Test
    void freshHitMakesNoDatabaseCallEvenOnTheMainThread() {
        when(firms.getFirmByName("Acme")).thenReturn(firm(false));
        when(firms.getTotalBalance(42)).thenReturn(BigDecimal.ONE);
        expansion.onRequest(null, "firm_balance_Acme");
        clearInvocations(firms);

        mainThread = true;
        now += BusinessPlaceholderExpansion.TTL_MILLIS - 1;
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("1");
        verifyNoInteractions(firms);
        assertThat(queued).isEmpty();
    }

    @Test
    void staleHitReturnsTheOldValueAndSchedulesExactlyOneRefresh() {
        when(firms.getFirmByName("Acme")).thenReturn(firm(false));
        when(firms.getTotalBalance(42)).thenReturn(BigDecimal.ONE, BigDecimal.TEN);
        expansion.onRequest(null, "firm_balance_Acme");

        mainThread = true;
        now += BusinessPlaceholderExpansion.TTL_MILLIS;
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("1");
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("1");
        assertThat(queued).hasSize(1);
        verify(firms, times(1)).getTotalBalance(42);

        runQueued();
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("10");
        assertThat(queued).isEmpty();
    }

    @Test
    void firmArchivedAfterCachingBecomesUnresolvedOnRefresh() {
        when(firms.getFirmByName("Acme")).thenReturn(firm(false), firm(true));
        when(firms.getTotalBalance(42)).thenReturn(BigDecimal.ONE);
        expansion.onRequest(null, "firm_balance_Acme");

        now += BusinessPlaceholderExpansion.TTL_MILLIS;
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("1");
        runQueued();
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isNull();
    }

    @Test
    void failedRefreshKeepsThePreviousValueLogsAndRetriesAfterAnotherTtl() {
        when(firms.getFirmByName("Acme")).thenReturn(firm(false));
        when(firms.getTotalBalance(42))
                .thenReturn(BigDecimal.ONE)
                .thenThrow(new IllegalStateException("db down"))
                .thenReturn(BigDecimal.TEN);
        expansion.onRequest(null, "firm_balance_Acme");

        now += BusinessPlaceholderExpansion.TTL_MILLIS;
        expansion.onRequest(null, "firm_balance_Acme");
        runQueued();
        verify(logger).log(eq(java.util.logging.Level.WARNING), anyString(), any(Throwable.class));
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("1");
        assertThat(queued).isEmpty();

        now += BusinessPlaceholderExpansion.TTL_MILLIS;
        expansion.onRequest(null, "firm_balance_Acme");
        runQueued();
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEqualTo("10");
    }

    @Test
    void failedInitialLoadReturnsEmptyInsteadOfThrowing() {
        when(firms.getFirmByName("Acme")).thenThrow(new IllegalStateException("db down"));
        assertThat(expansion.onRequest(null, "firm_balance_Acme")).isEmpty();
        verify(logger).log(eq(java.util.logging.Level.WARNING), anyString(), any(Throwable.class));
    }

    @Test
    void rejectedExecutorDoesNotLeakTheInFlightGuard() {
        Executor rejecting = r -> {
            throw new IllegalStateException("plugin disabled");
        };
        BusinessPlaceholderExpansion e =
                new BusinessPlaceholderExpansion(api, "2.3.0", rejecting, () -> true, logger, () -> now);
        assertThat(e.onRequest(null, "firm_balance_Acme")).isEmpty();
        assertThat(e.onRequest(null, "firm_balance_Acme")).isEmpty();
        verifyNoInteractions(firms);
    }

    @Test
    void cacheIsBounded() {
        when(firms.getFirmByName(anyString())).thenReturn(null);
        for (int i = 0; i < BusinessPlaceholderExpansion.MAX_ENTRIES + 50; i++) {
            now++;
            expansion.onRequest(null, "firm_balance_n" + i);
        }
        clearInvocations(firms);
        // The oldest names were evicted, so they load again; the newest are still cached.
        expansion.onRequest(null, "firm_balance_n0");
        verify(firms).getFirmByName("n0");
        clearInvocations(firms);
        expansion.onRequest(null, "firm_balance_n" + (BusinessPlaceholderExpansion.MAX_ENTRIES + 49));
        verifyNoInteractions(firms);
    }

    @Test
    void persistsAcrossPapiReloadsAndExposesMetadata() {
        assertThat(expansion.persist()).isTrue();
        assertThat(expansion.getIdentifier()).isEqualTo("business");
        assertThat(expansion.getVersion()).isEqualTo("2.3.0");
        assertThat(expansion.getAuthor()).isNotBlank();
    }

    private static Firm firm(boolean archived) {
        return new Firm(42, null, null, null, null, null, archived, null, null);
    }
}
