package io.paradaux.business.integration;

import io.paradaux.business.api.BusinessApi;
import io.paradaux.business.model.Firm;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.NotNull;

/**
 * Firm balances read exclusively through the public Business API (PAR-57).
 *
 * <p>PlaceholderAPI renders on whichever thread asks (the server thread for scoreboards, tab lists and
 * holograms), so this expansion never queries the database from the server thread (PAR-586). Values are
 * served from a bounded per-name cache that is refreshed on the injected executor:
 * <ul>
 *   <li>fresh entry (younger than {@link #TTL_MILLIS}): returned as-is;</li>
 *   <li>stale entry: the stale value is returned and at most one background refresh runs per name;</li>
 *   <li>no entry on the server thread: a background load is scheduled and an empty string is returned
 *       until it lands (better than echoing the raw placeholder or showing a fake 0 balance);</li>
 *   <li>no entry off the server thread: loaded inline and cached.</li>
 * </ul>
 * A failed load is logged and keeps the previous value (or empty string), re-stamped so it is retried after
 * one TTL rather than on every render.
 */
public final class BusinessPlaceholderExpansion extends PlaceholderExpansion implements Runnable {
    /** Cached values older than this are refreshed in the background. */
    static final long TTL_MILLIS = 30_000L;
    /** Upper bound on cached names so arbitrary placeholder strings cannot grow the cache without limit. */
    static final int MAX_ENTRIES = 500;

    private static final String BALANCE_PREFIX = "firm_balance_";

    /** {@code value == null} means the firm is unknown or archived. */
    private record Entry(String value, long fetchedAtMillis) {}

    private final BusinessApi api;
    private final String version;
    private final Executor executor;
    private final BooleanSupplier primaryThread;
    private final Logger logger;
    private final LongSupplier clockMillis;
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    public BusinessPlaceholderExpansion(
            BusinessApi api, String version, Executor executor, BooleanSupplier primaryThread, Logger logger) {
        this(api, version, executor, primaryThread, logger, System::currentTimeMillis);
    }

    BusinessPlaceholderExpansion(
            BusinessApi api,
            String version,
            Executor executor,
            BooleanSupplier primaryThread,
            Logger logger,
            LongSupplier clockMillis) {
        this.api = api;
        this.version = version;
        this.executor = executor;
        this.primaryThread = primaryThread;
        this.logger = logger;
        this.clockMillis = clockMillis;
    }

    @Override
    public @NotNull String getIdentifier() {
        return "business";
    }

    @Override
    public @NotNull String getAuthor() {
        return "ParadauxIO";
    }

    @Override
    public @NotNull String getVersion() {
        return version;
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, @NotNull String params) {
        if (!params.startsWith(BALANCE_PREFIX) || params.length() == BALANCE_PREFIX.length()) {
            return null;
        }
        // Keep the entire name, including underscores and spaces, intact.
        String name = params.substring(BALANCE_PREFIX.length());
        Entry entry = cache.get(key(name));
        if (entry != null) {
            if (clockMillis.getAsLong() - entry.fetchedAtMillis() >= TTL_MILLIS) {
                refreshAsync(name);
            }
            return entry.value();
        }
        if (primaryThread.getAsBoolean()) {
            refreshAsync(name);
            return "";
        }
        return load(name, null).value();
    }

    /** Firm names compare case-insensitively, so every spelling shares one cache entry. */
    private static String key(String name) {
        return name.toLowerCase(java.util.Locale.ROOT);
    }

    private void refreshAsync(String name) {
        if (!inFlight.add(key(name))) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    load(name, cache.get(key(name)));
                } finally {
                    inFlight.remove(key(name));
                }
            });
        } catch (RuntimeException e) {
            // e.g. the plugin is disabling and the scheduler refuses new tasks.
            inFlight.remove(key(name));
        }
    }

    private Entry load(String name, Entry previous) {
        Entry result;
        try {
            result = new Entry(fetch(name), clockMillis.getAsLong());
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Could not refresh Business placeholder for firm '" + name + "'", e);
            result = new Entry(previous == null ? "" : previous.value(), clockMillis.getAsLong());
        }
        cache.put(key(name), result);
        if (cache.size() > MAX_ENTRIES) {
            evictOldest();
        }
        return result;
    }

    private String fetch(String name) {
        Firm firm = api.firms().getFirmByName(name);
        if (firm == null || Boolean.TRUE.equals(firm.getArchived())) {
            return null;
        }
        return api.firms().getTotalBalance(firm.getFirmId()).toPlainString();
    }

    private void evictOldest() {
        while (cache.size() > MAX_ENTRIES) {
            cache.entrySet().stream()
                    .min((x, y) -> Long.compare(
                            x.getValue().fetchedAtMillis(), y.getValue().fetchedAtMillis()))
                    .ifPresent(oldest -> cache.remove(oldest.getKey()));
        }
    }

    /** Called when Business disables; persist() only covers PlaceholderAPI reloads. */
    @Override
    public void run() {
        unregister();
    }
}
