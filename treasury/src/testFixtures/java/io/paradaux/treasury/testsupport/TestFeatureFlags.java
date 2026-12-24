package io.paradaux.treasury.testsupport;

import io.paradaux.treasury.api.FeatureFlagApi;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** A release-flag provider the integration tests switch on and off. Every flag starts off. */
public final class TestFeatureFlags implements FeatureFlagApi {

    private final Set<String> enabled = ConcurrentHashMap.newKeySet();

    public void set(String key, boolean on) {
        if (on) {
            enabled.add(key);
        } else {
            enabled.remove(key);
        }
    }

    @Override
    public boolean isEnabled(String key) {
        return enabled.contains(key);
    }
}
