package io.paradaux.treasury.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.treasury.services.AdminConfirmationService;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** In-memory implementation: one pending preview per actor, expiring after {@link #TTL_SECONDS}. */
@Singleton
public class AdminConfirmationServiceImpl implements AdminConfirmationService {

    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private final LongSupplier clockMillis;

    @Inject
    public AdminConfirmationServiceImpl() {
        this(System::currentTimeMillis);
    }

    AdminConfirmationServiceImpl(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
    }

    @Override
    public void request(UUID actor, String action) {
        pending.put(actor, new Pending(action, clockMillis.getAsLong() + TTL_SECONDS * 1000L));
    }

    @Override
    public boolean consume(UUID actor, String action) {
        Pending p = pending.remove(actor);
        return p != null && p.action.equals(action) && clockMillis.getAsLong() <= p.expiresAt;
    }

    private record Pending(String action, long expiresAt) {}
}
