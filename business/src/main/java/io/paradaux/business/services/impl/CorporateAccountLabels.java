package io.paradaux.business.services.impl;

import io.paradaux.business.internal.model.FirmAccount;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.Account;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps a firm's first account labelled with the firm's name (PAR-501). Firm creation labels it
 * {@code <name> Corporate Account}, or {@code <name> Corporate Account (<firm id>)} when that label was
 * taken. A rename that left the label alone would let the old name keep resolving to the firm's account.
 * Only labels that are exactly one of those two forms are touched; anything a proprietor chose is theirs.
 */
public final class CorporateAccountLabels {
    private static final Logger LOG = Logger.getLogger("Business");
    private static final String SUFFIX = " Corporate Account";

    private final FirmAccountsMapper firmAccounts;
    private final TreasuryApi treasury;

    public CorporateAccountLabels(FirmAccountsMapper firmAccounts, TreasuryApi treasury) {
        this.firmAccounts = firmAccounts;
        this.treasury = treasury;
    }

    /**
     * Relabels the firm's linked accounts from the old name's label to the new name's label. One
     * account failing is logged as a warning and does not stop the others or throw.
     *
     * @return how many accounts were relabelled
     */
    public int relabel(int firmId, String oldName, String newName) {
        int relabelled = 0;
        List<FirmAccount> linked;
        try {
            linked = firmAccounts.listAccountsByFirm(firmId);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Could not list the accounts of firm " + firmId + " to relabel them", e);
            return 0;
        }
        for (FirmAccount link : linked) {
            int accountId = link.getAccountId();
            try {
                Account account = treasury.getAccountById(accountId);
                if (account == null || account.getDisplayName() == null) continue;
                String replacement = replacement(firmId, account.getDisplayName(), oldName, newName);
                if (replacement == null || replacement.equals(account.getDisplayName())) continue;
                treasury.renameAccount(accountId, replacement);
                relabelled++;
            } catch (RuntimeException e) {
                LOG.log(
                        Level.WARNING,
                        "Could not relabel account " + accountId + " of firm " + firmId + " from '" + oldName + "' to '"
                                + newName + "'; the firm rename stands.",
                        e);
            }
        }
        return relabelled;
    }

    /** The new label when {@code label} is a corporate label of {@code oldName}, otherwise null. */
    static String replacement(int firmId, String label, String oldName, String newName) {
        String plain = oldName + SUFFIX;
        String withId = plain + " (" + firmId + ")";
        if (equalsIgnoreCase(label, plain)) return newName + SUFFIX;
        if (equalsIgnoreCase(label, withId)) return newName + SUFFIX + " (" + firmId + ")";
        return null;
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        return a.toLowerCase(Locale.ROOT).equals(b.toLowerCase(Locale.ROOT));
    }
}
