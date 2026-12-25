package io.paradaux.chestshop;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;

/**
 * Runs the independent steps of a configuration reload. A step that fails is logged and its name
 * is returned, so the remaining steps still run and the caller can tell the sender. At startup a
 * failure of the {@link #ACCOUNTS} step is rethrown, because the plugin cannot run without its
 * server economy account.
 */
@Slf4j
final class ReloadSteps {
    static final String ACCOUNTS = "accounts";

    private ReloadSteps() {}

    /** Fail the step of a component that logged its own error and kept its previous state. */
    static void require(boolean loaded, String step) {
        if (!loaded) throw new IllegalStateException("The " + step + " were not loaded; the cause is logged above");
    }

    /** Run the steps in order; returns the names of the steps that failed. */
    static List<String> run(Map<String, Runnable> steps, boolean startup) {
        List<String> failed = new ArrayList<>();
        for (Map.Entry<String, Runnable> step : steps.entrySet()) {
            try {
                step.getValue().run();
            } catch (RuntimeException e) {
                if (startup && ACCOUNTS.equals(step.getKey())) throw e;
                log.error("Configuration reload step \"{}\" failed; continuing with the rest", step.getKey(), e);
                failed.add(step.getKey());
            }
        }
        return failed;
    }
}
