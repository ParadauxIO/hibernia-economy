package io.paradaux.chestshop.listeners;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.ProtectionService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.hibernia.framework.i18n.Message;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.world.WorldMock;

/** Real {@code BlockPlaceEvent} dispatch for blocks placed next to, under or into a shop. */
class BlockPlaceListenerTest extends ServerTest {

    private WorldMock world;
    private ProtectionService protection;
    private ShopBlockService shopBlocks;
    private SignService signService;
    private AdminBypassService adminBypass;
    private Message message;
    private Player stranger;
    private Block shopChest;

    @BeforeEach
    void setUp() {
        world = server.addSimpleWorld("blockplace");
        stranger = server.addPlayer("stranger");
        shopChest = world.getBlockAt(0, 64, 0);
        shopChest.setType(Material.CHEST);
        world.loadChunk(0, 0);

        protection = mock(ProtectionService.class);
        shopBlocks = mock(ShopBlockService.class);
        signService = mock(SignService.class);
        adminBypass = mock(AdminBypassService.class);
        message = mock(Message.class);
        when(shopBlocks.couldBeShopContainer(any(Block.class))).thenAnswer(inv -> {
            Material type = ((Block) inv.getArgument(0)).getType();
            return type == Material.CHEST;
        });
        when(protection.canAccess(any(Player.class), any(Block.class))).thenReturn(true);
        when(protection.canAccess(stranger, shopChest)).thenReturn(false);

        server.getPluginManager()
                .registerEvents(
                        new BlockPlaceListener(message, protection, signService, shopBlocks, adminBypass),
                        MockBukkit.createMockPlugin());
    }

    private BlockPlaceEvent place(Block placed, Block against, Material type) {
        BlockPlaceEvent event = new BlockPlaceEvent(
                placed, placed.getState(), against, new ItemStack(type), stranger, true, EquipmentSlot.HAND);
        server.getPluginManager().callEvent(event);
        return event;
    }

    @Test
    void aHopperPlacedDirectlyUnderAForeignShopChestIsCancelled() {
        Block hopper = world.getBlockAt(0, 63, 0);
        hopper.setType(Material.HOPPER);
        Block ground = world.getBlockAt(0, 62, 0);

        BlockPlaceEvent event = place(hopper, ground, Material.HOPPER);

        assertThat(event.isCancelled()).isTrue();
        verify(message).send(stranger, "chestshop.ACCESS_DENIED");
    }

    @Test
    void aHopperFacingAForeignShopChestIsCancelled() {
        Block hopper = world.getBlockAt(1, 64, 0);
        hopper.setType(Material.HOPPER);
        ((Directional) hopper.getBlockData()).setFacing(BlockFace.WEST);
        Directional facing = (Directional) hopper.getBlockData();
        facing.setFacing(BlockFace.WEST);
        hopper.setBlockData(facing);

        BlockPlaceEvent event = place(hopper, world.getBlockAt(2, 64, 0), Material.HOPPER);

        assertThat(event.isCancelled()).isTrue();
    }

    @Test
    void aDropperFacingAForeignShopChestIsCancelled() {
        Block dropper = world.getBlockAt(1, 64, 0);
        dropper.setType(Material.DROPPER);
        Directional facing = (Directional) dropper.getBlockData();
        facing.setFacing(BlockFace.WEST);
        dropper.setBlockData(facing);

        BlockPlaceEvent event = place(dropper, world.getBlockAt(2, 64, 0), Material.DROPPER);

        assertThat(event.isCancelled()).isTrue();
    }

    @Test
    void aDropperFacingAwayFromTheShopChestIsAllowed() {
        Block dropper = world.getBlockAt(1, 64, 0);
        dropper.setType(Material.DROPPER);
        Directional facing = (Directional) dropper.getBlockData();
        facing.setFacing(BlockFace.EAST);
        dropper.setBlockData(facing);

        assertThat(place(dropper, world.getBlockAt(2, 64, 0), Material.DROPPER).isCancelled())
                .isFalse();
    }

    @Test
    void aHopperUnderAChestTheirPlayerMayAccessIsAllowed() {
        when(protection.canAccess(stranger, shopChest)).thenReturn(true);
        Block hopper = world.getBlockAt(0, 63, 0);
        hopper.setType(Material.HOPPER);

        assertThat(place(hopper, world.getBlockAt(0, 62, 0), Material.HOPPER).isCancelled())
                .isFalse();
    }

    @Test
    void aBlockPlacedAgainstAShopSignIsCancelled() {
        Block signBlock = world.getBlockAt(10, 64, 0);
        signBlock.setType(Material.OAK_WALL_SIGN);
        when(signService.isValid(signBlock)).thenReturn(true);
        Block placed = world.getBlockAt(11, 64, 0);
        placed.setType(Material.STONE);

        assertThat(place(placed, signBlock, Material.STONE).isCancelled()).isTrue();
    }

    @Test
    void aBlockPlacedAgainstAnOrdinaryBlockIsAllowed() {
        Block placed = world.getBlockAt(11, 64, 0);
        placed.setType(Material.STONE);

        assertThat(place(placed, world.getBlockAt(12, 64, 0), Material.STONE).isCancelled())
                .isFalse();
    }

    @Test
    void aChestPlacedToMergeWithAForeignShopChestIsCancelled() {
        Block placed = world.getBlockAt(1, 64, 0);
        placed.setType(Material.CHEST);
        org.bukkit.block.data.type.Chest data = (org.bukkit.block.data.type.Chest) placed.getBlockData();
        data.setFacing(BlockFace.NORTH);
        data.setType(org.bukkit.block.data.type.Chest.Type.RIGHT); // joins the chest to its west
        placed.setBlockData(data);
        when(protection.canAccess(stranger, placed)).thenReturn(true);

        BlockPlaceEvent event = place(placed, world.getBlockAt(1, 63, 0), Material.CHEST);

        assertThat(event.isCancelled()).isTrue();
        verify(message).send(stranger, "chestshop.ACCESS_DENIED");
    }

    @Test
    void anAdminMayPlaceAChestBesideAForeignShopChest() {
        when(adminBypass.has(stranger, io.paradaux.chestshop.utils.Permissions.ADMIN))
                .thenReturn(true);
        Block placed = world.getBlockAt(1, 64, 0);
        placed.setType(Material.CHEST);

        assertThat(place(placed, world.getBlockAt(1, 63, 0), Material.CHEST).isCancelled())
                .isFalse();
        verify(message, never()).send(any(Player.class), org.mockito.ArgumentMatchers.anyString());
    }
}
