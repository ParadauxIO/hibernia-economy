package io.paradaux.chestshop.utils.encoding;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.bukkit.configuration.file.YamlRepresenter;
import org.bukkit.configuration.serialization.ConfigurationSerializable;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.bukkit.inventory.ItemStack;
import org.yaml.snakeyaml.nodes.Node;

/**
 * Writes an item as the same YAML text every time, because a stored code is found by that text.
 *
 * <p>Paper leaves two orders open. The components of an item come out in the order of a hash map,
 * which differs between an item in the world and the same item read back from the store. The
 * {@code hidden_components} list comes from a {@code Set.of}, which Java orders differently in every
 * run. Neither order means anything to the game, so both are sorted here (PAR-674).
 */
public final class StableItemRepresenter extends YamlRepresenter {

    private static final String HIDDEN_COMPONENTS = "hidden_components:[";

    public StableItemRepresenter() {
        multiRepresenters.put(ConfigurationSerializable.class, new RepresentSerializable());
    }

    private final class RepresentSerializable extends RepresentMap {
        @Override
        public Node representData(Object data) {
            ConfigurationSerializable serializable = (ConfigurationSerializable) data;
            Map<String, Object> values = new LinkedHashMap<>();
            values.put(
                    ConfigurationSerialization.SERIALIZED_TYPE_KEY,
                    ConfigurationSerialization.getAlias(serializable.getClass()));
            values.putAll(serializable.serialize());
            if (serializable instanceof ItemStack) {
                values.computeIfPresent("components", (key, components) -> sorted(components));
            }
            return super.representData(values);
        }
    }

    private static Object sorted(Object components) {
        if (!(components instanceof Map<?, ?> map)) {
            return components;
        }
        Map<String, Object> sorted = new TreeMap<>();
        map.forEach((name, value) ->
                sorted.put(String.valueOf(name), value instanceof String snbt ? sortHiddenComponents(snbt) : value));
        return sorted;
    }

    /**
     * Sorts every {@code hidden_components} list in a component's SNBT, including those of items held
     * inside it. Quoted text is copied as it is, so a book that merely mentions the name is not changed.
     */
    static String sortHiddenComponents(String snbt) {
        if (!snbt.contains(HIDDEN_COMPONENTS)) {
            return snbt;
        }
        StringBuilder out = new StringBuilder(snbt.length());
        int i = 0;
        while (i < snbt.length()) {
            int end;
            char c = snbt.charAt(i);
            if (c == '"' || c == '\'') {
                end = endOfQuote(snbt, i);
                out.append(snbt, i, end);
            } else if (snbt.startsWith(HIDDEN_COMPONENTS, i) && startsKey(snbt, i)) {
                int from = i + HIDDEN_COMPONENTS.length();
                // Component ids cannot contain a bracket or a comma.
                end = snbt.indexOf(']', from);
                if (end < 0) {
                    return snbt;
                }
                String[] ids = snbt.substring(from, end).split(",");
                Arrays.sort(ids);
                out.append(HIDDEN_COMPONENTS).append(String.join(",", ids));
            } else {
                end = i + 1;
                out.append(c);
            }
            i = end;
        }
        return out.toString();
    }

    private static boolean startsKey(String snbt, int at) {
        return at > 0 && (snbt.charAt(at - 1) == '{' || snbt.charAt(at - 1) == ',');
    }

    /** The index after the quoted string that starts at {@code open}. */
    private static int endOfQuote(String snbt, int open) {
        char quote = snbt.charAt(open);
        for (int i = open + 1; i < snbt.length(); i++) {
            char c = snbt.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == quote) {
                return i + 1;
            }
        }
        return snbt.length();
    }
}
