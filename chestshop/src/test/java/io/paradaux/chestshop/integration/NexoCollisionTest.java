package io.paradaux.chestshop.integration;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.chestshop.support.ServerTest;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A Nexo id that a vanilla material name also resolves is reported to the operator (ADT-265). */
class NexoCollisionTest extends ServerTest {

    @Test
    void aNexoIdEqualToAMaterialNameIsReported() {
        List<String> found = NexoIntegration.reportCollisions(List.of("ruby_sword", "diamond_sword"));

        assertThat(found).containsExactly("diamond_sword -> DIAMOND_SWORD (exact)");
    }

    @Test
    void idsThatNoMaterialNameResolvesAreNotReported() {
        assertThat(NexoIntegration.reportCollisions(List.of("ruby_sword", "emerald_axe_77")))
                .isEmpty();
    }
}
