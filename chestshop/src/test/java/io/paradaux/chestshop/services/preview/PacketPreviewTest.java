package io.paradaux.chestshop.services.preview;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** The encoded-metadata cache that lets one encoding serve every viewer (PAR-620). */
class PacketPreviewTest {

    private final AtomicInteger encodings = new AtomicInteger();
    private final ItemStack first = Mockito.mock(ItemStack.class);
    private final ItemStack second = Mockito.mock(ItemStack.class);
    private final PacketPreview preview =
            new PacketPreview(1, UUID.randomUUID(), UUID.randomUUID(), 0, 64, 0, first, "n", 1f);

    /** Stands in for the sender: the bytes say what the preview showed when they were encoded. */
    private byte[] encode(PacketPreview shown) {
        encodings.incrementAndGet();
        return describe(shown.item(), shown.name(), shown.scale());
    }

    private byte[] describe(ItemStack item, String name, float scale) {
        return ((item == first ? "first" : "second") + "|" + name + "|" + scale).getBytes(UTF_8);
    }

    @Test
    void encodesOnceAcrossManyViewers() {
        byte[] packet = preview.metadata(this::encode);
        for (int viewer = 0; viewer < 40; viewer++) {
            assertThat(preview.metadata(this::encode)).isSameAs(packet);
        }
        assertThat(packet).isEqualTo(describe(first, "n", 1f));
        assertThat(encodings.get()).isEqualTo(1);
    }

    @Test
    void aNewItemIsEncodedAgain() {
        preview.metadata(this::encode);
        preview.update(second, "n", 1f);
        assertThat(preview.metadata(this::encode)).isEqualTo(describe(second, "n", 1f));
        assertThat(encodings.get()).isEqualTo(2);
    }

    @Test
    void aRenameIsEncodedAgainEvenThoughTheItemIsTheSame() {
        preview.metadata(this::encode);
        preview.update(first, "other", 1f);
        assertThat(preview.metadata(this::encode)).isEqualTo(describe(first, "other", 1f));
        assertThat(encodings.get()).isEqualTo(2);
    }

    @Test
    void aRescaleIsEncodedAgain() {
        preview.metadata(this::encode);
        preview.rescale(3f);
        assertThat(preview.metadata(this::encode)).isEqualTo(describe(first, "n", 3f));
        preview.update(first, "n", 2f);
        assertThat(preview.metadata(this::encode)).isEqualTo(describe(first, "n", 2f));
        assertThat(encodings.get()).isEqualTo(3);
    }

    @Test
    void theNewEncodingIsReusedUntilTheNextChange() {
        preview.metadata(this::encode);
        preview.update(second, "other", 2f);
        byte[] packet = preview.metadata(this::encode);
        assertThat(preview.metadata(this::encode)).isSameAs(packet);
        assertThat(encodings.get()).isEqualTo(2);
    }
}
