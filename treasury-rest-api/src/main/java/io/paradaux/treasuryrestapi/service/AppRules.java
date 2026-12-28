package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.mapper.GovernmentKeyAccessMapper;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** The standing rules of wiki/developer-apps.md, checked on every request and never stored. */
@Service
public class AppRules {

    private final DeveloperAppMapper apps;
    private final AppGrantMapper grants;
    private final GovernmentKeyAccessMapper access;

    public AppRules(DeveloperAppMapper apps, AppGrantMapper grants, GovernmentKeyAccessMapper access) {
        this.apps = apps;
        this.grants = grants;
        this.access = access;
    }

    /**
     * The responsible player is linked to Explorer and, for a firm's app, is the firm's
     * active proprietor.
     */
    public boolean responsibleInPlace(DeveloperApp app) {
        return apps.hasIdentity(app.getResponsibleUuid())
                && (app.getOwnerFirmId() == null
                        || access.ownerIsActiveProprietor(app.getOwnerFirmId(), app.getResponsibleUuid()));
    }

    public void requireNotPaused(DeveloperApp app) {
        if (!responsibleInPlace(app)) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "APP_PAUSED",
                    "The app is paused: its developer no longer meets the requirements to run it.");
        }
    }

    public static void requireNotSuspended(DeveloperApp app) {
        if ("SUSPENDED".equals(app.getStatus())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "APP_SUSPENDED", "The app is suspended.");
        }
    }

    /** The approver is still linked and still controls the granted account. */
    public boolean approverControlsAccount(AppGrant grant) {
        UUID approver = grant.getApproverUuid();
        return apps.hasIdentity(approver)
                && (grant.getFirmId() == null
                        ? grants.ownsPersonalAccount(grant.getAccountId(), approver)
                        : grants.proprietorOfFirmAccount(grant.getAccountId(), grant.getFirmId(), approver));
    }

    /**
     * Refuses control and format characters, which include bidirectional overrides and
     * zero-width characters: this text is shown in chat and on approval pages.
     *
     * @param newlines whether line breaks are allowed
     */
    public static void requirePrintable(String text, String field, boolean newlines) {
        if (text == null) return;
        boolean hidden = text.codePoints().anyMatch(c -> {
            if (newlines && (c == '\n' || c == '\r')) return false;
            int type = Character.getType(c);
            return type == Character.CONTROL || type == Character.FORMAT;
        });
        if (hidden) throw invalid("Field '" + field + "' contains characters that are not allowed.");
    }

    public static ApiException appNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "APP_NOT_FOUND", "App not found.");
    }

    public static ApiException grantNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "GRANT_NOT_FOUND", "Grant not found.");
    }

    public static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_BODY", message);
    }
}
