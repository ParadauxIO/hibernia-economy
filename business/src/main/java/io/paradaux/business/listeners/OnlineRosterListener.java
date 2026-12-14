package io.paradaux.business.listeners;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.services.FirmPlayerNameIndex;
import io.paradaux.business.services.FirmSuggestionCache;
import io.paradaux.business.services.OnlineRosterCache;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * Maintains {@link OnlineRosterCache} on the main thread so the online-firm
 * tab-completer ({@code OnlineFirmNameResolver}) can read the roster off the
 * suggestion thread without touching live Bukkit state. (business/plugin-architecture/0003)
 */
@Singleton
public class OnlineRosterListener implements Listener {

    private final OnlineRosterCache roster;
    private final FirmSuggestionCache firmNames;
    private final FirmPlayerNameIndex playerNames;

    @Inject
    public OnlineRosterListener(
            OnlineRosterCache roster, FirmSuggestionCache firmNames, FirmPlayerNameIndex playerNames) {
        this.roster = roster;
        this.firmNames = firmNames;
        this.playerNames = playerNames;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        roster.add(event.getPlayer().getUniqueId());
        // Both are in-memory/async: warm the joiner's firm names and make their current name
        // completable immediately, without waiting for the next index refresh (PAR-592).
        firmNames.warm(event.getPlayer().getUniqueId());
        playerNames.record(event.getPlayer().getUniqueId(), event.getPlayer().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        roster.remove(event.getPlayer().getUniqueId());
    }
}
