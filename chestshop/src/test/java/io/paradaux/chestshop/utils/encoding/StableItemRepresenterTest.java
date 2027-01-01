package io.paradaux.chestshop.utils.encoding;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.chestshop.support.ServerTest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.configuration.serialization.ConfigurationSerializable;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** The order Paper happens to hand an item's data over in must not reach the stored text (PAR-674). */
class StableItemRepresenterTest extends ServerTest {

    /** An item whose serialised form is given, as MockBukkit does not reproduce Paper's. */
    private static final class SerialisedItem extends ItemStack {
        private final Object components;

        SerialisedItem(Object components) {
            super(Material.POTION);
            this.components = components;
        }

        @Override
        public Map<String, Object> serialize() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", "minecraft:potion");
            out.put("components", components);
            return out;
        }
    }

    private record Holder(Map<String, Object> components) implements ConfigurationSerializable {
        @Override
        public Map<String, Object> serialize() {
            return Map.of("components", components);
        }
    }

    private static String dump(Object value) {
        return new Yaml(new SafeConstructor(new LoaderOptions()), new StableItemRepresenter(), new DumperOptions())
                .dump(value);
    }

    private static Map<String, Object> map(Object... entries) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) {
            out.put((String) entries[i], entries[i + 1]);
        }
        return out;
    }

    @Test
    void oneItemGivesOneText_whateverOrderItsDataComesIn() {
        String one = dump(new SerialisedItem(map(
                "minecraft:tooltip_display", "{hidden_components:[\"minecraft:b\",\"minecraft:a\"]}",
                "minecraft:custom_name", "\"Fireball Elixir\"",
                "minecraft:max_stack_size", 1)));
        String other = dump(new SerialisedItem(map(
                "minecraft:max_stack_size", 1,
                "minecraft:custom_name", "\"Fireball Elixir\"",
                "minecraft:tooltip_display", "{hidden_components:[\"minecraft:a\",\"minecraft:b\"]}")));

        assertThat(one).isEqualTo(other).contains("Fireball Elixir").startsWith("==: ");
    }

    @Test
    void itemsThatDifferKeepDifferentTexts() {
        assertThat(dump(new SerialisedItem(map("minecraft:custom_name", "\"Fireball Elixir\""))))
                .isNotEqualTo(dump(new SerialisedItem(map("minecraft:custom_name", "\"Long Invisibility\""))));
    }

    @Test
    void componentsInAnUnknownFormAreWrittenAsTheyAre() {
        assertThat(dump(new SerialisedItem("as is"))).contains("components: as is");
    }

    @Test
    void onlyItemsAreSorted() {
        String text = dump(new Holder(map("b", 1, "a", 2)));

        assertThat(text.indexOf("b: 1")).isLessThan(text.indexOf("a: 2"));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '~',
            value = {
                // the list on its own, and after another entry
                "{hidden_components:[\"c\",\"a\",\"b\"]} | {hidden_components:[\"a\",\"b\",\"c\"]}",
                "{hide_tooltip:1b,hidden_components:[\"b\",\"a\"]} | {hide_tooltip:1b,hidden_components:[\"a\",\"b\"]}",
                // items held inside a shulker box
                "[{item:{d:{hidden_components:[\"b\",\"a\"]}}},{item:{d:{hidden_components:[\"d\",\"c\"]}}}]"
                        + " | [{item:{d:{hidden_components:[\"a\",\"b\"]}}},{item:{d:{hidden_components:[\"c\",\"d\"]}}}]",
                // text before the list, with an escaped quote in it
                "{name:\"a \\\" b\",hidden_components:[\"b\",\"a\"]} | {name:\"a \\\" b\",hidden_components:[\"a\",\"b\"]}",
            })
    void sortsEveryList(String snbt, String sorted) {
        assertThat(StableItemRepresenter.sortHiddenComponents(snbt)).isEqualTo(sorted);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{hidden_components:[]}",
                "{pages:[\"{hidden_components:[b,a]}\"]}", // a book that mentions the name
                "{pages:['{hidden_components:[b,a]}']}",
                "{not_hidden_components:[b,a]}",
                "hidden_components:[b,a]",
                "{hidden_components:[b,a", // cut short
                "{a:\"never closed {hidden_components:[b,a]}",
                "{a:1}",
            })
    void leavesOtherTextAlone(String snbt) {
        assertThat(StableItemRepresenter.sortHiddenComponents(snbt)).isEqualTo(snbt);
    }
}
