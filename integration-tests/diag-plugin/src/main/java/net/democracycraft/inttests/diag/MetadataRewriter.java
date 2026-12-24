package net.democracycraft.inttests.diag;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;

/**
 * Stands in for a plugin that decodes entity metadata on its way to a client, as LibsDisguises does
 * in production. Once a listener has read a packet through a wrapper, PacketEvents re-encodes the
 * packet into the buffer it arrived in. For the named player this listener also replaces every
 * entity's custom name with a marker, so a sender that shared one buffer between viewers would
 * leak the marker to the others (PAR-620).
 *
 * <p>Only {@code /diag metadatarewrite} loads this class, so DcDiag starts without PacketEvents.
 */
final class MetadataRewriter extends PacketListenerAbstract {

    private static final int CUSTOM_NAME = 2;
    private static MetadataRewriter registered;

    private final Map<String, String> markerByPlayer = new ConcurrentHashMap<>();

    /** {@code /diag metadatarewrite <player> <marker>} or {@code /diag metadatarewrite off}. */
    static synchronized boolean command(CommandSender sender, String[] args) {
        if (args.length == 2 && args[1].equalsIgnoreCase("off")) {
            if (registered != null) {
                PacketEvents.getAPI().getEventManager().unregisterListener(registered);
                registered = null;
            }
            sender.sendMessage("metadatarewrite off");
            return true;
        }
        if (args.length != 3) {
            sender.sendMessage("usage: /diag metadatarewrite <player> <marker> | off");
            return true;
        }
        if (registered == null) {
            registered = new MetadataRewriter();
            PacketEvents.getAPI().getEventManager().registerListener(registered);
        }
        registered.markerByPlayer.put(args[1], args[2]);
        sender.sendMessage("metadatarewrite player=" + args[1] + " marker=" + args[2]);
        return true;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() != PacketType.Play.Server.ENTITY_METADATA) return;
        String name = event.getUser().getName();
        String marker = name == null ? null : markerByPlayer.get(name);
        if (marker == null) return;
        // Reading the packet through a wrapper is what makes PacketEvents write it back in place.
        WrapperPlayServerEntityMetadata packet = new WrapperPlayServerEntityMetadata(event);
        for (EntityData<?> data : packet.getEntityMetadata()) {
            if (data.getIndex() == CUSTOM_NAME
                    && data.getType() == EntityDataTypes.OPTIONAL_ADV_COMPONENT
                    && ((Optional<Component>) data.getValue()).isPresent()) {
                ((EntityData<Optional<Component>>) data).setValue(Optional.of(Component.text(marker)));
            }
        }
    }
}
