package io.paradaux.business.services;

import io.paradaux.business.model.RolePermission;
import java.util.UUID;

/**
 * Sends in-game notifications to the online members of a firm (proprietor +
 * current employees). A single primitive that the various "tell the firm
 * something happened" features build on — incoming transfers, employee
 * join/leave, promotions, etc. (PAR-94). Delivery is best-effort: a failure to
 * notify never propagates to the operation that triggered it.
 */
public interface FirmNotificationService {

    /** Notify every online member of the firm. */
    void notifyFirm(int firmId, String messageKey, Object... placeholders);

    /**
     * Notify the online members of the firm who hold {@code required} on it. The
     * proprietor always does; an employee does according to their role, under the
     * same rule as {@link FirmStaffService#hasPermission} in either permission mode.
     * Used for facts that are gated on a permission everywhere else (sales, finances).
     */
    void notifyFirm(int firmId, RolePermission required, String messageKey, Object... placeholders);

    /**
     * Notify every online member of the firm except {@code excluded} — used so the
     * player who triggered an event isn't notified of their own action.
     */
    void notifyFirmExcept(int firmId, UUID excluded, String messageKey, Object... placeholders);
}
