package io.paradaux.chestshop.listeners;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.ShopCreation;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopService;
import io.paradaux.chestshop.services.SignBreakService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import io.paradaux.chestshop.utils.Permissions;
import java.util.ArrayList;
import java.util.Arrays;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.entity.Player;
import org.bukkit.event.block.SignChangeEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** Changing or retiring an existing shop sign takes destroy authority over the shop that is already there. */
class SignCreateListenerTest extends ServerTest {

    private static final String OLD_OWNER = "OldOwner";

    private AccountService accounts;
    private ShopService shops;
    private SignBreakService signBreak;
    private SignCreateListener listener;
    private Player player;
    private Block block;

    @BeforeEach
    void wire() {
        accounts = mock(AccountService.class);
        shops = mock(ShopService.class);
        signBreak = mock(SignBreakService.class);
        var signService = new SignService(TestConfigs.defaults());
        listener = new SignCreateListener(accounts, shops, signBreak, signService, mock(ShopBlockService.class));

        World world = server.addSimpleWorld("signs");
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -2; cz <= 2; cz++) {
                world.loadChunk(cx, cz);
            }
        }
        player = server.addPlayer("Editor");
        block = world.getBlockAt(0, 64, 0);
        block.setType(Material.OAK_SIGN);
        Sign sign = (Sign) block.getState();
        sign.setLine(SignService.NAME_LINE, OLD_OWNER);
        sign.setLine(SignService.QUANTITY_LINE, "64");
        sign.setLine(SignService.PRICE_LINE, "B 5");
        sign.setLine(SignService.ITEM_LINE, "Diamond");
        sign.update();
        // Access to the old shop alone must not be enough to change it.
        when(accounts.canAccess(any(Player.class), any(Sign.class))).thenReturn(true);
        when(accounts.canUseName(any(Player.class), eq(Permissions.OTHER_NAME_CREATE), anyString()))
                .thenReturn(true);
        var creation = mock(ShopCreation.class);
        when(creation.getOutcome()).thenReturn(ShopCreation.CreationOutcome.SHOP_CREATED_SUCCESSFULLY);
        when(creation.getSignLines()).thenReturn(new String[0]);
        when(shops.create(any(), any(), any())).thenReturn(creation);
    }

    private SignChangeEvent edit(String... lines) {
        return new SignChangeEvent(
                block,
                player,
                Arrays.stream(lines)
                        .map(Component::text)
                        .map(c -> (Component) c)
                        .collect(java.util.stream.Collectors.toCollection(ArrayList::new)),
                Side.FRONT);
    }

    private void handle(SignChangeEvent event) {
        try (var ignored = Mockito.mockStatic(io.paradaux.chestshop.ChestShop.class)) {
            listener.onSignChange(event);
        }
    }

    private void mayDestroyTheShop(boolean allowed) {
        when(accounts.canUseName(player, Permissions.OTHER_NAME_DESTROY, OLD_OWNER))
                .thenReturn(allowed);
    }

    @Test
    void rewritingTheOwnerLineIsRefusedWithoutDestroyAuthorityOverTheCurrentOwner() {
        mayDestroyTheShop(false);
        when(accounts.canUseName(player, Permissions.OTHER_NAME_DESTROY, "Editor"))
                .thenReturn(true);
        var event = edit("Editor", "64", "B 5", "Diamond");

        handle(event);

        assertThat(event.isCancelled()).isTrue();
        verify(shops, never()).create(any(), any(), any());
    }

    @Test
    void replacingTheShopWithPlainTextIsRefusedWithoutDestroyAuthority() {
        mayDestroyTheShop(false);
        var event = edit("hello", "", "", "");

        handle(event);

        assertThat(event.isCancelled()).isTrue();
        verify(signBreak, never()).sendShopDestroyed(any(), any());
    }

    @Test
    void replacingTheShopWithPlainTextRetiresItForSomeoneWithDestroyAuthority() {
        mayDestroyTheShop(true);

        handle(edit("hello", "", "", ""));

        verify(signBreak).sendShopDestroyed(any(Sign.class), eq(player));
    }

    @Test
    void aReplacementShopIsCreatedForSomeoneWithDestroyAndCreateAuthority() {
        mayDestroyTheShop(true);
        var event = edit(OLD_OWNER, "32", "B 9", "Diamond");

        handle(event);

        verify(shops).create(eq(player), any(Sign.class), any());
    }
}
