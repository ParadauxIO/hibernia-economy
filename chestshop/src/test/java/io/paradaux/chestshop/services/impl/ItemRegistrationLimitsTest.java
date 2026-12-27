package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.commands.ItemInfoCommand;
import io.paradaux.chestshop.listeners.PlayerInteractListener;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.ShopCreation;
import io.paradaux.chestshop.model.ShopCreation.CreationOutcome;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.services.InfoService;
import io.paradaux.chestshop.services.ItemCodeService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.ItemService.RegistrationRefusal;
import io.paradaux.chestshop.services.MarketSyncService;
import io.paradaux.chestshop.services.ProtectionService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopClickService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.StockCounterService;
import io.paradaux.chestshop.support.InMemoryItemCodeMapper;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import io.paradaux.chestshop.utils.Permissions;
import io.paradaux.hibernia.framework.i18n.Message;
import java.io.File;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Container;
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

/**
 * The per-player budget and the size cap on storing new item codes, and the order of storing
 * within shop creation (ADT-312).
 */
class ItemRegistrationLimitsTest extends ServerTest {

    @TempDir
    Path dataDir;

    private final AtomicInteger perMinute = new AtomicInteger(2);
    private final AtomicInteger cap = new AtomicInteger(0);
    private final AtomicLong clock = new AtomicLong(5_000_000L);

    private InMemoryItemCodeMapper store;
    private ItemCodeServiceImpl codes;
    private ItemServiceImpl items;
    private Message message;
    private Player player;

    @BeforeEach
    void wire() {
        File dataFolder = dataDir.toFile();
        ChestShopConfiguration config = TestConfigs.defaults();
        store = new InMemoryItemCodeMapper();
        MaterialServiceImpl material = new MaterialServiceImpl(config);
        codes = new ItemCodeServiceImpl(store, material, dataFolder, cap::get);
        items = new ItemServiceImpl(
                codes,
                material,
                new InventoryServiceImpl(config, material),
                new ShorthandItemCodec(material),
                dataFolder,
                new ItemRegistrationBudget(perMinute::get, clock::get));
        message = mock(Message.class);
        player = server.addPlayer("Registrar");
    }

    private static ItemStack fresh(String name) {
        ItemStack sword = new ItemStack(Material.DIAMOND_SWORD);
        sword.editMeta(meta -> meta.setDisplayName(name));
        return sword;
    }

    // ---- the budget ----------------------------------------------------------------

    @Test
    void claimingNewCodesIsRefusedOnceThePlayersBudgetIsUsed() {
        UUID id = player.getUniqueId();

        assertThat(items.claimRegistration(id, fresh("a"))).isEmpty();
        items.registerName(fresh("a"), 0);
        assertThat(items.claimRegistration(id, fresh("b"))).isEmpty();
        items.registerName(fresh("b"), 0);

        assertThat(items.claimRegistration(id, fresh("c"))).contains(RegistrationRefusal.LIMIT_REACHED);
        assertThat(items.checkRegistration(id, fresh("c"))).contains(RegistrationRefusal.LIMIT_REACHED);
        assertThat(store.inserts()).isEqualTo(2);
    }

    @Test
    void anExistingCodeCostsNothingToLookUp() {
        ItemStack sword = fresh("known");
        items.registerName(sword, 0);

        for (int i = 0; i < 10; i++) {
            assertThat(items.claimRegistration(player.getUniqueId(), sword)).isEmpty();
        }
        assertThat(items.claimRegistration(player.getUniqueId(), fresh("new-one")))
                .isEmpty();
    }

    @Test
    void anItemWithoutCustomDataNeverUsesTheBudget() {
        for (int i = 0; i < 10; i++) {
            assertThat(items.claimRegistration(player.getUniqueId(), new ItemStack(Material.AIR)))
                    .isEmpty();
        }
        assertThat(items.claimRegistration(player.getUniqueId(), fresh("first")))
                .isEmpty();
    }

    @Test
    void checkingDoesNotUseTheBudget() {
        for (int i = 0; i < 10; i++) {
            assertThat(items.checkRegistration(player.getUniqueId(), fresh("peek")))
                    .isEmpty();
        }
        assertThat(items.claimRegistration(player.getUniqueId(), fresh("one"))).isEmpty();
        assertThat(items.claimRegistration(player.getUniqueId(), fresh("two"))).isEmpty();
    }

    @Test
    void theBudgetRefillsAfterAMinute() {
        UUID id = player.getUniqueId();
        items.claimRegistration(id, fresh("a"));
        items.claimRegistration(id, fresh("b"));
        assertThat(items.claimRegistration(id, fresh("c"))).isPresent();

        clock.addAndGet(ItemRegistrationBudget.WINDOW_MILLIS);

        assertThat(items.claimRegistration(id, fresh("c"))).isEmpty();
    }

    @Test
    void theConsoleHasNoBudget() {
        for (int i = 0; i < 10; i++) {
            assertThat(items.claimRegistration(null, fresh("console" + i))).isEmpty();
        }
    }

    @Test
    void recordedSalesAndTheLegacyCallAreNotBudgeted() {
        UUID id = player.getUniqueId();
        items.claimRegistration(id, fresh("a"));
        items.claimRegistration(id, fresh("b"));

        items.registerName(fresh("sold"), 0);
        codes.getOrCreateItemCode(fresh("legacy"));

        assertThat(store.inserts()).isEqualTo(2);
        assertThat(items.claimRegistration(id, fresh("c"))).contains(RegistrationRefusal.LIMIT_REACHED);
    }

    @Test
    void aLimitOfZeroIsNoLimit() {
        perMinute.set(0);
        for (int i = 0; i < 30; i++) {
            assertThat(items.claimRegistration(player.getUniqueId(), fresh("n" + i)))
                    .isEmpty();
        }
    }

    private io.paradaux.chestshop.services.CustomItemResolver resolverNaming(String id, ItemStack base) {
        io.paradaux.chestshop.services.CustomItemResolver resolver =
                mock(io.paradaux.chestshop.services.CustomItemResolver.class);
        when(resolver.itemId(any())).thenReturn(id);
        when(resolver.queryString(any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(id);
        when(resolver.parseItem(id)).thenReturn(base);
        items.registerCustomItemResolver(resolver);
        return resolver;
    }

    @Test
    void aCustomItemWhoseNameIsExactNeedsNoCode_evenOverTheCap() {
        ItemStack base = fresh("base");
        resolverNaming("ruby_sword", base);
        cap.set(50);

        assertThat(items.needsCodeStored(base)).isFalse();
        assertThat(items.claimRegistration(player.getUniqueId(), base)).isEmpty();
    }

    @Test
    void aModifiedCustomItemIsCappedAndBudgeted() {
        resolverNaming("ruby_sword", fresh("base"));
        cap.set(50);

        assertThat(items.needsCodeStored(fresh("variant"))).isTrue();
        assertThat(items.claimRegistration(player.getUniqueId(), fresh("variant")))
                .contains(RegistrationRefusal.TOO_LARGE);

        cap.set(0);
        assertThat(items.claimRegistration(player.getUniqueId(), fresh("v1"))).isEmpty();
        assertThat(items.claimRegistration(player.getUniqueId(), fresh("v2"))).isEmpty();
        assertThat(items.claimRegistration(player.getUniqueId(), fresh("v3")))
                .contains(RegistrationRefusal.LIMIT_REACHED);
    }

    @Test
    void aStoredVariantOfACustomItemCostsNothing() {
        resolverNaming("ruby_sword", fresh("base"));
        ItemStack variant = fresh("variant");
        codes.getOrCreateItemCode(variant);
        cap.set(50);

        assertThat(items.needsCodeStored(variant)).isFalse();
        assertThat(items.claimRegistration(player.getUniqueId(), variant)).isEmpty();
    }

    // ---- the size cap --------------------------------------------------------------

    @Test
    void anItemOverTheCapIsRefused_andNothingIsStored() {
        cap.set(50);

        assertThat(items.claimRegistration(player.getUniqueId(), fresh("big"))).contains(RegistrationRefusal.TOO_LARGE);
        assertThat(items.checkRegistration(player.getUniqueId(), fresh("big"))).contains(RegistrationRefusal.TOO_LARGE);
        assertThat(codes.storageOf(fresh("big"))).isEqualTo(ItemCodeService.Storage.TOO_LARGE);
        assertThat(codes.getOrCreateItemCode(fresh("big"))).isNull();
        assertThat(store.inserts()).isZero();
    }

    @Test
    void aRefusedLargeItemDoesNotUseTheBudget() {
        cap.set(50);
        items.claimRegistration(player.getUniqueId(), fresh("big"));
        items.claimRegistration(player.getUniqueId(), fresh("big2"));
        cap.set(0);

        assertThat(items.claimRegistration(player.getUniqueId(), fresh("ok"))).isEmpty();
    }

    @Test
    void aCodeAlreadyStoredStaysUsableWhenTheCapIsSetBelowIt() {
        ItemStack sword = fresh("stored-before-cap");
        String code = codes.getOrCreateItemCode(sword);
        cap.set(50);

        assertThat(codes.storageOf(sword)).isEqualTo(ItemCodeService.Storage.STORED);
        assertThat(codes.getOrCreateItemCode(sword)).isEqualTo(code);
        assertThat(codes.getFromCode(code)).isNotNull();
        assertThat(items.claimRegistration(player.getUniqueId(), sword)).isEmpty();
        assertThat(store.inserts()).isEqualTo(1);
    }

    @Test
    void aCapAtTheStoredLengthAdmitsTheItemAndOneBelowRefusesIt() {
        ItemStack sword = fresh("edge");
        int length = lengthOf(sword);

        cap.set(length);
        assertThat(codes.storageOf(sword)).isEqualTo(ItemCodeService.Storage.NEW);
        cap.set(length - 1);
        assertThat(codes.storageOf(sword)).isEqualTo(ItemCodeService.Storage.TOO_LARGE);
    }

    private int lengthOf(ItemStack sword) {
        InMemoryItemCodeMapper scratch = new InMemoryItemCodeMapper();
        new ItemCodeServiceImpl(scratch, new MaterialServiceImpl(TestConfigs.defaults()), dataDir.toFile())
                .getOrCreateItemCode(sword);
        return scratch.findBlobById(1).length();
    }

    @Test
    void theDefaultCapIs131072StoredCharacters_andAppliesOnlyToNewCodes() {
        ChestShopConfiguration config = TestConfigs.defaults();
        assertThat(config.getItemRegistrationMaxCodeLength()).isEqualTo(131_072);
        InMemoryItemCodeMapper own = new InMemoryItemCodeMapper();
        ItemCodeServiceImpl byConfig =
                new ItemCodeServiceImpl(own, new MaterialServiceImpl(config), dataDir.toFile(), config);

        ItemStack large = fresh("x");
        large.editMeta(meta -> meta.setLore(java.util.List.of("y".repeat(120_000), "z".repeat(120_000))));
        ItemStack small = fresh("small");

        assertThat(byConfig.storageOf(large)).isEqualTo(ItemCodeService.Storage.TOO_LARGE);
        assertThat(byConfig.getOrCreateItemCode(large)).isNull();
        assertThat(byConfig.storageOf(small)).isEqualTo(ItemCodeService.Storage.NEW);
        assertThat(own.inserts()).isZero();
    }

    @Test
    void theCapDoesNotApplyToAnItemWithNoCustomData() {
        cap.set(1);

        assertThat(items.claimRegistration(player.getUniqueId(), new ItemStack(Material.AIR)))
                .isEmpty();
    }

    // ---- shop creation ----------------------------------------------------------------

    private record Creation(ShopServiceImpl service, Sign sign, Inventory inventory, AdminBypassService adminBypass) {}

    private Creation creation(ItemStack stockedItem) {
        return creation(stockedItem, items);
    }

    private Creation creation(ItemStack stockedItem, ItemService itemService) {
        ChestShopConfiguration config = TestConfigs.defaults();
        AccountService accounts = mock(AccountService.class);
        ProtectionService protection = mock(ProtectionService.class);
        AdminBypassService adminBypass = mock(AdminBypassService.class);
        ShopBlockService shopBlockService = mock(ShopBlockService.class);
        EconomyService economy = mock(EconomyService.class);
        World world = server.addSimpleWorld("creation");
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -2; cz <= 2; cz++) {
                world.loadChunk(cx, cz);
            }
        }
        Block signBlock = world.getBlockAt(0, 64, 0);
        signBlock.setType(Material.OAK_SIGN);
        Sign sign = (Sign) signBlock.getState();
        Block chestBlock = world.getBlockAt(0, 63, 0);
        chestBlock.setType(Material.CHEST);
        Container container = mock(Container.class);
        when(container.getBlock()).thenReturn(chestBlock);
        when(container.getLocation()).thenReturn(chestBlock.getLocation());
        Inventory inventory = server.createInventory(null, 27);
        inventory.addItem(stockedItem);
        when(container.getInventory()).thenReturn(inventory);
        when(shopBlockService.findConnectedContainer(any(Block.class))).thenReturn(container);
        when(shopBlockService.findConnectedContainer(any(Sign.class))).thenReturn(container);
        when(protection.canAccess(any(Player.class), any(Block.class))).thenReturn(true);
        when(protection.canPlaceSign(any(Player.class), any(Sign.class))).thenReturn(true);
        when(protection.canBuild(any(Player.class), any(), any(Location.class))).thenReturn(true);
        when(accounts.canUseName(any(Player.class), anyString(), eq("Registrar")))
                .thenReturn(true);
        when(accounts.resolveAccount("Registrar"))
                .thenReturn(new Account("Registrar", "Registrar", player.getUniqueId()));
        when(economy.hasFunds(any(UUID.class), any())).thenReturn(true);
        ShopServiceImpl service = new ShopServiceImpl(
                accounts,
                economy,
                itemService,
                protection,
                mock(StockCounterService.class),
                message,
                mock(MarketSyncService.class),
                config,
                new SignService(config),
                shopBlockService,
                adminBypass,
                codes);
        return new Creation(service, sign, inventory, adminBypass);
    }

    private static final String[] AUTOFILL_LINES = {"Registrar", "1", "B 5", "?"};

    private void allowCreation(Creation creation) {
        when(creation.adminBypass().has(any(Player.class), anyString())).thenReturn(true);
    }

    @Test
    void aShopRefusedForPermissionStoresNoCode() {
        Creation creation = creation(fresh("stocked"));

        ShopCreation result = creation.service().create(player, creation.sign(), AUTOFILL_LINES);

        assertThat(result.getOutcome()).isEqualTo(CreationOutcome.NO_PERMISSION);
        assertThat(store.inserts()).isZero();
    }

    @Test
    void aShopRefusedForAnInvalidPriceStoresNoCode() {
        Creation creation = creation(fresh("stocked"));
        allowCreation(creation);

        ShopCreation result =
                creation.service().create(player, creation.sign(), new String[] {"Registrar", "1", "B1Z", "?"});

        assertThat(result.isCancelled()).isTrue();
        assertThat(store.inserts()).isZero();
    }

    @Test
    void anAcceptedShopStoresTheCodeAndWritesItOnTheSign() {
        ItemStack stocked = fresh("stocked");
        Creation creation = creation(stocked);
        allowCreation(creation);

        ShopCreation result = creation.service().create(player, creation.sign(), AUTOFILL_LINES);

        assertThat(result.getOutcome()).isEqualTo(CreationOutcome.SHOP_CREATED_SUCCESSFULLY);
        assertThat(store.inserts()).isEqualTo(1);
        assertThat(SignService.getItem(result.getSignLines()))
                .isEqualTo("Diamond Sword#" + codes.findItemCode(stocked));
    }

    @Test
    void aShopIsRefusedWithTheLimitOutcome_andStoresNothing_whenTheBudgetIsUsed() {
        Creation creation = creation(fresh("stocked"));
        allowCreation(creation);
        items.claimRegistration(player.getUniqueId(), fresh("x"));
        items.claimRegistration(player.getUniqueId(), fresh("y"));

        ShopCreation result = creation.service().create(player, creation.sign(), AUTOFILL_LINES);

        assertThat(result.getOutcome()).isEqualTo(CreationOutcome.ITEM_REGISTRATION_LIMIT);
        assertThat(store.inserts()).isZero();
        verify(message).send(player, "chestshop.ITEM_REGISTRATION_LIMIT");
    }

    @Test
    void aShopForAnItemOverTheCapIsRefused_andStoresNothing() {
        cap.set(50);
        Creation creation = creation(fresh("stocked"));
        allowCreation(creation);

        ShopCreation result = creation.service().create(player, creation.sign(), AUTOFILL_LINES);

        assertThat(result.getOutcome()).isEqualTo(CreationOutcome.ITEM_TOO_LARGE);
        assertThat(store.inserts()).isZero();
        verify(message).send(player, "chestshop.ITEM_TOO_LARGE");
    }

    @Test
    void aShopWhoseCodeCannotBeStoredAfterTheChecksIsRefusedAsAnInvalidItem() {
        // The cap is raised after the checks, so registering the name throws IllegalArgumentException.
        ItemService raising = org.mockito.Mockito.spy(items);
        org.mockito.Mockito.doAnswer(invocation -> {
                    cap.set(50);
                    return java.util.Optional.empty();
                })
                .when(raising)
                .claimRegistration(any(), any());
        Creation creation = creation(fresh("stocked"), raising);
        allowCreation(creation);

        ShopCreation result = creation.service().create(player, creation.sign(), AUTOFILL_LINES);

        assertThat(result.getOutcome()).isEqualTo(CreationOutcome.INVALID_ITEM);
        assertThat(store.inserts()).isZero();
    }

    @Test
    void aNewCustomItemVariantWithALongIdIsAcceptedAndGetsItsStoredName() {
        resolverNaming("a_very_long_custom_item_identifier_that_cannot_fit_on_a_sign", fresh("base"));
        Creation creation = creation(fresh("variant"));
        allowCreation(creation);

        ShopCreation result = creation.service().create(player, creation.sign(), AUTOFILL_LINES);

        assertThat(result.getOutcome()).isEqualTo(CreationOutcome.SHOP_CREATED_SUCCESSFULLY);
        assertThat(store.inserts()).isEqualTo(1);
        assertThat(SignService.getItem(result.getSignLines())).endsWith("#1");
    }

    @Test
    void aPotionShopRefusedForPermissionStoresNoCode() {
        ItemStack potion = new ItemStack(Material.POTION);
        potion.editMeta(meta ->
                ((org.bukkit.inventory.meta.PotionMeta) meta).setBasePotionType(org.bukkit.potion.PotionType.HEALING));
        Creation creation = creation(potion);

        ShopCreation result = creation.service().create(player, creation.sign(), AUTOFILL_LINES);

        assertThat(result.getOutcome()).isEqualTo(CreationOutcome.NO_PERMISSION);
        assertThat(store.inserts()).isZero();
    }

    @Test
    void aShopWhoseStoredNameIsWiderThanTheSignIsRefusedAsAnInvalidItem() {
        ItemService wide = org.mockito.Mockito.spy(items);
        org.mockito.Mockito.doReturn("W".repeat(40)).when(wide).registerSignName(any());
        Creation creation = creation(fresh("stocked"), wide);
        allowCreation(creation);

        ShopCreation result = creation.service().create(player, creation.sign(), AUTOFILL_LINES);

        assertThat(result.getOutcome()).isEqualTo(CreationOutcome.INVALID_ITEM);
    }

    @Test
    void aShopForAnItemWithAStoredCodeCostsNoBudget() {
        ItemStack stocked = fresh("stocked");
        codes.getOrCreateItemCode(stocked);
        items.claimRegistration(player.getUniqueId(), fresh("x"));
        items.claimRegistration(player.getUniqueId(), fresh("y"));
        Creation creation = creation(stocked);
        allowCreation(creation);

        ShopCreation result = creation.service().create(player, creation.sign(), AUTOFILL_LINES);

        assertThat(result.getOutcome()).isEqualTo(CreationOutcome.SHOP_CREATED_SUCCESSFULLY);
        assertThat(store.inserts()).isEqualTo(1);
    }

    // ---- /iteminfo and the ? fill -------------------------------------------------------

    @Test
    void itemInfoRefusesWithAMessage_andStoresNothing_whenTheBudgetIsUsed() {
        items.claimRegistration(player.getUniqueId(), fresh("x"));
        items.claimRegistration(player.getUniqueId(), fresh("y"));
        player.getInventory().setItemInMainHand(fresh("held"));

        new ItemInfoCommand(mock(InfoService.class), items, message).heldItem(player);

        verify(message).send(player, "chestshop.ITEM_REGISTRATION_LIMIT");
        assertThat(store.inserts()).isZero();
    }

    @Test
    void itemInfoRefusesWithAMessage_andStoresNothing_forAnItemOverTheCap() {
        cap.set(50);
        player.getInventory().setItemInMainHand(fresh("held"));
        InfoService info = mock(InfoService.class);

        new ItemInfoCommand(info, items, message).heldItem(player);

        verify(message).send(player, "chestshop.ITEM_TOO_LARGE");
        verify(info, never()).sendItemName(any(), any(), anyString());
        assertThat(store.inserts()).isZero();
    }

    @Test
    void theQuestionMarkFillRefusesWithAMessage_andLeavesTheSignAlone_whenTheBudgetIsUsed() {
        items.claimRegistration(player.getUniqueId(), fresh("x"));
        items.claimRegistration(player.getUniqueId(), fresh("y"));
        World world = server.addSimpleWorld("fill");
        Block block = world.getBlockAt(2, 5, 2);
        world.loadChunk(0, 0);
        block.setType(Material.OAK_SIGN);
        Sign sign = (Sign) block.getState();
        sign.getSide(Side.FRONT).line(3, net.kyori.adventure.text.Component.text("?"));
        sign.update();
        ItemStack held = fresh("held");
        player.getInventory().setItemInMainHand(held);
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

        listener.onInteract(new PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, held, block, BlockFace.NORTH));

        verify(message).send(player, "chestshop.ITEM_REGISTRATION_LIMIT");
        assertThat(store.inserts()).isZero();
        assertThat(SignService.getItem((Sign) block.getState())).isEqualTo("?");
    }
}
