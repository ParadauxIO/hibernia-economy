package io.paradaux.chestshop.listeners;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.SignBreakService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.ArrayList;
import java.util.List;
import org.bukkit.ExplosionResult;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.entity.Creeper;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.world.WorldMock;

/**
 * Shop signs and shop containers must survive every kind of explosion, while the rest of the
 * blast still removes ordinary blocks. Covers both entity explosions ({@code EntityExplodeEvent})
 * and block explosions ({@code BlockExplodeEvent}).
 */
class ShopExplosionProtectionTest extends ServerTest {

    private WorldMock world;
    private ChestShopConfiguration config;
    private SignBreakService signBreak;
    private ShopBlockService shopBlocks;
    private SignBreakListener signListener;
    private ChestBreakListener chestListener;

    private Block shopSign;
    private Block shopChest;
    private Block plainBlock;

    @BeforeEach
    void setUp() {
        world = server.addSimpleWorld("explosionworld");
        config = mock(ChestShopConfiguration.class);
        when(config.isUseBuiltInProtection()).thenReturn(true);

        shopSign = block(0, Material.OAK_WALL_SIGN);
        shopChest = block(2, Material.CHEST);
        plainBlock = block(4, Material.STONE);

        signBreak = mock(SignBreakService.class);
        when(signBreak.canBlockBeBroken(any(), any()))
                .thenAnswer(inv -> !inv.getArgument(0).equals(shopSign));

        shopBlocks = mock(ShopBlockService.class);
        when(shopBlocks.couldBeShopContainer(any(Block.class)))
                .thenAnswer(inv -> inv.getArgument(0).equals(shopChest));
        when(shopBlocks.getConnectedSign(shopChest)).thenReturn(mock(Sign.class));

        signListener = new SignBreakListener(mock(Message.class), config, mock(SignService.class), signBreak);
        chestListener = new ChestBreakListener(mock(Message.class), mock(AccountService.class), config, shopBlocks);
    }

    private Block block(int x, Material material) {
        Block block = world.getBlockAt(x, 64, 0);
        block.setType(material);
        return block;
    }

    private List<Block> blast() {
        return new ArrayList<>(List.of(shopSign, shopChest, plainBlock));
    }

    private BlockExplodeEvent blockExplosion(List<Block> blocks) {
        return new BlockExplodeEvent(plainBlock, plainBlock.getState(), blocks, 1.0f, ExplosionResult.DESTROY);
    }

    private EntityExplodeEvent entityExplosion(List<Block> blocks) {
        Creeper creeper = mock(Creeper.class);
        Location where = plainBlock.getLocation();
        return new EntityExplodeEvent(creeper, where, blocks, 1.0f, ExplosionResult.DESTROY);
    }

    @Test
    void blockExplosion_keepsShopSignAndContainerButStillDestroysOtherBlocks() {
        BlockExplodeEvent event = blockExplosion(blast());

        signListener.onBlockExplosion(event);
        chestListener.onBlockExplosion(event);

        assertEquals(List.of(plainBlock), event.blockList());
        assertFalse(event.isCancelled());
    }

    @Test
    void entityExplosion_keepsShopSignAndContainerWithoutCancellingTheBlast() {
        EntityExplodeEvent event = entityExplosion(blast());

        signListener.onExplosion(event);
        chestListener.onExplosion(event);

        assertEquals(List.of(plainBlock), event.blockList());
        assertFalse(event.isCancelled());
    }

    @Test
    void builtInProtectionDisabled_leavesTheBlastUntouched() {
        when(config.isUseBuiltInProtection()).thenReturn(false);
        BlockExplodeEvent event = blockExplosion(blast());

        signListener.onBlockExplosion(event);
        chestListener.onBlockExplosion(event);

        assertTrue(event.blockList().containsAll(List.of(shopSign, shopChest, plainBlock)));
    }
}
