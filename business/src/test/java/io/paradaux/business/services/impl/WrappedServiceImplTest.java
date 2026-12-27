package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.business.mappers.WrappedMapper;
import io.paradaux.business.mappers.WrappedRow;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** The parts of the service that need no database; the SQL is covered by {@code WrappedServiceIT}. */
@ExtendWith(MockitoExtension.class)
class WrappedServiceImplTest {

    private static final String GOOD = "{\"v\":1,\"screens\":[{\"title\":\"T\",\"lines\":[[{\"t\":\"x\"}]]}]}";

    @Mock
    WrappedMapper mapper;

    @Mock
    FeatureFlagApi flags;

    private final UUID uuid = UUID.randomUUID();
    private WrappedServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new WrappedServiceImpl(mapper, flags);
    }

    @Test
    void flagOffTouchesNoMapperMethod() {
        when(flags.isEnabled("business.wrapped")).thenReturn(false);

        assertThat(service.open(uuid, 7)).isEmpty();
        assertThat(service.available(uuid)).isEmpty();
        assertThat(service.pendingReminders(uuid)).isEmpty();

        verifyNoInteractions(mapper);
    }

    @Test
    void unusableRecapIsAbsentAndIsNotMarkedOpened() {
        when(flags.isEnabled("business.wrapped")).thenReturn(true);
        when(mapper.find(uuid.toString(), 7, 14)).thenReturn(new WrappedRow(7, "Acme", 2026, "{\"v\":2}", false, true));
        when(mapper.listPending(uuid.toString(), 14))
                .thenReturn(List.of(new WrappedRow(7, "Acme", 2026, "{\"v\":2}", false, true)));

        assertThat(service.open(uuid, 7)).isEmpty();
        assertThat(service.pendingReminders(uuid)).isEmpty();

        verify(mapper, never()).markOpened(anyString(), anyInt(), anyInt());
    }

    @Test
    void unusableRecapIsLoggedOnceForEachFirmAndNeverItsTextOrName() {
        when(flags.isEnabled("business.wrapped")).thenReturn(true);
        when(mapper.find(anyString(), eq(7), eq(14)))
                .thenReturn(new WrappedRow(7, "Name <b>", 2026, "{\"v\":2,\"note\":\"stored text\"}", false, true));
        when(mapper.find(anyString(), eq(9), eq(14)))
                .thenReturn(new WrappedRow(9, "Other", 2026, "not json, stored text", false, true));

        // A login asks and the command asks again; only the first of them is worth a line.
        String logged = loggedDuring(() -> {
            service.open(uuid, 7);
            service.open(UUID.randomUUID(), 7);
            service.open(uuid, 9);
        });

        assertThat(logged).containsOnlyOnce("firm 7").containsOnlyOnce("firm 9");
        assertThat(logged)
                .contains("edition 2026")
                .doesNotContain("stored text")
                .doesNotContain("Name");
    }

    @Test
    void usableRecapIsNotLoggedAsUnusable() {
        when(flags.isEnabled("business.wrapped")).thenReturn(true);
        when(mapper.find(uuid.toString(), 7, 14)).thenReturn(new WrappedRow(7, "Acme", 2026, GOOD, false, true));

        String logged = loggedDuring(() -> service.open(uuid, 7));

        assertThat(logged).doesNotContain("firm 7");
    }

    @Test
    void openMarksTheFirmAndEditionJustRead() {
        when(flags.isEnabled("business.wrapped")).thenReturn(true);
        when(mapper.find(uuid.toString(), 7, 14)).thenReturn(new WrappedRow(7, "Acme", 2026, GOOD, false, false));

        var recap = service.open(uuid, 7).orElseThrow();

        assertThat(recap.firmName()).isEqualTo("Acme");
        assertThat(recap.edition().edition()).isEqualTo(2026);
        assertThat(recap.edition().recap().screens()).hasSize(1);
        verify(mapper).markOpened(uuid.toString(), 7, 2026);
    }

    @Test
    void noRowIsAbsent() {
        when(flags.isEnabled("business.wrapped")).thenReturn(true);
        when(mapper.find(any(), anyInt(), anyInt())).thenReturn(null);

        assertThat(service.open(uuid, 7)).isEmpty();
        verify(mapper, never()).markOpened(anyString(), anyInt(), anyInt());
    }

    @Test
    void availableAndPendingKeepOnlyUsableRecapsAndOpenNothing() {
        when(flags.isEnabled("business.wrapped")).thenReturn(true);
        var rows = List.of(
                new WrappedRow(7, "Acme", 2026, GOOD, false, true), new WrappedRow(9, "Bad", 2026, "{}", false, true));
        when(mapper.listOpenable(uuid.toString(), 14)).thenReturn(rows);
        when(mapper.listPending(uuid.toString(), 14)).thenReturn(rows);

        assertThat(service.available(uuid)).extracting("firmId").containsExactly(7);
        assertThat(service.pendingReminders(uuid)).extracting("firmId").containsExactly(7);
        verify(mapper, never()).markOpened(anyString(), anyInt(), anyInt());
    }

    /** What the service logged, read from the standard error stream the test logger writes to. */
    private static String loggedDuring(Runnable work) {
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            work.run();
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }
}
