package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.dto.apps.GrantView;
import io.paradaux.treasuryrestapi.mapper.AppEventMapper;
import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Writes app events. Always inside the transaction that makes the change, so an event
 * exists exactly when the change does.
 */
@Service
public class AppEventService {

    private final AppEventMapper mapper;
    private final AppGrantMapper grants;
    private final ObjectMapper json;

    public AppEventService(AppEventMapper mapper, AppGrantMapper grants, ObjectMapper json) {
        this.mapper = mapper;
        this.grants = grants;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void emit(DeveloperApp app, String type, UUID actor) {
        write(app, type, null, null, actor, Map.of());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void emit(DeveloperApp app, String type, UUID actor, Map<String, ?> extra) {
        write(app, type, null, null, actor, extra);
    }

    /** An event about a stored grant, described as it is now. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void emitGrant(DeveloperApp app, String type, long grantId, UUID actor) {
        AppGrant grant = grants.findById(grantId);
        write(app, type, grantId, AppViews.grant(grant), actor, Map.of());
    }

    /** An event about a decision that created no grant. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void emitUnstored(DeveloperApp app, String type, GrantView grant, UUID actor) {
        write(app, type, null, grant, actor, Map.of());
    }

    /**
     * Ends a live grant and records why. Does nothing when it has already ended.
     *
     * @param status REVOKED or EXPIRED
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void endGrant(DeveloperApp app, long grantId, String status, UUID actor, String reason) {
        if (grants.end(grantId, status, actor, reason) == 0) return;
        emitGrant(app, "EXPIRED".equals(status) ? "grant.expired" : "grant.revoked", grantId, actor);
    }

    private void write(
            DeveloperApp app, String type, Long grantId, GrantView grant, UUID actor, Map<String, ?> extra) {
        String id = UUID.randomUUID().toString();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("type", type);
        body.put("createdAt", Instant.now().truncatedTo(ChronoUnit.MILLIS).toString());
        body.put("appId", app.getPublicId());
        if (grant != null) body.put("grant", grant);
        body.putAll(extra);
        mapper.insert(id, app.getAppId(), grantId, type, actor, json.writeValueAsString(body));
    }
}
