package io.paradaux.business.listeners;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.Business;
import io.paradaux.business.services.WrappedService;
import io.paradaux.business.services.WrappedService.FirmWrapped;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/**
 * Tells a player at login that their firm's Wrapped is ready (PAR-657). Registered always and
 * does nothing while the {@code business.wrapped} flag is off. One message, however many firms.
 */
@Slf4j
@Singleton
public class WrappedReminders implements Listener {

    /** Three seconds, so the message does not scroll away with the join spam. */
    static final long DELAY_TICKS = 60L;

    private final Business plugin;
    private final BusinessMessages messages;
    private final FeatureFlagApi flags;
    private final WrappedService wrapped;

    @Inject
    public WrappedReminders(Business plugin, BusinessMessages messages, FeatureFlagApi flags, WrappedService wrapped) {
        this.plugin = plugin;
        this.messages = messages;
        this.flags = flags;
        this.wrapped = wrapped;
    }

    @EventHandler
    public void join(PlayerJoinEvent event) {
        if (!flags.isEnabled(WrappedService.FLAG)) {
            return;
        }
        UUID player = event.getPlayer().getUniqueId();
        plugin.getServer().getScheduler().runTaskLaterAsynchronously(plugin, () -> remind(player), DELAY_TICKS);
    }

    void remind(UUID player) {
        // Checked again: the flag can change during the delay.
        if (!flags.isEnabled(WrappedService.FLAG)) {
            return;
        }
        try {
            List<FirmWrapped> pending = wrapped.pendingReminders(player);
            if (pending.size() == 1) {
                FirmWrapped only = pending.get(0);
                messages.send(
                        player,
                        "business.wrapped.reminder",
                        "year",
                        only.edition().edition(),
                        "firm",
                        only.firmName(),
                        "firmId",
                        only.firmId());
            } else if (!pending.isEmpty()) {
                messages.send(
                        player,
                        "business.wrapped.reminder.many",
                        "year",
                        pending.get(0).edition().edition(),
                        "count",
                        pending.size());
            }
        } catch (RuntimeException e) {
            // Best-effort: a reminder must never surface as an uncaught async scheduler error.
            log.warn("Could not check the Wrapped reminder for {}", player, e);
        }
    }
}
