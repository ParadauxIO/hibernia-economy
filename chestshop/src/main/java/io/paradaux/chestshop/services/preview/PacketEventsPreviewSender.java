package io.paradaux.chestshop.services.preview;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.netty.buffer.UnpooledByteBufAllocationHelper;
import com.github.retrooper.packetevents.netty.channel.ChannelHelper;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.world.Location;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3f;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import java.util.List;
import java.util.Optional;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

/**
 * Sends previews as client-side {@code item_display} entities through PacketEvents. This is the only
 * class (besides {@link PreviewRenderers}, which names it) that references PacketEvents, so the
 * plugin loads without it; it is only instantiated after {@code packetevents} is confirmed enabled.
 *
 * <p>Entity data indices for Minecraft 26.3, read from the 26.3 server jar's static
 * {@code EntityDataAccessor} initialisers (indices are assigned in declaration order, continuing
 * from the superclass):
 * <pre>
 *  Entity:      0 shared flags, 1 air, 2 custom name (Optional&lt;Component&gt;), 3 custom name visible,
 *               4 silent, 5 no gravity, 6 pose, 7 ticks frozen
 *  Display:     8 interpolation start delay, 9 transformation interpolation duration,
 *               10 pos/rot interpolation duration, 11 translation, 12 scale (Vector3f),
 *               13 left rotation, 14 right rotation, 15 billboard constraints (byte),
 *               16 brightness, 17 view range, 18 shadow radius, 19 shadow strength,
 *               20 width, 21 height, 22 glow colour override
 *  ItemDisplay: 23 item stack, 24 item display context (byte)
 * </pre>
 * Enum ids from the same jar: {@code Display.BillboardConstraints} FIXED 0, VERTICAL 1, HORIZONTAL 2,
 * CENTER 3; {@code ItemDisplayContext} NONE 0 ... HEAD 5, GUI 6, GROUND 7, FIXED 8.
 */
public final class PacketEventsPreviewSender implements PreviewPacketSender {

    private static final int CUSTOM_NAME = 2;
    private static final int CUSTOM_NAME_VISIBLE = 3;
    private static final int SCALE = 12;
    private static final int BILLBOARD = 15;
    private static final int ITEM = 23;
    private static final int ITEM_DISPLAY_CONTEXT = 24;

    private static final byte BILLBOARD_CENTER = 3;
    private static final byte CONTEXT_GROUND = 7;

    /** Initialise conversion and packet codecs at enable, before the first dense chunk is sent. */
    static void warmup() {
        var zero = new java.util.UUID(0, 0);
        encodeMetadata(new PacketPreview(
                0, zero, zero, 0, 0, 0, new org.bukkit.inventory.ItemStack(org.bukkit.Material.STONE), "", 1));
    }

    @Override
    public void spawn(Player viewer, PacketPreview preview) {
        // The preview floats one block above the sign, centred on the block.
        Location at = new Location(preview.x() + 0.5, preview.y() + 1, preview.z() + 0.5, 0f, 0f);
        send(
                viewer,
                new WrapperPlayServerSpawnEntity(
                        preview.entityId(),
                        preview.uuid(),
                        EntityTypes.ITEM_DISPLAY,
                        at,
                        0f,
                        0,
                        new Vector3d(0, 0, 0)));
        update(viewer, preview);
    }

    /**
     * The metadata packet is encoded once per preview and its bytes are copied to each viewer (PAR-620):
     * converting and encoding the item, lore above all, was most of the cost of sending a preview. A
     * server encodes for its own version whoever the viewer is, so the bytes are the same for everyone.
     */
    @Override
    public void update(Player viewer, PacketPreview preview) {
        byte[] packet = preview.metadata(PacketEventsPreviewSender::encodeMetadata);
        Object channel = PacketEvents.getAPI().getPlayerManager().getChannel(viewer);
        // Each viewer gets its own buffer, never a view of the cached array. PacketEvents re-encodes a
        // packet into the buffer it arrived in once another plugin's listener has decoded it
        // (LibsDisguises reads entity metadata), and the channel releases the buffer after writing it.
        Object buffer = ChannelHelper.pooledByteBuf(channel);
        ByteBufHelper.writeBytes(buffer, packet);
        PacketEvents.getAPI().getProtocolManager().sendPacket(channel, buffer);
    }

    /** What {@code sendPacket(viewer, wrapper)} puts on the wire for this preview: the packet id, then the body. */
    private static byte[] encodeMetadata(PacketPreview preview) {
        String name = preview.name();
        float scale = preview.scale();
        List<EntityData<?>> data = List.of(
                new EntityData<>(
                        CUSTOM_NAME,
                        EntityDataTypes.OPTIONAL_ADV_COMPONENT,
                        name.isEmpty() ? Optional.<Component>empty() : Optional.of(Component.text(name))),
                new EntityData<>(CUSTOM_NAME_VISIBLE, EntityDataTypes.BOOLEAN, !name.isEmpty()),
                new EntityData<>(SCALE, EntityDataTypes.VECTOR3F, new Vector3f(scale, scale, scale)),
                new EntityData<>(BILLBOARD, EntityDataTypes.BYTE, BILLBOARD_CENTER),
                new EntityData<>(
                        ITEM, EntityDataTypes.ITEMSTACK, SpigotConversionUtil.fromBukkitItemStack(preview.item())),
                new EntityData<>(ITEM_DISPLAY_CONTEXT, EntityDataTypes.BYTE, CONTEXT_GROUND));
        WrapperPlayServerEntityMetadata packet = new WrapperPlayServerEntityMetadata(preview.entityId(), data);
        Object buffer = UnpooledByteBufAllocationHelper.buffer();
        try {
            packet.setBuffer(buffer);
            packet.writeVarInt(packet.getNativePacketId());
            packet.write();
            return ByteBufHelper.copyBytes(buffer);
        } finally {
            ByteBufHelper.release(buffer);
        }
    }

    @Override
    public void destroy(Player viewer, int[] entityIds) {
        send(viewer, new WrapperPlayServerDestroyEntities(entityIds));
    }

    private static void send(Player viewer, PacketWrapper<?> packet) {
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, packet);
    }
}
