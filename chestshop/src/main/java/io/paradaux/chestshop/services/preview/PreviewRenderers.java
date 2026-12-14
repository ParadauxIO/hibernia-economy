package io.paradaux.chestshop.services.preview;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

/** Picks the preview renderer for this server: packet entities when PacketEvents is running, else real entities. */
public final class PreviewRenderers {

    private PreviewRenderers() {}

    public static PreviewRenderer create(JavaPlugin plugin) {
        if (plugin.getServer().getPluginManager().isPluginEnabled("packetevents")) {
            try {
                PreviewRenderer renderer = packetRenderer();
                plugin.getLogger().info("PacketEvents found: shop previews are sent as client-side entities.");
                return renderer;
            } catch (LinkageError e) {
                plugin.getLogger().warning("PacketEvents is present but unusable (" + e + "); using real entities.");
            }
        }
        return new EntityPreviewRenderer(plugin);
    }

    /** Kept in its own method so PacketEvents classes are only resolved when this is actually called. */
    private static PreviewRenderer packetRenderer() {
        return new PacketPreviewRenderer(
                new PacketEventsPreviewSender(), world -> Bukkit.getUnsafe().nextEntityId(world));
    }
}
