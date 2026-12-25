package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.exception.ApiException;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/**
 * Which subscriptions an admin webhook mutation may change (ADT-230): the subscriptions of one owner,
 * or any subscription. A request names exactly one of the two; there is no default.
 */
public sealed interface WebhookOwnerScope {

    /** Only a subscription that belongs to {@code ownerUuid}. */
    record Owner(UUID ownerUuid) implements WebhookOwnerScope {
        public Owner {
            Objects.requireNonNull(ownerUuid, "ownerUuid");
        }
    }

    /** Any subscription, whoever owns it. */
    record AnyOwner() implements WebhookOwnerScope {}

    /**
     * Reads the {@code ownerUuid} and {@code anyOwner} query parameters. Exactly one must be given:
     * {@code ownerUuid=<uuid>} or {@code anyOwner=true}.
     */
    static WebhookOwnerScope fromQuery(UUID ownerUuid, Boolean anyOwner) {
        boolean fleet = Boolean.TRUE.equals(anyOwner);
        if (ownerUuid != null && fleet) {
            throw invalid("Give either 'ownerUuid' or 'anyOwner=true', not both.");
        }
        if (ownerUuid != null) {
            return new Owner(ownerUuid);
        }
        if (fleet) {
            return new AnyOwner();
        }
        throw invalid("Query parameter 'ownerUuid' or 'anyOwner=true' is required.");
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PARAM", message);
    }
}
