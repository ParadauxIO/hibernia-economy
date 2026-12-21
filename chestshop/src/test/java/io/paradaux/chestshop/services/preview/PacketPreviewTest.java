package io.paradaux.chestshop.services.preview;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** The converted-item cache that lets one conversion serve every viewer (PAR-613). */
class PacketPreviewTest {

    private final AtomicInteger conversions = new AtomicInteger();
    private final ItemStack first = Mockito.mock(ItemStack.class);
    private final ItemStack second = Mockito.mock(ItemStack.class);
    private final PacketPreview preview =
            new PacketPreview(1, UUID.randomUUID(), UUID.randomUUID(), 0, 64, 0, first, "n", 1f);

    private Object convert(ItemStack item) {
        conversions.incrementAndGet();
        return new Object();
    }

    @Test
    void convertsOncePerItemAcrossManyViewers() {
        Object a = preview.wireItem(this::convert);
        for (int viewer = 0; viewer < 40; viewer++) {
            assertThat(preview.wireItem(this::convert)).isSameAs(a);
        }
        assertThat(conversions.get()).isEqualTo(1);
    }

    @Test
    void renameAndRescaleKeepTheConvertedItem() {
        Object a = preview.wireItem(this::convert);
        preview.update(first, "other", 2f);
        preview.rescale(3f);
        assertThat(preview.wireItem(this::convert)).isSameAs(a);
        assertThat(conversions.get()).isEqualTo(1);
    }

    @Test
    void aNewItemReferenceInvalidatesTheCache() {
        Object a = preview.wireItem(this::convert);
        preview.update(second, "n", 1f);
        Object b = preview.wireItem(this::convert);
        assertThat(b).isNotSameAs(a);
        assertThat(conversions.get()).isEqualTo(2);
    }
}
