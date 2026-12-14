package io.paradaux.chestshop.listeners;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.InfoService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.ProtectionService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopClickService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import io.paradaux.hibernia.framework.i18n.Message;
import org.bukkit.Material;
import org.bukkit.block.Sign;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The listener decides only from the world: a click on a valid shop sign is cancelled at once and handed to
 * {@link ShopClickService}, whatever the clicker turns out to be. It reads no ledger itself.
 */
class PlayerInteractPurchaseTest extends ServerTest {

    private final AccountService accounts = mock(AccountService.class);
    private final ShopClickService clicks = mock(ShopClickService.class);
    private final SignService signs = mock(SignService.class);
    private PlayerInteractListener listener;

    private PlayerInteractListener listener(io.paradaux.chestshop.model.config.ChestShopConfiguration config) {
        return new PlayerInteractListener(
                mock(InfoService.class),
                accounts,
                mock(ItemService.class),
                mock(Message.class),
                mock(ProtectionService.class),
                config,
                signs,
                mock(ShopBlockService.class),
                mock(AdminBypassService.class),
                clicks);
    }

    private org.bukkit.block.Block shopSign() {
        var block = server.addSimpleWorld("shops").getBlockAt(0, 64, 0);
        block.getWorld().loadChunk(0, 0);
        block.setType(Material.OAK_SIGN);
        var sign = (Sign) block.getState();
        sign.setLine(3, "STONE");
        sign.update();
        return block;
    }

    @ParameterizedTest
    @EnumSource(
            value = Action.class,
            names = {"RIGHT_CLICK_BLOCK", "LEFT_CLICK_BLOCK"})
    void aClickOnAShopSignIsHandedToTheClickService_andOnlyARightClickIsCancelled(Action action) {
        when(signs.isValid(any(Sign.class))).thenReturn(true);
        listener = listener(TestConfigs.defaults());
        var block = shopSign();
        var player = player("Buyer");
        var event = new PlayerInteractEvent(player, action, null, block, org.bukkit.block.BlockFace.NORTH);

        listener.onInteract(event);

        // A right-click is cancelled at once; a left-click is left to vanilla mining, so an owner can
        // still break their own sign (BlockBreakEvent protection refuses everyone else).
        org.assertj.core.api.Assertions.assertThat(event.isCancelled()).isEqualTo(action == Action.RIGHT_CLICK_BLOCK);
        verify(clicks)
                .click(
                        org.mockito.ArgumentMatchers.eq(player),
                        org.mockito.ArgumentMatchers.eq(block),
                        any(),
                        org.mockito.ArgumentMatchers.eq(action));
        // The listener asks the ledger nothing: who the clicker is, is the service's to find out off-thread.
        verifyNoInteractions(accounts);
    }

    @ParameterizedTest
    @EnumSource(
            value = Action.class,
            names = {"RIGHT_CLICK_BLOCK", "LEFT_CLICK_BLOCK"})
    void aSignThatIsNotAShopIsLeftAlone(Action action) {
        when(signs.isValid(any(Sign.class))).thenReturn(false);
        listener = listener(TestConfigs.defaults());
        var block = shopSign();
        var event = new PlayerInteractEvent(player("Buyer"), action, null, block, org.bukkit.block.BlockFace.NORTH);

        listener.onInteract(event);

        org.assertj.core.api.Assertions.assertThat(event.isCancelled()).isFalse();
        verify(clicks, never()).click(any(), any(), any(), any());
    }

    @org.junit.jupiter.api.Test
    void aBlockThatIsNotASignIsLeftAlone() {
        listener = listener(TestConfigs.defaults());
        var block = server.addSimpleWorld("plain").getBlockAt(0, 64, 0);
        block.setType(Material.STONE);
        var event = new PlayerInteractEvent(
                player("Buyer"), Action.RIGHT_CLICK_BLOCK, null, block, org.bukkit.block.BlockFace.NORTH);

        listener.onInteract(event);

        org.assertj.core.api.Assertions.assertThat(event.isCancelled()).isFalse();
        verifyNoInteractions(clicks);
    }
}
