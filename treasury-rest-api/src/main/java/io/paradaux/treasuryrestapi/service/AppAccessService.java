package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import io.paradaux.treasuryrestapi.security.AppCaller;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** What an app may do right now. Every app request starts here. */
@Service
public class AppAccessService {

    private final DeveloperAppGate gate;
    private final DeveloperAppMapper apps;
    private final AppGrantMapper grants;
    private final AppRules rules;

    public AppAccessService(
            DeveloperAppGate gate, DeveloperAppMapper apps, AppGrantMapper grants, AppRules rules) {
        this.gate = gate;
        this.apps = apps;
        this.grants = grants;
        this.rules = rules;
    }

    /** The calling app, whatever its state. */
    public DeveloperApp knownApp(AppCaller caller) {
        DeveloperApp app = apps.findById(caller.appId());
        if (app == null || "DELETED".equals(app.getStatus())) throw AppRules.appNotFound();
        gate.require(app.getResponsibleUuid());
        return app;
    }

    /** The calling app, neither suspended nor paused. */
    public DeveloperApp workingApp(AppCaller caller) {
        DeveloperApp app = knownApp(caller);
        AppRules.requireNotSuspended(app);
        rules.requireNotPaused(app);
        return app;
    }

    /**
     * The grant named by the request, usable for {@code permission}: it is the app's, active,
     * approved by a player the feature is available to and who still controls the account.
     *
     * @param permission the permission needed, or {@code null} when any active grant will do
     */
    public AppGrant activeGrant(AppCaller caller, DeveloperApp app, String permission) {
        if (caller.grantId() == null) throw AppRules.grantNotFound();
        AppGrant grant = grants.findById(caller.grantId());
        if (grant == null || grant.getAppId() != app.getAppId()) throw AppRules.grantNotFound();
        gate.require(grant.getApproverUuid());
        if (!"ACTIVE".equals(grant.getStatus())
                || grant.isExpired()
                || !rules.approverControlsAccount(grant)
                || (app.getLiveVersionId() == null
                        && !grant.getApproverUuid().equals(app.getResponsibleUuid()))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "GRANT_NOT_ACTIVE", "The grant is not active.");
        }
        if (permission != null && !AppViews.permissions(grant.getPermissions()).contains(permission)) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN, "PERMISSION_NOT_GRANTED", "The grant does not include " + permission + ".");
        }
        return grant;
    }
}
