package io.paradaux.chestshop.listeners;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.RestrictedSignService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.List;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.event.block.SignChangeEvent;
import org.junit.jupiter.api.Test;

/** An existing {@code [restricted]} sign is edited only by someone who may destroy it. */
class RestrictedSignEditTest extends ServerTest {

    private final RestrictedSignService restricted = mock(RestrictedSignService.class);
    private final Message message = mock(Message.class);

    private SignChangeEvent edit(Block block, String first, String second) {
        return new SignChangeEvent(
                block,
                server.addPlayer("Editor"),
                List.of(Component.text(first), Component.text(second), Component.text(""), Component.text("")),
                Side.FRONT);
    }

    private Block restrictedSignBlock() {
        var world = server.addSimpleWorld("restricted");
        world.loadChunk(0, 0);
        Block block = world.getBlockAt(0, 64, 0);
        block.setType(Material.OAK_SIGN);
        Sign sign = (Sign) block.getState();
        sign.setLine(0, "[restricted]");
        sign.setLine(1, "vip");
        sign.update();
        return block;
    }

    private RestrictedSignListener listener() {
        return new RestrictedSignListener(
                message,
                mock(AccountService.class),
                mock(SignService.class),
                mock(AdminBypassService.class),
                restricted);
    }

    @Test
    void editingAnExistingRestrictedSignAway_isRefusedWithoutDestroyRights() {
        Block block = restrictedSignBlock();
        when(restricted.canDestroy(any(), any())).thenReturn(false);
        var event = edit(block, "", "open to all");

        listener().onSignChange(event);

        assertThat(event.isCancelled()).isTrue();
        verify(message).send(event.getPlayer(), "chestshop.ACCESS_DENIED");
    }

    @Test
    void editingAnExistingRestrictedSign_isAllowedWithDestroyRights() {
        Block block = restrictedSignBlock();
        when(restricted.canDestroy(any(), any())).thenReturn(true);
        var event = edit(block, "", "open to all");

        listener().onSignChange(event);

        assertThat(event.isCancelled()).isFalse();
    }
}
