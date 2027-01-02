package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.mappers.ItemCodeMapper;
import io.paradaux.chestshop.model.Item;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.CustomItemResolver;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real end-to-end item-string resolution on MockBukkit: {@link ItemServiceImpl} over the real
 * {@link ItemCodeServiceImpl}/{@link MaterialServiceImpl}/{@link InventoryServiceImpl} graph
 * (only the MyBatis mapper is faked), exercising parse/queryString/getName and the
 * configurable item-alias map from {@code itemAliases.yml}.
 *
 * <p>Note: every MockBukkit {@link ItemStack} carries a (Damageable) meta, so
 * {@code MaterialUtil.hasCustomData} is always true and a vanilla item's canonical code always
 * ends with a {@code #<base62 id>} suffix (the first stored item is {@code #1}).
 */
class ItemServiceImplTest extends ServerTest {

    @TempDir
    Path dataDir;

    private static final class FakeMapper implements ItemCodeMapper {
        final Map<Integer, String> rows = new HashMap<>();
        int seq = 0;

        @Override
        public void createTable() {}

        @Override
        public void createCodeIndex() {}

        @Override
        public Integer findIdByBlob(String blob) {
            for (Map.Entry<Integer, String> e : rows.entrySet()) {
                if (e.getValue().equals(blob)) return e.getKey();
            }
            return null;
        }

        @Override
        public void insert(Item item) {
            int id = ++seq;
            rows.put(id, item.getBase64ItemCode());
            item.setId(id);
        }

        @Override
        public String findBlobById(int id) {
            return rows.get(id);
        }

        @Override
        public void updateBlob(int id, String blob) {
            rows.put(id, blob);
        }

        @Override
        public void updateBlobs(List<Item> changed) {
            changed.forEach(row -> rows.put(row.getId(), row.getBase64ItemCode()));
        }

        @Override
        public List<Integer> findAllIds() {
            return new ArrayList<>(rows.keySet());
        }

        @Override
        public long count() {
            return rows.size();
        }
    }

    private File dataFolder;
    private ChestShopConfiguration config;
    private FakeMapper store;
    private ItemCodeServiceImpl codes;

    @BeforeEach
    void wire() {
        dataFolder = dataDir.toFile();
        config = TestConfigs.defaults();
        store = new FakeMapper();
        codes = new ItemCodeServiceImpl(store, new MaterialServiceImpl(config), dataFolder);
    }

    /**
     * An item whose code a shop has already stored, which is what a name lookup normally meets. Names
     * are read-only, so tests about naming register the item first. Items no shop has stored are
     * covered by {@code ReadOnlyItemLookupTest}.
     */
    @Override
    protected ItemStack item(Material material, int amount) {
        ItemStack stack = super.item(material, amount);
        codes.getOrCreateItemCode(stack);
        return stack;
    }

    private ItemServiceImpl newService() {
        MaterialServiceImpl material = new MaterialServiceImpl(config);
        InventoryServiceImpl inventory = new InventoryServiceImpl(config, material);
        return new ItemServiceImpl(codes, material, inventory, new ShorthandItemCodec(material), dataFolder);
    }

    private void writeAliases(String yaml) {
        try {
            Files.writeString(new File(dataFolder, "itemAliases.yml").toPath(), yaml, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(strings = {"abc"})
    void getName_rejectsFallbackWhenStorageFailsOrReturnsTheWrongItem(String storedCode) {
        var codes = mock(io.paradaux.chestshop.services.ItemCodeService.class);
        when(codes.encodeAndRegister(any(), anyInt())).thenReturn("Stone");
        when(codes.getOrCreateItemCode(any())).thenReturn(storedCode);
        when(codes.decode(any())).thenReturn(new ItemStack(Material.STONE));
        var material = new MaterialServiceImpl(config);
        var service = new ItemServiceImpl(
                codes,
                material,
                new InventoryServiceImpl(config, material),
                new ShorthandItemCodec(material),
                dataFolder);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.registerSignName(new ItemStack(Material.DIAMOND)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot generate code");
    }

    @Test
    void configuredAliasCannotReplaceTheExactFallbackItem() {
        writeAliases("Splash_Potion: Potion\n");
        var service = newService();
        var potion = new ItemStack(Material.POTION);
        codes.getOrCreateItemCode(potion);
        var resolver = mock(CustomItemResolver.class);
        when(resolver.queryString(any(), anyInt())).thenReturn("Potion");
        service.registerCustomItemResolver(resolver);
        String code = service.getName(potion);
        assertThat(code).startsWith("#");
        assertThat(io.paradaux.chestshop.services.SignService.SHOP_SIGN_PATTERN[2])
                .anyMatch(pattern -> pattern.matcher(code).matches());
        assertThat(service.parse(code).isSimilar(potion)).isTrue();
    }

    @Test
    void ambiguousCustomName_fallsBackToExactStoredItem() {
        var service = newService();
        var crown = new ItemStack(Material.QUARTZ, 6);
        codes.getOrCreateItemCode(crown);
        var resolver = mock(CustomItemResolver.class);
        when(resolver.queryString(any(), anyInt())).thenReturn("crown");
        when(resolver.parseItem("crown")).thenReturn(new ItemStack(Material.POTION));
        service.registerCustomItemResolver(resolver);
        String code = service.getSignName(crown);
        assertThat(service.parse(code).isSimilar(crown)).isTrue();
        assertThat(io.paradaux.chestshop.utils.StringUtil.getMinecraftStringWidth(code))
                .isLessThanOrEqualTo(90);
    }

    @Test
    void wildcardIdentityUsesStableCustomIdAndFallsBackForOrdinaryItems() {
        var service = newService();
        var diamond = item(Material.DIAMOND, 1);
        assertThat(service.wildcardName(diamond)).startsWith("Diamond");
        var resolver = mock(CustomItemResolver.class);
        service.registerCustomItemResolver(resolver);
        when(resolver.itemId(diamond)).thenReturn("carlton_dry_bottle");
        when(resolver.queryString(diamond, 0)).thenReturn("ShortAlias");
        assertThat(service.wildcardName(diamond)).isEqualTo("carlton_dry_bottle");
        when(resolver.itemId(diamond)).thenReturn(null);
        when(resolver.queryString(diamond, 0)).thenReturn(null);
        // Names are kept until a reload, which is how a changed custom-item config arrives.
        assertThat(service.wildcardName(diamond)).isEqualTo("carlton_dry_bottle");
        service.reloadAliases();
        assertThat(service.wildcardName(diamond)).startsWith("Diamond");
    }

    @Test
    void namesAreComputedOncePerDistinctItemAndWidth() {
        var service = newService();
        var named = item(Material.DIAMOND, 1);
        named.editMeta(meta -> meta.setDisplayName("Gem"));
        codes.getOrCreateItemCode(named);
        var stack = named.clone();
        stack.setAmount(37);

        String full = service.getName(named);
        String sign = service.getSignName(named);
        for (int i = 0; i < 5; i++) {
            assertThat(service.getName(stack)).isEqualTo(full);
            assertThat(service.getSignName(stack)).isEqualTo(sign);
            assertThat(service.wildcardName(stack)).isEqualTo(full);
        }

        // Full name, sign name and wildcard name once each, whatever the stack size.
        assertThat(service.namesComputed()).isEqualTo(3);
        service.getName(item(Material.STONE, 1));
        assertThat(service.namesComputed()).isEqualTo(4);
    }

    @Test
    void reloadingAliasesOrTheResolverRecomputesNames() {
        var service = newService();
        var diamond = item(Material.DIAMOND, 1);
        String before = service.getName(diamond);
        writeAliases(before + ": Gem\n");
        assertThat(service.getName(diamond)).isEqualTo(before);

        service.reloadAliases();
        assertThat(service.getName(diamond)).isEqualTo("Gem");

        var resolver = mock(CustomItemResolver.class);
        when(resolver.itemId(any())).thenReturn("ruby");
        service.registerCustomItemResolver(resolver);
        assertThat(service.wildcardName(diamond)).isEqualTo("ruby");
    }

    @Test
    void changingTheExcludedAttributesRecomputesNames() {
        var service = newService();
        var merged = new ItemStack(Material.ENCHANTED_BOOK);
        merged.editMeta(meta -> {
            ((org.bukkit.inventory.meta.EnchantmentStorageMeta) meta)
                    .addStoredEnchant(org.bukkit.enchantments.Enchantment.SHARPNESS, 5, true);
            ((org.bukkit.inventory.meta.Repairable) meta).setRepairCost(1);
        });
        codes.getOrCreateItemCode(merged);
        assertThat(service.getSignName(merged)).contains("#");

        TestConfigs.with(config, "excludedItemAttributesRaw", java.util.List.of("repair-cost"));

        assertThat(service.getSignName(merged)).isEqualTo("Bk Sharpness V");
    }

    @Test
    void aNameThatCannotBeGeneratedIsNotCached() {
        var codes = mock(io.paradaux.chestshop.services.ItemCodeService.class);
        when(codes.encode(any(), anyInt())).thenReturn("Stone");
        when(codes.findItemCode(any())).thenReturn("abc"); // a stored code that is the wrong item
        when(codes.decode(any())).thenReturn(new ItemStack(Material.STONE));
        var material = new MaterialServiceImpl(config);
        var service = new ItemServiceImpl(
                codes,
                material,
                new InventoryServiceImpl(config, material),
                new ShorthandItemCodec(material),
                dataFolder);
        var diamond = new ItemStack(Material.DIAMOND);

        for (int i = 0; i < 2; i++) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.getName(diamond))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(service.namesComputed()).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.wildcardName(diamond))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- loadAliases (constructor) ---------------------------------------------

    @Test
    void constructor_writesDefaultAliasesFile_whenAbsent() {
        newService();
        assertThat(new File(dataFolder, "itemAliases.yml")).exists();
    }

    @Test
    void constructor_loadsExistingAliasesFile_ignoringNonStringValues() {
        // A pre-existing file with a string alias (keyed on the full code) and a skipped section.
        writeAliases("Diamond#1: Gem\nnested:\n  a: b\n");
        ItemServiceImpl svc = newService();
        assertThat(svc.queryString(item(Material.DIAMOND, 1), 0)).isEqualTo("Gem");
    }

    // ---- parse ------------------------------------------------------------------

    @Test
    void parse_vanillaMaterial_whenNoResolverNoAlias() {
        ItemStack parsed = newService().parse("Diamond");
        assertThat(parsed).isNotNull();
        assertThat(parsed.getType()).isEqualTo(Material.DIAMOND);
    }

    @Test
    void parse_nullForUnknown() {
        assertThat(newService().parse("Not_A_Material")).isNull();
    }

    @Test
    void parse_usesCustomResolver_whenRegistered() {
        ItemServiceImpl svc = newService();
        CustomItemResolver resolver = mock(CustomItemResolver.class);
        when(resolver.parseItem("magic")).thenReturn(item(Material.EMERALD, 1));
        svc.registerCustomItemResolver(resolver);
        assertThat(svc.parse("magic").getType()).isEqualTo(Material.EMERALD);
    }

    @Test
    void parse_configuredAliasOverridesCustomResolver() {
        writeAliases("Diamond: Gem\n"); // inverse: "Gem" -> code "Diamond"
        ItemServiceImpl svc = newService();
        CustomItemResolver resolver = mock(CustomItemResolver.class);
        when(resolver.parseItem("Gem")).thenReturn(item(Material.EMERALD, 1));
        svc.registerCustomItemResolver(resolver);
        assertThat(svc.parse("Gem").getType()).isEqualTo(Material.DIAMOND);
    }

    // ---- resolveAlias fuzzy branches -------------------------------------------

    @Test
    void parse_resolvesAliasByExactInverse() {
        writeAliases("Diamond: Gem\n");
        assertThat(newService().parse("Gem").getType()).isEqualTo(Material.DIAMOND);
    }

    @Test
    void parse_resolvesAliasByPrefix() {
        // No exact inverse hit; the alias value "Gemstone" startsWith the query "Gem".
        writeAliases("Diamond: Gemstone\n");
        assertThat(newService().parse("Gem").getType()).isEqualTo(Material.DIAMOND);
    }

    @Test
    void parse_aliasValuePrefixStillAppliesToAnExactVanillaName() {
        // Existing signs keep the item they trade on: an alias value that starts with the sign text
        // still wins over the vanilla name. Operators are warned about collisions in the log instead.
        writeAliases("Diamond: Diamond_Sword_Deluxe\n");
        ItemServiceImpl svc = newService();

        assertThat(svc.parse("Diamond_Sword").getType()).isEqualTo(Material.DIAMOND);
        assertThat(svc.parse("Diamond_Sword_Deluxe").getType()).isEqualTo(Material.DIAMOND);
    }

    @Test
    void aliasValueThatIsAMaterialNameStillLoadsAndResolves() {
        // Logged as a collision at load; the alias keeps working.
        writeAliases("Diamond: Emerald\n");

        assertThat(newService().parse("Emerald").getType()).isEqualTo(Material.DIAMOND);
    }

    @Test
    void parse_aliasValuePrefixStillAppliesToACustomItemName() {
        writeAliases("Diamond: Gemstone\n");
        ItemServiceImpl svc = newService();
        CustomItemResolver resolver = mock(CustomItemResolver.class);
        when(resolver.parseItem("Gem")).thenReturn(item(Material.EMERALD, 1));
        svc.registerCustomItemResolver(resolver);

        assertThat(svc.parse("Gem").getType()).isEqualTo(Material.DIAMOND);
    }

    @Test
    void parse_resolvesAliasByMultiWordPartMatch() {
        // lowercase "aa bb" prefixes each word of the alias value "aa bbcc" (prefix startsWith
        // fails, so the multi-word part-by-part match path runs and succeeds).
        writeAliases("Diamond: aaxx bbyy\n");
        assertThat(newService().parse("aa bb").getType()).isEqualTo(Material.DIAMOND);
    }

    @Test
    void parse_noAliasMatch_fallsThroughToVanilla() {
        writeAliases("Diamond: Zzz Alias Value\n");
        // "Gold_Ingot" matches no alias -> vanilla decode.
        assertThat(newService().parse("Gold_Ingot").getType()).isEqualTo(Material.GOLD_INGOT);
    }

    // ---- queryString / applyAlias ----------------------------------------------

    @Test
    void queryString_vanillaCode_whenNoResolver() {
        assertThat(newService().queryString(item(Material.DIAMOND, 1), 0)).isEqualTo("Diamond#1");
    }

    @Test
    void queryString_usesResolverResult_whenPresent() {
        ItemServiceImpl svc = newService();
        CustomItemResolver resolver = mock(CustomItemResolver.class);
        when(resolver.queryString(any(), anyInt())).thenReturn("CustomThing");
        svc.registerCustomItemResolver(resolver);
        assertThat(svc.queryString(item(Material.DIAMOND, 1), 0)).isEqualTo("CustomThing");
    }

    @Test
    void queryString_appliesAlias_directKeyOnFullCode() {
        writeAliases("Diamond#1: Gem\n");
        assertThat(newService().queryString(item(Material.DIAMOND, 1), 0)).isEqualTo("Gem");
    }

    @Test
    void queryString_appliesAlias_lowercaseHashCode() {
        // Code "Diamond#1" not a direct key, but "diamond#1" (lowercased material part) is.
        writeAliases("diamond#1: Gem\n");
        assertThat(newService().queryString(item(Material.DIAMOND, 1), 0)).isEqualTo("Gem");
    }

    @Test
    void queryString_appliesAlias_lowercaseNonHashCode_viaResolverString() {
        // applyAlias's no-'#' branch: feed a '#'-less string through the resolver.
        writeAliases("diamond: Gem\n");
        ItemServiceImpl svc = newService();
        CustomItemResolver resolver = mock(CustomItemResolver.class);
        when(resolver.queryString(any(), anyInt())).thenReturn("Diamond");
        svc.registerCustomItemResolver(resolver);
        assertThat(svc.queryString(item(Material.DIAMOND, 1), 0)).isEqualTo("Gem");
    }

    @Test
    void queryString_noAlias_returnsInput() {
        writeAliases("Iron_Ingot#5: Bar\n");
        assertThat(newService().queryString(item(Material.DIAMOND, 1), 0)).isEqualTo("Diamond#1");
    }

    @Test
    void queryString_aliasTooWide_isRejected() {
        // Wide enough max width that encode does not shorten, but the alias itself overflows it.
        String wide = "ThisAliasIsWayTooWideToEverFitOnASignAndExceedsTheGivenMaximumWidthByFar";
        writeAliases("Diamond#1: " + wide + "\n");
        assertThat(newService().queryString(item(Material.DIAMOND, 1), 70)).isEqualTo("Diamond#1");
    }

    // ---- parseMaterial ----------------------------------------------------------

    @Test
    void parseMaterial_resolvesVanilla() {
        assertThat(newService().parseMaterial("Diamond", (short) 0)).isEqualTo(Material.DIAMOND);
    }

    // ---- getItemList ------------------------------------------------------------

    @Test
    void getItemList_joinsCountsAndNames() {
        String list = newService().getItemList(new ItemStack[] {item(Material.DIAMOND, 3), item(Material.DIRT, 2)});
        assertThat(list).contains("3 Diamond").contains("2 Dirt");
    }

    // ---- getName / getSignName --------------------------------------------------

    @Test
    void getName_fullCode() {
        assertThat(newService().getName(item(Material.DIAMOND, 1))).isEqualTo("Diamond#1");
    }

    @Test
    void getSignName_constrainsToSignWidth() {
        assertThat(newService().getSignName(item(Material.DIAMOND, 1))).isEqualTo("Diamond#1");
    }

    @Test
    void getName_shortensPoundCode_whenItStillRoundTrips() {
        // A wide material name shortened by a small amount still resolves back to the same item.
        ItemServiceImpl svc = newService();
        ItemStack sword = item(Material.NETHERITE_SWORD, 1);
        String full = svc.getName(sword, 0); // "Netherite_Sword#1"
        int width = io.paradaux.chestshop.utils.StringUtil.getMinecraftStringWidth(full);
        String shortened = svc.getName(sword, width - 4); // minor shortening, still reversible
        assertThat(shortened).contains("#1");
        assertThat(shortened.length()).isLessThanOrEqualTo(full.length());
    }

    @Test
    void getName_shortensColonCode_forDamagedItem() {
        ItemServiceImpl svc = newService();
        ItemStack sword = new ItemStack(Material.NETHERITE_SWORD);
        var meta = sword.getItemMeta();
        ((org.bukkit.inventory.meta.Damageable) meta).setDamage(4);
        sword.setItemMeta(meta);
        String full = svc.getName(sword, 0); // Netherite_Sword:4#1  (durability then metadata)
        assertThat(full).contains(":4");
        int width = io.paradaux.chestshop.utils.StringUtil.getMinecraftStringWidth(full);
        String shortened = svc.getName(sword, width - 4);
        assertThat(shortened).contains(":4");
    }

    @Test
    void getName_usesExactCodeWhenShortenedMaterialIsAmbiguous() {
        // Netherite_Sword at width 20 shortens the material to "N", which resolves to NAME_TAG.
        ItemServiceImpl svc = newService();
        ItemStack sword = item(Material.NETHERITE_SWORD, 1);
        assertThat(svc.parse(svc.getName(sword, 20)).isSimilar(sword)).isTrue();
    }

    // ---- reloadAliases ----------------------------------------------------------

    @Test
    void getName_noShortening_whenCodeFitsLargeWidth() {
        // maxWidth large enough that the code already fits -> the shorten block is skipped.
        assertThat(newService().getName(item(Material.DIAMOND, 1), 1000)).isEqualTo("Diamond#1");
    }

    @Test
    void queryString_appliesNarrowAlias_withMaxWidth() {
        // Alias fits the (>0) max width -> the width-check's "fits" branch.
        writeAliases("Diamond#1: Gm\n");
        assertThat(newService().queryString(item(Material.DIAMOND, 1), 50)).isEqualTo("Gm");
    }

    @Test
    void parse_prefixLoop_skipsLongerAndNonMatchingEntries() {
        // Two entries: "Gemstone" matches "Gem" by prefix; the longer "Xylophone" is then skipped.
        writeAliases("Diamond: Gemstone\nGold_Ingot: Xylophone\n");
        assertThat(newService().parse("Gem").getType()).isEqualTo(Material.DIAMOND);
    }

    @Test
    void parse_multiWord_noMatchWhenAPartDiffers() {
        // parts [AA, ZZ] vs [AA, BBCC]: second part fails startsWith -> matched=false break.
        writeAliases("Diamond: aaxx bbyy\n");
        assertThat(newService().parse("aa zz")).isNull();
    }

    @Test
    void parse_multiWord_noMatchWhenPartCountDiffers() {
        // "aa bb cc" -> 3 parts vs alias value "aa bbcc" -> 2 parts: length mismatch, skipped.
        writeAliases("Diamond: aaxx bbyy\n");
        assertThat(newService().parse("aa bb cc")).isNull();
    }

    // ---- getName shortening block (driven via a resolver returning wide codes) ---

    /** getName shortens a resolver-supplied wide code; falling back to an exact code if the shortened name is ambiguous. */
    private void assertShorteningRoundTrips(String resolverCode, int maxWidth) {
        ItemServiceImpl svc = newService();
        CustomItemResolver resolver = mock(CustomItemResolver.class);
        when(resolver.queryString(any(), anyInt())).thenReturn(resolverCode);
        svc.registerCustomItemResolver(resolver);
        ItemStack diamond = item(Material.DIAMOND, 1);
        String code = svc.getName(diamond, maxWidth);
        assertThat(svc.parse(code).isSimilar(diamond)).isTrue();
        assertThat(io.paradaux.chestshop.utils.StringUtil.getMinecraftStringWidth(code))
                .isLessThanOrEqualTo(maxWidth);
    }

    @Test
    void getName_shortens_poundOnlyCode() {
        assertShorteningRoundTrips("Netherite Sword Extra#1", 20); // pound, no colon
    }

    @Test
    void getName_shortens_colonOnlyCode() {
        assertShorteningRoundTrips("Netherite Sword Extra:5", 20); // colon, no pound
    }

    @Test
    void getName_shortens_plainCode_noPoundNoColon() {
        assertShorteningRoundTrips("Netherite Sword Extra Long", 20); // neither
    }

    @Test
    void getName_shortens_poundBeforeColon() {
        assertShorteningRoundTrips("Netherite Sword#1:2", 20); // '#' before ':'
    }

    @Test
    void getName_shortens_colonBeforePound() {
        assertShorteningRoundTrips("Netherite Sword:1#2", 20); // ':' before '#'
    }

    @Test
    void reloadAliases_reloadsFileAndResolver() {
        ItemServiceImpl svc = newService();
        CustomItemResolver resolver = mock(CustomItemResolver.class);
        svc.registerCustomItemResolver(resolver);
        svc.reloadAliases();
        verify(resolver).reload();
    }

    @Test
    void reloadAliases_withoutResolver_picksUpAnEditedAliasFile() {
        ItemServiceImpl svc = newService();
        assertThat(svc.parse("Gem")).isNull();

        writeAliases("Diamond: Gem\n");
        svc.reloadAliases();

        assertThat(svc.parse("Gem").getType()).isEqualTo(Material.DIAMOND);
    }

    // ---- shorthand names for potions and enchanted books -------------------------

    private ItemStack sharpnessBook(int repairCost) {
        ItemStack item = new ItemStack(Material.ENCHANTED_BOOK);
        var meta = (org.bukkit.inventory.meta.EnchantmentStorageMeta) item.getItemMeta();
        meta.addStoredEnchant(org.bukkit.enchantments.Enchantment.SHARPNESS, 5, true);
        ((org.bukkit.inventory.meta.Repairable) meta).setRepairCost(repairCost);
        item.setItemMeta(meta);
        codes.getOrCreateItemCode(item);
        return item;
    }

    @Test
    void getSignName_usesTheShorthandForAPlainEnchantedBook() {
        assertThat(newService().getSignName(sharpnessBook(0))).isEqualTo("Bk Sharpness V");
    }

    @Test
    void parse_resolvesAShorthandBackToThePlainItem() {
        assertThat(newService().parse("Bk Sharpness V").isSimilar(sharpnessBook(0)))
                .isTrue();
    }

    @Test
    void getName_withoutAWidthLimit_keepsTheStoredCode_soMarketKeysAndWildcardsAreUnchanged() {
        assertThat(newService().getName(sharpnessBook(0))).startsWith("Enchanted Book#");
    }

    @Test
    void getSignName_keepsTheStoredCodeForAnAnvilMergedBook() {
        assertThat(newService().getSignName(sharpnessBook(1))).contains("#");
    }

    @Test
    void getSignName_usesTheShorthandForAnAnvilMergedBook_whenRepairCostIsExcluded() {
        config = TestConfigs.with(config, "excludedItemAttributesRaw", List.of("repair-cost"));
        assertThat(newService().getSignName(sharpnessBook(1))).isEqualTo("Bk Sharpness V");
    }

    @Test
    void queryString_skipsAShorthandThatIsWiderThanTheRequestedWidth() {
        assertThat(newService().queryString(sharpnessBook(0), 20)).doesNotStartWith("Bk");
    }

    @Test
    void getSignName_prefersACustomItemResolverOverTheShorthand() {
        ItemServiceImpl service = newService();
        CustomItemResolver resolver = mock(CustomItemResolver.class);
        when(resolver.queryString(any(), anyInt())).thenReturn("nexo_book");
        when(resolver.parseItem("nexo_book")).thenReturn(sharpnessBook(0));
        service.registerCustomItemResolver(resolver);
        assertThat(service.getSignName(sharpnessBook(0))).isEqualTo("nexo_book");
    }

    // ---- display names (PAR-569) ------------------------------------------------

    @Test
    void getDisplayName_usesTheShorthandForAPlainEnchantedBook() {
        assertThat(newService().getDisplayName(sharpnessBook(0))).isEqualTo("Bk Sharpness V");
    }

    @Test
    void getDisplayName_keepsTheStoredCodeWhenTheSignDoes() {
        ItemServiceImpl service = newService();
        ItemStack merged = sharpnessBook(1);
        assertThat(service.getDisplayName(merged))
                .isEqualTo(service.getName(merged))
                .contains("#");
    }

    @Test
    void getDisplayName_isTheFullNameForOrdinaryItems() {
        ItemServiceImpl service = newService();
        ItemStack pane = item(Material.LIGHT_BLUE_STAINED_GLASS_PANE, 1);
        assertThat(service.getDisplayName(pane))
                .isEqualTo(service.getName(pane))
                .startsWith("Light Blue Stained Glass Pane");
    }

    @Test
    void getDisplayName_prefersAConfiguredAliasOverTheShorthand() {
        String code = newService().getName(sharpnessBook(0));
        writeAliases(code + ": SharpBook\n");
        assertThat(newService().getDisplayName(sharpnessBook(0))).isEqualTo("SharpBook");
    }

    @Test
    void getDisplayName_prefersACustomItemResolverOverTheShorthand() {
        ItemServiceImpl service = newService();
        CustomItemResolver resolver = mock(CustomItemResolver.class);
        when(resolver.queryString(any(), anyInt())).thenReturn("nexo_book");
        when(resolver.parseItem("nexo_book")).thenReturn(sharpnessBook(0));
        service.registerCustomItemResolver(resolver);
        assertThat(service.getDisplayName(sharpnessBook(0))).isEqualTo("nexo_book");
    }

    @Test
    void getItemList_usesReadableNames() {
        ItemStack book = sharpnessBook(0);
        assertThat(newService().getItemList(new ItemStack[] {book, book.clone()}))
                .isEqualTo("2 Bk Sharpness V");
    }

    // ---- residual branches ------------------------------------------------------

    @Test
    void getName_nullWhenQueryStringYieldsNull() {
        // itemCodes.encode returns null (no resolver, no alias) -> queryString returns null via
        // applyAlias(null) (242 true / 243), so getName's `code != null` guard is false (142 false).
        io.paradaux.chestshop.services.ItemCodeService codes =
                mock(io.paradaux.chestshop.services.ItemCodeService.class);
        when(codes.encode(any(), anyInt())).thenReturn(null);
        MaterialServiceImpl material = new MaterialServiceImpl(config);
        InventoryServiceImpl inventory = new InventoryServiceImpl(config, material);
        ItemServiceImpl svc =
                new ItemServiceImpl(codes, material, inventory, new ShorthandItemCodec(material), dataFolder);
        assertThat(svc.getName(item(Material.DIAMOND, 1), 0)).isNull();
    }

    @Test
    void getName_shortens_hashAtIndexZero() {
        // A resolver code whose '#' is at index 0: poundIndex==0 so the 152 guard (pound>0) is
        // false, and 155's (pound<0 || colon<pound) is also false -> material stays the whole code.
        assertShorteningRoundTrips("#NetheriteSwordExtraLong:5", 20);
    }

    @Test
    void loadAliases_swallowsIoError_whenDefaultFileCannotBeSaved() throws Exception {
        // Point the data folder at a regular file so createParentDirs for itemAliases.yml fails
        // -> the default-file save throws IOException, which loadAliases logs and swallows (195/196).
        File blocker = new File(dataFolder, "blocker");
        Files.writeString(blocker.toPath(), "x", StandardCharsets.UTF_8);
        ItemCodeServiceImpl codes =
                new ItemCodeServiceImpl(new FakeMapper(), new MaterialServiceImpl(config), dataFolder);
        MaterialServiceImpl material = new MaterialServiceImpl(config);
        InventoryServiceImpl inventory = new InventoryServiceImpl(config, material);
        ItemServiceImpl svc =
                new ItemServiceImpl(codes, material, inventory, new ShorthandItemCodec(material), blocker);
        // Construction did not throw; the alias map is simply empty.
        assertThat(svc.parse("Diamond").getType()).isEqualTo(Material.DIAMOND);
    }

    @Test
    void parse_preservesExistingAliasThatCollidesWithShorthand() {
        writeAliases("Diamond: Bk Sharpness V\n");
        assertThat(newService().parse("Bk Sharpness V").getType()).isEqualTo(Material.DIAMOND);
    }

    @Test
    void getSignName_preservesConfiguredPotionAlias() {
        var svc = newService();
        var potion = new ItemStack(Material.POTION);
        var meta = (org.bukkit.inventory.meta.PotionMeta) potion.getItemMeta();
        meta.setBasePotionType(org.bukkit.potion.PotionType.SWIFTNESS);
        potion.setItemMeta(meta);
        codes.getOrCreateItemCode(potion);
        String stored = svc.getName(potion);
        assertThat(stored).contains("#");
        writeAliases(stored + ": Speed Juice\n");
        svc.reloadAliases();
        assertThat(svc.getSignName(potion)).isEqualTo("Speed Juice");
    }

    @Test
    void getSignName_fallsBackToExactCodeWhenAnAliasOwnsTheShorthand() {
        writeAliases("Diamond: Bk Sharpness V\n");
        var service = newService();
        var book = sharpnessBook(0);
        String name = service.getSignName(book);
        assertThat(name).startsWith("#");
        assertThat(service.parse(name).isSimilar(book)).isTrue();
    }

    @Test
    void parse_preservesCustomResolverWhenItsNameCollidesWithShorthand() {
        var service = newService();
        var resolver = mock(CustomItemResolver.class);
        var customBook = sharpnessBook(1);
        when(resolver.parseItem("Bk Sharpness V")).thenReturn(customBook);
        service.registerCustomItemResolver(resolver);
        assertThat(service.parse("Bk Sharpness V").isSimilar(customBook)).isTrue();
        String plainName = service.getSignName(sharpnessBook(0));
        assertThat(plainName).startsWith("#");
        assertThat(service.parse(plainName).isSimilar(sharpnessBook(0))).isTrue();
    }

    @Test
    void getSignName_usesShorthandWhenConfiguredAliasExceedsSignWidth() {
        var service = newService();
        var book = sharpnessBook(0);
        String code = service.getName(book);
        writeAliases(code + ": This configured book alias is far too long for a sign\n");
        service.reloadAliases();
        assertThat(service.getSignName(book)).isEqualTo("Bk Sharpness V");
    }
}
