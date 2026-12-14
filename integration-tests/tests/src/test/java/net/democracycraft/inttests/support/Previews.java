package net.democracycraft.inttests.support;

import io.paradaux.mockclient.MockPlayer;
import io.paradaux.mockclient.MockPlayer.TrackedEntity;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;

/**
 * What a real client sees of ChestShop's floating item previews (PAR-591). With PacketEvents they
 * are client-side-only {@code item_display} entities; without it they are real server entities.
 * Either way the client receives the same spawn and metadata packets, which is what is read here.
 *
 * <p>Entity data indices for Minecraft 26.3: custom name 2, name visible 3, scale 12, billboard 15
 * (CENTER = 3), item 23, display context 24 (GROUND = 7).
 */
public final class Previews {

    public static final int NAME = 2, NAME_VISIBLE = 3, SCALE = 12, BILLBOARD = 15, ITEM = 23, CONTEXT = 24;
    public static final int BILLBOARD_CENTER = 3, CONTEXT_GROUND = 7;

    /** The metadata a preview shows, decoded. */
    public record View(int itemId, int itemCount, String name, boolean nameVisible, float scale, int billboard,
                       int context) {}

    /** Whether the server under test runs PacketEvents (the server is the single source of truth). */
    public static boolean packetEvents() {
        return RconClient.send("diag plugin packetevents").trim().startsWith("enabled=true");
    }

    /** Every item_display entity this client currently holds. */
    public static List<TrackedEntity> displays(MockPlayer player) {
        return player.entities(EntityType.ITEM_DISPLAY);
    }

    /** The preview above {@code shop}'s sign that this client holds, if any. */
    public static Optional<TrackedEntity> at(MockPlayer player, ChestShopFixture shop) {
        double x = shop.signPos().x() + 0.5, y = shop.signPos().y() + 1, z = shop.signPos().z() + 0.5;
        return displays(player).stream()
                .filter(e -> Math.abs(e.x() - x) < 0.01 && Math.abs(e.y() - y) < 0.01 && Math.abs(e.z() - z) < 0.01)
                .findFirst();
    }

    /** Wait until the client holds the shop's preview with its metadata (spawn and data arrive in order). */
    public static TrackedEntity awaitAt(MockPlayer player, ChestShopFixture shop, Duration timeout) {
        return Await.until(player.getUsername() + " to hold the preview above " + shop.signPos(),
                () -> at(player, shop).filter(e -> e.data().containsKey(ITEM)).orElse(null), e -> e != null, timeout);
    }

    /** Wait until the client no longer holds a preview above the shop. */
    public static void awaitNone(MockPlayer player, ChestShopFixture shop, Duration timeout) {
        Await.until(player.getUsername() + " to hold no preview above " + shop.signPos(),
                () -> at(player, shop).isPresent(), present -> !present, timeout);
    }

    /** Real server-side ItemDisplay entities at the shop's preview spot (always zero for packet previews). */
    public static int realDisplays(ChestShopFixture shop) {
        String reply = RconClient.send("diag displays world " + shop.signPos().x() + " " + shop.signPos().y()
                + " " + shop.signPos().z()).trim();
        Matcher m = Pattern.compile("count=(\\d+)").matcher(reply);
        if (!m.find()) throw new IllegalStateException("unexpected /diag displays reply: " + reply);
        return Integer.parseInt(m.group(1));
    }

    public static View view(TrackedEntity entity) {
        Map<Integer, Object> data = entity.data();
        ItemStack item = (ItemStack) data.get(ITEM);
        return new View(item == null ? -1 : item.getId(), item == null ? 0 : item.getAmount(),
                plain(data.get(NAME)), Boolean.TRUE.equals(data.get(NAME_VISIBLE)), scale(data.get(SCALE)),
                number(data.get(BILLBOARD)), number(data.get(CONTEXT)));
    }

    /** The protocol id this server gives {@code material}, learnt the way a client learns it: from an inventory slot. */
    public static int protocolItemId(MockPlayer player, String material) {
        Inv.clear(player.getUsername());
        var slot = player.awaitClientboundAfter(() -> Inv.give(player.getUsername(), material, 1),
                org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundContainerSetSlotPacket.class,
                p -> p.getItem() != null && p.getItem().getAmount() == 1, Duration.ofSeconds(10));
        Inv.clear(player.getUsername());
        return slot.getItem().getId();
    }

    private static String plain(Object value) {
        if (value instanceof Optional<?> o) return o.map(Previews::plain).orElse("");
        if (value instanceof TextComponent c) return c.content();
        if (value instanceof Component c) return c.toString();
        return value == null ? "" : value.toString();
    }

    private static float scale(Object value) {
        if (value instanceof org.cloudburstmc.math.vector.Vector3f v) return v.getX();
        return -1f;
    }

    private static int number(Object value) {
        return value instanceof Number n ? n.intValue() : -1;
    }

    private Previews() {}
}
