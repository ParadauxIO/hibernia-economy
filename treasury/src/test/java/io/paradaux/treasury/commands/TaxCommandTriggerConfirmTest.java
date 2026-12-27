package io.paradaux.treasury.commands;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.api.TaxApi;
import io.paradaux.treasury.internal.model.config.TaxCycleConfiguration;
import io.paradaux.treasury.model.tax.TaxCycleType;
import io.paradaux.treasury.services.TaxCycleRegistry;
import io.paradaux.treasury.services.TaxWebhookService;
import io.paradaux.treasury.services.impl.AdminConfirmationServiceImpl;
import java.time.Instant;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/** ADT-300: /tax trigger previews first and only fires on a confirmed repeat. */
class TaxCommandTriggerConfirmTest {

    private TaxCycleRegistry registry;
    private Message message;
    private MockedStatic<Bukkit> bukkit;
    private TaxCommand command;

    @BeforeEach
    void setUp() {
        registry = mock(TaxCycleRegistry.class);
        message = mock(Message.class);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
        command = new TaxCommand(
                mock(TaxApi.class),
                registry,
                mock(TaxCycleConfiguration.class),
                mock(TaxWebhookService.class),
                message,
                new AdminConfirmationServiceImpl());
    }

    @AfterEach
    void tearDown() {
        bukkit.close();
    }

    private static Player admin() {
        Player player = mock(Player.class);
        when(player.getName()).thenReturn("Admin");
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        return player;
    }

    @Test
    void firstRunOnlyPreviews() {
        Player admin = admin();

        command.trigger(admin, "weekly");

        verify(message).send(eq(admin), eq("treasury.tax.trigger.confirm"), any(Object[].class));
        verify(registry, never())
                .startSession(any(), any(Instant.class), org.mockito.ArgumentMatchers.anyBoolean(), any());
    }

    @Test
    void confirmedRepeatFires() {
        Player admin = admin();

        command.trigger(admin, "weekly");
        command.triggerConfirm(admin, "weekly");

        verify(registry).startSession(eq(TaxCycleType.WEEKLY), any(Instant.class), eq(true), eq("Admin"));
    }

    @Test
    void confirmWithoutAPreview_doesNotFire() {
        Player admin = admin();

        command.triggerConfirm(admin, "weekly");

        verify(message).send(eq(admin), eq("treasury.admin.confirm.expired"), any(Object[].class));
        verify(registry, never())
                .startSession(any(), any(Instant.class), org.mockito.ArgumentMatchers.anyBoolean(), any());
    }

    @Test
    void confirmForADifferentCycle_doesNotFire() {
        Player admin = admin();

        command.trigger(admin, "weekly");
        command.triggerConfirm(admin, "daily");

        verify(registry, never())
                .startSession(any(), any(Instant.class), org.mockito.ArgumentMatchers.anyBoolean(), any());
    }

    @Test
    void consoleConfirmFiresInOneCall() {
        CommandSender console = mock(CommandSender.class);
        when(console.getName()).thenReturn("CONSOLE");

        command.triggerConfirm(console, "daily");

        verify(registry).startSession(eq(TaxCycleType.DAILY), any(Instant.class), eq(true), eq("CONSOLE"));
    }
}
