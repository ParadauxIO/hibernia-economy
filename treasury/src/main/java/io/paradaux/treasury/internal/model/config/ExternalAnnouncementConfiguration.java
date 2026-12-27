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
}
