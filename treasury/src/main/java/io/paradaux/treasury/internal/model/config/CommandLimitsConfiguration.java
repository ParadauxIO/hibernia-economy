package io.paradaux.treasury.internal.model.config;

import io.paradaux.hibernia.framework.configurator.annotations.ConfigurationComponent;
import io.paradaux.hibernia.framework.configurator.annotations.ConfigurationValue;
import lombok.Getter;

/** Limits on the commands that read a lot of the ledger at once. */
@ConfigurationComponent
@Getter
public class CommandLimitsConfiguration {

    // Framework reload writes these fields in place; publish each value to async readers.

    /** Seconds a /baltop page and the /economy totals are served before being recomputed; 0 turns the cache off. */
    @ConfigurationValue(path = "limits.leaderboard-cache-seconds", defaultValue = "30")
    private volatile int leaderboardCacheSeconds;

    /** Seconds a player waits between two transaction exports; 0 turns the wait off. */
    @ConfigurationValue(path = "limits.export-cooldown-seconds", defaultValue = "60")
    private volatile int exportCooldownSeconds;
}
