package io.paradaux.treasuryapi.listeners;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasuryapi.TreasuryAPI;
import io.paradaux.treasuryapi.model.apps.PendingGrant;
import io.paradaux.treasuryapi.model.apps.WaitingGrant;
import io.paradaux.treasuryapi.services.DeveloperGrantService;
import io.paradaux.treasuryapi.services.PendingGrantCache;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.permissions.PermissionAttachment;

/**
 * Per-session state for developer apps: shows {@code /treasuryapi apps} only to players
 * the feature is open to, and reminds them once of each grant waiting on them. Database
 * work runs on the async scheduler; permissions and command trees change on the server thread.
 */
@Singleton
public class DeveloperAppSessions implements Listener {

    /** Carried only by the attachment made here; false by default in plugin.yml. */
    public static final String PERMISSION = "treasuryapi.apps";

    private static final long POLL_SECONDS = 20;

    private final TreasuryAPI plugin;
    private final DeveloperGrantService grants;
    private final PendingGrantCache cache;
    private final Message message;

    private final Set<UUID> online = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Set<String>> reminded = new ConcurrentHashMap<>();
    /** Written on the server thread only. */
    private final Map<UUID, PermissionAttachment> attachments = new ConcurrentHashMap<>();

    @Inject
    public DeveloperAppSessions(
            TreasuryAPI plugin, DeveloperGrantService grants, PendingGrantCache cache, Message message) {
        this.plugin = plugin;
        this.grants = grants;
        this.cache = cache;
        this.message = message;
    }

    @EventHandler
    public void join(PlayerJoinEvent event) {
        UUID player = event.getPlayer().getUniqueId();
        online.add(player);
        plugin.getServer().getAsyncScheduler().runDelayed(plugin, task -> welcome(player), 2, TimeUnit.SECONDS);
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        UUID player = event.getPlayer().getUniqueId();
        online.remove(player);
        reminded.remove(player);
        attachments.remove(player);
        cache.remove(player);
    }

    public void schedule() {
        plugin.getServer()
                .getAsyncScheduler()
                .runAtFixedRate(plugin, task -> poll(), POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
    }

    /** One player, shortly after joining. */
    void welcome(UUID player) {
        if (!online.contains(player)) return;
        try {
            boolean available = grants.available(player);
            show(player, available);
            if (!available) return;
            List<String> ids = grants.pending(player).stream()
                    .map(PendingGrant::getPublicId)
                    .toList();
            remind(player, ids);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "Could not check developer app requests", e);
        }
    }

    /** Picks up flag and role changes, and grants created on the web while their approver is online. */
    void poll() {
        try {
            Set<UUID> open = grants.availableAmong(Set.copyOf(online));
            online.forEach(player -> show(player, open.contains(player)));
            if (open.isEmpty()) return;
            List<WaitingGrant> waiting = grants.waiting();
            for (UUID player : open) {
                remind(
                        player,
                        waiting.stream()
                                .filter(grant -> grant.getApproverUuid().equals(player))
                                .map(WaitingGrant::getPublicId)
                                .toList());
            }
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "Could not check developer app requests", e);
        }
    }

    private void remind(UUID player, List<String> ids) {
        cache.put(player, ids);
        if (ids.isEmpty()) return;
        Set<String> seen = reminded.computeIfAbsent(player, ignored -> ConcurrentHashMap.newKeySet());
        long fresh = ids.stream().filter(seen::add).count();
        if (fresh == 0) return;
        onServerThread(player, online -> message.send(online, "treasuryapi.apps.reminder"));
    }

    private void show(UUID player, boolean available) {
        if (available == attachments.containsKey(player)) return;
        onServerThread(player, target -> {
            PermissionAttachment attachment = attachments.get(player);
            if (available && attachment == null) {
                attachments.put(player, target.addAttachment(plugin, PERMISSION, true));
                target.updateCommands();
            } else if (!available && attachment != null) {
                attachments.remove(player);
                target.removeAttachment(attachment);
                target.updateCommands();
            }
        });
    }

    private void onServerThread(UUID player, java.util.function.Consumer<Player> action) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            Player target = plugin.getServer().getPlayer(player);
            if (target != null) action.accept(target);
        });
    }
}
