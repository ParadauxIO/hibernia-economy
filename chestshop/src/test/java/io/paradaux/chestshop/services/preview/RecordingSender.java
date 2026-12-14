package io.paradaux.chestshop.services.preview;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.entity.Player;

/** Records what would have been written to each viewer, as {@code kind:playerName:entityId[,id...]}. */
public final class RecordingSender implements PreviewPacketSender {

    public final List<String> sent = new ArrayList<>();
    final List<PacketPreview> spawned = new ArrayList<>();

    @Override
    public void spawn(Player viewer, PacketPreview preview) {
        sent.add("spawn:" + viewer.getName() + ":" + preview.entityId());
        spawned.add(preview);
    }

    @Override
    public void update(Player viewer, PacketPreview preview) {
        sent.add("update:" + viewer.getName() + ":" + preview.entityId());
    }

    @Override
    public void destroy(Player viewer, int[] entityIds) {
        StringBuilder ids = new StringBuilder();
        for (int id : entityIds) ids.append(ids.isEmpty() ? "" : ",").append(id);
        sent.add("destroy:" + viewer.getName() + ":" + ids);
    }

    public void clear() {
        sent.clear();
    }
}
