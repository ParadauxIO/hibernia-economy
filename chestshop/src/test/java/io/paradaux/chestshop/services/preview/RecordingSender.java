package io.paradaux.chestshop.services.preview;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.entity.Player;

/**
 * Records what would have been written to each viewer, as {@code kind:playerName:entityId[,id...]}.
 * Like the real sender, it takes the metadata from the preview's cache and encodes only on a miss.
 */
public final class RecordingSender implements PreviewPacketSender {

    public final List<String> sent = new ArrayList<>();
    final List<PacketPreview> spawned = new ArrayList<>();
    /** The metadata each viewer received, as {@code playerName:entityId:item|name|scale}. */
    final List<String> metadata = new ArrayList<>();

    int encodings;

    @Override
    public void spawn(Player viewer, PacketPreview preview) {
        sent.add("spawn:" + viewer.getName() + ":" + preview.entityId());
        spawned.add(preview);
        deliverMetadata(viewer, preview);
    }

    @Override
    public void update(Player viewer, PacketPreview preview) {
        sent.add("update:" + viewer.getName() + ":" + preview.entityId());
        deliverMetadata(viewer, preview);
    }

    private void deliverMetadata(Player viewer, PacketPreview preview) {
        String packet = new String(preview.metadata(this::encode), UTF_8);
        metadata.add(viewer.getName() + ":" + preview.entityId() + ":" + packet);
    }

    private byte[] encode(PacketPreview preview) {
        encodings++;
        return (preview.item().getType() + "|" + preview.name() + "|" + preview.scale()).getBytes(UTF_8);
    }

    @Override
    public void destroy(Player viewer, int[] entityIds) {
        StringBuilder ids = new StringBuilder();
        for (int id : entityIds) ids.append(ids.isEmpty() ? "" : ",").append(id);
        sent.add("destroy:" + viewer.getName() + ":" + ids);
    }

    public void clear() {
        sent.clear();
        metadata.clear();
        encodings = 0;
    }
}
