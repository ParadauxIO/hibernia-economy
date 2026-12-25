package io.paradaux.chestshop.listeners;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.BusinessAccountService.Action;
import io.paradaux.chestshop.services.InfoService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.ProtectionService;
import io.paradaux.chestshop.services.RestrictedSignService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopClickService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.impl.ShopAccessCheck;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.List;
import java.util.Set;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Sign;
import org.bukkit.block.data.type.WallSign;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Firm and government shop signs answer who may do what from ledger reads. Every listener path that needs
 * them goes through {@link ShopAccessCheck#request} and never asks {@link AccountService} on the calling thread.
 */
class ShopAccessDeferralTest extends ServerTest {

    private final ShopAccessCheck checks = mock(ShopAccessCheck.class);
    private final ShopBlockService blocks = mock(ShopBlockService.class);
    private final SignService signs = mock(SignService.class);
    private final AccountService accounts = mock(AccountService.class);
    private final ShopClickService clicks = mock(ShopClickService.class);
    private final RestrictedSignService restricted = mock(RestrictedSignService.class);
    private ShopAccessListener access;
    private World world;
    private Player player;

    @BeforeEach
    void wire() {
        world = server.addSimpleWorld("shops");
        world.loadChunk(0, 0);
        player = player("Clicker");
        player.teleport(new Location(world, 0.5, 64, 0.5));
        when(signs.isValid(any(Sign.class)))
                .thenAnswer(call -> !((Sign) call.getArgument(0)).getLine(0).startsWith("["));
        when(clicks.admit(any())).thenReturn(true);
        access = new ShopAccessListener(checks, blocks, signs, TestConfigs.defaults(), restricted);
    }

    private Block wallSign(int x, int y, int z, String owner, String item) {
        Block block = world.getBlockAt(x, y, z);
        block.setType(Material.OAK_WALL_SIGN);
        WallSign data = (WallSign) block.getBlockData();
        data.setFacing(BlockFace.NORTH);
        block.setBlockData(data);
        Sign sign = (Sign) block.getState();
        sign.setLine(0, owner);
        sign.setLine(3, item);
        sign.update();
        return block;
    }

    private PlayerInteractListener interact() {
        return interact(access, mock(ItemService.class));
    }

    private PlayerInteractListener interact(ShopAccessListener accessListener, ItemService items) {
        var listener = new PlayerInteractListener(
                mock(InfoService.class),
                accounts,
                items,
                mock(Message.class),
                mock(ProtectionService.class),
                TestConfigs.defaults(),
                signs,
                blocks,
                mock(AdminBypassService.class),
                clicks);
        try {
            var field = PlayerInteractListener.class.getDeclaredField("accessListener");
            field.setAccessible(true);
            field.set(listener, accessListener);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        return listener;
    }

    private PlayerInteractEvent rightClick(Block block) {
        return new PlayerInteractEvent(
                player, org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK, null, block, BlockFace.NORTH);
    }

    @Test
    void autofillClickOnAFirmSign_requestsTheDecisionAndReadsNoLedgerInline() {
        Block sign = wallSign(0, 64, 0, "B:Acme", "?");
        player.getInventory().setItemInMainHand(item(Material.DIAMOND, 1));
        var event = rightClick(sign);

        interact().onInteract(event);

        verify(checks).request(eq(player), eq(Set.of("B:Acme")), eq(java.util.EnumSet.allOf(Action.class)), any());
        verifyNoInteractions(accounts);
        assertThat(event.isCancelled()).isTrue();
    }

    @Test
    void autofillClickOnAFirmSign_isThrottledBeforeAnyRequest() {
        Block sign = wallSign(0, 64, 0, "B:Acme", "?");
        player.getInventory().setItemInMainHand(item(Material.DIAMOND, 1));
        when(clicks.admit(player)).thenReturn(false);

        interact().onInteract(rightClick(sign));

        verify(clicks).admit(player);
        verify(checks, never()).request(any(), anySet(), anySet(), any());
        verifyNoInteractions(accounts);
    }

    @Test
    void breakingTheBlockAFirmSignHangsOn_requestsADestroyDecision() {
        Block sign = wallSign(0, 64, 0, "B:Acme", "STONE");
        Block support = sign.getRelative(BlockFace.SOUTH);
        support.setType(Material.STONE);
        var event = new BlockBreakEvent(support, player);

        access.onBreak(event);

        assertThat(event.isCancelled()).isTrue();
        verify(checks).request(eq(player), eq(Set.of("B:Acme")), eq(Set.of(Action.DESTROY)), any());
        verifyNoInteractions(accounts);
    }

    @Test
    void breakingABlockWithNoShopSignOnIt_isLeftAlone() {
        Block support = world.getBlockAt(0, 64, 1);
        support.setType(Material.STONE);
        var event = new BlockBreakEvent(support, player);

        access.onBreak(event);

        assertThat(event.isCancelled()).isFalse();
        verify(checks, never()).request(any(), anySet(), anySet(), any());
    }

    @Test
    void breakingABlockWithAPersonalShopSign_isLeftToTheSynchronousPath() {
        Block sign = wallSign(0, 64, 0, "Clicker", "STONE");
        Block support = sign.getRelative(BlockFace.SOUTH);
        support.setType(Material.STONE);
        var event = new BlockBreakEvent(support, player);

        access.onBreak(event);

        assertThat(event.isCancelled()).isFalse();
        verify(checks, never()).request(any(), anySet(), anySet(), any());
    }

    @Test
    void breakingARestrictedSignOverAFirmShop_requestsTheFirmsDestroyDecision() {
        wallSign(0, 64, 0, "B:Acme", "STONE");
        Block above = wallSign(0, 65, 0, "[restricted]", "");
        Sign restrictedSign = (Sign) above.getState();
        when(restricted.getRestrictedSign(above.getLocation())).thenReturn(restrictedSign);
        var event = new BlockBreakEvent(above, player);

        access.onBreak(event);

        assertThat(event.isCancelled()).isTrue();
        verify(checks).request(eq(player), eq(Set.of("B:Acme")), eq(Set.of(Action.DESTROY)), any());
        verifyNoInteractions(accounts);
    }

    @Test
    void creatingASignNextToAFirmShop_requestsTheNeighbouringOwnerToo() {
        wallSign(0, 64, 0, "B:Acme", "STONE");
        world.getBlockAt(0, 64, 1).setType(Material.STONE);
        Block editing = world.getBlockAt(0, 65, 1);
        editing.setType(Material.OAK_SIGN);
        var event = new SignChangeEvent(
                editing,
                player,
                List.of(
                        net.kyori.adventure.text.Component.text(""),
                        net.kyori.adventure.text.Component.text("1"),
                        net.kyori.adventure.text.Component.text("B 1"),
                        net.kyori.adventure.text.Component.text("STONE")),
                org.bukkit.block.sign.Side.FRONT);

        access.onEdit(event);

        verify(checks).request(eq(player), eq(Set.of("B:Acme")), any(), any());
        assertThat(event.isCancelled()).isTrue();
    }

    @Test
    void autofillOnAFirmSign_completesThroughTheReplayWithEveryActionAnswered() {
        Block sign = wallSign(0, 64, 0, "B:Acme", "?");
        player.getInventory().setItemInMainHand(item(Material.DIAMOND, 1));
        var firm = new io.paradaux.chestshop.model.Account("Acme", "B:Acme", java.util.UUID.randomUUID());
        var business = mock(io.paradaux.chestshop.services.BusinessAccountService.class);
        when(accounts.resolveAccount(any())).thenReturn(firm);
        when(accounts.hasPermission(any(), any(), any(Sign.class))).thenReturn(true);
        when(business.canAccessBusinessAccount(any(java.util.UUID.class), any(), any()))
                .thenReturn(true);
        var scheduler = new io.paradaux.chestshop.services.TradeScheduler() {
            @Override
            public void async(Runnable task) {
                task.run();
            }

            @Override
            public void main(Runnable task) {
                task.run();
            }

            @Override
            public void close() {}
        };
        var realChecks = org.mockito.Mockito.spy(new ShopAccessCheck(scheduler, accounts, business));
        var realAccess = new ShopAccessListener(realChecks, blocks, signs, TestConfigs.defaults(), restricted);
        server.getPluginManager().registerEvents(realAccess, org.mockbukkit.mockbukkit.MockBukkit.createMockPlugin());
        var items = mock(ItemService.class);
        when(items.registerSignName(any())).thenReturn("Diamond");

        interact(realAccess, items).onInteract(rightClick(sign));

        // One request, for every action; the replayed edit found its answers and did not ask again.
        verify(realChecks).request(eq(player), eq(Set.of("B:Acme")), eq(java.util.EnumSet.allOf(Action.class)), any());
        for (Action action : Action.values())
            verify(business).canAccessBusinessAccount(any(java.util.UUID.class), eq(firm), eq(action));
        assertThat(((Sign) sign.getState()).getLine(3)).isEqualTo("Diamond");
    }

    @Test
    void creatingASign_requestsEveryNameOnceAnyOfThemNeedsAnAnswer() {
        wallSign(0, 64, 0, "B:Acme", "STONE");
        world.getBlockAt(0, 64, 1).setType(Material.STONE);
        Block editing = world.getBlockAt(0, 65, 1);
        editing.setType(Material.OAK_SIGN);
        when(checks.resolving("B:Mine", player.getUniqueId())).thenReturn(true);
        var event = signEdit(editing, "B:Mine");

        access.onEdit(event);

        verify(checks).request(eq(player), eq(Set.of("B:Mine", "B:Acme")), any(), any());
    }

    @Test
    void editingAnExistingRestrictedSign_requestsTheOwnerOfTheShopBelow() {
        wallSign(0, 64, 0, "B:Acme", "STONE");
        Block above = world.getBlockAt(0, 65, 0);
        above.setType(Material.OAK_SIGN);
        Sign existing = (Sign) above.getState();
        existing.setLine(0, "[restricted]");
        existing.update();
        var event = signEdit(above, "[restricted]");

        access.onEdit(event);

        assertThat(event.isCancelled()).isTrue();
        verify(checks).request(eq(player), eq(Set.of("B:Acme")), any(), any());
    }

    private SignChangeEvent signEdit(Block block, String first) {
        return new SignChangeEvent(
                block,
                player,
                List.of(
                        net.kyori.adventure.text.Component.text(first),
                        net.kyori.adventure.text.Component.text("1"),
                        net.kyori.adventure.text.Component.text("B 1"),
                        net.kyori.adventure.text.Component.text("STONE")),
                org.bukkit.block.sign.Side.FRONT);
    }
}
