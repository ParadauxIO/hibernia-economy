package io.paradaux.chestshop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ReloadStepsTest {
    @Test
    void failedStepsAreNamedAndTheRemainingStepsStillRun() {
        var ran = new AtomicInteger();
        var steps = new LinkedHashMap<String, Runnable>();
        steps.put("finder aliases", () -> {
            throw new IllegalStateException("bad file");
        });
        steps.put(ReloadSteps.ACCOUNTS, ran::incrementAndGet);
        steps.put("reload event", ran::incrementAndGet);

        assertThat(ReloadSteps.run(steps, false)).isEqualTo(List.of("finder aliases"));
        assertThat(ran).hasValue(2);
    }

    @Test
    void aStepWhoseComponentKeptItsPreviousStateIsNamed() {
        var steps = new LinkedHashMap<String, Runnable>();
        steps.put("finder aliases", () -> ReloadSteps.require(false, "finder aliases"));
        steps.put("finder settings", () -> ReloadSteps.require(true, "finder settings"));

        assertThat(ReloadSteps.run(steps, false)).containsExactly("finder aliases");
    }

    @Test
    void aCleanReloadReportsNoFailures() {
        var steps = new LinkedHashMap<String, Runnable>();
        steps.put("previews", () -> {});
        assertThat(ReloadSteps.run(steps, true)).isEmpty();
    }

    @Test
    void accountsFailureAtStartupStopsEnableButOtherStepsKeepRunning() {
        var steps = new LinkedHashMap<String, Runnable>();
        steps.put("finder settings", () -> {
            throw new IllegalStateException("bad file");
        });
        steps.put(ReloadSteps.ACCOUNTS, () -> {
            throw new IllegalStateException("no database");
        });
        assertThatThrownBy(() -> ReloadSteps.run(steps, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("no database");
    }

    @Test
    void accountsFailureOnAReloadIsReportedNotThrown() {
        var steps = new LinkedHashMap<String, Runnable>();
        steps.put(ReloadSteps.ACCOUNTS, () -> {
            throw new IllegalStateException("no database");
        });
        assertThat(ReloadSteps.run(steps, false)).containsExactly(ReloadSteps.ACCOUNTS);
    }
}
