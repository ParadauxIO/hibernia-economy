package io.paradaux.treasury.services.impl;

import com.google.gson.JsonObject;
import com.google.inject.Inject;
import io.paradaux.treasury.internal.model.economy.ExplorerAuditEntry;
import io.paradaux.treasury.mappers.ExplorerAuditMapper;
import io.paradaux.treasury.services.AuditService;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class AuditServiceImpl implements AuditService {

    /** Effective capability recorded for an in-game audit. */
    private static final String AUDIT_ROLE = "treasury.transactions.audit";
    /** Distinguishes an in-game command from the explorer's HTTP methods. */
    private static final String CMD_METHOD = "CMD";

    /** Effective capability recorded for an admin transfer. */
    private static final String ADMIN_TRANSFER_ROLE = "treasury.admin.transfer";
    /** The explorer's action verb for a transfer between accounts. */
    private static final String ADMIN_TRANSFER_ACTION = "account.transfer";

    private static final String TARGET_ACCOUNT = "account";
    private static final int OUTCOME_OK = 200;

    private final ExplorerAuditMapper explorerAuditMapper;

    @Inject
    public AuditServiceImpl(ExplorerAuditMapper explorerAuditMapper) {
        this.explorerAuditMapper = explorerAuditMapper;
    }

    // Not @Transactional: the single insert auto-commits, and any failure is
    // swallowed (fail-open) so logging can never break the audit read it records.
    @Override
    public void recordTransactionAudit(UUID actorUuid, String actorName, int accountId, String commandPath, int page) {
        try {
            ExplorerAuditEntry entry = new ExplorerAuditEntry();
            entry.setActorSub("minecraft:" + actorUuid);
            entry.setActorUuid(actorUuid);
            entry.setActorName(actorName);
            entry.setActorRole(AUDIT_ROLE);
            entry.setMethod(CMD_METHOD);
            entry.setPath(page > 1 ? commandPath + " (page " + page + ")" : commandPath);
            entry.setTargetType(TARGET_ACCOUNT);
            entry.setTargetId(String.valueOf(accountId));
            entry.setOutcome(OUTCOME_OK);
            explorerAuditMapper.insert(entry);
        } catch (RuntimeException ex) {
            log.warn(
                    "Failed to persist transaction-audit log (actor={}, account={}): {}",
                    actorName,
                    accountId,
                    ex.toString());
        }
    }

    @Override
    public void recordAdminTransfer(
            UUID actorUuid,
            String actorName,
            int fromAccountId,
            int toAccountId,
            BigDecimal amount,
            String memo,
            long txnId) {
        try {
            JsonObject after = new JsonObject();
            after.addProperty("fromAccountId", fromAccountId);
            after.addProperty("toAccountId", toAccountId);
            after.addProperty("amount", amount.toPlainString());
            after.addProperty("memo", memo);
            after.addProperty("txnId", txnId);

            ExplorerAuditEntry entry = new ExplorerAuditEntry();
            entry.setActorSub("minecraft:" + actorUuid);
            entry.setActorUuid(actorUuid);
            entry.setActorName(actorName);
            entry.setActorRole(ADMIN_TRANSFER_ROLE);
            entry.setAction(ADMIN_TRANSFER_ACTION);
            entry.setMethod(CMD_METHOD);
            entry.setPath("/treasury admin transfer " + fromAccountId + " -> " + toAccountId);
            entry.setTargetType(TARGET_ACCOUNT);
            entry.setTargetId(fromAccountId + "->" + toAccountId);
            entry.setOutcome(OUTCOME_OK);
            entry.setAfterJson(after.toString());
            explorerAuditMapper.insert(entry);
        } catch (RuntimeException ex) {
            log.warn(
                    "Failed to persist admin-transfer audit log (actor={}, from={}, to={}): {}",
                    actorName,
                    fromAccountId,
                    toAccountId,
                    ex.toString());
        }
    }
}
