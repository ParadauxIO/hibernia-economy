package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.dto.apps.AppFields;
import io.paradaux.treasuryrestapi.dto.apps.AppRequests;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.AppEventMapper;
import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.mapper.GovernmentKeyAccessMapper;
import io.paradaux.treasuryrestapi.model.apps.AppAddress;
import io.paradaux.treasuryrestapi.model.apps.AppCredential;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import io.paradaux.treasuryrestapi.model.apps.AppVersion;
import io.paradaux.treasuryrestapi.model.apps.AppWebhook;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import io.paradaux.treasuryrestapi.security.AdminScope;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.util.Cidr;
import io.paradaux.treasuryrestapi.util.Secrets;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A developer's management of their own apps, called by Explorer with a SERVICE key and the
 * acting player. Only the app's responsible player may manage it.
 *
 * <p>Transactions run at READ_COMMITTED so that what is read after a row lock includes what
 * the previous holder committed.
 */
@Service
public class DeveloperAppService {

    public static final int TERMS_VERSION = 1;
    static final int MAX_LIVE_CREDENTIALS = 2;
    static final int MAX_ADDRESSES = 20;
    static final int MAX_DOMAINS = 10;
    static final int MAX_APPS = 10;

    static final List<String> PERMISSIONS = List.of("balance.read", "transactions.read", "payments.create");

    private static final Pattern HOST =
            Pattern.compile("(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]");

    private static final Logger log = LoggerFactory.getLogger(DeveloperAppService.class);

    private final DeveloperAppGate gate;
    private final DeveloperAppMapper apps;
    private final AppGrantMapper grants;
    private final AppEventMapper eventRows;
    private final GovernmentKeyAccessMapper access;
    private final AppRules rules;
    private final AppEventService events;
    private final AppStaffNotifier staff;
    private final WebhookTargetPolicy targetPolicy;
    private final AppDomainFetcher domainFetcher;
    private final TransactionTemplate transaction;

    public DeveloperAppService(
            DeveloperAppGate gate,
            DeveloperAppMapper apps,
            AppGrantMapper grants,
            AppEventMapper eventRows,
            GovernmentKeyAccessMapper access,
            AppRules rules,
            AppEventService events,
            AppStaffNotifier staff,
            WebhookTargetPolicy targetPolicy,
            AppDomainFetcher domainFetcher,
            PlatformTransactionManager transactionManager) {
        this.gate = gate;
        this.apps = apps;
        this.grants = grants;
        this.eventRows = eventRows;
        this.access = access;
        this.rules = rules;
        this.events = events;
        this.staff = staff;
        this.targetPolicy = targetPolicy;
        this.domainFetcher = domainFetcher;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    // ── apps and versions ───────────────────────────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AppRequests.Created create(VerifiedToken token, UUID actor, AppFields fields) {
        requireActor(token, actor);
        AppVersion version = version(fields);
        if (!apps.hasIdentity(actor)) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN, "IDENTITY_REQUIRED", "Link your Explorer sign-in to your player first.");
        }
        if (fields.ownerFirmId() != null && !access.ownerIsActiveProprietor(fields.ownerFirmId(), actor)) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN, "NOT_PROPRIETOR", "Only the firm's proprietor can register its apps.");
        }
        // The player's identity row serialises their creations, so the count cannot be passed.
        apps.lockIdentity(actor);
        if (apps.countApps(actor) >= MAX_APPS) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "APP_LIMIT", "You can have " + MAX_APPS + " apps. Delete one first.");
        }
        DeveloperApp app = new DeveloperApp();
        app.setPublicId(UUID.randomUUID().toString());
        app.setOwnerFirmId(fields.ownerFirmId());
        app.setResponsibleUuid(actor);
        apps.insert(app);
        version.setAppId(app.getAppId());
        apps.insertVersion(version);
        log.info("App {} created by {}", app.getPublicId(), actor);
        return new AppRequests.Created(app.getPublicId());
    }

    /** Creates or edits the open draft. A version under review is left alone. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void saveDraft(VerifiedToken token, UUID actor, String appId, AppFields fields) {
        DeveloperApp app = lockOwned(token, actor, appId);
        rules.requireNotPaused(app);
        AppVersion draft = version(fields);
        draft.setAppId(app.getAppId());
        AppVersion newest = apps.findNewestVersion(app.getAppId());
        if ("SUBMITTED".equals(newest.getState())) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "VERSION_IN_REVIEW", "Wait for the review before editing the app again.");
        }
        if (isOpen(newest)) {
            draft.setVersionId(newest.getVersionId());
            apps.updateDraft(draft);
        } else {
            apps.insertVersion(draft);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void submit(VerifiedToken token, UUID actor, String appId, Integer termsVersion, String sourceIp) {
        DeveloperApp app = lockOwned(token, actor, appId);
        rules.requireNotPaused(app);
        if (termsVersion == null || termsVersion != TERMS_VERSION) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "TERMS_OUTDATED", "Accept the current developer terms and submit again.");
        }
        AppVersion newest = apps.findNewestVersion(app.getAppId());
        if (!isOpen(newest)) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_DRAFT", "There is no draft to submit.");
        }
        apps.submit(newest.getVersionId(), TERMS_VERSION);
        apps.acceptTerms(actor, app.getAppId(), TERMS_VERSION, sourceIp);
    }

    /** Ends the app's grants and credentials. Allowed even while the app is paused. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(VerifiedToken token, UUID actor, String appId) {
        DeveloperApp app = lockOwned(token, actor, appId);
        for (AppGrant grant : grants.liveForApp(app.getAppId())) {
            events.endGrant(app, grant.getGrantId(), "REVOKED", actor, "app deleted");
        }
        apps.revokeAllCredentials(app.getAppId());
        eventRows.cancelPending(app.getAppId());
        apps.deleteWebhook(app.getAppId());
        apps.updateStatus(app.getAppId(), "DELETED", null);
        log.info("App {} deleted by {}", app.getPublicId(), actor);
    }

    // ── credentials ─────────────────────────────────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AppRequests.Credential createCredential(VerifiedToken token, UUID actor, String appId) {
        DeveloperApp app = lockOwned(token, actor, appId);
        rules.requireNotPaused(app);
        if (apps.countLiveCredentials(app.getAppId()) >= MAX_LIVE_CREDENTIALS) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "CREDENTIAL_LIMIT",
                    "The app already has " + MAX_LIVE_CREDENTIALS + " credentials. Revoke one first.");
        }
        String secret = Secrets.random();
        AppCredential holder = new AppCredential();
        apps.insertCredential(holder, app.getAppId(), Secrets.sha256(secret), actor);
        log.info("App {} credential {} created by {}", app.getPublicId(), holder.getCredentialId(), actor);
        return new AppRequests.Credential(holder.getCredentialId(), "hbapp_" + holder.getCredentialId() + "_" + secret);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokeCredential(VerifiedToken token, UUID actor, String appId, long credentialId) {
        DeveloperApp app = lockOwned(token, actor, appId);
        if (apps.revokeCredential(app.getAppId(), credentialId) == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "CREDENTIAL_NOT_FOUND", "Credential not found.");
        }
        log.info("App {} credential {} revoked by {}", app.getPublicId(), credentialId, actor);
    }

    // ── addresses ───────────────────────────────────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AppRequests.Address addAddress(
            VerifiedToken token, UUID actor, String appId, AppRequests.AddAddress request) {
        DeveloperApp app = lockOwned(token, actor, appId);
        rules.requireNotPaused(app);
        Cidr cidr = Cidr.parse(request.cidr());
        if (cidr == null || !cidr.isDeclarable()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_ADDRESS",
                    "Declare a public IP address or range, at most /24 for IPv4 and /48 for IPv6.");
        }
        String label = optional(request.label(), "label", 64);
        String canonical = cidr.toString();
        List<AppAddress> live = apps.liveAddresses(app.getAppId());
        for (AppAddress address : live) {
            if (address.getCidr().equals(canonical)) {
                return new AppRequests.Address(address.getAddressId(), canonical);
            }
        }
        if (live.size() >= MAX_ADDRESSES) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "ADDRESS_LIMIT", "An app can declare " + MAX_ADDRESSES + " addresses.");
        }
        AppAddress holder = new AppAddress();
        apps.insertAddress(holder, app.getAppId(), canonical, label, actor);
        events.emit(app, "address.added", actor, Map.of("address", canonical));
        staff.afterCommit("App " + app.getPublicId() + " declared the address " + canonical);
        return new AppRequests.Address(holder.getAddressId(), canonical);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void removeAddress(VerifiedToken token, UUID actor, String appId, long addressId) {
        DeveloperApp app = lockOwned(token, actor, appId);
        if (apps.removeAddress(app.getAppId(), addressId, actor) == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ADDRESS_NOT_FOUND", "Address not found.");
        }
    }

    // ── domains ─────────────────────────────────────────────────────────────

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AppRequests.DomainCode addDomain(VerifiedToken token, UUID actor, String appId, String rawHost) {
        DeveloperApp app = lockOwned(token, actor, appId);
        rules.requireNotPaused(app);
        String host = host(rawHost);
        String code = apps.findDomainCode(app.getAppId(), host);
        if (code == null) {
            if (apps.countDomains(app.getAppId()) >= MAX_DOMAINS) {
                throw new ApiException(
                        HttpStatus.CONFLICT, "DOMAIN_LIMIT", "An app can have " + MAX_DOMAINS + " domains.");
            }
            code = Secrets.random();
            apps.insertDomain(app.getAppId(), host, code);
        }
        return new AppRequests.DomainCode(code);
    }

    /** Fetches the domain's file outside any transaction. */
    public AppRequests.DomainVerified verifyDomain(VerifiedToken token, UUID actor, String appId, String rawHost) {
        String host = host(rawHost);
        DeveloperApp app = owned(token, actor, appId);
        String code = apps.findDomainCode(app.getAppId(), host);
        if (code == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "DOMAIN_NOT_FOUND", "Add the domain first.");
        }
        String body = domainFetcher.fetch(host);
        boolean verified =
                body != null && body.lines().anyMatch(line -> line.strip().equals(code));
        if (verified) apps.markDomainVerified(app.getAppId(), host);
        return new AppRequests.DomainVerified(verified);
    }

    // ── webhook ─────────────────────────────────────────────────────────────

    public AppRequests.WebhookSecret setWebhook(
            VerifiedToken token, UUID actor, String appId, AppRequests.SetWebhook request) {
        requireActor(token, actor);
        String url = request.targetUrl() == null ? "" : request.targetUrl().trim();
        if (url.length() > 2048) throw AppRules.invalid("Field 'targetUrl' is too long.");
        targetPolicy.validate(url);
        boolean active = request.active() == null || request.active();
        return transaction.execute(status -> {
            DeveloperApp app = lockOwned(token, actor, appId);
            rules.requireNotPaused(app);
            if (apps.findWebhook(app.getAppId()) != null) {
                apps.updateWebhook(app.getAppId(), url, active);
                return new AppRequests.WebhookSecret(null);
            }
            AppWebhook webhook = new AppWebhook();
            webhook.setAppId(app.getAppId());
            webhook.setTargetUrl(url);
            webhook.setSecret(Secrets.randomHex());
            webhook.setActive(active);
            apps.insertWebhook(webhook);
            return new AppRequests.WebhookSecret(webhook.getSecret());
        });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AppRequests.WebhookSecret rotateWebhookSecret(VerifiedToken token, UUID actor, String appId) {
        DeveloperApp app = lockOwned(token, actor, appId);
        rules.requireNotPaused(app);
        requireWebhook(app);
        String secret = Secrets.randomHex();
        apps.updateWebhookSecret(app.getAppId(), secret);
        return new AppRequests.WebhookSecret(secret);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteWebhook(VerifiedToken token, UUID actor, String appId) {
        DeveloperApp app = lockOwned(token, actor, appId);
        eventRows.cancelPending(app.getAppId());
        apps.deleteWebhook(app.getAppId());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void testWebhook(VerifiedToken token, UUID actor, String appId) {
        DeveloperApp app = lockOwned(token, actor, appId);
        rules.requireNotPaused(app);
        if (!requireWebhook(app).isActive()) {
            throw new ApiException(HttpStatus.CONFLICT, "WEBHOOK_INACTIVE", "Turn the webhook on first.");
        }
        events.emit(app, "webhook.test", actor);
    }

    // ── shared checks ───────────────────────────────────────────────────────

    /** A SERVICE call on behalf of a player the feature is available to. */
    private void requireActor(VerifiedToken token, UUID actor) {
        AdminScope.require(token);
        if (actor == null) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_ACTING_PLAYER", "Header 'X-Acting-Player' is required.");
        }
        gate.require(actor);
    }

    private DeveloperApp owned(VerifiedToken token, UUID actor, String appId) {
        requireActor(token, actor);
        return requireOwnedBy(apps.findByPublicId(appId), actor);
    }

    private DeveloperApp lockOwned(VerifiedToken token, UUID actor, String appId) {
        DeveloperApp found = owned(token, actor, appId);
        return requireOwnedBy(apps.lockById(found.getAppId()), actor);
    }

    private static DeveloperApp requireOwnedBy(DeveloperApp app, UUID actor) {
        if (app == null
                || "DELETED".equals(app.getStatus())
                || !app.getResponsibleUuid().equals(actor)) {
            throw AppRules.appNotFound();
        }
        return app;
    }

    private AppWebhook requireWebhook(DeveloperApp app) {
        AppWebhook webhook = apps.findWebhook(app.getAppId());
        if (webhook == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "WEBHOOK_NOT_FOUND", "Webhook not found.");
        }
        return webhook;
    }

    private static boolean isOpen(AppVersion version) {
        return "DRAFT".equals(version.getState()) || "CHANGES_REQUESTED".equals(version.getState());
    }

    private static AppVersion version(AppFields f) {
        if (f.permissions() == null || f.permissions().isEmpty()) {
            throw AppRules.invalid("Field 'permissions' needs at least one permission.");
        }
        Set<String> requested = new LinkedHashSet<>(f.permissions());
        if (!PERMISSIONS.containsAll(requested)) {
            throw AppRules.invalid("Field 'permissions' accepts " + String.join(", ", PERMISSIONS) + ".");
        }
        AppVersion v = new AppVersion();
        v.setName(required(f.name(), "name", 64));
        v.setDescription(prose(f.description(), "description"));
        v.setPermissions(String.join(
                ",", PERMISSIONS.stream().filter(requested::contains).toList()));
        v.setPermissionReason(prose(f.permissionReason(), "permissionReason"));
        v.setReturnUrl(url(f.returnUrl(), "returnUrl"));
        v.setWebsiteUrl(url(f.websiteUrl(), "websiteUrl"));
        v.setDiscordUrl(url(f.discordUrl(), "discordUrl"));
        v.setSourceUrl(url(f.sourceUrl(), "sourceUrl"));
        v.setSupportContact(required(f.supportContact(), "supportContact", 255));
        v.setDiscordHandle(required(f.discordHandle(), "discordHandle", 64));
        v.setBackupContact(required(f.backupContact(), "backupContact", 255));
        v.setHostingProvider(required(f.hostingProvider(), "hostingProvider", 128));
        return v;
    }

    /** Required text of up to 1000 characters that may run over several lines. */
    private static String prose(String value, String field) {
        String text = stripped(value, field, 1000);
        if (text == null) throw AppRules.invalid("Field '" + field + "' is required.");
        AppRules.requirePrintable(text, field, true);
        return text;
    }

    private static String required(String value, String field, int max) {
        String text = optional(value, field, max);
        if (text == null) throw AppRules.invalid("Field '" + field + "' is required.");
        return text;
    }

    /** A single line. */
    private static String optional(String value, String field, int max) {
        String text = stripped(value, field, max);
        AppRules.requirePrintable(text, field, false);
        return text;
    }

    private static String stripped(String value, String field, int max) {
        if (value == null || value.isBlank()) return null;
        String text = value.strip();
        if (text.length() > max) {
            throw AppRules.invalid("Field '" + field + "' must be at most " + max + " characters.");
        }
        return text;
    }

    /** Links are shown to customers and staff and the return URL is redirected to: https only. */
    private static String url(String value, String field) {
        String text = optional(value, field, 2048);
        if (text == null) return null;
        try {
            URI uri = new URI(text);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null) {
                return text;
            }
        } catch (URISyntaxException e) {
            // reported below
        }
        throw AppRules.invalid("Field '" + field + "' must be an https URL.");
    }

    private static String host(String raw) {
        String host = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (!HOST.matcher(host).matches()) throw AppRules.invalid("Field 'host' must be a domain name.");
        return host;
    }
}
