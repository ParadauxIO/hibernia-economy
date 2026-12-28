package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.dto.apps.AppRequests;
import io.paradaux.treasuryrestapi.dto.apps.GrantView;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.mapper.GovernmentKeyAccessMapper;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import io.paradaux.treasuryrestapi.model.apps.AppLink;
import io.paradaux.treasuryrestapi.model.apps.AppVersion;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import io.paradaux.treasuryrestapi.security.AdminScope;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.util.Secrets;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * A customer's side of a grant: approving or declining an app, lowering its caps and
 * revoking it. Each locks the app row before any grant row.
 *
 * <p>Transactions run at READ_COMMITTED so that what is read after a row lock includes what
 * the previous holder committed.
 */
@Service
public class AppConnectService {

    static final int MAX_GRANT_DAYS = 365;

    private final DeveloperAppGate gate;
    private final DeveloperAppMapper apps;
    private final AppGrantMapper grants;
    private final GovernmentKeyAccessMapper access;
    private final AppRules rules;
    private final AppEventService events;

    public AppConnectService(
            DeveloperAppGate gate,
            DeveloperAppMapper apps,
            AppGrantMapper grants,
            GovernmentKeyAccessMapper access,
            AppRules rules,
            AppEventService events) {
        this.gate = gate;
        this.apps = apps;
        this.grants = grants;
        this.access = access;
        this.rules = rules;
        this.events = events;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AppRequests.Connected connect(VerifiedToken token, UUID actor, String appId, AppRequests.Connect request) {
        requireActor(token, actor);
        boolean approve = "approve".equals(request.decision());
        if (!approve && !"decline".equals(request.decision())) {
            throw AppRules.invalid("Field 'decision' must be approve or decline.");
        }
        if (request.versionId() == null) throw AppRules.invalid("Field 'versionId' is required.");
        DeveloperApp found = apps.findByPublicId(appId);
        if (found == null) throw AppRules.appNotFound();
        DeveloperApp app = apps.lockById(found.getAppId());
        if ("DELETED".equals(app.getStatus())) throw AppRules.appNotFound();
        AppRules.requireNotSuspended(app);
        gate.require(app.getResponsibleUuid());
        rules.requireNotPaused(app);
        // An app with no approved version exists only for its developer.
        if (app.getLiveVersionId() == null && !app.getResponsibleUuid().equals(actor)) {
            throw AppRules.appNotFound();
        }
        AppVersion version = app.getLiveVersionId() == null
                ? apps.findNewestVersion(app.getAppId())
                : apps.findVersion(app.getLiveVersionId());
        // The decision is about what the player was shown.
        if (version.getVersionId() != request.versionId()) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "VERSION_CHANGED", "The app has changed. Review it again before deciding.");
        }

        String customerRef = request.linkToken() == null ? null : consume(app, request.linkToken());
        if (!approve) {
            events.emitUnstored(
                    app,
                    "grant.declined",
                    customerRef == null
                            ? null
                            : new GrantView(
                                    null,
                                    "DECLINED",
                                    actor.toString(),
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    customerRef),
                    actor);
            return new AppRequests.Connected(null, "declined", version.getReturnUrl());
        }

        AppGrant grant = new AppGrant();
        grant.setPublicId(UUID.randomUUID().toString());
        grant.setAppId(app.getAppId());
        grant.setApproverUuid(actor);
        grant.setPermissions(version.getPermissions());
        grant.setCustomerRef(customerRef);
        setAccount(grant, actor, request.accountId());

        boolean pays = AppViews.permissions(version.getPermissions()).contains("payments.create");
        if (pays) {
            grant.setPaymentLimit(limit(request.paymentLimit(), "paymentLimit"));
            grant.setDailyLimit(limit(request.dailyLimit(), "dailyLimit"));
        }
        grant.setStatus(pays ? "PENDING" : "ACTIVE");
        Integer days = request.expiresInDays();
        if (days != null && (days < 1 || days > MAX_GRANT_DAYS)) {
            throw AppRules.invalid("Field 'expiresInDays' must be between 1 and " + MAX_GRANT_DAYS + ".");
        }

        // An active grant replaces every earlier one. A pending grant replaces only an
        // earlier pending one: the active grant stays until this one is confirmed.
        for (AppGrant earlier : grants.liveForAccount(app.getAppId(), grant.getAccountId())) {
            if (!pays || "PENDING".equals(earlier.getStatus())) {
                events.endGrant(app, earlier.getGrantId(), "REVOKED", actor, "replaced by a new approval");
            }
        }
        grants.insert(grant, grant, days);
        events.emitGrant(app, pays ? "grant.pending" : "grant.approved", grant.getGrantId(), actor);
        return new AppRequests.Connected(grant.getPublicId(), pays ? "pending" : "approved", version.getReturnUrl());
    }

    /** Lowers a payment grant's caps at once. Raising one needs a new grant. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void lowerLimits(VerifiedToken token, UUID actor, String grantId, AppRequests.Limits request) {
        requireActor(token, actor);
        BigDecimal payment = limit(request.paymentLimit(), "paymentLimit");
        BigDecimal daily = limit(request.dailyLimit(), "dailyLimit");
        Managed managed = lockManaged(actor, grantId);
        AppGrant grant = managed.grant();
        if ((!"ACTIVE".equals(grant.getStatus()) && !"PENDING".equals(grant.getStatus())) || grant.isExpired()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "GRANT_NOT_ACTIVE", "The grant has ended.");
        }
        if (grant.getPaymentLimit() == null
                || payment.compareTo(grant.getPaymentLimit()) > 0
                || daily.compareTo(grant.getDailyLimit()) > 0) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "LIMIT_RAISE",
                    "Caps can only be lowered. Approve the app again to raise one.");
        }
        grants.updateLimits(grant.getGrantId(), payment, daily);
        events.emitGrant(managed.app(), "grant.changed", grant.getGrantId(), actor);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revoke(VerifiedToken token, UUID actor, String grantId) {
        requireActor(token, actor);
        Managed managed = lockManaged(actor, grantId);
        events.endGrant(managed.app(), managed.grant().getGrantId(), "REVOKED", actor, "revoked by the customer");
    }

    private record Managed(DeveloperApp app, AppGrant grant) {}

    /** The grant's approver, or the current proprietor of the firm whose account it is. */
    private Managed lockManaged(UUID actor, String grantId) {
        AppGrant found = grants.findByPublicId(grantId);
        if (found == null
                || !(found.getApproverUuid().equals(actor)
                        || (found.getFirmId() != null && access.ownerIsActiveProprietor(found.getFirmId(), actor)))) {
            throw AppRules.grantNotFound();
        }
        DeveloperApp app = apps.lockById(found.getAppId());
        grants.lock(found.getGrantId());
        return new Managed(app, grants.findById(found.getGrantId()));
    }

    private void requireActor(VerifiedToken token, UUID actor) {
        AdminScope.require(token);
        if (actor == null) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ACTING_PLAYER", "Header 'X-Acting-Player' is required.");
        }
        gate.require(actor);
    }

    private String consume(DeveloperApp app, String linkToken) {
        AppLink link = apps.findLink(app.getAppId(), Secrets.sha256(linkToken));
        if (link == null || apps.useLink(link.getLinkId()) != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "LINK_INVALID", "This link has been used or has expired.");
        }
        return link.getCustomerRef();
    }

    private void setAccount(AppGrant grant, UUID actor, Long accountId) {
        if (accountId == null || accountId <= 0) throw AppRules.invalid("Field 'accountId' is required.");
        grant.setAccountId(accountId);
        if (apps.hasIdentity(actor)) {
            if (grants.ownsPersonalAccount(accountId, actor)) return;
            Long firmId = grants.firmOfAccount(accountId);
            if (firmId != null && grants.proprietorOfFirmAccount(accountId, firmId, actor)) {
                grant.setFirmId(firmId);
                return;
            }
        }
        throw new ApiException(
                HttpStatus.FORBIDDEN, "ACCOUNT_NOT_ALLOWED", "You cannot give an app access to this account.");
    }

    private static BigDecimal limit(String raw, String field) {
        if (raw == null || raw.isBlank()) throw AppRules.invalid("Field '" + field + "' is required.");
        return TransferService.validatedAmount(raw);
    }
}
