package io.paradaux.chestshop.listeners;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.SignBreakService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.List;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.world.WorldMock;

/** Real break, piston, burn and entity-change events dispatched at a protected shop block. */
class SignBreakListenerTest extends ServerTest {

    private SignBreakService signBreak;
    private Message message;
    private Block protectedBlock;
    private Block plain;
    private Block piston;
    private Player stranger;

    @BeforeEach
    void setUp() {
        WorldMock world = server.addSimpleWorld("signbreak");
        protectedBlock = world.getBlockAt(0, 64, 0);
        protectedBlock.setType(Material.CHEST);
        plain = world.getBlockAt(3, 64, 0);
        plain.setType(Material.STONE);
        piston = world.getBlockAt(6, 64, 0);
        piston.setType(Material.PISTON);
        stranger = server.addPlayer("stranger");

        signBreak = mock(SignBreakService.class);
        message = mock(Message.class);
        when(signBreak.canBlockBeBroken(any(), any()))
                .thenAnswer(inv -> !inv.getArgument(0).equals(protectedBlock));
        ChestShopConfiguration config = mock(ChestShopConfiguration.class);
        when(config.isUseBuiltInProtection()).thenReturn(true);

        server.getPluginManager()
                .registerEvents(
                        new SignBreakListener(message, config, mock(SignService.class), signBreak),
                        MockBukkit.createMockPlugin());
    }

    @Test
    void breakingAProtectedBlockIsCancelledAndTheBreakerIsTold() {
        BlockBreakEvent event = new BlockBreakEvent(protectedBlock, stranger);
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isTrue();
        assertThat(protectedBlock.getType()).isEqualTo(Material.CHEST);
        verify(message).send(stranger, "chestshop.ACCESS_DENIED");
    }

    @Test
    void breakingAnUnprotectedBlockIsAllowed() {
        BlockBreakEvent event = new BlockBreakEvent(plain, stranger);
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isFalse();
        verify(message, never()).send(any(Player.class), anyString());
    }

    @Test
    void aPistonExtendingIntoAProtectedBlockIsCancelled() {
        BlockPistonExtendEvent event =
                new BlockPistonExtendEvent(piston, List.of(plain, protectedBlock), BlockFace.EAST);
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isTrue();
        verify(signBreak).canBlockBeBroken(protectedBlock, null);
    }

    @Test
    void aPistonExtendingOnlyOverOrdinaryBlocksIsAllowed() {
        BlockPistonExtendEvent event = new BlockPistonExtendEvent(piston, List.of(plain), BlockFace.EAST);
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isFalse();
    }

    @Test
    void aPistonRetractingAProtectedBlockIsCancelled() {
        BlockPistonRetractEvent event = new BlockPistonRetractEvent(piston, List.of(protectedBlock), BlockFace.EAST);
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isTrue();
    }

    @Test
    void aPistonRetractingOnlyOrdinaryBlocksIsAllowed() {
        BlockPistonRetractEvent event = new BlockPistonRetractEvent(piston, List.of(plain), BlockFace.EAST);
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isFalse();
    }

    @Test
    void aBlockBurnAtAProtectedBlockIsCancelled() {
        BlockBurnEvent event = new BlockBurnEvent(protectedBlock, plain);
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isTrue();
        verify(signBreak).canBlockBeBroken(protectedBlock, null);
    }

    @Test
    void aBlockBurnAtAnOrdinaryBlockIsAllowed() {
        BlockBurnEvent event = new BlockBurnEvent(plain, null);
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isFalse();
    }

    @Test
    void anEntityChangingAProtectedBlockIsCancelled() {
        EntityChangeBlockEvent event =
                new EntityChangeBlockEvent(mock(Creeper.class), protectedBlock, Material.AIR.createBlockData());
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isTrue();
        verify(signBreak).canBlockBeBroken(org.mockito.ArgumentMatchers.eq(protectedBlock), isNull());
    }

    @Test
    void anEntityChangingAnOrdinaryBlockIsAllowed() {
        EntityChangeBlockEvent event =
                new EntityChangeBlockEvent(mock(Creeper.class), plain, Material.AIR.createBlockData());
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isFalse();
    }
}
