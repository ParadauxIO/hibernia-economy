package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppGateMapper;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Who may use developer apps (PAR-660): everyone while {@code treasury.developer_apps} is on,
 * otherwise only holders of {@code apps.preview}. Evaluate it before any query on a V79 table
 * or on {@code api_keys.label}. Fails closed.
 */
@Service
public class DeveloperAppGate {

    public static final String FLAG = "treasury.developer_apps";
    public static final String PREVIEW_PERMISSION = "apps.preview";

    private static final Logger log = LoggerFactory.getLogger(DeveloperAppGate.class);

    private final FeatureFlagService flags;
    private final DeveloperAppGateMapper mapper;

    public DeveloperAppGate(FeatureFlagService flags, DeveloperAppGateMapper mapper) {
        this.flags = flags;
        this.mapper = mapper;
    }

    public boolean isAvailable(UUID player) {
        if (player == null) return false;
        try {
            return flags.isEnabled(FLAG) || mapper.holdsPermission(player, PREVIEW_PERMISSION);
        } catch (RuntimeException e) {
            log.warn("Developer app availability could not be read: {}", e.toString());
            return false;
        }
    }

    /** @throws ApiException 404 {@code FEATURE_DISABLED} when the feature is unavailable to {@code player} */
    public void require(UUID player) {
        if (!isAvailable(player)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "FEATURE_DISABLED", "This feature is unavailable.");
        }
    }
}
