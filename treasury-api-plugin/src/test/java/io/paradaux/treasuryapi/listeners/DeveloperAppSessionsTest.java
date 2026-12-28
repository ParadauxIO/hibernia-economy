package io.paradaux.treasuryapi.listeners;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasuryapi.TreasuryAPI;
import io.paradaux.treasuryapi.model.apps.PendingGrant;
import io.paradaux.treasuryapi.model.apps.WaitingGrant;
import io.paradaux.treasuryapi.services.DeveloperGrantService;
import io.paradaux.treasuryapi.services.PendingGrantCache;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DeveloperAppSessionsTest {

    private final UUID uuid = UUID.randomUUID();
    private final TreasuryAPI plugin = mock(TreasuryAPI.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
    private final DeveloperGrantService grants = mock(DeveloperGrantService.class);
    private final PendingGrantCache cache = new PendingGrantCache();
    private final Message message = mock(Message.class);
    private final Player player = mock(Player.class);
    private final PermissionAttachment attachment = mock(PermissionAttachment.class);
    private DeveloperAppSessions sessions;

    @BeforeEach
    void setUp() {
        Server server = plugin.getServer();
        BukkitScheduler scheduler = server.getScheduler();
        when(scheduler.runTask(any(org.bukkit.plugin.Plugin.class), any(Runnable.class)))
                .thenAnswer(call -> {
                    call.<Runnable>getArgument(1).run();
                    return null;
                });
        when(server.getPlayer(uuid)).thenReturn(player);
        when(player.getUniqueId()).thenReturn(uuid);
        when(player.addAttachment(plugin, DeveloperAppSessions.PERMISSION, true))
                .thenReturn(attachment);
        sessions = new DeveloperAppSessions(plugin, grants, cache, message);
    }

    private void join() {
        PlayerJoinEvent event = mock(PlayerJoinEvent.class);
        when(event.getPlayer()).thenReturn(player);
        sessions.join(event);
    }

    private static PendingGrant pending(String id) {
        PendingGrant grant = new PendingGrant();
        grant.setPublicId(id);
        return grant;
    }

    private WaitingGrant waiting(UUID approver, String id) {
        WaitingGrant grant = new WaitingGrant();
        grant.setApproverUuid(approver);
        grant.setPublicId(id);
        return grant;
    }

    @Test
    void remindsOncePerGrantPerSession() {
        when(grants.available(uuid)).thenReturn(true);
        when(grants.pending(uuid)).thenReturn(List.of(pending("a"), pending("b")));
        when(grants.availableAmong(anySet())).thenReturn(Set.of(uuid));
        when(grants.waiting())
                .thenReturn(List.of(waiting(uuid, "a"), waiting(uuid, "b"), waiting(UUID.randomUUID(), "z")));

        join();
        sessions.welcome(uuid);
        sessions.poll();

        verify(message, times(1)).send(player, "treasuryapi.apps.reminder");
        assertThat(cache.get(uuid)).containsExactly("a", "b");

        when(grants.waiting()).thenReturn(List.of(waiting(uuid, "c")));
        sessions.poll();
        verify(message, times(2)).send(player, "treasuryapi.apps.reminder");

        PlayerQuitEvent quit = mock(PlayerQuitEvent.class);
        when(quit.getPlayer()).thenReturn(player);
        sessions.quit(quit);
        assertThat(cache.get(uuid)).isEmpty();
        join();
        sessions.poll();
        verify(message, times(3)).send(player, "treasuryapi.apps.reminder");
    }

    @Test
    void showsTheCommandOnlyWhileTheFeatureIsOpen() {
        when(grants.availableAmong(anySet())).thenReturn(Set.of(uuid));
        join();
        sessions.poll();
        sessions.poll();
        verify(player, times(1)).addAttachment(plugin, DeveloperAppSessions.PERMISSION, true);
        verify(player, times(1)).updateCommands();

        when(grants.availableAmong(anySet())).thenReturn(Set.of());
        sessions.poll();
        verify(player).removeAttachment(attachment);
        verify(player, times(2)).updateCommands();
    }

    @Test
    void readsNoGrantsForAPlayerItIsClosedTo() {
        when(grants.availableAmong(anySet())).thenReturn(Set.of());
        join();
        sessions.welcome(uuid);
        sessions.poll();

        verify(grants, never()).pending(uuid);
        verify(grants, never()).waiting();
        verify(player, never()).addAttachment(plugin, DeveloperAppSessions.PERMISSION, true);
        verify(message, never()).send(player, "treasuryapi.apps.reminder");
    }

    @Test
    void joiningQueriesOffTheServerThread() {
        join();

        verify(grants, never()).available(uuid);
        verify(plugin.getServer().getAsyncScheduler()).runDelayed(any(), any(), anyLong(), any());
    }
}
