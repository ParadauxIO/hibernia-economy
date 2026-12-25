package io.paradaux.treasury.internal.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import io.paradaux.treasury.api.market.ChestShopSaleRecord;
import io.paradaux.treasury.api.market.ChestShopShopRecord;
import io.paradaux.treasury.mappers.ChestShopMarketMapper;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class MarketApiImplTest {

    @Mock
    ChestShopMarketMapper mapper;

    @SuppressWarnings("unchecked")
    @Test
    void importShop_preservesFlagsAndObservationTime_andPropagatesWriteFailure() {
        MarketApiImpl api = new MarketApiImpl(mapper);
        var shop = new ChestShopShopRecord(
                "world",
                1,
                2,
                3,
                true,
                null,
                null,
                null,
                null,
                "DIAMOND",
                "DIAMOND",
                "Diamond",
                false,
                null,
                BigDecimal.ONE,
                null,
                1,
                null,
                null,
                UUID.randomUUID());
        var observed = java.time.Instant.parse("2025-01-01T00:00:00Z");
        api.importShop(shop, false, true, observed);
        ArgumentCaptor<Map<String, Object>> cap = ArgumentCaptor.forClass(Map.class);
        verify(mapper).importShop(cap.capture());
        assertEquals(false, cap.getValue().get("visible"));
        assertEquals(true, cap.getValue().get("hologram"));
        assertEquals(java.sql.Timestamp.from(observed), cap.getValue().get("observedAt"));
        assertEquals(shop.worldUuid(), cap.getValue().get("worldUuid"));
        doThrow(new RuntimeException("write failed")).when(mapper).importShop(anyMap());
        org.junit.jupiter.api.Assertions.assertThrows(
                RuntimeException.class, () -> api.importShop(shop, false, true, null));
    }

    @SuppressWarnings("unchecked")
    @Test
    void recordSale_buildsParamMapAndInserts() {
        MarketApiImpl api = new MarketApiImpl(mapper);
        UUID customer = UUID.randomUUID();
        ChestShopSaleRecord sale = new ChestShopSaleRecord(
                42L,
                "BUY",
                customer,
                100,
                "BUSINESS",
                7,
                null,
                false,
                "DIAMOND",
                "DIAMOND",
                "Diamond",
                false,
                null,
                3,
                new BigDecimal("5.00"),
                new BigDecimal("15.00"),
                new BigDecimal("0.30"),
                "world",
                1,
                2,
                3,
                64);

        api.recordSale(sale);

        ArgumentCaptor<Map<String, Object>> cap = ArgumentCaptor.forClass(Map.class);
        verify(mapper).insertSale(cap.capture());
        Map<String, Object> p = cap.getValue();
        assertEquals(42L, p.get("txnId"));
        assertEquals("BUY", p.get("direction"));
        assertEquals(customer, p.get("customerUuid"));
        assertEquals(7, p.get("shopFirmId"));
        assertEquals("DIAMOND", p.get("itemKey"));
        assertEquals(3, p.get("quantity"));
        assertEquals(64, p.get("shopStock"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void upsertShop_buildsParamMapAndUpserts() {
        MarketApiImpl api = new MarketApiImpl(mapper);
        ChestShopShopRecord shop = new ChestShopShopRecord(
                "world",
                1,
                2,
                3,
                false,
                100,
                "PERSONAL",
                null,
                UUID.randomUUID(),
                "DIAMOND",
                "DIAMOND",
                "Diamond",
                false,
                null,
                new BigDecimal("5.00"),
                null,
                1,
                64,
                192,
                UUID.randomUUID());

        api.upsertShop(shop);

        ArgumentCaptor<Map<String, Object>> cap = ArgumentCaptor.forClass(Map.class);
        verify(mapper).upsertShop(cap.capture());
        Map<String, Object> p = cap.getValue();
        assertEquals("PERSONAL", p.get("shopAccountType"));
        assertEquals(64, p.get("currentStock"));
        assertEquals(192, p.get("estimatedCapacity"));
        assertEquals(1, p.get("batchQty"));
    }

    @Test
    void deactivateAndUpdateStock_delegate() {
        MarketApiImpl api = new MarketApiImpl(mapper);
        api.deactivateShop("world", 1, 2, 3);
        verify(mapper).deactivateShop("world", 1, 2, 3);
        api.updateShopStock("world", 1, 2, 3, 10, 54);
        verify(mapper).updateShopStock("world", 1, 2, 3, 10, 54);
    }

    @Test
    void visibilityHologramAndPreview_delegate() {
        MarketApiImpl api = new MarketApiImpl(mapper);
        UUID player = UUID.randomUUID();

        api.setShopVisibility("world", 1, 2, 3, false);
        verify(mapper).setShopVisibility("world", 1, 2, 3, false);

        api.setShopHologram("world", 4, 5, 6, true);
        verify(mapper).setShopHologram("world", 4, 5, 6, true);

        api.setPreviewPreference(player, false);
        verify(mapper).upsertPreviewPreference(player, false);
    }

    @Test
    void writes_propagateMapperErrorsToTheCaller() {
        MarketApiImpl api = new MarketApiImpl(mapper);
        UUID player = UUID.randomUUID();
        doThrow(new RuntimeException("db down"))
                .when(mapper)
                .setShopVisibility(anyString(), anyInt(), anyInt(), anyInt(), anyBoolean());
        doThrow(new RuntimeException("db down"))
                .when(mapper)
                .setShopHologram(anyString(), anyInt(), anyInt(), anyInt(), anyBoolean());
        doThrow(new RuntimeException("db down")).when(mapper).upsertPreviewPreference(any(), anyBoolean());
        doThrow(new RuntimeException("db down"))
                .when(mapper)
                .updateShopStock(anyString(), anyInt(), anyInt(), anyInt(), any(), any());
        doThrow(new RuntimeException("db down")).when(mapper).deactivateShop(anyString(), anyInt(), anyInt(), anyInt());

        doThrow(new RuntimeException("db down")).when(mapper).upsertShop(anyMap());

        assertThrows(RuntimeException.class, () -> api.setShopVisibility("w", 0, 0, 0, true));
        assertThrows(RuntimeException.class, () -> api.setShopHologram("w", 0, 0, 0, true));
        assertThrows(RuntimeException.class, () -> api.setPreviewPreference(player, true));
        assertThrows(RuntimeException.class, () -> api.updateShopStock("w", 0, 0, 0, 1, 1));
        assertThrows(RuntimeException.class, () -> api.deactivateShop("w", 0, 0, 0));
        assertThrows(RuntimeException.class, () -> api.upsertShop(aShop()));
    }

    @Test
    void recordSale_failurePropagatesToTheCaller() {
        MarketApiImpl api = new MarketApiImpl(mapper);
        doThrow(new RuntimeException("db down")).when(mapper).insertSale(anyMap());
        ChestShopSaleRecord sale = new ChestShopSaleRecord(
                null,
                "SELL",
                UUID.randomUUID(),
                null,
                null,
                null,
                null,
                true,
                "DIRT",
                "DIRT",
                "Dirt",
                false,
                null,
                1,
                BigDecimal.ONE,
                BigDecimal.ONE,
                BigDecimal.ZERO,
                "w",
                0,
                0,
                0,
                null);
        assertThrows(RuntimeException.class, () -> api.recordSale(sale));
    }

    @Test
    void preferenceImportPropagatesWriteFailureSoCutoverCannotClaimSuccess() {
        MarketApiImpl api = new MarketApiImpl(mapper);
        UUID player = UUID.randomUUID();
        doThrow(new IllegalStateException("db down")).when(mapper).importPreviewPreference(player, false);
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, () -> api.importPreviewPreference(player, false));
    }

    private static ChestShopShopRecord aShop() {
        return new ChestShopShopRecord(
                "world",
                1,
                2,
                3,
                true,
                null,
                null,
                null,
                null,
                "DIAMOND",
                "DIAMOND",
                "Diamond",
                false,
                null,
                BigDecimal.ONE,
                null,
                1,
                null,
                null,
                UUID.randomUUID());
    }

    private static ChestShopSaleRecord aSale() {
        return new ChestShopSaleRecord(
                42L,
                "BUY",
                UUID.randomUUID(),
                100,
                "BUSINESS",
                7,
                null,
                false,
                "DIAMOND",
                "DIAMOND",
                "Diamond",
                false,
                null,
                3,
                new BigDecimal("5.00"),
                new BigDecimal("15.00"),
                new BigDecimal("0.30"),
                "world",
                1,
                2,
                3,
                64);
    }

    @Test
    void recordSale_onTheMainThread_firesTheSaleEventAtOnce() {
        MarketApiImpl api = new MarketApiImpl(mapper);
        org.bukkit.plugin.PluginManager plugins = org.mockito.Mockito.mock(org.bukkit.plugin.PluginManager.class);
        try (var bukkit = org.mockito.Mockito.mockStatic(org.bukkit.Bukkit.class)) {
            bukkit.when(org.bukkit.Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(org.bukkit.Bukkit::getPluginManager).thenReturn(plugins);

            api.recordSale(aSale());

            verify(mapper).insertSale(anyMap());
            verify(plugins).callEvent(any(io.paradaux.treasury.event.ChestShopSaleEvent.class));
        }
    }

    @Test
    void recordSale_offTheMainThread_handsTheSaleEventToTheNextTickInsteadOfFiringItThere() {
        // ChestShop records sales from a worker. A synchronous Bukkit event raised there is refused by
        // Paper, which used to drop it silently and with it Business's firm sale notifications.
        MarketApiImpl api = new MarketApiImpl(mapper);
        org.bukkit.plugin.PluginManager plugins = org.mockito.Mockito.mock(org.bukkit.plugin.PluginManager.class);
        org.bukkit.scheduler.BukkitScheduler scheduler =
                org.mockito.Mockito.mock(org.bukkit.scheduler.BukkitScheduler.class);
        org.bukkit.plugin.java.JavaPlugin owner = org.mockito.Mockito.mock(org.bukkit.plugin.java.JavaPlugin.class);
        try (var bukkit = org.mockito.Mockito.mockStatic(org.bukkit.Bukkit.class);
                var providing = org.mockito.Mockito.mockStatic(org.bukkit.plugin.java.JavaPlugin.class)) {
            bukkit.when(org.bukkit.Bukkit::isPrimaryThread).thenReturn(false);
            bukkit.when(org.bukkit.Bukkit::getPluginManager).thenReturn(plugins);
            bukkit.when(org.bukkit.Bukkit::getScheduler).thenReturn(scheduler);
            providing
                    .when(() -> org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(MarketApiImpl.class))
                    .thenReturn(owner);

            api.recordSale(aSale());

            verify(mapper).insertSale(anyMap());
            org.mockito.Mockito.verifyNoInteractions(plugins); // not fired on the worker
            ArgumentCaptor<Runnable> tick = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler).runTask(org.mockito.ArgumentMatchers.eq(owner), tick.capture());
            tick.getValue().run(); // the main thread's next tick
            verify(plugins).callEvent(any(io.paradaux.treasury.event.ChestShopSaleEvent.class));
        }
    }
}
