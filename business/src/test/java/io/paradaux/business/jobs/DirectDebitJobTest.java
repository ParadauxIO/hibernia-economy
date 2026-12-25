package io.paradaux.business.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.business.Business;
import io.paradaux.business.services.DirectDebitService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DirectDebitJobTest {
    private final DirectDebitService debits = mock(DirectDebitService.class);
    private final DirectDebitJob job = new DirectDebitJob(mock(Business.class), debits);

    @Test
    void runsOnePassPerTickWhetherOrNotAnythingHappened() {
        when(debits.runJob())
                .thenReturn(new DirectDebitService.JobResult(0, 0, 0, 0))
                .thenReturn(new DirectDebitService.JobResult(1, 2, 3, 4));

        job.run();
        job.run();

        verify(debits, times(2)).runJob();
    }

    @Test
    void aFailingPassIsSwallowedSoTheNextTickStillRuns() {
        when(debits.runJob())
                .thenThrow(new IllegalStateException("database unavailable"))
                .thenReturn(new DirectDebitService.JobResult(0, 0, 0, 0));

        assertThatCode(job::run).doesNotThrowAnyException();
        job.run();

        verify(debits, times(2)).runJob();
    }

    @Test
    void aRunThatStartsWhileAnotherIsStillGoingDoesNothing() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger passes = new AtomicInteger();
        when(debits.runJob()).thenAnswer(invocation -> {
            passes.incrementAndGet();
            inside.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new DirectDebitService.JobResult(0, 0, 0, 0);
        });
        Thread first = new Thread(job::run);
        first.start();
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();

        job.run();
        release.countDown();
        first.join(5000);

        assertThat(passes).hasValue(1);
        verify(debits, times(1)).runJob();
        job.run();
        verify(debits, times(2)).runJob();
    }
}
