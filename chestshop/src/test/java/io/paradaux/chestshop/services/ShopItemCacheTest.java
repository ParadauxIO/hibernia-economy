package io.paradaux.chestshop.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.paradaux.chestshop.model.ShopItem;
import io.paradaux.chestshop.model.ShopItemCache;
import io.paradaux.chestshop.support.ServerTest;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

class ShopItemCacheTest extends ServerTest {
    @Test
    void repeatedContentDecodesOnceAndReturnedStacksCannotCorruptTheCache() {
        var cache = new ShopItemCache();
        try (var decoder = mockStatic(ShopItem.class)) {
            decoder.when(() -> ShopItem.decode("DIAMOND", "data")).thenReturn(new ItemStack(Material.DIAMOND, 2));
            cache.decode("DIAMOND", "data").setAmount(7);
            ItemStack next = cache.decode("DIAMOND", "data");
            assertThat(next.getAmount()).isEqualTo(2);
            next.setType(Material.STONE);
            assertThat(cache.decode("DIAMOND", "data").getType()).isEqualTo(Material.DIAMOND);
            decoder.verify(() -> ShopItem.decode("DIAMOND", "data"), times(1));
            cache.clear();
            cache.decode("DIAMOND", "data");
            decoder.verify(() -> ShopItem.decode("DIAMOND", "data"), times(2));
        }
    }

    @Test
    void changedMetadataAndMaterialGetIndependentEntries() {
        var cache = new ShopItemCache();
        try (var decoder = mockStatic(ShopItem.class)) {
            decoder.when(() -> ShopItem.decode("DIAMOND", "old")).thenReturn(new ItemStack(Material.DIAMOND, 2));
            decoder.when(() -> ShopItem.decode("DIAMOND", "new")).thenReturn(new ItemStack(Material.DIAMOND, 3));
            decoder.when(() -> ShopItem.decode("STONE", "new")).thenReturn(new ItemStack(Material.STONE, 4));
            assertThat(cache.decode("DIAMOND", "old").getAmount()).isEqualTo(2);
            assertThat(cache.decode("DIAMOND", "new").getAmount()).isEqualTo(3);
            assertThat(cache.decode("STONE", "new").getAmount()).isEqualTo(4);
        }
    }

    @Test
    void leastRecentlyUsedEntryIsEvictedAndOversizedOrMissingItemsAreNotCached() {
        var cache = new ShopItemCache();
        try (var decoder = mockStatic(ShopItem.class)) {
            decoder.when(() -> ShopItem.decode(eq("DIAMOND"), anyString()))
                    .thenAnswer(call -> new ItemStack(Material.DIAMOND));
            // The cache holds 8,192 items (PAR-621), so filling it evicts nothing.
            for (int i = 0; i < 8_192; i++) cache.decode("DIAMOND", "data" + i);
            cache.decode("DIAMOND", "data0"); // keep the first; data1 is now oldest
            decoder.verify(() -> ShopItem.decode("DIAMOND", "data0"), times(1));
            cache.decode("DIAMOND", "data8192");
            cache.decode("DIAMOND", "data0");
            cache.decode("DIAMOND", "data1");
            decoder.verify(() -> ShopItem.decode("DIAMOND", "data0"), times(1));
            decoder.verify(() -> ShopItem.decode("DIAMOND", "data1"), times(2));
            String large = "a".repeat(65537);
            cache.decode("DIAMOND", large);
            cache.decode("DIAMOND", large);
            decoder.verify(() -> ShopItem.decode("DIAMOND", large), times(2));
            assertThat(cache.decode("UNKNOWN", "broken")).isNull();
            assertThat(cache.decode("UNKNOWN", "broken")).isNull();
            decoder.verify(() -> ShopItem.decode("UNKNOWN", "broken"), times(2));
        }
    }

    @Test
    void cacheEvictsLargeItemsBeforeReachingTheEntryCountLimit() {
        var cache = new ShopItemCache();
        // 256 of the largest cacheable items (64 Ki characters each) use the whole 16 Mi character
        // budget (PAR-621) while the cache is far from its 8,192 entries.
        String[] items = new String[257];
        for (int i = 0; i < items.length; i++) items[i] = String.format("%04d", i) + "a".repeat(64 * 1024 - 4);
        try (var decoder = mockStatic(ShopItem.class)) {
            decoder.when(() -> ShopItem.decode(eq("DIAMOND"), anyString()))
                    .thenAnswer(call -> new ItemStack(Material.DIAMOND));
            for (int i = 0; i < 256; i++) cache.decode("DIAMOND", items[i]);
            cache.decode("DIAMOND", items[0]); // the budget is full, not exceeded: still cached, and now newest
            decoder.verify(() -> ShopItem.decode("DIAMOND", items[0]), times(1));
            cache.decode("DIAMOND", items[256]); // over budget: the least recently used item goes
            cache.decode("DIAMOND", items[0]);
            cache.decode("DIAMOND", items[1]);
            decoder.verify(() -> ShopItem.decode("DIAMOND", items[0]), times(1));
            decoder.verify(() -> ShopItem.decode("DIAMOND", items[1]), times(2));
        }
    }
}
