package io.paradaux.treasury.internal.model.config;

import io.paradaux.hibernia.framework.configurator.annotations.ConfigurationComponent;
import io.paradaux.hibernia.framework.configurator.annotations.ConfigurationValue;
import lombok.Getter;

/** Timing of the task that announces ledger transactions written outside the plugins (ADT-310). */
@ConfigurationComponent
@Getter
public class ExternalAnnouncementConfiguration {

    /** Seconds between runs. Read when Treasury starts. */
    @ConfigurationValue(path = "external-announcements.interval-seconds", defaultValue = "10")
    private volatile int intervalSeconds;

    /**
     * Seconds a transaction must have existed before it is announced. Keep it above the database's
     * {@code innodb_lock_wait_timeout} (60 by default). Read when Treasury starts.
     */
    @ConfigurationValue(path = "external-announcements.settle-seconds", defaultValue = "60")
    private volatile int settleSeconds;
}
