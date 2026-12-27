package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** ADT-300: the "run it again with confirm" window for destructive admin commands. */
class AdminConfirmationServiceImplTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final AdminConfirmationServiceImpl service = new AdminConfirmationServiceImpl(now::get);
    private final UUID admin = UUID.randomUUID();

    @Test
    void confirmWithoutAPreview_isRefused() {
        assertThat(service.consume(admin, "eco set x 5")).isFalse();
    }

    @Test
    void previewedActionConfirmsOnce() {
        service.request(admin, "eco set x 5");

        assertThat(service.consume(admin, "eco set x 5")).isTrue();
        assertThat(service.consume(admin, "eco set x 5")).isFalse();
    }

    @Test
    void aDifferentActionDoesNotConfirm_andClearsThePreview() {
        service.request(admin, "eco set x 5");

        assertThat(service.consume(admin, "eco set x 6")).isFalse();
        assertThat(service.consume(admin, "eco set x 5")).isFalse();
    }

    @Test
    void anotherActorCannotUseThePreview() {
        service.request(admin, "eco set x 5");

        assertThat(service.consume(UUID.randomUUID(), "eco set x 5")).isFalse();
    }

    @Test
    void confirmsUpToThirtySeconds_butNotAfter() {
        service.request(admin, "a");
        now.addAndGet(30_000L);
        assertThat(service.consume(admin, "a")).isTrue();

        service.request(admin, "a");
        now.addAndGet(30_001L);
        assertThat(service.consume(admin, "a")).isFalse();
    }
}
