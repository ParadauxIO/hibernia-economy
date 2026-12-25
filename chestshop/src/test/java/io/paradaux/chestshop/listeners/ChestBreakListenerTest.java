package io.paradaux.chestshop.listeners;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.utils.Permissions;
import io.paradaux.hibernia.framework.i18n.Message;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.world.WorldMock;

/** Real {@code BlockBreakEvent} and {@code EntityChangeBlockEvent} dispatch through the plugin manager. */
class ChestBreakListenerTest extends ServerTest {

    private AccountService accounts;
    private ShopBlockService shopBlocks;
    private ChestShopConfiguration config;
    private Message message;
    private Block chest;
    private Block plain;
    private Sign sign;
    private Player owner;
    private Player stranger;

    @BeforeEach
    void setUp() {
        WorldMock world = server.addSimpleWorld("chestbreak");
        chest = world.getBlockAt(0, 64, 0);
        chest.setType(Material.CHEST);
        plain = world.getBlockAt(3, 64, 0);
        plain.setType(Material.STONE);
        owner = server.addPlayer("owner");
        stranger = server.addPlayer("stranger");

        sign = mock(Sign.class);
        accounts = mock(AccountService.class);
        shopBlocks = mock(ShopBlockService.class);
        config = mock(ChestShopConfiguration.class);
        message = mock(Message.class);
        when(config.isUseBuiltInProtection()).thenReturn(true);
        when(shopBlocks.couldBeShopContainer(any(Block.class)))
                .thenAnswer(inv -> inv.getArgument(0).equals(chest));
        when(shopBlocks.getConnectedSign(chest)).thenReturn(sign);
        when(accounts.hasPermission(same(owner), eq(Permissions.OTHER_NAME_DESTROY), same(sign)))
                .thenReturn(true);

        server.getPluginManager()
                .registerEvents(
                        new ChestBreakListener(message, accounts, config, shopBlocks), MockBukkit.createMockPlugin());
    }

    private BlockBreakEvent breakBy(Player player, Block block) {
        BlockBreakEvent event = new BlockBreakEvent(block, player);
        server.getPluginManager().callEvent(event);
        return event;
    }

    @Test
    void aShopChestBrokenByAPlayerWithoutPermissionIsKeptAndTheyAreTold() {
        BlockBreakEvent event = breakBy(stranger, chest);

        assertThat(event.isCancelled()).isTrue();
        assertThat(chest.getType()).isEqualTo(Material.CHEST);
        verify(message).send(stranger, "chestshop.ACCESS_DENIED");
    }

    @Test
    void aShopChestBrokenByAPlayerWithPermissionIsAllowed() {
        BlockBreakEvent event = breakBy(owner, chest);

        assertThat(event.isCancelled()).isFalse();
        verify(message, never()).send(any(Player.class), anyString());
    }

    @Test
    void anOrdinaryBlockIsNeverProtected() {
        assertThat(breakBy(stranger, plain).isCancelled()).isFalse();
    }

    @Test
    void withBuiltInProtectionOffAShopChestCanBeBroken() {
        when(config.isUseBuiltInProtection()).thenReturn(false);

        assertThat(breakBy(stranger, chest).isCancelled()).isFalse();
    }

    @Test
    void aShopChestWithoutAConnectedSignIsDecidedByTheBreakersPermissionOnANullSign() {
        // A container that only could be a shop but has no sign: permission lookup receives a null sign.
        when(shopBlocks.getConnectedSign(chest)).thenReturn(null);
        when(accounts.hasPermission(same(stranger), eq(Permissions.OTHER_NAME_DESTROY), eq(null)))
                .thenReturn(true);

        assertThat(breakBy(stranger, chest).isCancelled()).isFalse();
    }

    @Test
    void anEntityChangingAShopChestIsCancelled() {
        EntityChangeBlockEvent event =
                new EntityChangeBlockEvent(mock(Creeper.class), chest, Material.AIR.createBlockData());
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isTrue();
    }

    @Test
    void anEntityChangingAnOrdinaryBlockIsNotCancelled() {
        EntityChangeBlockEvent event =
                new EntityChangeBlockEvent(mock(Creeper.class), plain, Material.AIR.createBlockData());
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isFalse();
    }

    @Test
    void anEntityChangingAShopChestIsAllowedWhenBuiltInProtectionIsOff() {
        when(config.isUseBuiltInProtection()).thenReturn(false);
        EntityChangeBlockEvent event =
                new EntityChangeBlockEvent(mock(Creeper.class), chest, Material.AIR.createBlockData());
        server.getPluginManager().callEvent(event);

        assertThat(event.isCancelled()).isFalse();
    }
}
