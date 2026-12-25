package io.paradaux.chestshop.services.impl;

import static io.paradaux.chestshop.model.Transaction.TransactionType.BUY;
import static io.paradaux.chestshop.model.Transaction.TransactionType.SELL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.EconomyService.SettleResult;
import io.paradaux.chestshop.services.GoodsTransfer;
import io.paradaux.chestshop.services.GoodsTransfer.Placement;
import io.paradaux.chestshop.services.InventoryService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.impl.TradeRecoveryService.Owed;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * Real end-to-end goods movement on a live MockBukkit server: {@link GoodsTransfer} over the real
 * {@link InventoryServiceImpl}/{@link MaterialServiceImpl}, so items actually move between real
 * inventories and the atomic snapshot/restore is exercised for real.
 */
class GoodsTransferTest extends ServerTest {

    private ChestShopConfiguration config;
    private GoodsTransfer transfer;
    private TradeRecoveryService recovery;
    private ShopBlockService shopBlocks;

    @BeforeEach
    void wire() {
        config = TestConfigs.defaults();
        MaterialServiceImpl material = new MaterialServiceImpl(config);
        InventoryServiceImpl inv = new InventoryServiceImpl(config, material);
        recovery = Mockito.mock(TradeRecoveryService.class);
        shopBlocks = Mockito.mock(ShopBlockService.class);
        transfer = new GoodsTransferImpl(inv, config, recovery, shopBlocks);
    }

    private static int count(Inventory inv, Material m) {
        int n = 0;
        for (ItemStack s : inv.getContents()) {
            if (s != null && s.getType() == m) {
                n += s.getAmount();
            }
        }
        return n;
    }

    // ── take: out of the source only, all or nothing ───────────────────────────────────────────

    @Test
    void take_buy_removesTheStockFromTheShopOnlyAndHoldsIt() {
        Inventory owner = chestWith(27, item(Material.DIAMOND, 32));
        Inventory client = chest(27);
        Transaction event = txn(BUY, false, owner, client, item(Material.DIAMOND, 20));

        ItemStack[] held = transfer.take(event);

        assertThat(held).isNotNull();
        assertThat(total(held, Material.DIAMOND)).isEqualTo(20);
        assertThat(count(owner, Material.DIAMOND)).isEqualTo(12);
        assertThat(count(client, Material.DIAMOND)).isZero(); // nothing reaches the destination yet
    }

    @Test
    void take_sell_removesTheStockFromTheClientOnly() {
        Inventory owner = chest(27);
        Inventory client = chestWith(27, item(Material.DIAMOND, 10));
        Transaction event = txn(SELL, false, owner, client, item(Material.DIAMOND, 4));

        ItemStack[] held = transfer.take(event);

        assertThat(total(held, Material.DIAMOND)).isEqualTo(4);
        assertThat(count(client, Material.DIAMOND)).isEqualTo(6);
        assertThat(count(owner, Material.DIAMOND)).isZero();
    }

    @Test
    void take_holdsTheStacksThatWereActuallyRemoved_metadataIncluded() {
        ItemStack named = item(Material.DIAMOND, 5);
        named.editMeta(meta -> meta.displayName(net.kyori.adventure.text.Component.text("Gem")));
        Inventory owner = chestWith(27, named.clone());
        Transaction event = txn(BUY, false, owner, chest(27), named.clone());

        ItemStack[] held = transfer.take(event);

        assertThat(held).hasSize(1);
        assertThat(held[0].isSimilar(named)).isTrue();
        assertThat(held[0].getAmount()).isEqualTo(5);
    }

    @Test
    void take_restoresTheSourceAndReturnsNull_whenItLacksTheStock() {
        Inventory owner = chestWith(27, item(Material.DIAMOND, 3));
        Transaction event = txn(BUY, false, owner, chest(27), item(Material.DIAMOND, 8));

        assertThat(transfer.take(event)).isNull();

        assertThat(count(owner, Material.DIAMOND)).isEqualTo(3);
    }

    @Test
    void take_unlimitedBuy_makesTheStockWithoutTouchingAnyContainer() {
        Inventory client = chest(27);
        Transaction event = txn(BUY, true, null, client, item(Material.DIAMOND, 10));

        ItemStack[] held = transfer.take(event);

        assertThat(total(held, Material.DIAMOND)).isEqualTo(10);
        assertThat(count(client, Material.DIAMOND)).isZero();
    }

    @Test
    void take_unlimitedSell_removesTheStockFromTheClient() {
        Inventory client = chestWith(27, item(Material.DIAMOND, 10));
        Transaction event = txn(SELL, true, null, client, item(Material.DIAMOND, 4));

        assertThat(total(transfer.take(event), Material.DIAMOND)).isEqualTo(4);
        assertThat(count(client, Material.DIAMOND)).isEqualTo(6);
    }

    @Test
    void take_unlimitedSell_restoresTheClientAndReturnsNull_whenItLacksTheStock() {
        Inventory client = chestWith(27, item(Material.DIAMOND, 1));
        Transaction event = txn(SELL, true, null, client, item(Material.DIAMOND, 4));

        assertThat(transfer.take(event)).isNull();
        assertThat(count(client, Material.DIAMOND)).isEqualTo(1);
    }

    @Test
    void take_restoresTheSourceAndRethrows_whenTheRemovalFails() {
        ItemStack[] contents = {item(Material.DIAMOND, 8)};
        Inventory owner = Mockito.mock(Inventory.class);
        when(owner.getContents()).thenReturn(contents);
        when(owner.removeItem(Mockito.any())).thenThrow(new IllegalStateException("boom"));
        Transaction event = txn(BUY, false, owner, chest(27), item(Material.DIAMOND, 8));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> transfer.take(event))
                .isInstanceOf(IllegalStateException.class);

        Mockito.verify(owner).setContents(Mockito.any(ItemStack[].class));
    }

    @Test
    void take_usesStackTo64Configuration_withoutChangingWhatIsHeld() {
        TestConfigs.with(config, "stackTo64", true);
        Inventory owner = chestWith(27, item(Material.DIAMOND, 32));
        Transaction event = txn(BUY, false, owner, chest(27), item(Material.DIAMOND, 32));

        assertThat(total(transfer.take(event), Material.DIAMOND)).isEqualTo(32);
    }

    // ── deliver: the money settled ─────────────────────────────────────────────────────────────

    @Test
    void deliver_buy_putsTheGoodsInTheClient() {
        Inventory client = chest(27);
        Transaction event = txn(BUY, false, chest(27), client, item(Material.DIAMOND, 8));

        Placement placement = transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 8)});

        assertThat(placement).isEqualTo(Placement.COMPLETE);
        assertThat(count(client, Material.DIAMOND)).isEqualTo(8);
        Mockito.verifyNoInteractions(recovery);
    }

    @Test
    void deliver_sell_putsTheGoodsInTheShopContainer() {
        Inventory owner = chest(27);
        Transaction event = txn(SELL, false, owner, chest(27), item(Material.DIAMOND, 8));

        Placement placement = transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 8)});

        assertThat(placement).isEqualTo(Placement.COMPLETE);
        assertThat(count(owner, Material.DIAMOND)).isEqualTo(8);
    }

    @Test
    void deliver_unlimitedSell_keepsNothingAndRecordsNothing() {
        Transaction event = txn(SELL, true, null, chest(27), item(Material.DIAMOND, 8));

        assertThat(transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 8)}))
                .isEqualTo(Placement.COMPLETE);
        Mockito.verifyNoInteractions(recovery);
    }

    @Test
    void deliver_buy_placesWhatFitsAndDropsTheRestAtAnOnlineClient() {
        Inventory client = server.createInventory(null, 9);
        for (int i = 0; i < 8; i++) {
            client.setItem(i, item(Material.STONE, 64));
        }
        org.mockbukkit.mockbukkit.entity.PlayerMock buyer = server.addPlayer("Dropped");
        buyer.teleport(new org.bukkit.Location(server.addSimpleWorld("drops"), 4, 70, 4));
        Transaction event = txn(BUY, false, chest(27), client, item(Material.DIAMOND, 100));
        when(event.getClient()).thenReturn(buyer);

        Placement placement = transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 100)});

        assertThat(count(client, Material.DIAMOND)).isEqualTo(64); // one free slot
        assertThat(placement).isEqualTo(new Placement(36, 0));
        int onTheGround = buyer.getWorld().getEntitiesByClass(org.bukkit.entity.Item.class).stream()
                .mapToInt(dropped -> dropped.getItemStack().getAmount())
                .sum();
        assertThat(onTheGround).isEqualTo(36);
        Mockito.verifyNoInteractions(recovery);
    }

    @Test
    void deliver_buy_toAnOfflineClientRecordsEveryItemForThem() {
        Inventory client = chest(27);
        org.bukkit.entity.Player gone = Mockito.mock(org.bukkit.entity.Player.class);
        when(gone.isOnline()).thenReturn(false);
        Transaction event = txn(BUY, false, chest(27), client, item(Material.DIAMOND, 5));
        when(event.getClient()).thenReturn(gone);

        Placement placement = transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 5)});

        assertThat(placement).isEqualTo(new Placement(0, 5));
        assertThat(count(client, Material.DIAMOND)).isZero(); // their saved inventory is not touched
        ArgumentCaptor<ItemStack[]> items = ArgumentCaptor.forClass(ItemStack[].class);
        Mockito.verify(recovery)
                .recordOutstanding(
                        Mockito.eq(event),
                        Mockito.eq(TradeRecoveryService.REASON_NOT_DELIVERED),
                        Mockito.eq(SettleResult.SETTLED),
                        Mockito.eq(Owed.CLIENT),
                        items.capture(),
                        Mockito.isNull());
        assertThat(total(items.getValue(), Material.DIAMOND)).isEqualTo(5);
    }

    @Test
    void deliver_sell_toAFullContainerRecordsTheRemainderForTheShopOwner() {
        Inventory owner = server.createInventory(null, 9);
        for (int i = 0; i < 8; i++) {
            owner.setItem(i, item(Material.STONE, 64));
        }
        Transaction event = txn(SELL, false, owner, chest(27), item(Material.DIAMOND, 100));

        Placement placement = transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 100)});

        assertThat(count(owner, Material.DIAMOND)).isEqualTo(64);
        assertThat(placement).isEqualTo(new Placement(0, 36));
        ArgumentCaptor<ItemStack[]> items = ArgumentCaptor.forClass(ItemStack[].class);
        Mockito.verify(recovery)
                .recordOutstanding(
                        Mockito.eq(event),
                        Mockito.eq(TradeRecoveryService.REASON_NOT_DELIVERED),
                        Mockito.eq(SettleResult.SETTLED),
                        Mockito.eq(Owed.SHOP_OWNER),
                        items.capture(),
                        Mockito.isNull());
        assertThat(total(items.getValue(), Material.DIAMOND)).isEqualTo(36);
    }

    @Test
    void deliver_sell_toAContainerThatIsNoLongerTheShopsRecordsEverything() {
        Inventory owner = chest(27);
        org.bukkit.block.Sign sign = Mockito.mock(org.bukkit.block.Sign.class);
        Transaction event = txn(SELL, false, owner, chest(27), item(Material.DIAMOND, 7));
        when(event.getSign()).thenReturn(sign);
        when(shopBlocks.liveContainer(sign)).thenReturn(null);

        Placement placement = transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 7)});

        assertThat(placement).isEqualTo(new Placement(0, 7));
        assertThat(count(owner, Material.DIAMOND)).isZero();
    }

    @Test
    void deliver_sell_toADifferentContainerThanTheTradeStartedWithRecordsEverything() {
        Inventory owner = chest(27);
        org.bukkit.block.Sign sign = Mockito.mock(org.bukkit.block.Sign.class);
        org.bukkit.block.Container other = Mockito.mock(org.bukkit.block.Container.class);
        Inventory otherInventory = chest(27);
        when(other.getInventory()).thenReturn(otherInventory);
        when(shopBlocks.liveContainer(sign)).thenReturn(other);
        Transaction event = txn(SELL, false, owner, chest(27), item(Material.DIAMOND, 7));
        when(event.getSign()).thenReturn(sign);

        assertThat(transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 7)}))
                .isEqualTo(new Placement(0, 7));
        assertThat(count(otherInventory, Material.DIAMOND)).isZero();
    }

    @Test
    void deliver_recordsEverythingWhenPlacementThrows() {
        Inventory owner = Mockito.mock(Inventory.class);
        RuntimeException failure = new IllegalStateException("inventory unavailable");
        when(owner.addItem(Mockito.any())).thenThrow(failure);
        Transaction event = txn(SELL, false, owner, chest(27), item(Material.DIAMOND, 5));

        Placement placement = transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 5)});

        assertThat(placement).isEqualTo(new Placement(0, 5));
        Mockito.verify(recovery)
                .recordOutstanding(
                        Mockito.eq(event),
                        Mockito.anyString(),
                        Mockito.any(),
                        Mockito.eq(Owed.SHOP_OWNER),
                        Mockito.any(),
                        Mockito.eq(failure));
    }

    @Test
    void deliver_usesStackTo64_whenConfigured() {
        TestConfigs.with(config, "stackTo64", true);
        Inventory client = chest(27);
        Transaction event = txn(BUY, false, chest(27), client, item(Material.DIAMOND, 10));

        assertThat(transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 10)}))
                .isEqualTo(Placement.COMPLETE);
        assertThat(count(client, Material.DIAMOND)).isEqualTo(10);
    }

    @Test
    void deliver_sell_withNoShopContainerRecordsEverything() {
        Transaction event = txn(SELL, false, null, chest(27), item(Material.DIAMOND, 3));

        assertThat(transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 3)}))
                .isEqualTo(new Placement(0, 3));
    }

    @Test
    void deliver_sell_whenTheContainerCannotBeReadRecordsEverything() {
        org.bukkit.block.Sign sign = Mockito.mock(org.bukkit.block.Sign.class);
        when(shopBlocks.liveContainer(sign)).thenThrow(new IllegalStateException("chunk unloaded"));
        Transaction event = txn(SELL, false, chest(27), chest(27), item(Material.DIAMOND, 3));
        when(event.getSign()).thenReturn(sign);

        assertThat(transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 3)}))
                .isEqualTo(new Placement(0, 3));
    }

    @Test
    void deliver_buy_recordsTheRemainderWhenItCannotBeDroppedAtTheClientEither() {
        org.mockbukkit.mockbukkit.entity.PlayerMock buyer = server.addPlayer("NoDrop");
        var world = Mockito.mock(org.mockbukkit.mockbukkit.world.WorldMock.class);
        when(world.dropItemNaturally(Mockito.any(), Mockito.any())).thenThrow(new IllegalStateException("no world"));
        buyer.setLocation(new org.bukkit.Location(world, 4, 70, 4));
        Inventory full = server.createInventory(null, 9);
        for (int i = 0; i < 9; i++) {
            full.setItem(i, item(Material.STONE, 64));
        }
        Transaction event = txn(BUY, false, chest(27), full, item(Material.DIAMOND, 4));
        when(event.getClient()).thenReturn(buyer);

        assertThat(transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 4)}))
                .isEqualTo(new Placement(0, 4));
        Mockito.verify(recovery)
                .recordOutstanding(
                        Mockito.eq(event),
                        Mockito.eq(TradeRecoveryService.REASON_NOT_DELIVERED),
                        Mockito.eq(SettleResult.SETTLED),
                        Mockito.eq(Owed.CLIENT),
                        Mockito.any(),
                        Mockito.any(IllegalStateException.class));
    }

    @Test
    void deliver_buy_recordsOnlyWhatWasNotDropped_whenDroppingFailsPartWay() {
        org.mockbukkit.mockbukkit.entity.PlayerMock buyer = server.addPlayer("HalfDrop");
        var world = Mockito.mock(org.mockbukkit.mockbukkit.world.WorldMock.class);
        RuntimeException failure = new IllegalStateException("chunk unloaded");
        when(world.dropItemNaturally(Mockito.any(), Mockito.any()))
                .thenReturn(null) // the first stack lands
                .thenThrow(failure);
        buyer.setLocation(new org.bukkit.Location(world, 4, 70, 4));
        Inventory full = server.createInventory(null, 9);
        for (int i = 0; i < 9; i++) {
            full.setItem(i, item(Material.STONE, 64));
        }
        Transaction event = txn(BUY, false, chest(27), full, item(Material.DIAMOND, 100));
        when(event.getClient()).thenReturn(buyer);

        // 100 diamonds drop as a stack of 64 and one of 36; the second drop fails.
        assertThat(transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 100)}))
                .isEqualTo(new Placement(64, 36));
        ArgumentCaptor<ItemStack[]> items = ArgumentCaptor.forClass(ItemStack[].class);
        Mockito.verify(recovery)
                .recordOutstanding(
                        Mockito.eq(event),
                        Mockito.eq(TradeRecoveryService.REASON_NOT_DELIVERED),
                        Mockito.eq(SettleResult.SETTLED),
                        Mockito.eq(Owed.CLIENT),
                        items.capture(),
                        Mockito.eq(failure));
        assertThat(total(items.getValue(), Material.DIAMOND)).isEqualTo(36);
    }

    @Test
    void deliver_recordsOnlyWhatDidNotGoIn_whenPlacementFailsPartWay() {
        Inventory owner = chest(27);
        RuntimeException failure = new IllegalStateException("container unloaded");
        // An add that puts three of the five in and then fails.
        InventoryService inventories = Mockito.mock(InventoryService.class);
        when(inventories.getAmount(Mockito.any(), Mockito.eq(owner)))
                .thenAnswer(call -> count(owner, Material.DIAMOND));
        Mockito.doAnswer(call -> {
                    owner.addItem(item(Material.DIAMOND, 3));
                    throw failure;
                })
                .when(inventories)
                .add(Mockito.any(), Mockito.eq(owner));
        GoodsTransfer partial = new GoodsTransferImpl(inventories, config, recovery, shopBlocks);
        Transaction event = txn(SELL, false, owner, chest(27), item(Material.DIAMOND, 5));

        assertThat(partial.deliver(event, new ItemStack[] {item(Material.DIAMOND, 5)}))
                .isEqualTo(new Placement(0, 2));
        assertThat(count(owner, Material.DIAMOND)).isEqualTo(3);
        ArgumentCaptor<ItemStack[]> items = ArgumentCaptor.forClass(ItemStack[].class);
        Mockito.verify(recovery)
                .recordOutstanding(
                        Mockito.eq(event),
                        Mockito.eq(TradeRecoveryService.REASON_NOT_DELIVERED),
                        Mockito.eq(SettleResult.SETTLED),
                        Mockito.eq(Owed.SHOP_OWNER),
                        items.capture(),
                        Mockito.eq(failure));
        assertThat(total(items.getValue(), Material.DIAMOND)).isEqualTo(2);
    }

    // ── the client's side is the inventory they hold now ─────────────────────────────

    /** {@code old} leaves and comes back: the server then has another Player for them, holding another inventory. */
    private org.mockbukkit.mockbukkit.entity.PlayerMock rejoin(org.mockbukkit.mockbukkit.entity.PlayerMock old) {
        old.disconnect();
        var again = new org.mockbukkit.mockbukkit.entity.PlayerMock(server, old.getName(), old.getUniqueId());
        server.addPlayer(again);
        return again;
    }

    @Test
    void deliver_buy_putsTheGoodsInTheInventoryThePlayerHoldsNow() {
        org.mockbukkit.mockbukkit.entity.PlayerMock clicked = server.addPlayer("Rejoiner");
        Transaction event = txn(BUY, false, chest(27), clicked.getInventory(), item(Material.DIAMOND, 5));
        when(event.getClient()).thenReturn(clicked);
        var again = rejoin(clicked);

        assertThat(transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 5)}))
                .isEqualTo(Placement.COMPLETE);

        assertThat(count(again.getInventory(), Material.DIAMOND)).isEqualTo(5);
        assertThat(count(clicked.getInventory(), Material.DIAMOND)).isZero();
        Mockito.verifyNoInteractions(recovery);
    }

    @Test
    void giveBack_sell_putsTheGoodsInTheInventoryThePlayerHoldsNow() {
        org.mockbukkit.mockbukkit.entity.PlayerMock clicked = server.addPlayer("ReturningSeller");
        Transaction event = txn(SELL, false, chest(27), clicked.getInventory(), item(Material.DIAMOND, 5));
        when(event.getClient()).thenReturn(clicked);
        var again = rejoin(clicked);

        assertThat(transfer.giveBack(event, new ItemStack[] {item(Material.DIAMOND, 5)}))
                .isEqualTo(Placement.COMPLETE);

        assertThat(count(again.getInventory(), Material.DIAMOND)).isEqualTo(5);
        assertThat(count(clicked.getInventory(), Material.DIAMOND)).isZero();
    }

    @Test
    void take_sell_takesFromTheInventoryThePlayerHoldsNow() {
        org.mockbukkit.mockbukkit.entity.PlayerMock clicked = server.addPlayer("SellerNow");
        clicked.getInventory().addItem(item(Material.DIAMOND, 10));
        Transaction event = txn(SELL, false, chest(27), clicked.getInventory(), item(Material.DIAMOND, 4));
        when(event.getClient()).thenReturn(clicked);
        var again = rejoin(clicked);
        again.getInventory().addItem(item(Material.DIAMOND, 10));

        ItemStack[] held = transfer.take(event);

        assertThat(total(held, Material.DIAMOND)).isEqualTo(4);
        assertThat(count(again.getInventory(), Material.DIAMOND)).isEqualTo(6);
        assertThat(count(clicked.getInventory(), Material.DIAMOND)).isEqualTo(10);
    }

    @Test
    void take_sell_fromAClientWhoLeftTakesNothing() {
        org.mockbukkit.mockbukkit.entity.PlayerMock clicked = server.addPlayer("SellerGone");
        clicked.getInventory().addItem(item(Material.DIAMOND, 10));
        Transaction event = txn(SELL, false, chest(27), clicked.getInventory(), item(Material.DIAMOND, 4));
        when(event.getClient()).thenReturn(clicked);
        clicked.disconnect();

        assertThat(transfer.take(event)).isNull();

        assertThat(count(clicked.getInventory(), Material.DIAMOND)).isEqualTo(10);
    }

    // ── a client who is dead cannot hold goods ─────────────────────────────────────────────────

    private org.mockbukkit.mockbukkit.entity.PlayerMock dead(String name) {
        org.mockbukkit.mockbukkit.entity.PlayerMock player = server.addPlayer(name);
        player.setHealth(0);
        assertThat(player.isDead()).isTrue();
        assertThat(player.isOnline()).isTrue();
        return player;
    }

    @Test
    void deliver_buy_toAClientWhoIsDeadRecordsEveryItemForThem() {
        org.mockbukkit.mockbukkit.entity.PlayerMock buyer = dead("DeadBuyer");
        Transaction event = txn(BUY, false, chest(27), buyer.getInventory(), item(Material.DIAMOND, 5));
        when(event.getClient()).thenReturn(buyer);

        Placement placement = transfer.deliver(event, new ItemStack[] {item(Material.DIAMOND, 5)});

        assertThat(placement).isEqualTo(new Placement(0, 5)); // nothing is dropped where they died
        assertThat(count(buyer.getInventory(), Material.DIAMOND)).isZero();
        ArgumentCaptor<ItemStack[]> items = ArgumentCaptor.forClass(ItemStack[].class);
        Mockito.verify(recovery)
                .recordOutstanding(
                        Mockito.eq(event),
                        Mockito.eq(TradeRecoveryService.REASON_NOT_DELIVERED),
                        Mockito.eq(SettleResult.SETTLED),
                        Mockito.eq(Owed.CLIENT),
                        items.capture(),
                        Mockito.isNull());
        assertThat(total(items.getValue(), Material.DIAMOND)).isEqualTo(5);
    }

    @Test
    void giveBack_sell_toAClientWhoIsDeadRecordsEverythingForThem() {
        org.mockbukkit.mockbukkit.entity.PlayerMock seller = dead("DeadSeller");
        Transaction event = txn(SELL, false, chest(27), seller.getInventory(), item(Material.DIAMOND, 5));
        when(event.getClient()).thenReturn(seller);

        assertThat(transfer.giveBack(event, new ItemStack[] {item(Material.DIAMOND, 5)}))
                .isEqualTo(new Placement(0, 5));

        assertThat(count(seller.getInventory(), Material.DIAMOND)).isZero();
        Mockito.verify(recovery)
                .recordOutstanding(
                        Mockito.eq(event),
                        Mockito.eq(TradeRecoveryService.REASON_NOT_RETURNED),
                        Mockito.eq(SettleResult.REFUSED),
                        Mockito.eq(Owed.CLIENT),
                        Mockito.any(),
                        Mockito.isNull());
    }

    @Test
    void take_sell_fromAClientWhoIsDeadTakesNothing() {
        org.mockbukkit.mockbukkit.entity.PlayerMock seller = dead("DeadTaker");
        // Whatever the dead player's inventory still shows is not taken.
        seller.getInventory().addItem(item(Material.DIAMOND, 10));
        Transaction event = txn(SELL, false, chest(27), seller.getInventory(), item(Material.DIAMOND, 4));
        when(event.getClient()).thenReturn(seller);

        assertThat(transfer.take(event)).isNull();

        assertThat(count(seller.getInventory(), Material.DIAMOND)).isEqualTo(10);
    }

    @Test
    void take_restoresTheSourceAndRethrows_whenTheRemovalFailsWithAnError() {
        ItemStack[] contents = {item(Material.DIAMOND, 8)};
        Inventory owner = Mockito.mock(Inventory.class);
        when(owner.getContents()).thenReturn(contents);
        when(owner.removeItem(Mockito.any())).thenThrow(new StackOverflowError("boom"));
        Transaction event = txn(BUY, false, owner, chest(27), item(Material.DIAMOND, 8));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> transfer.take(event))
                .isInstanceOf(StackOverflowError.class);

        Mockito.verify(owner).setContents(Mockito.any(ItemStack[].class));
    }

    // ── giveBack: the money was refused ────────────────────────────────────────────────────────

    @Test
    void giveBack_buy_returnsTheGoodsToTheShopContainer() {
        Inventory owner = chest(27);
        Transaction event = txn(BUY, false, owner, chest(27), item(Material.DIAMOND, 8));

        assertThat(transfer.giveBack(event, new ItemStack[] {item(Material.DIAMOND, 8)}))
                .isEqualTo(Placement.COMPLETE);
        assertThat(count(owner, Material.DIAMOND)).isEqualTo(8);
    }

    @Test
    void giveBack_sell_returnsTheGoodsToTheClient() {
        Inventory client = chest(27);
        Transaction event = txn(SELL, false, chest(27), client, item(Material.DIAMOND, 8));

        assertThat(transfer.giveBack(event, new ItemStack[] {item(Material.DIAMOND, 8)}))
                .isEqualTo(Placement.COMPLETE);
        assertThat(count(client, Material.DIAMOND)).isEqualTo(8);
    }

    @Test
    void giveBack_unlimitedBuy_hasNothingToReturn() {
        Inventory client = chest(27);
        Transaction event = txn(BUY, true, null, client, item(Material.DIAMOND, 5));

        assertThat(transfer.giveBack(event, new ItemStack[] {item(Material.DIAMOND, 5)}))
                .isEqualTo(Placement.COMPLETE);
        assertThat(count(client, Material.DIAMOND)).isZero();
        Mockito.verifyNoInteractions(recovery);
    }

    @Test
    void giveBack_unlimitedSell_returnsTheGoodsToTheClient() {
        Inventory client = chest(27);
        Transaction event = txn(SELL, true, null, client, item(Material.DIAMOND, 5));

        assertThat(transfer.giveBack(event, new ItemStack[] {item(Material.DIAMOND, 5)}))
                .isEqualTo(Placement.COMPLETE);
        assertThat(count(client, Material.DIAMOND)).isEqualTo(5);
    }

    @Test
    void giveBack_sell_toAnOfflineClientRecordsEverythingForThem() {
        Inventory client = chest(27);
        org.bukkit.entity.Player gone = Mockito.mock(org.bukkit.entity.Player.class);
        when(gone.isOnline()).thenReturn(false);
        Transaction event = txn(SELL, false, chest(27), client, item(Material.DIAMOND, 5));
        when(event.getClient()).thenReturn(gone);

        assertThat(transfer.giveBack(event, new ItemStack[] {item(Material.DIAMOND, 5)}))
                .isEqualTo(new Placement(0, 5));
        Mockito.verify(recovery)
                .recordOutstanding(
                        Mockito.eq(event),
                        Mockito.eq(TradeRecoveryService.REASON_NOT_RETURNED),
                        Mockito.eq(SettleResult.REFUSED),
                        Mockito.eq(Owed.CLIENT),
                        Mockito.any(),
                        Mockito.isNull());
        assertThat(count(client, Material.DIAMOND)).isZero();
    }

    @Test
    void giveBack_buy_toAFullContainerReturnsWhatFitsAndRecordsTheRest() {
        Inventory owner = server.createInventory(null, 9);
        for (int i = 0; i < 8; i++) {
            owner.setItem(i, item(Material.STONE, 64));
        }
        Transaction event = txn(BUY, false, owner, chest(27), item(Material.DIAMOND, 100));

        assertThat(transfer.giveBack(event, new ItemStack[] {item(Material.DIAMOND, 100)}))
                .isEqualTo(new Placement(0, 36));
        assertThat(count(owner, Material.DIAMOND)).isEqualTo(64);
    }

    @Test
    void giveBack_sell_toAFullInventoryDropsTheRestAtTheOnlineClient() {
        Inventory client = server.createInventory(null, 9);
        for (int i = 0; i < 9; i++) {
            client.setItem(i, item(Material.STONE, 64));
        }
        org.mockbukkit.mockbukkit.entity.PlayerMock seller = server.addPlayer("FullSeller");
        seller.teleport(new org.bukkit.Location(server.addSimpleWorld("drops2"), 4, 70, 4));
        Transaction event = txn(SELL, false, chest(27), client, item(Material.DIAMOND, 5));
        when(event.getClient()).thenReturn(seller);

        assertThat(transfer.giveBack(event, new ItemStack[] {item(Material.DIAMOND, 5)}))
                .isEqualTo(new Placement(5, 0));
        assertThat(seller.getWorld().getEntitiesByClass(org.bukkit.entity.Item.class))
                .hasSize(1);
    }

    // ── retainForReview: the money's outcome is unknown ────────────────────────────────────────

    @Test
    void retainForReview_recordsTheHeldGoodsAndPlacesNothing() {
        Inventory owner = chest(27);
        Inventory client = chest(27);
        Transaction event = txn(BUY, false, owner, client, item(Material.DIAMOND, 5));
        ItemStack[] held = {item(Material.DIAMOND, 5)};

        transfer.retainForReview(event, held);

        Mockito.verify(recovery)
                .recordOutstanding(
                        event,
                        TradeRecoveryService.REASON_SETTLEMENT_UNKNOWN,
                        SettleResult.UNKNOWN,
                        Owed.UNDECIDED,
                        held,
                        null);
        assertThat(count(owner, Material.DIAMOND)).isZero();
        assertThat(count(client, Material.DIAMOND)).isZero();
    }

    @Test
    void update_refreshesEachHolderType_andNoOpsForAPlainHolder() throws Exception {
        java.lang.reflect.Method update =
                GoodsTransferImpl.class.getDeclaredMethod("update", org.bukkit.inventory.InventoryHolder.class);
        update.setAccessible(true);

        org.bukkit.entity.Player player = Mockito.mock(org.bukkit.entity.Player.class);
        update.invoke(null, player);
        Mockito.verify(player).updateInventory();

        org.bukkit.inventory.InventoryHolder state = Mockito.mock(
                org.bukkit.inventory.InventoryHolder.class,
                Mockito.withSettings().extraInterfaces(org.bukkit.block.BlockState.class));
        update.invoke(null, state);
        Mockito.verify((org.bukkit.block.BlockState) state).update();

        // A double chest recurses into its two halves' holders.
        org.bukkit.block.DoubleChest dc = Mockito.mock(org.bukkit.block.DoubleChest.class);
        org.bukkit.entity.Player left = Mockito.mock(org.bukkit.entity.Player.class); // Player is an InventoryHolder
        org.bukkit.inventory.InventoryHolder right = Mockito.mock(
                org.bukkit.inventory.InventoryHolder.class,
                Mockito.withSettings().extraInterfaces(org.bukkit.block.BlockState.class));
        when(dc.getLeftSide(false)).thenReturn(left);
        when(dc.getRightSide(false)).thenReturn(right);
        update.invoke(null, dc);
        Mockito.verify(left).updateInventory();
        Mockito.verify((org.bukkit.block.BlockState) right).update();

        // A plain holder matches none of the branches — must not throw.
        update.invoke(null, Mockito.mock(org.bukkit.inventory.InventoryHolder.class));
    }

    private Transaction txn(
            Transaction.TransactionType type,
            boolean unlimited,
            Inventory owner,
            Inventory client,
            ItemStack... stock) {
        Transaction t = Mockito.mock(Transaction.class);
        when(t.getTransactionType()).thenReturn(type);
        when(t.isUnlimitedOwner()).thenReturn(unlimited);
        when(t.getOwnerInventory()).thenReturn(owner);
        when(t.getClientInventory()).thenReturn(client);
        when(t.getStock()).thenReturn(stock);
        when(t.getSign()).thenReturn(null);
        when(t.getClient()).thenReturn(player("Client"));
        return t;
    }

    private static int total(ItemStack[] items, Material material) {
        int n = 0;
        for (ItemStack s : items) {
            if (s != null && s.getType() == material) {
                n += s.getAmount();
            }
        }
        return n;
    }
}
