package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.config.CacheConfig;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.ChestShopMapper;
import io.paradaux.treasuryrestapi.model.ChestShopItemAllTimeRow;
import io.paradaux.treasuryrestapi.model.ChestShopItemVariantRow;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * The expensive {@code chestshop_sale} aggregates, each held under a key that
 * does not depend on the request shape (ADT-237).
 *
 * <p>The item directory is one aggregate over the whole table, so it is not read
 * on a request thread: it is loaded on one background thread, held in memory and
 * reloaded there ({@link RefreshingSnapshot}). Requests read the held copy and
 * never wait for a reload. Only before the first load has finished can a request
 * wait, for at most {@link #DIRECTORY_MAX_WAIT}, after which it is answered
 * {@code 503}.
 *
 * <p>The per-item figures and the active shop count are Spring caches read with
 * {@code sync}, so concurrent misses for one key run the query once.
 */
@Component
public class ChestShopAggregates {

    private static final Logger log = LoggerFactory.getLogger(ChestShopAggregates.class);

    /** A held directory is served this long before a reload starts. */
    static final Duration DIRECTORY_REFRESH_AFTER = Duration.ofSeconds(30);
    /** A failed load is tried again this long after it. */
    static final Duration DIRECTORY_RETRY_AFTER = Duration.ofMinutes(2);
    /**
     * The pause before the next load is at least this many times as long as the
     * last load took, so the aggregate takes at most about a twentieth of one
     * database connection's time, however long the table scan takes.
     */
    static final int DIRECTORY_REST_FACTOR = 20;
    /** How long a request waits for the first load before it is answered 503. */
    static final Duration DIRECTORY_MAX_WAIT = Duration.ofSeconds(20);

    private final ChestShopMapper mapper;
    private final ExecutorService directoryLoader;
    private final RefreshingSnapshot<ChestShopItemDirectory> directory;

    public ChestShopAggregates(ChestShopMapper mapper) {
        this.mapper = mapper;
        this.directoryLoader = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "chestshop-item-directory");
            thread.setDaemon(true);
            return thread;
        });
        this.directory = new RefreshingSnapshot<>(
                "ChestShop item directory",
                this::loadItemDirectory,
                directoryLoader,
                System::nanoTime,
                DIRECTORY_REFRESH_AFTER,
                DIRECTORY_RETRY_AFTER,
                DIRECTORY_MAX_WAIT,
                DIRECTORY_REST_FACTOR);
    }

    @PreDestroy
    void shutdown() {
        directoryLoader.shutdownNow();
    }

    /**
     * Every item's sales, grouped and prepared; search, paging and the market
     * totals are derived from this in memory.
     *
     * @throws ApiException 503 while no directory has been loaded yet
     */
    public ChestShopItemDirectory itemDirectory() {
        try {
            return directory.get();
        } catch (RefreshingSnapshot.Unavailable e) {
            log.debug("Item directory read refused: {}", e.getMessage());
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "ITEM_DIRECTORY_UNAVAILABLE",
                    "The item directory is being prepared. Try again in a minute.");
        }
    }

    /** Drops the held directory, so the next read loads it afresh. */
    public void clearItemDirectory() {
        directory.clear();
    }

    /** The number of active shops: the one figure of the market totals that is not taken from the item directory. */
    @Cacheable(cacheNames = CacheConfig.STATS, sync = true)
    public long activeShopCount() {
        return mapper.countActiveShops();
    }

    /** All-time facts for one item, shared by every {@code days} window of that item. */
    @Cacheable(cacheNames = CacheConfig.ITEM_ALL_TIME, key = "#itemKey", sync = true)
    public ChestShopItemAllTimeRow itemAllTime(String itemKey) {
        return mapper.itemAllTime(itemKey);
    }

    private ChestShopItemDirectory loadItemDirectory() {
        List<ChestShopItemVariantRow> variants = mapper.itemVariants();
        ChestShopItemDirectory loaded = ChestShopItemDirectory.of(variants);
        log.info(
                "ChestShop item directory: {} sales of {} items under {} labels",
                loaded.totals().sales(),
                loaded.totals().distinctItems(),
                variants.size());
        return loaded;
    }
}
