package io.paradaux.treasuryrestapi.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * One-off catch-up for fine notices created before Government API fines collected at issue time (PAR-612).
 * Each unpaid notice is debited like a fine issued today. A payer who cannot afford it keeps an outstanding
 * notice (still payable in Explorer) and is retried on the next start; running again after a full pass is a no-op.
 * Each notice settles in its own transaction under a row lock, so replicas starting together cannot double-debit.
 */
@Component
public class OutstandingFineNoticeMigration {
    private static final Logger log = LoggerFactory.getLogger(OutstandingFineNoticeMigration.class);

    private final DepartmentService departments;
    private final FeatureFlagService flags;

    public OutstandingFineNoticeMigration(DepartmentService departments, FeatureFlagService flags) {
        this.departments = departments;
        this.flags = flags;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void run() {
        if (!flags.isEnabled("treasury.government_api_keys")) {
            log.info("Fine notice migration skipped: treasury.government_api_keys is disabled");
            return;
        }
        collectAll();
    }

    /** @return how many notices were collected */
    public int collectAll() {
        int collected = 0;
        int failed = 0;
        for (long id : departments.outstandingNoticeIds()) {
            try {
                departments.collectOutstandingNotice(id);
                collected++;
            } catch (RuntimeException e) {
                failed++;
                log.warn("Fine notice {} was not collected and stays outstanding: {}", id, e.getMessage());
            }
        }
        if (collected > 0 || failed > 0) {
            log.info("Fine notice migration: {} collected, {} left outstanding", collected, failed);
        }
        return collected;
    }
}
