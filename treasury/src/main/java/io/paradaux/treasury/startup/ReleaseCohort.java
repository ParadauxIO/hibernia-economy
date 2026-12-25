package io.paradaux.treasury.startup;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Reject partial deployments before Treasury can migrate the shared schema. */
public final class ReleaseCohort {
    private ReleaseCohort() {}

    /**
     * Checks all four plugins and reports every one that is not at {@code expectedVersion}, so
     * a single start shows the whole problem. {@code installedVersion} returns {@code null}
     * for a plugin the server does not have loaded.
     */
    public static void verify(String expectedVersion, Function<String, String> installedVersion) {
        List<String> problems = new ArrayList<>();
        for (String name : List.of("Treasury", "Business", "ChestShop", "TreasuryAPI")) {
            String actual = installedVersion.apply(name);
            if (actual == null) {
                problems.add(name + " is not installed or failed to load");
            } else if (!expectedVersion.equals(actual)) {
                problems.add(name + " is " + actual + ", expected " + expectedVersion);
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Incomplete economy release: " + String.join("; ", problems)
                    + ". All four plugins must be " + expectedVersion + ".");
        }
    }
}
