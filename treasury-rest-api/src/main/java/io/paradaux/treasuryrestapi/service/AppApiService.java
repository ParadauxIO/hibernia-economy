package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.dto.TransactionFeedResponse;
import io.paradaux.treasuryrestapi.dto.apps.AppApi;
import io.paradaux.treasuryrestapi.dto.apps.GrantView;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.AccountMapper;
import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import io.paradaux.treasuryrestapi.model.apps.AppVersion;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import io.paradaux.treasuryrestapi.security.AppCaller;
import io.paradaux.treasuryrestapi.util.Secrets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** The reads and customer links of the app-facing API. */
@Service
public class AppApiService {

    static final int DEFAULT_LINK_MINUTES = 24 * 60;
    static final int MAX_LINK_MINUTES = 7 * 24 * 60;
    private static final int MAX_PAGE = 100;
    private static final Logger log = LoggerFactory.getLogger(AppApiService.class);

    private final AppAccessService access;
    private final DeveloperAppGate gate;
    private final DeveloperAppMapper apps;
    private final AppGrantMapper grants;
    private final AppRules rules;
    private final AccountMapper accounts;
    private final TransactionService transactions;

    public AppApiService(
            AppAccessService access,
            DeveloperAppGate gate,
            DeveloperAppMapper apps,
            AppGrantMapper grants,
            AppRules rules,
            AccountMapper accounts,
            TransactionService transactions) {
        this.access = access;
        this.gate = gate;
        this.apps = apps;
        this.grants = grants;
        this.rules = rules;
        this.accounts = accounts;
        this.transactions = transactions;
    }

    /** Readable while the app is suspended or paused, so it can tell why it is refused. */
    public AppApi.AppInfo info(AppCaller caller) {
        DeveloperApp app = access.knownApp(caller);
        AppVersion version = app.getLiveVersionId() == null
                ? apps.findNewestVersion(app.getAppId())
                : apps.findVersion(app.getLiveVersionId());
        String status =
                "SUSPENDED".equals(app.getStatus()) ? "SUSPENDED" : rules.responsibleInPlace(app) ? "ACTIVE" : "PAUSED";
        return new AppApi.AppInfo(
                app.getPublicId(),
                version.getName(),
                version.getDescription(),
                status,
                app.getLiveVersionId() != null,
                AppViews.permissions(version.getPermissions()));
    }

    /**
     * The app's grants in the order they were made. A grant whose approver the feature is not
     * available to is left out, so a page can be shorter than {@code limit}.
     */
    public AppApi.Grants grants(AppCaller caller, String after, int limit) {
        DeveloperApp app = access.workingApp(caller);
        if (limit < 1 || limit > MAX_PAGE) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PARAM",
                    "Query parameter 'limit' must be between 1 and " + MAX_PAGE + ".");
        }
        long afterId = 0;
        if (after != null && !after.isBlank()) afterId = own(app, after).getGrantId();
        List<AppGrant> page = grants.page(app.getAppId(), afterId, limit);
        List<GrantView> visible = new ArrayList<>();
        for (AppGrant grant : page) {
            if (gate.isAvailable(grant.getApproverUuid())) visible.add(AppViews.grant(grant));
        }
        String next = page.size() == limit ? page.getLast().getPublicId() : null;
        return new AppApi.Grants(visible, next);
    }

    public GrantView grant(AppCaller caller, String grantId) {
        DeveloperApp app = access.workingApp(caller);
        AppGrant grant = own(app, grantId);
        gate.require(grant.getApproverUuid());
        return AppViews.grant(grant);
    }

    public AppApi.Link createLink(AppCaller caller, AppApi.LinkRequest request) {
        DeveloperApp app = access.workingApp(caller);
        String ref = request.customerRef();
        if (ref == null || ref.isBlank() || ref.length() > 128) {
            throw AppRules.invalid("Field 'customerRef' is required and at most 128 characters.");
        }
        AppRules.requirePrintable(ref, "customerRef", false);
        int minutes = request.expiresInMinutes() == null ? DEFAULT_LINK_MINUTES : request.expiresInMinutes();
        if (minutes < 1 || minutes > MAX_LINK_MINUTES) {
            throw AppRules.invalid("Field 'expiresInMinutes' must be between 1 and " + MAX_LINK_MINUTES + ".");
        }
        String token = Secrets.random();
        apps.insertLink(app.getAppId(), Secrets.sha256(token), ref, minutes);
        return new AppApi.Link(
                token,
                "/connect/" + app.getPublicId() + "?link=" + token,
                Instant.now().plus(minutes, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS));
    }

    public AppApi.Account account(AppCaller caller) {
        DeveloperApp app = access.workingApp(caller);
        AppGrant grant = access.activeGrant(caller, app, null);
        String balance = AppViews.permissions(grant.getPermissions()).contains("balance.read")
                ? accounts.findBalance(grant.getAccountId()).getBalance().toPlainString()
                : null;
        touch(grant);
        return new AppApi.Account(grant.getAccountId(), grant.getAccountName(), balance);
    }

    public TransactionFeedResponse transactions(AppCaller caller, long since, int limit) {
        DeveloperApp app = access.workingApp(caller);
        AppGrant grant = access.activeGrant(caller, app, "transactions.read");
        TransactionFeedResponse feed = transactions.readFeed(grant.getAccountId(), since, limit);
        touch(grant);
        return feed;
    }

    /** Records that the grant was used. Never fails the read it follows. */
    private void touch(AppGrant grant) {
        try {
            grants.touch(grant.getGrantId());
        } catch (RuntimeException e) {
            log.warn("Grant {} last use could not be recorded: {}", grant.getGrantId(), e.toString());
        }
    }

    /** Another app's grant answers as one that does not exist. */
    private AppGrant own(DeveloperApp app, String grantId) {
        AppGrant grant = grants.findByPublicId(grantId);
        if (grant == null || grant.getAppId() != app.getAppId()) throw AppRules.grantNotFound();
        return grant;
    }
}
