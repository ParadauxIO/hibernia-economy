package io.paradaux.treasury.services.exceptions;

/**
 * Thrown by {@code issueFine} when the debtor account may not be fined by this caller:
 * the account is a GOVERNMENT or SYSTEM account, or has no balance floor, and the caller
 * is not a government admin. Nothing is debited when this is thrown.
 */
public class FineDebtorNotAllowedException extends TreasuryException {
    private static final long serialVersionUID = 1L;
    private final int debtorAccountId;

    public FineDebtorNotAllowedException(int debtorAccountId) {
        super("Account " + debtorAccountId + " cannot be fined by this caller");
        this.debtorAccountId = debtorAccountId;
    }

    public int getDebtorAccountId() {
        return debtorAccountId;
    }
}
