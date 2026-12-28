package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.dto.apps.AppRequests;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.mapper.GovernmentKeyAccessMapper;
import io.paradaux.treasuryrestapi.model.apps.AppVersion;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import io.paradaux.treasuryrestapi.security.AdminScope;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Staff decisions on apps. Explorer checks the staff member's permissions.
 *
 * <p>Transactions run at READ_COMMITTED so that what is read after the app lock includes what
 * the previous holder committed.
 */
@Service
public class AppReviewService {

    private static final Logger log = LoggerFactory.getLogger(AppReviewService.class);

    private final DeveloperAppGate gate;
    private final DeveloperAppMapper apps;
    private final GovernmentKeyAccessMapper access;
    private final AppEventService events;

    public AppReviewService(
            DeveloperAppGate gate, DeveloperAppMapper apps, GovernmentKeyAccessMapper access, AppEventService events) {
        this.gate = gate;
        this.apps = apps;
        this.access = access;
        this.events = events;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void decide(VerifiedToken token, UUID actor, String appId, long versionId, AppRequests.Decision request) {
        DeveloperApp app = lockApp(token, actor, appId);
        String decision = request.decision() == null ? "" : request.decision();
        String state = switch (decision) {
            case "APPROVE" -> "APPROVED";
            case "REJECT" -> "REJECTED";
            case "REQUEST_CHANGES" -> "CHANGES_REQUESTED";
            default -> throw AppRules.invalid("Field 'decision' must be APPROVE, REJECT or REQUEST_CHANGES.");
        };
        String note = request.note() == null || request.note().isBlank()
                ? null
                : request.note().strip();
        if (note == null && !"APPROVED".equals(state)) throw AppRules.invalid("Field 'note' is required.");
        if (note != null && note.length() > 1000) {
            throw AppRules.invalid("Field 'note' must be at most 1000 characters.");
        }
        AppRules.requirePrintable(note, "note", true);
        if (actor.equals(app.getResponsibleUuid())
                || (app.getOwnerFirmId() != null && access.ownerIsActiveProprietor(app.getOwnerFirmId(), actor))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWN_APP", "You cannot review your own app.");
        }
        AppVersion version = apps.findVersion(versionId);
        if (version == null || version.getAppId() != app.getAppId() || !"SUBMITTED".equals(version.getState())) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "VERSION_NOT_SUBMITTED", "That version is not waiting for review.");
        }
        apps.review(versionId, state, actor, note);
        if ("APPROVED".equals(state)) {
            if (app.getLiveVersionId() != null) apps.supersede(app.getLiveVersionId());
            apps.setLiveVersion(app.getAppId(), versionId);
        }
        events.emit(
                app,
                switch (state) {
                    case "APPROVED" -> "app.approved";
                    case "REJECTED" -> "app.rejected";
                    default -> "app.changes_requested";
                },
                actor);
        log.info("App {} version {} {} by {}", app.getPublicId(), versionId, state, actor);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void suspend(VerifiedToken token, UUID actor, String appId, String reason) {
        DeveloperApp app = lockApp(token, actor, appId);
        String text = reason(reason);
        if ("SUSPENDED".equals(app.getStatus())) return;
        apps.updateStatus(app.getAppId(), "SUSPENDED", text);
        events.emit(app, "app.suspended", actor, Map.of("reason", text));
        log.info("App {} suspended by {}", app.getPublicId(), actor);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void resume(VerifiedToken token, UUID actor, String appId, String reason) {
        DeveloperApp app = lockApp(token, actor, appId);
        String text = reason(reason);
        if (!"SUSPENDED".equals(app.getStatus())) return;
        apps.updateStatus(app.getAppId(), "ACTIVE", null);
        events.emit(app, "app.resumed", actor, Map.of("reason", text));
        log.info("App {} resumed by {}", app.getPublicId(), actor);
    }

    /** @param exempt whether the app may pay from addresses it has not declared */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void setAddressExemption(VerifiedToken token, UUID actor, String appId, String reason, boolean exempt) {
        DeveloperApp app = lockApp(token, actor, appId);
        String text = reason(reason);
        apps.setExemption(app.getAppId(), exempt ? text : null, exempt ? actor : null);
        log.info("App {} address exemption set to {} by {}: {}", app.getPublicId(), exempt, actor, text);
    }

    private DeveloperApp lockApp(VerifiedToken token, UUID actor, String appId) {
        AdminScope.require(token);
        if (actor == null) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ACTING_PLAYER", "Header 'X-Acting-Player' is required.");
        }
        gate.require(actor);
        DeveloperApp found = apps.findByPublicId(appId);
        if (found == null) throw AppRules.appNotFound();
        DeveloperApp app = apps.lockById(found.getAppId());
        if ("DELETED".equals(app.getStatus())) throw AppRules.appNotFound();
        return app;
    }

    private static String reason(String reason) {
        if (reason == null || reason.isBlank()) throw AppRules.invalid("Field 'reason' is required.");
        String text = reason.strip();
        if (text.length() > 500) throw AppRules.invalid("Field 'reason' must be at most 500 characters.");
        return text;
    }
}
