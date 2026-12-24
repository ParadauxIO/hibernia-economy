package io.paradaux.chestshop.services.preview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

class PacedPreviewSenderTest {
    private final Player a = mock(Player.class), b = mock(Player.class);
    private final PreviewPacketSender wire = mock(PreviewPacketSender.class);
    private final ArrayDeque<Runnable> ticks = new ArrayDeque<>();
    private final AtomicLong clock = new AtomicLong();
    private final PacedPreviewSender sender = new PacedPreviewSender(wire, ticks::addLast, clock::get);

    private PacketPreview preview(int id) {
        return new PacketPreview(id, UUID.randomUUID(), UUID.randomUUID(), 0, 1, 2, mock(ItemStack.class), "", 1);
    }

    @Test
    void denseChunkSharesOneAllowanceBetweenViewersAndMakesProgress() {
        for (int i = 0; i < 345; i++) sender.spawn(a, preview(i));
        PacketPreview first = preview(400);
        sender.spawn(b, first);
        sender.update(b, first);
        assertThat(ticks).hasSize(1);
        ticks.remove().run();
        verify(wire).spawn(b, first);
        verify(wire, times(31)).spawn(eq(a), any());
        verify(wire, never()).update(any(), any());
        for (int i = 0; i < 10; i++) ticks.remove().run();
        verify(wire, times(345)).spawn(eq(a), any());
        assertThat(ticks).isEmpty();
    }

    @Test
    void delayedSendIsCancelledAndDestroyIsBatchedBeforeReshow() {
        PacketPreview old = preview(1), kept = preview(2), again = preview(3);
        sender.spawn(a, old);
        sender.spawn(a, kept);
        sender.destroy(a, new int[] {1});
        sender.destroy(a, new int[] {3});
        sender.spawn(a, again);
        sender.spawn(b, old);
        sender.forget(b);
        ticks.remove().run();
        var order = inOrder(wire);
        order.verify(wire).destroy(a, new int[] {1, 3});
        order.verify(wire).spawn(a, kept);
        order.verify(wire).spawn(a, again);
        verifyNoMoreInteractions(wire);
    }

    @Test
    void slowEncodeYieldsToTheNextTickAndDisableCancelsTheRest() {
        doAnswer(inv -> {
                    clock.addAndGet(5_000_000L);
                    return null;
                })
                .when(wire)
                .spawn(any(), any());
        sender.spawn(a, preview(1));
        sender.spawn(a, preview(2));
        ticks.remove().run();
        verify(wire).spawn(eq(a), any());
        sender.destroy(a, new int[] {1, 2});
        sender.flush();
        ticks.remove().run();
        verify(wire).destroy(a, new int[] {1, 2});
        verifyNoMoreInteractions(wire);
    }
}
