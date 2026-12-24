package io.paradaux.chestshop.services.preview;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

/** Picks the preview renderer for this server: packet entities when PacketEvents is running, else real entities. */
public final class PreviewRenderers {

    private PreviewRenderers() {}

    public static PreviewRenderer create(JavaPlugin plugin) {
        if (plugin.getServer().getPluginManager().isPluginEnabled("packetevents")) {
            try {
                PreviewRenderer renderer = packetRenderer(plugin);
                plugin.getLogger().info("PacketEvents found: shop previews are sent as client-side entities.");
                return renderer;
            } catch (LinkageError e) {
                plugin.getLogger().warning("PacketEvents is present but unusable (" + e + "); using real entities.");
            }
        }
        return new EntityPreviewRenderer(plugin);
    }

    /** Kept in its own method so PacketEvents classes are only resolved when this is actually called. */
    private static PreviewRenderer packetRenderer(JavaPlugin plugin) {
        PacketEventsPreviewSender.warmup();
        return new PacketPreviewRenderer(
                new PacedPreviewSender(
                        new PacketEventsPreviewSender(),
                        task -> plugin.getServer().getScheduler().runTaskLater(plugin, task, 1L),
                        System::nanoTime),
                world -> Bukkit.getUnsafe().nextEntityId(world));
    }
}
