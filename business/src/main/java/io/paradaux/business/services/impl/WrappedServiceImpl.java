package io.paradaux.business.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.internal.model.wrapped.WrappedEdition;
import io.paradaux.business.internal.model.wrapped.WrappedRecapParser;
import io.paradaux.business.mappers.WrappedMapper;
import io.paradaux.business.mappers.WrappedRow;
import io.paradaux.business.services.WrappedService;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.mybatis.guice.transactional.Transactional;

@Slf4j
@Singleton
public class WrappedServiceImpl implements WrappedService {

    /** A recap built longer ago than this no longer triggers the login reminder. */
    static final int REMINDER_MAX_AGE_DAYS = 14;

    private final WrappedMapper wrapped;
    private final FeatureFlagApi flags;

    /** Firms whose unusable recap has been logged since startup, so each reader does not log it again. */
    private final Set<Integer> reportedUnusable = ConcurrentHashMap.newKeySet();

    @Inject
    public WrappedServiceImpl(WrappedMapper wrapped, FeatureFlagApi flags) {
        this.wrapped = wrapped;
        this.flags = flags;
    }

    @Override
    @Transactional
    public Optional<FirmWrapped> open(UUID playerUuid, int firmId) {
        if (!flags.isEnabled(FLAG)) {
            return Optional.empty();
        }
        Optional<FirmWrapped> recap = usable(wrapped.find(playerUuid.toString(), firmId, REMINDER_MAX_AGE_DAYS));
        // The edition comes from the row just read, so the insert cannot name a newer one.
        recap.ifPresent(r -> wrapped.markOpened(
                playerUuid.toString(), r.firmId(), r.edition().edition()));
        return recap;
    }

    @Override
    @Transactional
    public List<FirmWrapped> available(UUID playerUuid) {
        if (!flags.isEnabled(FLAG)) {
            return List.of();
        }
        return usable(wrapped.listOpenable(playerUuid.toString(), REMINDER_MAX_AGE_DAYS));
    }

    @Override
    @Transactional
    public List<FirmWrapped> pendingReminders(UUID playerUuid) {
        if (!flags.isEnabled(FLAG)) {
            return List.of();
        }
        return usable(wrapped.listPending(playerUuid.toString(), REMINDER_MAX_AGE_DAYS));
    }

    private List<FirmWrapped> usable(List<WrappedRow> rows) {
        return rows.stream().map(this::usable).flatMap(Optional::stream).toList();
    }

    private Optional<FirmWrapped> usable(WrappedRow row) {
        if (row == null) {
            return Optional.empty();
        }
        Optional<FirmWrapped> recap = WrappedRecapParser.parse(row.recap())
                .map(r -> new FirmWrapped(row.firmId(), row.firmName(), new WrappedEdition(row.edition(), r)));
        if (recap.isEmpty() && reportedUnusable.add(row.firmId())) {
            // Never the content: it can be large, and the firm name is player-written.
            log.warn(
                    "Wrapped recap for firm {} edition {} is not usable; treating it as absent",
                    row.firmId(),
                    row.edition());
        }
        return recap;
    }
}
