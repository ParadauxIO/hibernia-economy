package io.paradaux.treasury.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.internal.model.wrapped.WrappedEdition;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecapParser;
import io.paradaux.treasury.mappers.WrappedMapper;
import io.paradaux.treasury.mappers.WrappedRow;
import io.paradaux.treasury.services.WrappedService;
import java.util.Optional;
import java.util.OptionalInt;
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

    /** Players whose unusable recap has been logged since startup, so each login does not log it again. */
    private final Set<UUID> reportedUnusable = ConcurrentHashMap.newKeySet();

    @Inject
    public WrappedServiceImpl(WrappedMapper wrapped, FeatureFlagApi flags) {
        this.wrapped = wrapped;
        this.flags = flags;
    }

    @Override
    @Transactional
    public Optional<WrappedEdition> open(UUID playerUuid) {
        Optional<WrappedEdition> edition = current(playerUuid).map(Current::edition);
        // The edition comes from the row just read, so the update cannot touch a newer one.
        edition.ifPresent(e -> wrapped.markOpened(playerUuid, e.edition()));
        return edition;
    }

    @Override
    @Transactional
    public OptionalInt pendingReminder(UUID playerUuid) {
        return current(playerUuid)
                .filter(c -> !c.row().opened() && c.row().recent())
                .map(c -> OptionalInt.of(c.edition().edition()))
                .orElseGet(OptionalInt::empty);
    }

    /** The player's usable row for the current edition, or empty. Never reads while the flag is off. */
    private Optional<Current> current(UUID playerUuid) {
        if (!flags.isEnabled(FLAG)) {
            return Optional.empty();
        }
        WrappedRow row = wrapped.findCurrent(playerUuid, REMINDER_MAX_AGE_DAYS);
        if (row == null) {
            return Optional.empty();
        }
        Optional<WrappedEdition> edition =
                WrappedRecapParser.parse(row.recap()).map(recap -> new WrappedEdition(row.edition(), recap));
        if (edition.isEmpty() && reportedUnusable.add(playerUuid)) {
            // Never the content: it is player-influenced and can be large.
            log.warn(
                    "Wrapped recap for player {} edition {} is not usable; treating it as absent",
                    playerUuid,
                    row.edition());
        }
        return edition.map(e -> new Current(row, e));
    }

    private record Current(WrappedRow row, WrappedEdition edition) {}
}
