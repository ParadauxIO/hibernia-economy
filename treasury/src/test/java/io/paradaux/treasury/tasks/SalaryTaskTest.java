package io.paradaux.treasury.tasks;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.internal.model.salary.SalaryPayment;
import io.paradaux.treasury.services.SalaryService;
import java.util.List;
import org.bukkit.Bukkit;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SalaryTaskTest {

    private final Treasury plugin = mock(Treasury.class);
    private final SalaryService salaryService = mock(SalaryService.class);
    private final BukkitScheduler scheduler = mock(BukkitScheduler.class);

    @Test
    void emptyPayroll_schedulesNoPayout() {
        when(salaryService.preparePayroll()).thenReturn(new SalaryService.Payroll(List.of(), "Gov"));

        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);

            new SalaryTask(plugin, salaryService).run();

            verifyNoInteractions(scheduler);
            verify(salaryService, never()).payoutPayroll(any());
        }
    }

    @Test
    void preparingThePayrollThrows_noPayoutIsScheduledAndTheErrorReachesTheScheduler() {
        when(salaryService.preparePayroll()).thenThrow(new IllegalStateException("permissions unavailable"));

        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);

            assertThatThrownBy(new SalaryTask(plugin, salaryService)::run).isInstanceOf(IllegalStateException.class);

            verifyNoInteractions(scheduler);
            verify(salaryService, never()).payoutPayroll(any());
        }
    }

    @Test
    void nonEmptyPayroll_isPaidOutOffTheMainThreadWithThePreparedPlan() {
        var payment = new SalaryPayment(java.util.UUID.randomUUID(), "worker", java.math.BigDecimal.TEN);
        var plan = new SalaryService.Payroll(List.of(payment), "Gov");
        when(salaryService.preparePayroll()).thenReturn(plan);
        when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenReturn(mock(BukkitTask.class));

        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);

            new SalaryTask(plugin, salaryService).run();

            var work = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler).runTaskAsynchronously(eq(plugin), work.capture());
            verify(salaryService, never()).payoutPayroll(any());
            work.getValue().run();
            verify(salaryService).payoutPayroll(plan);
        }
    }
}
