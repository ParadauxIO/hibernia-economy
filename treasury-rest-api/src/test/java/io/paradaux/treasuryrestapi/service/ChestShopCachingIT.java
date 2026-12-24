package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.ChestShopMapper;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * How often the ChestShop aggregates reach the database, and from where
 * (ADT-237): the item directory is read once, on its own thread, whatever page or
 * search asks for it and whether the market totals or the item list ask first;
 * the per-item all-time figures are computed once per cache window, whatever
 * {@code days} value asks for them; and identical concurrent misses run a query
 * once.
 */
class ChestShopCachingIT extends EmbeddedDbIT {

    private static final UUID CUST = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID SELLER = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Autowired
    private ChestShopService service;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private ChestShopAggregates aggregates;

    @Autowired
    private org.mybatis.spring.SqlSessionTemplate sqlSession;

    @MockitoSpyBean
    private ChestShopMapper mapper;

    @BeforeEach
    void reset() {
        cacheManager.getCacheNames().forEach(n -> {
            var c = cacheManager.getCache(n);
            if (c != null) c.clear();
        });
        aggregates.clearItemDirectory();
        clearInvocations(mapper);
    }

    private void seedItems(int count) {
        for (int i = 0; i < count; i++) {
            String key = "minecraft:item_" + i;
            insertSale(
                    "BUY",
                    CUST,
                    "PERSONAL",
                    null,
                    SELLER,
                    false,
                    "ITEM_" + i,
                    key,
                    "Item " + i,
                    1,
                    "1.00",
                    LocalDateTime.now(ZoneOffset.UTC).minusDays(i % 3));
        }
    }

    @Test
    void listItems_pagesAndSearches_makeOneAggregateQuery() {
        seedItems(7);

        for (int page = 1; page <= 4; page++) {
            service.listItems(null, page, 2);
        }
        service.listItems("item", 1, 3);
        service.listItems("item_1", 1, 50);
        service.listItems(null, 1, 100);

        verify(mapper, times(1)).itemVariants();
    }

    @Test
    void getItem_differentDays_reuseTheAllTimeAggregate() {
        seedItems(1);

        var week = service.getItem("minecraft:item_0", 7);
        var month = service.getItem("minecraft:item_0", 30);
        var year = service.getItem("minecraft:item_0", 365);
        var oddWindow = service.getItem("minecraft:item_0", 13);

        verify(mapper, times(1)).itemAllTime("minecraft:item_0");
        verify(mapper, times(4)).itemWindow(eq("minecraft:item_0"), any());
        assertThat(List.of(week.windowDays(), month.windowDays(), year.windowDays(), oddWindow.windowDays()))
                .containsExactly(7, 30, 365, 13);
        assertThat(month.itemName()).isEqualTo("Item 0");
    }

    @Test
    void listItems_concurrentIdenticalMisses_runTheQueryOnce() throws Exception {
        seedItems(3);
        slowDown(m -> m.itemVariants());

        runConcurrently(8, () -> service.listItems(null, 1, 50));

        verify(mapper, times(1)).itemVariants();
    }

    @Test
    void getItem_concurrentMissesForDifferentDays_runTheAllTimeQueryOnce() throws Exception {
        seedItems(1);
        slowDown(m -> m.itemAllTime("minecraft:item_0"));

        List<Callable<Object>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            int days = 5 + i;
            calls.add(() -> service.getItem("minecraft:item_0", days));
        }
        runAll(calls);

        verify(mapper, times(1)).itemAllTime("minecraft:item_0");
    }

    @Test
    void getItem_concurrentIdenticalMisses_runTheWindowQueryOnce() throws Exception {
        seedItems(1);
        slowDown(m -> m.itemWindow(eq("minecraft:item_0"), any()));

        runConcurrently(8, () -> service.getItem("minecraft:item_0", 30));

        verify(mapper, times(1)).itemWindow(eq("minecraft:item_0"), any());
    }

    @Test
    void marketStats_concurrentIdenticalMisses_runTheQueriesOnce() throws Exception {
        seedItems(2);
        slowDown(m -> m.countActiveShops());

        runConcurrently(8, () -> service.marketStats());

        verify(mapper, times(1)).countActiveShops();
        verify(mapper, times(1)).itemVariants();
    }

    @Test
    void marketStats_andListItems_readTheSalesTableOnceBetweenThem() {
        seedItems(3);

        assertThat(service.marketStats().totalSales()).isEqualTo(3);
        assertThat(service.listItems(null, 1, 50).totalItems()).isEqualTo(3);
        assertThat(service.listItems("item_1", 1, 50).totalItems()).isEqualTo(1);
        service.marketStats();

        verify(mapper, times(1)).itemVariants();
    }

    @Test
    void theItemDirectory_isReadOnItsOwnThread_withItsOwnStatementTimeout() {
        seedItems(1);
        AtomicReference<String> readOn = new AtomicReference<>();
        doAnswer(inv -> {
                    readOn.set(Thread.currentThread().getName());
                    return inv.getMethod().invoke(sqlSession.getMapper(ChestShopMapper.class), inv.getArguments());
                })
                .when(mapper)
                .itemVariants();

        service.listItems(null, 1, 50);

        assertThat(readOn.get())
                .isEqualTo("chestshop-item-directory")
                .isNotEqualTo(Thread.currentThread().getName());
        assertThat(sqlSession
                        .getConfiguration()
                        .getMappedStatement(ChestShopMapper.class.getName() + ".itemVariants")
                        .getTimeout())
                .isEqualTo(ChestShopMapper.ITEM_VARIANTS_TIMEOUT_SECONDS)
                .isGreaterThan(sqlSession.getConfiguration().getDefaultStatementTimeout());
    }

    @Test
    void whenTheItemDirectoryCannotBeRead_itemsAndTotalsAnswer503_withoutReadingAgainAtOnce() {
        seedItems(1);
        doThrow(new IllegalStateException("statement timed out")).when(mapper).itemVariants();

        assertThatThrownBy(() -> service.listItems(null, 1, 50)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(e.getErrorCode()).isEqualTo("ITEM_DIRECTORY_UNAVAILABLE");
        });
        assertThatThrownBy(() -> service.listItems("item", 2, 10)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.marketStats())
                .isInstanceOfSatisfying(
                        ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));

        verify(mapper, times(1)).itemVariants();
        verify(mapper, times(0)).countActiveShops();
        // The other market routes do not depend on the directory.
        assertThat(service.getItem("minecraft:item_0", 30).tradeCount()).isEqualTo(1);
    }

    /** Make the stubbed mapper call slow, so concurrent callers overlap. */
    private void slowDown(java.util.function.Consumer<ChestShopMapper> stubbedCall) {
        stubbedCall.accept(doAnswer(inv -> {
                    Thread.sleep(300);
                    // The spied bean is an interface proxy with no real method to call, so
                    // delegate to a fresh mapper from the same SqlSession.
                    return inv.getMethod().invoke(sqlSession.getMapper(ChestShopMapper.class), inv.getArguments());
                })
                .when(mapper));
    }

    private void runConcurrently(int threads, Callable<Object> call) throws Exception {
        List<Callable<Object>> calls = new ArrayList<>();
        for (int i = 0; i < threads; i++) calls.add(call);
        runAll(calls);
    }

    private void runAll(List<Callable<Object>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<Object> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            for (Future<Object> f : futures) f.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }
}
