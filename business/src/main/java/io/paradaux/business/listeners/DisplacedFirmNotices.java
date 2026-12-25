package io.paradaux.business.listeners;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.Business;
import io.paradaux.business.services.DisplacedFirmService;
import io.paradaux.business.services.OnlineRosterCache;
import io.paradaux.business.threading.BusinessMessages;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/**
 * Tells a proprietor, when they next join, that their firm was renamed because a player took its
 * name (PAR-501). The proprietor is usually offline when it happens, so the online notification is
 * not enough. {@link DisplacedFirmService} asks the database nothing unless the namespace is enforced.
 */
@Singleton
public class DisplacedFirmNotices implements Listener {
    private static final Logger LOG = Logger.getLogger(DisplacedFirmNotices.class.getName());

    private final Business plugin;
    private final DisplacedFirmService displaced;
    private final BusinessMessages messages;
    private final OnlineRosterCache roster;

    @Inject
    public DisplacedFirmNotices(
            Business plugin, DisplacedFirmService displaced, BusinessMessages messages, OnlineRosterCache roster) {
        this.plugin = plugin;
        this.displaced = displaced;
        this.messages = messages;
        this.roster = roster;
    }

    @EventHandler
    public void join(PlayerJoinEvent event) {
        UUID player = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, () -> notice(player), 40L);
    }

    void notice(UUID player) {
        if (!roster.snapshot().contains(player)) return;
        try {
            for (var firm : displaced.renamedFirmsOf(player)) {
                messages.send(
                        player,
                        DisplacedFirmService.RENAMED_MESSAGE_KEY,
                        "old",
                        firm.getEventName(),
                        "new",
                        firm.getDisplayName(),
                        "player",
                        firm.getPlayerName());
            }
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Could not check renamed firms for " + player, e);
        }
    }
}
