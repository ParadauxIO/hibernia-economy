package io.paradaux.chestshop.utils;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.chestshop.support.ServerTest;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Names that the vanilla material lookups also resolve are reported (ADT-265). */
class ItemNameCollisionsTest extends ServerTest {

    @Test
    void anExactMaterialNameIsReported() {
        assertThat(ItemNameCollisions.collisions(List.of("diamond_sword")))
                .containsExactly("diamond_sword -> DIAMOND_SWORD (exact)");
    }

    @Test
    void aNameTheFuzzyLookupResolvesIsReported() {
        assertThat(ItemNameCollisions.collisions(List.of("DiamondSwor")))
                .singleElement()
                .asString()
                .contains("-> DIAMOND_SWORD")
                .contains("(prefix)");
    }

    @Test
    void aNameNothingResolvesIsNotReported_andBlankNamesAreSkipped() {
        assertThat(ItemNameCollisions.collisions(Arrays.asList("ruby_blade_77", " ", "", null)))
                .isEmpty();
    }
}
