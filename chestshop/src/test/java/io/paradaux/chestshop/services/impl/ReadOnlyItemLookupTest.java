package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.commands.FindCommand;
import io.paradaux.chestshop.commands.ItemInfoCommand;
import io.paradaux.chestshop.commands.ShopToggleCommand;
import io.paradaux.chestshop.commands.resolvers.FindItemResolver;
import io.paradaux.chestshop.dialogs.FindDialog;
import io.paradaux.chestshop.dialogs.FindState;
import io.paradaux.chestshop.listeners.PlayerInteractListener;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.FindAliases;
import io.paradaux.chestshop.services.InfoService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.ProtectionService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopClickService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.WildcardItems;
import io.paradaux.chestshop.support.InMemoryItemCodeMapper;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import io.paradaux.chestshop.utils.Permissions;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.hibernia.framework.usher.DialogManager;
import io.paradaux.treasury.api.market.ChestShopSaleRecord;
import io.paradaux.treasury.api.market.ChestShopShopRecord;
import java.io.File;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

/**
 * Naming, matching and searching by item is read-only: an item with custom data that has no stored
 * code is named by its material, is never inserted into the item store, and is not mistaken for
 * the plain item. A code is stored by creating a shop, by {@code /iteminfo} and by a recorded sale
 * (ADT-241).
 */
class ReadOnlyItemLookupTest extends ServerTest {

    @TempDir
    Path dataDir;

    private InMemoryItemCodeMapper store;
    private ItemCodeServiceImpl codes;
    private ItemServiceImpl items;
    private Message message;

    @BeforeEach
    void wire() {
        File dataFolder = dataDir.toFile();
        ChestShopConfiguration config = TestConfigs.defaults();
        store = new InMemoryItemCodeMapper();
        MaterialServiceImpl material = new MaterialServiceImpl(config);
        codes = new ItemCodeServiceImpl(store, material, dataFolder);
        items = new ItemServiceImpl(
                codes,
                material,
                new InventoryServiceImpl(config, material),
                new ShorthandItemCodec(material),
                dataFolder);
        message = mock(Message.class);
        lenient().when(message.component(anyString(), any(Map.class))).thenReturn(Component.text("x"));
    }

    /** A sword with a display name: custom data that no shop has stored. */
    private static ItemStack fresh(String name) {
        ItemStack sword = new ItemStack(Material.DIAMOND_SWORD);
        sword.editMeta(meta -> meta.setDisplayName(name));
        return sword;
    }

    // ---- names ---------------------------------------------------------------

    @Test
    void wildcardName_ofAnItemWithoutACode_insertsNothingAndNamesTheMaterial() {
        assertThat(items.wildcardName(fresh("one"))).isEqualTo("Diamond Sword");
        assertThat(store.inserts()).isZero();
    }

    @Test
    void getName_andGetSignName_ofAnItemWithoutACode_insertNothing() {
        ItemStack sword = fresh("two");
        assertThat(items.getName(sword)).isEqualTo("Diamond Sword");
        assertThat(items.getSignName(sword)).isEqualTo("Diamond Sword");
        assertThat(items.getDisplayName(sword)).isEqualTo("Diamond Sword");
        assertThat(store.inserts()).isZero();
    }

    @Test
    void hasFallbackName_isTrueOnlyForAnItemWithoutACode() {
        ItemStack sword = fresh("three");
        assertThat(items.hasFallbackName(sword)).isTrue();
        assertThat(items.hasFallbackName(new ItemStack(Material.STONE))).isFalse();
        items.registerSignName(sword);
        assertThat(items.hasFallbackName(sword)).isFalse();
    }

    @Test
    void aFallbackNameDoesNotHideACodeStoredLater() {
        ItemStack sword = fresh("four");
        assertThat(items.wildcardName(sword)).isEqualTo("Diamond Sword");
        assertThat(items.getName(sword)).isEqualTo("Diamond Sword");

        String signName = items.registerSignName(sword);

        assertThat(signName).startsWith("Diamond Sword#");
        assertThat(items.getName(sword)).isEqualTo(signName);
        assertThat(items.wildcardName(sword)).isEqualTo(signName);
        assertThat(items.getSignName(sword)).isEqualTo(signName);
    }

    @Test
    void aFallbackName_isThePlainMaterialName_notAnAliasOfThePlainItem() throws Exception {
        ItemStack plain = new ItemStack(Material.DIAMOND_SWORD);
        String material = items.getName(plain);
        Files.writeString(dataDir.resolve("itemAliases.yml"), material + ": Blade\n");
        items.reloadAliases();
        assertThat(items.getName(plain)).isEqualTo("Blade");

        ItemStack sword = fresh("nineteen");

        assertThat(items.getName(sword)).isEqualTo(material);
        assertThat(items.wildcardName(sword)).isEqualTo(material);
        assertThat(new WildcardItems(items).matches("diamond*", sword)).isTrue();
        assertThat(store.inserts()).isZero();
    }

    @Test
    void repeatedReadsOfAnItemWithoutACodeStayOffTheStore() {
        ItemStack sword = fresh("five");
        for (int i = 0; i < 20; i++) {
            items.wildcardName(sword);
            items.getName(sword);
        }
        assertThat(store.inserts()).isZero();
    }

    // ---- creating ------------------------------------------------------------

    @Test
    void registerSignName_storesExactlyOneCode_andTheSignResolvesToTheSameItem() {
        ItemStack sword = fresh("six");

        String signName = items.registerSignName(sword);
        String again = items.registerSignName(sword);

        assertThat(store.inserts()).isEqualTo(1);
        assertThat(again).isEqualTo(signName);
        assertThat(signName).startsWith("Diamond Sword#");
        ItemStack onSign = items.parse(signName);
        assertThat(onSign).isNotNull();
        assertThat(onSign.isSimilar(sword)).isTrue();
    }

    @Test
    void anItemWithACode_hasTheSameCodeAndNameThroughEveryLookup() {
        ItemStack sword = fresh("seven");
        String created = codes.getOrCreateItemCode(sword);

        assertThat(codes.findItemCode(sword)).isEqualTo(created);
        assertThat(codes.encode(sword, 0)).isEqualTo("Diamond Sword#" + created);
        assertThat(codes.encodeAndRegister(sword, 0)).isEqualTo("Diamond Sword#" + created);
        assertThat(items.getName(sword)).isEqualTo("Diamond Sword#" + created);
        assertThat(items.wildcardName(sword)).isEqualTo("Diamond Sword#" + created);
        assertThat(items.registerSignName(sword)).isEqualTo("Diamond Sword#" + created);
        assertThat(store.inserts()).isEqualTo(1);
    }

    @Test
    void findItemCode_neverInserts_andSeesACodeCreatedAfterAMiss() {
        ItemStack sword = fresh("eight");
        assertThat(codes.findItemCode(sword)).isNull();
        assertThat(codes.findItemCode(sword)).isNull();
        assertThat(store.inserts()).isZero();

        String created = codes.getOrCreateItemCode(sword);

        assertThat(codes.findItemCode(sword)).isEqualTo(created);
    }

    @Test
    void findItemCode_doesNotRememberAMiss_whenTheCodeWasStoredWhileItLooked() {
        ItemStack sword = fresh("twenty");
        String[] created = new String[1];
        store.afterNextRead(() -> created[0] = codes.getOrCreateItemCode(sword));

        // This lookup read the store before the code existed.
        assertThat(codes.findItemCode(sword)).isNull();

        assertThat(created[0]).isNotNull();
        assertThat(codes.findItemCode(sword)).isEqualTo(created[0]);
        assertThat(store.inserts()).isEqualTo(1);
    }

    @Test
    void aCustomItemResolverIsAskedToRegisterOnlyWhenACodeIsBeingStored() {
        io.paradaux.chestshop.services.CustomItemResolver resolver =
                mock(io.paradaux.chestshop.services.CustomItemResolver.class);
        org.mockito.Mockito.when(resolver.queryString(any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn("custom_sword");
        org.mockito.Mockito.when(resolver.registerString(any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn("custom_sword");
        org.mockito.Mockito.when(resolver.parseItem("custom_sword")).thenReturn(fresh("sixteen"));
        items.registerCustomItemResolver(resolver);

        items.getSignName(fresh("sixteen"));
        verify(resolver, org.mockito.Mockito.never()).registerString(any(), org.mockito.ArgumentMatchers.anyInt());

        items.registerSignName(fresh("sixteen"));
        verify(resolver).registerString(any(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void anItemWithoutACodeThatACustomResolverIdentifies_isNamedByThatId() {
        io.paradaux.chestshop.services.CustomItemResolver resolver =
                mock(io.paradaux.chestshop.services.CustomItemResolver.class);
        org.mockito.Mockito.when(resolver.itemId(any())).thenReturn("ruby_sword");
        items.registerCustomItemResolver(resolver);

        assertThat(items.getName(fresh("seventeen"))).isEqualTo("ruby_sword");
        assertThat(items.hasFallbackName(fresh("seventeen"))).isTrue();
        assertThat(store.inserts()).isZero();
    }

    @Test
    void findItemCode_whenTheStoreFails_returnsNullInsteadOfThrowing() {
        io.paradaux.chestshop.mappers.ItemCodeMapper broken = mock(io.paradaux.chestshop.mappers.ItemCodeMapper.class);
        org.mockito.Mockito.when(broken.findIdByBlob(anyString())).thenThrow(new IllegalStateException("db down"));
        ItemCodeServiceImpl failing =
                new ItemCodeServiceImpl(broken, new MaterialServiceImpl(TestConfigs.defaults()), dataDir.toFile());

        assertThat(failing.findItemCode(fresh("eighteen"))).isNull();
    }

    @Test
    void aShorthandSignName_isUnchangedByRegistering_andStillStoresTheCode() {
        ItemStack book = new ItemStack(Material.ENCHANTED_BOOK);
        book.editMeta(meta -> ((org.bukkit.inventory.meta.EnchantmentStorageMeta) meta)
                .addStoredEnchant(org.bukkit.enchantments.Enchantment.SHARPNESS, 5, true));

        assertThat(items.getSignName(book)).isEqualTo("Bk Sharpness V");
        assertThat(store.inserts()).isZero();

        assertThat(items.registerSignName(book)).isEqualTo("Bk Sharpness V");
        assertThat(store.inserts()).isEqualTo(1);
        assertThat(items.getName(book)).startsWith("Enchanted Book#");
    }

    // ---- the click-to-fill sign ----------------------------------------------------

    @Test
    void fillingInASignWhoseItemLineIsAQuestionMark_storesTheHeldItemsCode_andWritesItOnTheSign() {
        Block block = server.addSimpleWorld("fill").getBlockAt(2, 5, 2);
        block.getWorld().loadChunk(0, 0);
        block.setType(Material.OAK_SIGN);
        Sign sign = (Sign) block.getState();
        sign.getSide(Side.FRONT).line(0, Component.text("Owner"));
        sign.getSide(Side.FRONT).line(1, Component.text("1"));
        sign.getSide(Side.FRONT).line(2, Component.text("B 10"));
        sign.getSide(Side.FRONT).line(3, Component.text("?"));
        sign.update();
        ItemStack sword = fresh("twenty");
        Player player = player("Filler");
        player.getInventory().setItemInMainHand(sword);
        SignService signs = mock(SignService.class);
        when(signs.isValid(any(Sign.class))).thenReturn(true);
        AccountService accounts = mock(AccountService.class);
        when(accounts.hasPermission(eq(player), eq(Permissions.OTHER_NAME_CREATE), any(Sign.class)))
                .thenReturn(true);
        PlayerInteractListener listener = new PlayerInteractListener(
                mock(InfoService.class),
                accounts,
                items,
                message,
                mock(ProtectionService.class),
                TestConfigs.defaults(),
                signs,
                mock(ShopBlockService.class),
                mock(AdminBypassService.class),
                mock(ShopClickService.class));
        PlayerInteractEvent click =
                new PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, sword, block, BlockFace.NORTH);

        listener.onInteract(click);

        assertThat(store.inserts()).isEqualTo(1);
        assertThat(SignService.getItem((Sign) block.getState()))
                .isEqualTo("Diamond Sword#" + codes.findItemCode(sword));
        assertThat(click.isCancelled()).isTrue();
    }

    // ---- wildcard matching and stock counting ------------------------------------

    @Test
    void wildcardMatchingAndCounting_neverInsert_andStillMatchTheMaterialPrefix() {
        WildcardItems wildcards = new WildcardItems(items);
        Inventory chest = chest(27);
        ItemStack first = fresh("nine");
        first.setAmount(2);
        chest.addItem(first, fresh("ten"));

        assertThat(wildcards.matches("diamond*", first)).isTrue();
        assertThat(wildcards.matches("emerald*", first)).isFalse();
        assertThat(wildcards.count("Diamond*", chest)).isEqualTo(3);
        assertThat(wildcards.hasMatch("Diamond*", chest)).isTrue();
        assertThat(wildcards.variants("Diamond*", chest)).hasSize(2);
        assertThat(store.inserts()).isZero();
    }

    // ---- /iteminfo ---------------------------------------------------------------

    private ItemInfoCommand itemInfoCommand() {
        return itemInfoCommand(items);
    }

    private ItemInfoCommand itemInfoCommand(ItemService itemService) {
        InfoServiceImpl info = new InfoServiceImpl(
                mock(io.paradaux.chestshop.services.AccountService.class),
                mock(io.paradaux.chestshop.services.EconomyService.class),
                itemService,
                message,
                mock(io.paradaux.chestshop.services.SignService.class),
                mock(io.paradaux.chestshop.services.ShopBlockService.class),
                mock(io.paradaux.chestshop.services.InventoryService.class));
        return new ItemInfoCommand(info, itemService, message);
    }

    @Test
    void itemInfo_ofAnItemWithoutACode_storesItsCodeOnce_andShowsItOnBothLines() {
        ItemStack sword = fresh("eleven");
        Player player = player("Viewer");
        player.getInventory().setItemInMainHand(sword);

        itemInfoCommand().heldItem(player);
        itemInfoCommand().heldItem(player);

        assertThat(store.inserts()).isEqualTo(1);
        String name = "Diamond Sword#" + codes.findItemCode(sword);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> shown = ArgumentCaptor.forClass(Map.class);
        verify(message, org.mockito.Mockito.times(2)).component(eq("chestshop.iteminfo_fullname"), shown.capture());
        assertThat(shown.getAllValues()).allSatisfy(values -> assertThat(values).containsEntry("item", name));
        verify(message, org.mockito.Mockito.times(2))
                .send(eq(player), eq("chestshop.iteminfo_shopname"), eq("prefix"), eq(""), eq("item"), eq(name));
        verify(message, org.mockito.Mockito.never())
                .send(any(org.bukkit.command.CommandSender.class), eq("chestshop.FULL_NAME_ERROR"));
        verify(message, org.mockito.Mockito.never())
                .send(any(org.bukkit.command.CommandSender.class), eq("chestshop.ITEM_NAME_ERROR"));
    }

    @Test
    void itemInfo_whenTheCodeCannotBeStored_reportsTheError_andShowsNoName() {
        ItemServiceImpl failing = itemsOver(failingStore());
        Player player = player("Viewer");
        player.getInventory().setItemInMainHand(fresh("twenty-four"));

        itemInfoCommand(failing).heldItem(player);

        verify(message).send(player, "chestshop.FULL_NAME_ERROR");
        verify(message, org.mockito.Mockito.never()).component(eq("chestshop.iteminfo_fullname"), any(Map.class));
    }

    /** A store that can be read (it is empty) but refuses every insert. */
    private static io.paradaux.chestshop.mappers.ItemCodeMapper failingStore() {
        io.paradaux.chestshop.mappers.ItemCodeMapper broken = mock(io.paradaux.chestshop.mappers.ItemCodeMapper.class);
        // A mock's default for an Integer is 0, which would read as an existing row.
        org.mockito.Mockito.when(broken.findIdByBlob(anyString())).thenReturn(null);
        org.mockito.Mockito.doThrow(new IllegalStateException("db down"))
                .when(broken)
                .insert(any());
        return broken;
    }

    private ItemServiceImpl itemsOver(io.paradaux.chestshop.mappers.ItemCodeMapper mapper) {
        ChestShopConfiguration config = TestConfigs.defaults();
        MaterialServiceImpl material = new MaterialServiceImpl(config);
        File dataFolder = dataDir.toFile();
        return new ItemServiceImpl(
                new ItemCodeServiceImpl(mapper, material, dataFolder),
                material,
                new InventoryServiceImpl(config, material),
                new ShorthandItemCodec(material),
                dataFolder);
    }

    @Test
    void itemInfo_ofAnItemWithACode_showsTheStoredCode() {
        ItemStack sword = fresh("twelve");
        String code = codes.getOrCreateItemCode(sword);
        Player player = player("Viewer");
        player.getInventory().setItemInMainHand(sword);

        itemInfoCommand().heldItem(player);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> shown = ArgumentCaptor.forClass(Map.class);
        verify(message).component(eq("chestshop.iteminfo_fullname"), shown.capture());
        assertThat(shown.getValue()).containsEntry("item", "Diamond Sword#" + code);
        assertThat(store.inserts()).isEqualTo(1);
    }

    @Test
    void sendItemName_ofAnItemWithoutACode_insertsNothing() {
        org.bukkit.command.CommandSender sender = mock(org.bukkit.command.CommandSender.class);
        InfoServiceImpl info = new InfoServiceImpl(
                mock(io.paradaux.chestshop.services.AccountService.class),
                mock(io.paradaux.chestshop.services.EconomyService.class),
                items,
                message,
                mock(io.paradaux.chestshop.services.SignService.class),
                mock(io.paradaux.chestshop.services.ShopBlockService.class),
                mock(io.paradaux.chestshop.services.InventoryService.class));

        assertThat(info.sendItemName(sender, fresh("fifteen"), "chestshop.key")).isTrue();

        assertThat(store.inserts()).isZero();
    }

    // ---- recorded sales and shop records --------------------------------------------

    private static final MarketService.Owner ADMIN_SHOP = new MarketService.Owner(null, null, null, null, true);

    private MarketServiceImpl market(
            ItemService itemService, io.paradaux.chestshop.services.ItemCodeService codeService) {
        return new MarketServiceImpl(
                itemService,
                codeService,
                mock(io.paradaux.chestshop.services.InventoryService.class),
                mock(io.paradaux.chestshop.services.BusinessAccountService.class));
    }

    private Sign wildcardSign() {
        org.bukkit.World world = server.addSimpleWorld("market");
        world.getBlockAt(1, 5, 1).setType(Material.OAK_SIGN);
        Sign sign = (Sign) world.getBlockAt(1, 5, 1).getState();
        sign.getSide(Side.FRONT).line(0, Component.text("Owner"));
        sign.getSide(Side.FRONT).line(1, Component.text("1"));
        sign.getSide(Side.FRONT).line(2, Component.text("B 10"));
        sign.getSide(Side.FRONT).line(3, Component.text("Diamond*"));
        sign.update();
        return sign;
    }

    private static ChestShopSaleRecord sell(MarketServiceImpl market, Sign sign, ItemStack item) {
        return market.sale(sign, item, 1, UUID.randomUUID(), ADMIN_SHOP, BigDecimal.TEN, null, "BUY", null, null);
    }

    @Test
    void aSale_ofAnItemWithoutACode_storesItOnce_andIsRecordedUnderItsOwnKey() {
        MarketServiceImpl market = market(items, codes);
        Sign sign = wildcardSign();
        ItemStack sword = fresh("twenty-one");

        ChestShopSaleRecord first = sell(market, sign, sword);
        ChestShopSaleRecord second = sell(market, sign, sword);
        ChestShopSaleRecord other = sell(market, sign, fresh("twenty-two"));

        assertThat(first.itemKey()).isEqualTo("Diamond Sword#" + codes.findItemCode(sword));
        assertThat(second.itemKey()).isEqualTo(first.itemKey());
        assertThat(other.itemKey()).startsWith("Diamond Sword#").isNotEqualTo(first.itemKey());
        assertThat(store.inserts()).isEqualTo(2);
    }

    @Test
    void aSale_whenTheCodeCannotBeStored_isStillRecorded_andNotUnderThePlainItemsKey() {
        io.paradaux.chestshop.mappers.ItemCodeMapper broken = failingStore();
        ChestShopConfiguration config = TestConfigs.defaults();
        MaterialServiceImpl material = new MaterialServiceImpl(config);
        ItemCodeServiceImpl failingCodes = new ItemCodeServiceImpl(broken, material, dataDir.toFile());
        ItemServiceImpl failingItems = new ItemServiceImpl(
                failingCodes,
                material,
                new InventoryServiceImpl(config, material),
                new ShorthandItemCodec(material),
                dataDir.toFile());

        ChestShopSaleRecord sale = sell(market(failingItems, failingCodes), wildcardSign(), fresh("twenty-five"));

        assertThat(sale.itemKey()).isEqualTo("Diamond Sword" + ItemService.UNREGISTERED_KEY_MARKER);
    }

    @Test
    void aShopRecord_ofAnItemWithoutACode_storesNothing_andIsNotKeyedAsThePlainItem() {
        ChestShopShopRecord shop =
                market(items, codes).shop(wildcardSign(), fresh("twenty-three"), ADMIN_SHOP, null, null);

        assertThat(shop.itemKey()).isEqualTo("Diamond Sword" + ItemService.UNREGISTERED_KEY_MARKER);
        assertThat(store.inserts()).isZero();
    }

    // ---- /find ---------------------------------------------------------------------

    private FindState openFind(ItemStack held) {
        DialogManager dialogs = mock(DialogManager.class);
        ChestShopConfiguration config = TestConfigs.defaults();
        FindCommand find = new FindCommand(
                dialogs,
                items,
                codes,
                message,
                mock(ShopToggleCommand.class),
                mock(FindAliases.class),
                mock(FindItemResolver.class),
                new ShorthandItemCodec(new MaterialServiceImpl(config)));
        Player player = player("Finder");
        player.getInventory().setItemInMainHand(held);

        find.heldItem(player);

        ArgumentCaptor<FindState> state = ArgumentCaptor.forClass(FindState.class);
        verify(dialogs).open(eq(player), eq(FindDialog.class), state.capture());
        return state.getValue();
    }

    @Test
    void find_withAHeldItemWithoutACode_insertsNothing_andSearchesForNoStoredKey() {
        FindState state = openFind(fresh("thirteen"));

        assertThat(store.inserts()).isZero();
        // Not the plain item's key: nothing on a sign can be stored under this item's key.
        assertThat(state.itemKey()).isEqualTo("Diamond Sword" + ItemService.UNREGISTERED_KEY_MARKER);
        assertThat(state.isSearchedItem("Diamond Sword")).isFalse();
    }

    @Test
    void find_withAHeldItemWithACode_searchesForItsStoredKey() {
        ItemStack sword = fresh("fourteen");
        String code = codes.getOrCreateItemCode(sword);

        FindState state = openFind(sword);

        assertThat(state.itemKey()).isEqualTo("Diamond Sword#" + code);
        assertThat(store.inserts()).isEqualTo(1);
    }
}
