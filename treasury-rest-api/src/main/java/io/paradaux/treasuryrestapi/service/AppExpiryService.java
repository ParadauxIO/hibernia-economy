package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Records grants that have run out: pending ones after 24 hours, active ones past their end.
 * Requests already treat them as ended.
 */
@Service
public class AppExpiryService {

    private static final Logger log = LoggerFactory.getLogger(AppExpiryService.class);
    private static final int BATCH = 100;

    private final AppSchema schema;
    private final AppGrantMapper grants;
    private final DeveloperAppMapper apps;
    private final AppEventService events;
    private final TransactionTemplate transaction;

    public AppExpiryService(
            AppSchema schema,
            AppGrantMapper grants,
            DeveloperAppMapper apps,
            AppEventService events,
            PlatformTransactionManager transactionManager) {
        this.schema = schema;
        this.grants = grants;
        this.apps = apps;
        this.events = events;
        // READ_COMMITTED: the grant read after the lock must include a confirmation made meanwhile.
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public void expire() {
        if (!schema.present()) return;
        for (long grantId : grants.findExpired(BATCH)) {
            try {
                transaction.executeWithoutResult(status -> {
                    DeveloperApp app = apps.lockById(grants.findById(grantId).getAppId());
                    grants.lock(grantId);
                    AppGrant grant = grants.findById(grantId);
                    if (grant.isExpired()) events.endGrant(app, grantId, "EXPIRED", null, "expired");
                });
            } catch (RuntimeException e) {
                log.warn("Grant {} could not be expired: {}", grantId, e.toString());
            }
        }
    }
}
