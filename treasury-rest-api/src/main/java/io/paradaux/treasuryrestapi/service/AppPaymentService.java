package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.dto.TransferResponse;
import io.paradaux.treasuryrestapi.dto.apps.AppApi;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.AppEventMapper;
import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import io.paradaux.treasuryrestapi.security.AppCaller;
import io.paradaux.treasuryrestapi.util.Cidr;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Payments made by an app. The money moves through {@link TransferService}; this adds the
 * app's own rules around it. The grant row is locked before any balance row, and the grant,
 * the app and the caps are checked under that lock.
 */
@Service
public class AppPaymentService {

    private static final int MAX_KEY_LENGTH = 255;

    private final AppAccessService access;
    private final DeveloperAppMapper apps;
    private final AppGrantMapper grants;
    private final AppEventMapper eventRows;
    private final AppEventService events;
    private final AppStaffNotifier staff;
    private final TransferService transfers;
    private final TransactionTemplate transaction;

    public AppPaymentService(
            AppAccessService access,
            DeveloperAppMapper apps,
            AppGrantMapper grants,
            AppEventMapper eventRows,
            AppEventService events,
            AppStaffNotifier staff,
            TransferService transfers,
            TransactionTemplate transaction) {
        this.access = access;
        this.apps = apps;
        this.grants = grants;
        this.eventRows = eventRows;
        this.events = events;
        this.staff = staff;
        this.transfers = transfers;
        this.transaction = transaction;
    }

    /** @param sourceIp the gateway's source address, or {@code null} when unknown */
    public TransferResponse pay(AppCaller caller, AppApi.Payment request, String idempotencyKey, String sourceIp) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > MAX_KEY_LENGTH) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PARAM",
                    "Header 'Idempotency-Key' must be 1 to " + MAX_KEY_LENGTH + " characters.");
        }
        DeveloperApp app = access.workingApp(caller);
        access.activeGrant(caller, app, "payments.create");
        requireDeclaredAddress(app, sourceIp);
        if (request.toAccountId() == null || request.toAccountId() <= 0) {
            throw AppRules.invalid("Field 'toAccountId' is required and must be a positive integer.");
        }
        BigDecimal amount = TransferService.validatedAmount(request.amount());

        return IdempotencyReplay.withReplay(() -> transaction.execute(status -> {
            // First statement of the transaction: everything read afterwards is current.
            grants.lock(caller.grantId());
            DeveloperApp current = access.workingApp(caller);
            AppGrant grant = access.activeGrant(caller, current, "payments.create");
            return transfers.executeScoped(
                    grant.getAccountId(),
                    request.toAccountId(),
                    amount,
                    request.memo(),
                    grant.getApproverUuid(),
                    // Keys are the app's own: they cannot meet the customer's or another app's.
                    "app:" + current.getAppId(),
                    idempotencyKey,
                    paid -> spend(grant.getGrantId(), paid));
        }));
    }

    /** Called for a new payment only, so a replay is counted once; rolls back with it. */
    private void spend(long grantId, BigDecimal amount) {
        if (grants.spend(grantId, amount) != 1) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "SPENDING_LIMIT_EXCEEDED",
                    "This payment exceeds the grant's per-payment or daily spending limit.");
        }
    }

    private void requireDeclaredAddress(DeveloperApp app, String sourceIp) {
        if (app.getAddressExemptReason() != null) return;
        if (sourceIp != null) {
            boolean declared = apps.liveAddresses(app.getAppId()).stream()
                    .map(address -> Cidr.parse(address.getCidr()))
                    .anyMatch(cidr -> cidr != null && cidr.contains(sourceIp));
            if (declared) return;
            recordUndeclared(app, sourceIp);
        }
        throw new ApiException(
                HttpStatus.FORBIDDEN,
                "ADDRESS_NOT_DECLARED",
                "Payments are accepted only from the app's declared addresses.");
    }

    /** One event per new address, committed although the payment is refused. */
    private void recordUndeclared(DeveloperApp app, String sourceIp) {
        transaction.executeWithoutResult(status -> {
            // The app row serialises concurrent first uses of an address.
            apps.lockById(app.getAppId());
            if (eventRows.undeclaredAddressSeen(app.getAppId(), sourceIp)) return;
            events.emit(app, "address.undeclared", null, Map.of("address", sourceIp));
            staff.afterCommit("App " + app.getPublicId() + " used the undeclared address " + sourceIp);
        });
    }
}
