package io.paradaux.treasury.services.impl;

import com.google.inject.Inject;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.internal.model.config.ExternalAnnouncementConfiguration;
import io.paradaux.treasury.mappers.ExternalAnnouncementMapper;
import io.paradaux.treasury.mappers.GovernmentFineMapper;
import io.paradaux.treasury.model.economy.GovernmentFine;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.FineWebhookService;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

/**
 * Announces ledger transactions that were not written by the in-game plugins, which already notify
 * the players they affect (ADT-310). The REST API is the one external writer ({@code plugin_system}
 * {@value #REST_API_SYSTEM}); the Explorer writes no ledger rows.
 *
 * <ul>
 *   <li>A fine issued through an API key is posted to the fines webhook and noticed to the fined
 *       player, as {@code /fine} does.
 *   <li>A transfer into a personal account is noticed to its owner, as {@code /pay} does, with the
 *       source labelled.
 * </ul>
 *
 * Offline players get no notice, as with {@code /fine} and {@code /pay}.
 *
 * <p>Each run claims its batch by moving the watermark with a compare-and-set before announcing, so
 * a run that overlaps another (or itself) never announces the same transaction twice. A transaction
 * whose announcement fails is not retried.
 */
@Slf4j
public class ExternalAnnouncementService {

    public static final String FLAG = "treasury.external_announcements";

    /** {@code ledger_txns.plugin_system} written by the REST API's transfer service. */
    public static final String REST_API_SYSTEM = "rest-api";

    static final int DEFAULT_BATCH_SIZE = 50;
    /** Transactions older than this when first seen are skipped, so a long pause never announces late. */
    static final int DEFAULT_MAX_AGE_SECONDS = 3600;
    /**
     * Wait for a transaction to be this old before the cursor may pass it. A REST transaction stamps its
     * {@code trade_time} when it inserts the row and keeps working afterwards, so a lock wait can delay its
     * commit by up to {@code innodb_lock_wait_timeout} (60 s by default). Until it commits it is invisible and
     * a later id could be passed. The default exceeds that timeout.
     */
    static final int DEFAULT_SETTLE_SECONDS = 60;

    private final ExternalAnnouncementMapper mapper;
    private final GovernmentFineMapper fines;
    private final FeatureFlagApi flags;
    private final FineWebhookService fineWebhook;
    private final AccountService accounts;
    private final Message message;
    private final int batchSize;
    private final int maxAgeSeconds;
    private final int settleSeconds;

    @Inject
    public ExternalAnnouncementService(
            ExternalAnnouncementMapper mapper,
            GovernmentFineMapper fines,
            FeatureFlagApi flags,
            FineWebhookService fineWebhook,
            AccountService accounts,
            Message message,
            ExternalAnnouncementConfiguration config) {
        this(
                mapper,
                fines,
                flags,
                fineWebhook,
                accounts,
                message,
                DEFAULT_BATCH_SIZE,
                DEFAULT_MAX_AGE_SECONDS,
                config.getSettleSeconds());
    }

    ExternalAnnouncementService(
            ExternalAnnouncementMapper mapper,
            GovernmentFineMapper fines,
            FeatureFlagApi flags,
            FineWebhookService fineWebhook,
            AccountService accounts,
            Message message,
            int batchSize,
            int maxAgeSeconds,
            int settleSeconds) {
        this.mapper = mapper;
        this.fines = fines;
        this.flags = flags;
        this.fineWebhook = fineWebhook;
        this.accounts = accounts;
        this.message = message;
        this.batchSize = batchSize;
        // The age limit always stays well above the settle window, or every transaction would be skipped.
        this.maxAgeSeconds = Math.max(maxAgeSeconds, settleSeconds + DEFAULT_MAX_AGE_SECONDS);
        this.settleSeconds = settleSeconds;
    }

    /** One pass. Never throws: the next run starts from the stored watermark. */
    public void runOnce() {
        try {
            if (!flags.isEnabled(FLAG)) {
                return;
            }
            announceNextBatch();
        } catch (RuntimeException e) {
            log.warn("External announcements: run failed; will retry at the next interval", e);
        }
    }

    private void announceNextBatch() {
        Long from = mapper.cursor();
        if (from == null) {
            // First run with the flag on: start at the newest transaction so history is not announced.
            mapper.initialiseCursor();
            return;
        }
        Long upTo = mapper.newestSettledTxnId(settleSeconds);
        if (upTo == null || upTo <= from) {
            return;
        }
        List<Long> txns = mapper.externalTxnIds(from, upTo, REST_API_SYSTEM, maxAgeSeconds, batchSize);
        long to = txns.size() >= batchSize ? txns.get(txns.size() - 1) : upTo;
        if (mapper.claim(from, to) != 1) {
            return; // another server claimed this range
        }
        for (long txnId : txns) {
            try {
                announce(txnId);
            } catch (RuntimeException e) {
                log.warn("External announcements: could not announce txn {}", txnId, e);
            }
        }
    }

    private void announce(long txnId) {
        Long fineId = mapper.apiFineId(txnId);
        if (fineId != null) {
            announceFine(fineId);
            return;
        }
        for (ExternalAnnouncementMapper.Credit credit : mapper.personalCredits(txnId)) {
            message.send(
                    credit.owner(),
                    "treasury.pay.received.api",
                    "amount",
                    accounts.formatAmount(credit.amount()),
                    "sender",
                    credit.sender() == null ? "the API" : credit.sender());
        }
    }

    private void announceFine(long fineId) {
        GovernmentFine fine = fines.findFineById(fineId);
        if (fine == null || fine.getPlayerUuid() == null) {
            return;
        }
        // The notice goes first: the webhook post is a blocking network call.
        message.send(
                fine.getPlayerUuid(),
                "treasury.fine.issued.notify",
                "amount",
                accounts.formatAmount(fine.getAmount()),
                "reason",
                fine.getReason());
        fineWebhook.sendFineIssued(fine);
    }
}
