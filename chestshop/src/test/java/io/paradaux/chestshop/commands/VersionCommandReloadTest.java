package io.paradaux.chestshop.commands;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.ChestShop;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.List;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

class VersionCommandReloadTest {
    private final ItemService items = mock(ItemService.class);
    private final Message message = mock(Message.class);
    private final CommandSender sender = mock(CommandSender.class);

    private void reload(List<String> failed) {
        var plugin = mock(ChestShop.class);
        when(plugin.loadConfig()).thenReturn(failed);
        try (var chestShop = mockStatic(ChestShop.class)) {
            chestShop.when(ChestShop::getPlugin).thenReturn(plugin);
            new VersionCommand(items, message).reload(sender);
        }
    }

    @Test
    void cleanReloadSendsTheUsualReply() {
        reload(List.of());
        verify(message).send(sender, "chestshop.CONFIG_RELOADED");
    }

    @Test
    void reloadWithFailedStepsNamesThem() {
        reload(List.of("finder aliases", "previews"));
        verify(message).send(sender, "chestshop.CONFIG_RELOAD_FAILED", "steps", "finder aliases, previews");
        org.mockito.Mockito.verify(message, org.mockito.Mockito.never()).send(sender, "chestshop.CONFIG_RELOADED");
    }
}
