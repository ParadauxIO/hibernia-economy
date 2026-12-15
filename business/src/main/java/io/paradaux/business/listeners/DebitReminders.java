package io.paradaux.business.listeners;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.Business;
import io.paradaux.business.commands.DirectDebitCommands;
import io.paradaux.business.internal.model.directdebit.DirectDebitMandate;
import io.paradaux.business.internal.model.directdebit.DirectDebitStatus;
import io.paradaux.business.mappers.DirectDebitMapper;
import io.paradaux.business.services.DirectDebitService;
import io.paradaux.business.services.OnlineRosterCache;
import io.paradaux.business.threading.BusinessMessages;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

@Slf4j
@Singleton
public class DebitReminders implements Listener {
    private final Business plugin;
    private final DirectDebitService service;
    private final DirectDebitMapper mapper;
    private final DirectDebitCommands commands;
    private final BusinessMessages messages;
    private final OnlineRosterCache roster;
    private final ConcurrentHashMap<UUID, Set<Long>> seen = new ConcurrentHashMap<>();

    @Inject
    public DebitReminders(
            Business plugin,
            DirectDebitService service,
            DirectDebitMapper mapper,
            DirectDebitCommands commands,
            BusinessMessages messages,
            OnlineRosterCache roster) {
        this.plugin = plugin;
        this.service = service;
        this.mapper = mapper;
        this.commands = commands;
        this.messages = messages;
        this.roster = roster;
    }

    @EventHandler
    public void join(PlayerJoinEvent event) {
        UUID player = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, () -> remind(player), 40L);
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        seen.remove(event.getPlayer().getUniqueId());
    }

    void remind(UUID player) {
        if (!service.isEnabled() || !roster.snapshot().contains(player)) return;
        var now = LocalDateTime.now(ZoneOffset.UTC);
        var pending = service.listForPayer(player).stream()
                .filter(m -> m.getStatus() == DirectDebitStatus.PENDING
                        && m.getExpiresAt().isAfter(now))
                .toList();
        if (pending.isEmpty()) return;
        messages.send(player, "business.debit.pending", "count", pending.size());
        pending.stream().limit(3).forEach(m -> prompt(player, m));
    }

    public void schedule() {
        Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::poll, 200L, 400L);
    }

    // External proposals arrive outside Bukkit. Overlap polls and deduplicate per session.
    void poll() {
        try {
            var online = roster.snapshot();
            if (online.isEmpty() || !service.isEnabled()) return;
            var now = LocalDateTime.now(ZoneOffset.UTC);
            for (var m : mapper.recentRequests(now.minusMinutes(2), now)) {
                UUID player = UUID.fromString(m.getPayerUuid());
                if (online.contains(player)) prompt(player, m);
            }
        } catch (RuntimeException e) {
            log.warn("Could not check new debit proposals", e);
        }
    }

    private void prompt(UUID player, DirectDebitMandate m) {
        if (!seen.computeIfAbsent(player, ignored -> ConcurrentHashMap.newKeySet())
                .add(m.getMandateId())) return;
        messages.send(
                player,
                "business.debit.propose.received",
                "id",
                m.getMandateId(),
                "firm",
                commands.payee(m),
                "terms",
                commands.terms(m),
                "reference",
                m.getReference(),
                "expires",
                m.getExpiresAt().toLocalDate());
    }
}
