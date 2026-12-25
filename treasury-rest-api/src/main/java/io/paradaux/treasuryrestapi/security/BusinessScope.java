package io.paradaux.treasuryrestapi.security;

import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.FirmMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/** The account scope of a BUSINESS key: one firm, optionally narrowed to a single account. */
public final class BusinessScope {

    private static final Logger log = LoggerFactory.getLogger(BusinessScope.class);

    private BusinessScope() {}

    /**
     * Throws 403 unless {@code accountId} is one of the firm's accounts and, when the key is
     * pinned to a single account, is that account.
     */
    public static void requireAccount(FirmMapper firmMapper, VerifiedToken verified, long accountId) {
        boolean outsidePinnedAccount =
                verified.accountId() != null && verified.accountId().longValue() != accountId;
        if (outsidePinnedAccount || firmMapper.isFirmAccount(verified.firmId(), accountId) == 0) {
            log.warn("Access denied: firmId={} does not own accountId={}", verified.firmId(), accountId);
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Account does not belong to the firm associated with this API key.");
        }
    }
}
