package io.paradaux.chestshop.utils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.bukkit.Material;

/**
 * Finds names (custom-item ids, aliases) that the vanilla material lookups also resolve, so an
 * operator sees them in the log before a sign could mean a different item (ADT-265).
 */
public final class ItemNameCollisions {

    private ItemNameCollisions() {}

    /**
     * Each name that {@link Material#matchMaterial} or {@link MaterialUtil#resolveMaterial} resolves,
     * as {@code name -> MATERIAL}, in the order given. Blank names are skipped.
     */
    public static List<String> collisions(Collection<String> names) {
        List<String> found = new ArrayList<>();
        for (String name : names) {
            if (name == null || name.isBlank()) {
                continue;
            }
            Material exact = Material.matchMaterial(name);
            Material material = exact != null ? exact : resolve(name);
            if (material != null) {
                found.add(name + " -> " + material.name() + (exact != null ? " (exact)" : " (prefix)"));
            }
        }
        return found;
    }

    private static Material resolve(String name) {
        try {
            return MaterialUtil.resolveMaterial(name);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
