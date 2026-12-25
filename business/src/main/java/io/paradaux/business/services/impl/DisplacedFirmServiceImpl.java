package io.paradaux.business.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.internal.model.DisplacedFirm;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.services.DisplacedFirmService;
import io.paradaux.business.services.FirmNotificationService;
import io.paradaux.business.services.FirmService;
import io.paradaux.common.NameReservationErrors;
import io.paradaux.common.flags.NameNamespaceFlags;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.api.TreasuryApi;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * While the name namespace is enforced, renames the firms that a player has displaced and releases
 * the names of disbanded ones. A player is never refused a name, so a firm that holds it has to move.
 * Only displacements logged since enforcement was last switched on, and in the last 30 days, are
 * handled; older clashes are staff work.
 *
 * <p>Every step is guarded in SQL by the state it expects, so two servers sweeping at once, or a
 * staff rename in between, cannot both act, and a second pass changes nothing. Renames are not
 * recorded in any audit or history table today (staff renames are not either), so none is written.
 */
@Singleton
public class DisplacedFirmServiceImpl implements DisplacedFirmService {

    private static final Logger LOG = Logger.getLogger(DisplacedFirmServiceImpl.class.getName());
    private static final String SUFFIX = "-Firm";
    private static final int NAME_LIMIT = 32;

    private final FeatureFlagApi flags;
    private final FirmMapper firms;
    private final FirmService firmService;
    private final FirmNotificationService notifications;
    private final CorporateAccountLabels labels;
    private final Set<Integer> reportedStuck = ConcurrentHashMap.newKeySet();
    private final Set<Integer> reportedIncomplete = ConcurrentHashMap.newKeySet();

    @Inject
    public DisplacedFirmServiceImpl(
            FeatureFlagApi flags,
            FirmMapper firms,
            FirmAccountsMapper firmAccounts,
            FirmService firmService,
            FirmNotificationService notifications,
            TreasuryApi treasury) {
        this.flags = flags;
        this.firms = firms;
        this.firmService = firmService;
        this.notifications = notifications;
        this.labels = new CorporateAccountLabels(firmAccounts, treasury);
    }

    @Override
    public void sweep() {
        // The flag API is a cached snapshot: with either flag off nothing here touches the database.
        if (!NameNamespaceFlags.isEnforcing(flags::isEnabled)) return;
        List<DisplacedFirm> worklist =
                firms.listDisplacedFirms(NameNamespaceFlags.NAME_CLAIMS, NameNamespaceFlags.NAME_NAMESPACE);
        for (DisplacedFirm entry : worklist) {
            try {
                if (entry.isArchived()) {
                    releaseIfFullyDisbanded(entry);
                } else {
                    rename(entry);
                }
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Could not handle displaced firm " + entry.getFirmId() + "; continuing.", e);
            }
        }
        relabel();
    }

    @Override
    public List<DisplacedFirm> renamedFirmsOf(UUID proprietor) {
        if (!NameNamespaceFlags.isEnforcing(flags::isEnabled)) return List.of();
        return firms.listRenamedForProprietor(proprietor.toString());
    }

    private void releaseIfFullyDisbanded(DisplacedFirm entry) {
        int firmId = entry.getFirmId();
        Firm firm = firmService.getAnyFirmById(firmId);
        if (firm == null) return;
        if (firmService.isDisbandIncomplete(firm)) {
            if (reportedIncomplete.add(firmId)) {
                LOG.warning("Disbanded firm " + firmId + " '" + entry.getDisplayName() + "' holds the name of player "
                        + entry.getPlayerName() + " but its disband is incomplete; leaving it for staff.");
            }
            return;
        }
        if (firms.releaseFirmName(firmId) > 0) {
            LOG.info("Released the name of disbanded firm " + firmId + " '" + entry.getDisplayName()
                    + "' because player " + entry.getPlayerName() + " (" + entry.getPlayerUuid() + ") holds it.");
        }
    }

    private void rename(DisplacedFirm entry) {
        int firmId = entry.getFirmId();
        String oldName = entry.getDisplayName();
        for (String candidate : new String[] {oldName + SUFFIX, oldName + SUFFIX + "-" + firmId}) {
            // The suffix only adds valid characters, so this is the one limit left to check.
            if (candidate.length() > NAME_LIMIT) continue;
            int changed;
            try {
                changed = firms.renameFirmIfUnchanged(firmId, oldName, candidate);
            } catch (RuntimeException e) {
                if (NameReservationErrors.isConflict(e)) continue;
                throw e;
            }
            if (changed == 0) return; // renamed or disbanded in the meantime; whoever did it owns it
            renamed(entry, oldName, candidate);
            return;
        }
        if (reportedStuck.add(firmId)) {
            LOG.warning("Could not rename firm " + firmId + " '" + oldName + "' away from the name of player "
                    + entry.getPlayerName() + " (" + entry.getPlayerUuid() + "): "
                    + "both replacement names are held or too long. Leaving it for staff.");
        }
    }

    private void renamed(DisplacedFirm entry, String oldName, String newName) {
        int firmId = entry.getFirmId();
        LOG.info("Renamed firm " + firmId + " '" + oldName + "' to '" + newName + "' because player "
                + entry.getPlayerName() + " (" + entry.getPlayerUuid() + ") holds the name.");
        notifications.notifyFirm(
                firmId, RENAMED_MESSAGE_KEY, "old", oldName, "new", newName, "player", entry.getPlayerName());
    }

    /**
     * Brings the corporate account labels of displaced firms in line with their new names. It works
     * from the database, not from what this pass renamed, so a pass that died after a rename, or a
     * relabel that failed, is made good by the next one.
     */
    private void relabel() {
        List<DisplacedFirm> stale;
        try {
            stale = firms.listFirmsWithStaleAccountLabels(
                    NameNamespaceFlags.NAME_CLAIMS, NameNamespaceFlags.NAME_NAMESPACE);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Could not look for stale corporate account labels; will retry.", e);
            return;
        }
        for (DisplacedFirm entry : stale) {
            int fixed = labels.relabel(entry.getFirmId(), entry.getEventName(), entry.getDisplayName());
            if (fixed > 0) {
                LOG.info("Relabelled " + fixed + " corporate account(s) of firm " + entry.getFirmId() + " from '"
                        + entry.getEventName() + "' to '" + entry.getDisplayName() + "'.");
            }
        }
    }
}
