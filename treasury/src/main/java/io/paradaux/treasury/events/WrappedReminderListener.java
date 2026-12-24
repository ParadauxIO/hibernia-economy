package io.paradaux.treasury.events;

import com.google.inject.Inject;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.services.WrappedService;
import java.util.OptionalInt;
import java.util.UUID;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/**
 * Tells a player at login that their Wrapped is ready (PAR-654). Registered always and does nothing
 * while the {@code treasury.wrapped} flag is off.
 */
public class WrappedReminderListener implements Listener {

    /** Three seconds, so the message does not scroll away with the join spam. */
    static final long DELAY_TICKS = 60L;

    private final Treasury plugin;
    private final Message message;
    private final FeatureFlagApi flags;
    private final WrappedService wrapped;

    @Inject
    public WrappedReminderListener(Treasury plugin, Message message, FeatureFlagApi flags, WrappedService wrapped) {
        this.plugin = plugin;
        this.message = message;
        this.flags = flags;
        this.wrapped = wrapped;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (!flags.isEnabled(WrappedService.FLAG)) {
            return;
        }
        UUID playerUuid = event.getPlayer().getUniqueId();
        plugin.getServer().getScheduler().runTaskLaterAsynchronously(plugin, () -> remind(playerUuid), DELAY_TICKS);
    }

    void remind(UUID playerUuid) {
        // Checked again: the flag can change during the delay.
        if (!flags.isEnabled(WrappedService.FLAG)) {
            return;
        }
        try {
            OptionalInt edition = wrapped.pendingReminder(playerUuid);
            if (edition.isPresent()) {
                message.send(playerUuid, "treasury.wrapped.reminder", "year", edition.getAsInt());
            }
        } catch (RuntimeException e) {
            // Best-effort: a reminder must never surface as an uncaught async scheduler error.
            plugin.getLogger().warning("Could not check the Wrapped reminder for " + playerUuid + ": " + e);
        }
    }
}
