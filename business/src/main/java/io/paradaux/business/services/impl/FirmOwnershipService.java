package io.paradaux.business.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.mappers.DirectDebitMapper;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.mappers.FirmRequestMapper;
import io.paradaux.business.mappers.FirmStaffMapper;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.utils.StringUtils;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import org.mybatis.guice.transactional.Transactional;

/** Separate Guice transaction boundary: no Treasury or chat side effects before commit. */
@Singleton
public class FirmOwnershipService {
    private final FirmMapper firms;
    private final FirmStaffMapper staff;
    private final FirmRequestMapper requests;
    private final DirectDebitMapper mandates;

    @Inject
    public FirmOwnershipService(
            FirmMapper firms, FirmStaffMapper staff, FirmRequestMapper requests, DirectDebitMapper mandates) {
        this.firms = firms;
        this.staff = staff;
        this.requests = requests;
        this.mandates = mandates;
    }

    @Transactional
    public void transfer(int firmId, UUID newOwner, UUID actor) {
        Objects.requireNonNull(newOwner, "newOwner");
        Objects.requireNonNull(actor, "actor");
        Firm current = firms.lockFirm(firmId);
        if (current == null || Boolean.TRUE.equals(current.getArchived())) {
            throw new BadCommandException("Cannot transfer ownership of an archived or missing firm.");
        }
        Firm update = new Firm();
        update.setFirmId(firmId);
        update.setProprietorUuid(newOwner.toString());
        if (firms.updateFirm(update) == 0) {
            throw new BadCommandException("Cannot transfer ownership of an archived or missing firm.");
        }
        // End employee roles for both proprietors, including stale outgoing-owner
        // employment. Preserve their history and attribute the change to the admin.
        staff.endCurrentEmployment(firmId, newOwner.toString(), actor.toString());
        staff.endCurrentEmployment(firmId, current.getProprietorUuid(), actor.toString());
        requests.cancelActiveTransfers(firmId);
        requests.recordAdminOverride(
                firmId, current.getProprietorUuid(), newOwner.toString(), actor.toString(), StringUtils.random32());
        // The previous proprietor's firm API keys end with their ownership (ADT-234).
        requests.revokeBusinessKeysIssuedBy(firmId, current.getProprietorUuid());
    }

    /**
     * Marks the firm disbanded, revokes its BUSINESS API keys and ends what hangs off
     * the firm (current employment, pending invites, in-flight ownership transfers and
     * open direct-debit mandates) in one transaction (ADT-234, ADT-302).
     *
     * @return {@code true} if this call archived the firm, {@code false} if the
     *         archive guard matched no row (nothing is revoked in that case)
     */
    @Transactional
    public boolean disband(int firmId, String expectedOwner) {
        if (firms.archiveFirm(firmId, expectedOwner) == 0) {
            return false;
        }
        firms.revokeAllBusinessKeys(firmId);
        staff.endAllCurrentEmployment(firmId, expectedOwner);
        requests.cancelPendingInvites(firmId);
        requests.cancelActiveTransfers(firmId);
        mandates.endOpenForFirm(firmId, expectedOwner, "Firm disbanded", LocalDateTime.now(ZoneOffset.UTC));
        return true;
    }
}
