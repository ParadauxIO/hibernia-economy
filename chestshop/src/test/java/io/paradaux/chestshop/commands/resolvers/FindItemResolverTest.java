package io.paradaux.chestshop.commands.resolvers;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.paradaux.chestshop.services.FindAliases;
import io.paradaux.chestshop.services.ItemCodeService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.impl.MaterialServiceImpl;
import io.paradaux.chestshop.services.impl.ShorthandItemCodec;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import io.paradaux.treasury.api.ShopQueryApi;
import java.util.List;
import java.util.Set;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;

class FindItemResolverTest extends ServerTest {
    private final MarketService market = mock(MarketService.class);
    private final ShopQueryApi api = mock(ShopQueryApi.class);
    private final FindAliases aliases = mock(FindAliases.class);
    private final ItemCodeService itemCodes = mock(ItemCodeService.class);

    private FindItemResolver resolver(JavaPlugin plugin) {
        var codec = new ShorthandItemCodec(new MaterialServiceImpl(TestConfigs.defaults()));
        return new FindItemResolver(plugin, market, aliases, itemCodes, codec);
    }

    private static ItemStack book(Enchantment... enchantments) {
        ItemStack item = new ItemStack(Material.ENCHANTED_BOOK);
        EnchantmentStorageMeta meta = (EnchantmentStorageMeta) item.getItemMeta();
        for (Enchantment enchantment : enchantments) meta.addStoredEnchant(enchantment, 1, true);
        item.setItemMeta(meta);
        return item;
    }

    @Test
    void suggestionsUseCachedRegistryCodesAndLiveSearchAliasesWithoutPerKeystrokeQueries() {
        when(market.shopQuery()).thenReturn(api);
        when(api.matchingItemKeys("", Integer.MAX_VALUE)).thenReturn(List.of("Diamond", "DIAMOND_BLOCK", "STONE"));
        when(aliases.names()).thenReturn(Set.of("gems"));
        var resolver = resolver(mock(JavaPlugin.class));
        resolver.refresh();
        clearInvocations(api);
        assertThat(resolver.suggestions("mond", null)).containsExactlyInAnyOrder("Diamond", "DIAMOND_BLOCK");
        assertThat(resolver.suggestions("GEM", null)).containsExactly("gems");
        assertThat(resolver.suggestions("missing", null)).isEmpty();
        verifyNoInteractions(api);
        verifyNoInteractions(itemCodes); // plain material codes have no readable name to look up
        assertThat(resolver.resolve("Potion#code with spaces", null)
                        .orElseThrow()
                        .code())
                .isEqualTo("Potion#code with spaces");
        assertThat(resolver.resolve(" ", null)).isEmpty();
        assertThat(resolver.resolve(null, null)).isEmpty();
        assertThat(resolver.type()).isEqualTo(FindItem.class);
    }

    @Test
    void codesForOneBookAreSuggestedByItsNameAndSearchedTogether() {
        when(market.shopQuery()).thenReturn(api);
        when(aliases.names()).thenReturn(Set.of());
        when(api.matchingItemKeys("", Integer.MAX_VALUE))
                .thenReturn(List.of(
                        "Enchanted Book#9fD",
                        "Enchanted Book#ahr",
                        "Enchanted Book#two",
                        "Enchanted Book#gone",
                        "Diamond"));
        when(itemCodes.decode("Enchanted Book#9fD")).thenReturn(book(Enchantment.MENDING));
        when(itemCodes.decode("Enchanted Book#ahr")).thenReturn(book(Enchantment.MENDING));
        when(itemCodes.decode("Enchanted Book#two")).thenReturn(book(Enchantment.MENDING, Enchantment.INFINITY));
        when(itemCodes.decode("Enchanted Book#gone")).thenThrow(new IllegalStateException("corrupt blob"));
        var resolver = resolver(mock(JavaPlugin.class));

        resolver.refresh();
        resolver.refresh();

        assertThat(resolver.suggestions("", null))
                .containsExactlyInAnyOrder("Bk Mending", "Enchanted Book#two", "Enchanted Book#gone", "Diamond");
        assertThat(resolver.suggestions("mend", null)).containsExactly("Bk Mending");
        assertThat(resolver.keysNamed("bk MENDING"))
                .containsExactlyInAnyOrder("Enchanted Book#9fD", "Enchanted Book#ahr");
        assertThat(resolver.keysNamed("Bk Infinity")).isEmpty();
        assertThat(resolver.keysNamed(null)).isEmpty();
        // A stored code never changes meaning, so a refresh does not decode it again.
        verify(itemCodes, times(1)).decode("Enchanted Book#9fD");
        verify(itemCodes, times(1)).decode("Enchanted Book#gone");
        verify(itemCodes, never()).decode("Diamond");
    }

    @Test
    void aBookWhoseLastShopClosesLeavesTheIndex() {
        when(market.shopQuery()).thenReturn(api);
        when(aliases.names()).thenReturn(Set.of());
        when(api.matchingItemKeys("", Integer.MAX_VALUE)).thenReturn(List.of("Enchanted Book#9fD"));
        when(itemCodes.decode("Enchanted Book#9fD")).thenReturn(book(Enchantment.MENDING));
        var resolver = resolver(mock(JavaPlugin.class));
        resolver.refresh();
        assertThat(resolver.keysNamed("Bk Mending")).containsExactly("Enchanted Book#9fD");

        when(api.matchingItemKeys("", Integer.MAX_VALUE)).thenReturn(List.of());
        resolver.refresh();
        assertThat(resolver.keysNamed("Bk Mending")).isEmpty();
        assertThat(resolver.suggestions("", null)).isEmpty();
    }

    @Test
    void missingApiLeavesSuggestionsEmptyAndFailedRefreshKeepsTheLastSnapshot() {
        var plugin = mock(JavaPlugin.class);
        when(aliases.names()).thenReturn(Set.of());
        var resolver = resolver(plugin);
        resolver.refresh();
        assertThat(resolver.suggestions("", null)).isEmpty();
        when(market.shopQuery()).thenReturn(api);
        when(api.matchingItemKeys("", Integer.MAX_VALUE)).thenReturn(List.of("STONE"));
        resolver.refresh();
        when(api.matchingItemKeys("", Integer.MAX_VALUE)).thenThrow(new IllegalStateException("offline"));
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        resolver.refresh();
        assertThat(resolver.suggestions("", null)).containsExactly("STONE");
    }
}
