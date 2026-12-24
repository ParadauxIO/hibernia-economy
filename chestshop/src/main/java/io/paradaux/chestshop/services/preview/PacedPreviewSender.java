package io.paradaux.chestshop.services.preview;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.entity.Player;

/** Main-thread send queue. Rotate viewers after each send and retain only the last state per entity. */
@Slf4j
final class PacedPreviewSender implements PreviewPacketSender {
    static final int SENDS_PER_TICK = 32;
    private static final long NANOS = 1_500_000L;

    private record Send(PacketPreview preview, boolean spawn) {}

    private static final class Outbox {
        final LinkedHashMap<Integer, Send> sends = new LinkedHashMap<>();
        final LinkedHashSet<Integer> destroys = new LinkedHashSet<>();
    }

    private final LinkedHashMap<Player, Outbox> ready = new LinkedHashMap<>();
    private final PreviewPacketSender wire;
    private final Consumer<Runnable> nextTick;
    private final LongSupplier clock;
    private boolean scheduled;

    PacedPreviewSender(PreviewPacketSender wire, Consumer<Runnable> nextTick, LongSupplier clock) {
        this.wire = wire;
        this.nextTick = nextTick;
        this.clock = clock;
    }

    @Override
    public void spawn(Player viewer, PacketPreview preview) {
        Outbox box = ready.computeIfAbsent(viewer, ignored -> new Outbox());
        box.sends.put(preview.entityId(), new Send(preview, true));
        schedule();
    }

    @Override
    public void update(Player viewer, PacketPreview preview) {
        Outbox box = ready.computeIfAbsent(viewer, ignored -> new Outbox());
        // A pending spawn reads the latest metadata when it is actually delivered.
        box.sends.putIfAbsent(preview.entityId(), new Send(preview, false));
        schedule();
    }

    @Override
    public void destroy(Player viewer, int[] ids) {
        Outbox box = ready.computeIfAbsent(viewer, ignored -> new Outbox());
        for (int id : ids) {
            box.sends.remove(id);
            box.destroys.add(id);
        }
        schedule();
    }

    @Override
    public void forget(Player viewer) {
        ready.remove(viewer);
    }

    private void schedule() {
        if (scheduled || ready.isEmpty()) return;
        scheduled = true;
        nextTick.accept(this::drain);
    }

    private void drain() {
        long start = clock.getAsLong();
        try {
            for (int i = 0; i < SENDS_PER_TICK && !ready.isEmpty(); i++) {
                deliver();
                if (clock.getAsLong() - start >= NANOS) break;
            }
        } finally {
            scheduled = false;
            schedule();
        }
    }

    private void deliver() {
        var entry = ready.firstEntry();
        Outbox box = entry.getValue();
        Player viewer = entry.getKey();
        try {
            if (!box.destroys.isEmpty()) {
                int[] ids = new int[Math.min(256, box.destroys.size())];
                for (int i = 0; i < ids.length; i++) ids[i] = box.destroys.removeFirst();
                wire.destroy(viewer, ids);
            } else if (!box.sends.isEmpty()) {
                Send send = box.sends.pollFirstEntry().getValue();
                if (send.spawn()) wire.spawn(viewer, send.preview());
                else wire.update(viewer, send.preview());
            }
        } catch (RuntimeException failure) {
            log.warn("Could not deliver a shop preview to {}", viewer.getUniqueId(), failure);
        } finally {
            if (ready.get(viewer) == box) {
                if (box.destroys.isEmpty() && box.sends.isEmpty()) ready.remove(viewer);
                else ready.putLast(viewer, box);
            }
        }
    }

    @Override
    public void flush() {
        // Disable has already requested destruction of all live displays.
        for (Outbox box : ready.values()) box.sends.clear();
        while (!ready.isEmpty()) deliver();
    }
}
