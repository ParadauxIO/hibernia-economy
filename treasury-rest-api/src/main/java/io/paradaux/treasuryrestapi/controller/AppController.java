package io.paradaux.treasuryrestapi.controller;

import io.paradaux.treasuryrestapi.dto.TransactionFeedResponse;
import io.paradaux.treasuryrestapi.dto.TransferResponse;
import io.paradaux.treasuryrestapi.dto.apps.AppApi;
import io.paradaux.treasuryrestapi.dto.apps.GrantView;
import io.paradaux.treasuryrestapi.ratelimit.RateLimit;
import io.paradaux.treasuryrestapi.security.AppCaller;
import io.paradaux.treasuryrestapi.security.ClientAddress;
import io.paradaux.treasuryrestapi.service.AppApiService;
import io.paradaux.treasuryrestapi.service.AppPaymentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The app-facing API, for developer app credentials only. */
@RestController
@RequestMapping("/api/v1/app")
@Tag(name = "Developer apps", description = """
        Endpoints for a registered developer app. API keys cannot call them, and an app \
        credential cannot call anything else.

        Authenticate with `Authorization: Bearer hbapp_<credentialId>_<secret>`. Routes that \
        act on a customer's account also need `X-Grant-Id`, the id of that customer's grant. \
        Rate limits are per app.

        Error codes: `APP_SUSPENDED`, `APP_PAUSED`, `GRANT_NOT_FOUND`, `GRANT_NOT_ACTIVE`, \
        `PERMISSION_NOT_GRANTED`, `SPENDING_LIMIT_EXCEEDED`, `ADDRESS_NOT_DECLARED`.
        """)
@SecurityScheme(
        name = "AppCredential",
        type = SecuritySchemeType.HTTP,
        scheme = "bearer",
        description = "A developer app credential, `hbapp_<credentialId>_<secret>`.")
@SecurityRequirement(name = "AppCredential")
public class AppController {

    private static final String GRANT = "X-Grant-Id";

    private final AppApiService api;
    private final AppPaymentService payments;

    public AppController(AppApiService api, AppPaymentService payments) {
        this.api = api;
        this.payments = payments;
    }

    @Operation(summary = "The app, its state and permissions")
    @GetMapping
    @RateLimit(appPerMinute = 120)
    public AppApi.AppInfo info(@AuthenticationPrincipal AppCaller app) {
        return api.info(app);
    }

    @Operation(summary = "The app's grants, oldest first")
    @GetMapping("/grants")
    @RateLimit(appPerMinute = 120)
    public AppApi.Grants grants(
            @AuthenticationPrincipal AppCaller app,
            @Parameter(description = "nextCursor of the previous page") @RequestParam(required = false) String after,
            @RequestParam(defaultValue = "50") int limit) {
        return api.grants(app, after, limit);
    }

    @Operation(summary = "One grant")
    @GetMapping("/grants/{grantId}")
    @RateLimit(appPerMinute = 600)
    public GrantView grant(@AuthenticationPrincipal AppCaller app, @PathVariable String grantId) {
        return api.grant(app, grantId);
    }

    @Operation(
            summary = "Make a single-use customer link",
            description = "The grant the customer makes through it carries your customerRef.")
    @PostMapping("/links")
    @RateLimit(appPerMinute = 60, failClosed = true)
    public AppApi.Link link(@AuthenticationPrincipal AppCaller app, @RequestBody AppApi.LinkRequest body) {
        return api.createLink(app, body);
    }

    @Operation(summary = "The granted account", description = "The balance is present only with balance.read.")
    @GetMapping("/account")
    @RateLimit(appPerMinute = 600)
    public AppApi.Account account(
            @AuthenticationPrincipal AppCaller app, @RequestHeader(GRANT) String grantId) {
        return api.account(app);
    }

    @Operation(
            summary = "The granted account's settled transactions",
            description = "Needs transactions.read. A forward cursor feed, like the account transaction feed.")
    @GetMapping("/transactions")
    @RateLimit(appPerMinute = 600)
    public TransactionFeedResponse transactions(
            @AuthenticationPrincipal AppCaller app,
            @RequestHeader(GRANT) String grantId,
            @RequestParam(defaultValue = "0") long since,
            @RequestParam(defaultValue = "0") int limit) {
        return api.transactions(app, since, limit);
    }

    @Operation(
            summary = "Pay from the granted account",
            description = "Needs payments.create, an Idempotency-Key, and a request from one of the app's declared "
                    + "addresses. The payment counts against the grant's per-payment and daily limits.")
    @PostMapping("/payments")
    @RateLimit(appPerMinute = 60, failClosed = true)
    public TransferResponse pay(
            @AuthenticationPrincipal AppCaller app,
            @RequestHeader(GRANT) String grantId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody AppApi.Payment body,
            HttpServletRequest request) {
        return payments.pay(app, body, idempotencyKey, ClientAddress.resolve(request, app));
    }
}
