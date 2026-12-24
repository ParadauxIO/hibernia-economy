package io.paradaux.chestshop.services.preview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

/** Per-player visibility and lifecycle of client-side previews, against a recording fake sender. */
class PacketPreviewRendererTest {

    private final RecordingSender sender = new RecordingSender();
    private final AtomicInteger ids = new AtomicInteger(1000);
    private PacketPreviewRenderer renderer;
    private World world;
    private World other;
    private Player alice;
    private Player bob;
    private ItemStack diamond;

    @BeforeEach
    void setUp() {
        MockBukkit.mock();
        diamond = new ItemStack(Material.DIAMOND);
        renderer = new PacketPreviewRenderer(sender, w -> ids.getAndIncrement());
        world = world();
        other = world();
        alice = player("alice");
        bob = player("bob");
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    private static World world() {
        World w = mock(World.class);
        when(w.getUID()).thenReturn(UUID.randomUUID());
        return w;
    }

    private static Player player(String name) {
        Player p = mock(Player.class);
        when(p.getName()).thenReturn(name);
        when(p.getUniqueId()).thenReturn(UUID.randomUUID());
        return p;
    }

    private PreviewRenderer.Handle show(int x, int z) {
        return renderer.show(null, world, x, 64, z, diamond, "name", 0.5f);
    }

    @Test
    void previewIsSentOnlyToPlayersHoldingItsChunk() {
        renderer.chunkSent(alice, world, 0, 0);
        renderer.chunkSent(bob, world, 5, 5);
        show(3, 4);
        assertThat(sender.sent).containsExactly("spawn:alice:1000");
    }

    @Test
    void chunkSentAfterThePreviewExistsSpawnsEveryPreviewInIt() {
        show(1, 1);
        show(2, 2);
        renderer.chunkSent(alice, world, 0, 0);
        assertThat(sender.sent).containsExactly("spawn:alice:1000", "spawn:alice:1001");
    }

    @Test
    void entityIdsAreAllocatedPerPreviewAndUuidsAreRandom() {
        show(1, 1);
        show(2, 2);
        renderer.chunkSent(alice, world, 0, 0);
        assertThat(sender.spawned).extracting(PacketPreview::entityId).containsExactly(1000, 1001);
        assertThat(sender.spawned).extracting(PacketPreview::uuid).doesNotHaveDuplicates();
    }

    @Test
    void updateGoesToCurrentViewersOnlyAndKeepsTheEntityId() {
        renderer.chunkSent(alice, world, 0, 0);
        PreviewRenderer.Handle handle = show(1, 1);
        sender.clear();
        PreviewRenderer.Handle again =
                renderer.show(handle, world, 1, 64, 1, new ItemStack(Material.EMERALD), "n2", 0.5f);
        assertThat(again).isSameAs(handle);
        assertThat(sender.sent).containsExactly("update:alice:1000");
        PacketPreview preview = (PacketPreview) handle;
        assertThat(preview.item().getType()).isEqualTo(Material.EMERALD);
        assertThat(preview.name()).isEqualTo("n2");
    }

    @Test
    void hideDestroysForViewersAndForgetsThePreview() {
        renderer.chunkSent(alice, world, 0, 0);
        PreviewRenderer.Handle handle = show(1, 1);
        sender.clear();
        renderer.hide(handle);
        assertThat(sender.sent).containsExactly("destroy:alice:1000");
        sender.clear();
        renderer.chunkSent(bob, world, 0, 0);
        renderer.hide(handle); // already gone: no second destroy
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void chunkForgottenDestroysThePreviewsForThatPlayerOnly() {
        renderer.chunkSent(alice, world, 0, 0);
        renderer.chunkSent(bob, world, 0, 0);
        show(1, 1);
        sender.clear();
        renderer.chunkForgotten(alice, world, 0, 0);
        assertThat(sender.sent).containsExactly("destroy:alice:1000");
        sender.clear();
        PreviewRenderer.Handle later = show(2, 2);
        assertThat(sender.sent).containsExactly("spawn:bob:1001");
        renderer.chunkForgotten(alice, world, 0, 0); // not held any more
        assertThat(sender.sent).hasSize(1);
        assertThat(renderer.isObserved(later)).isTrue();
        renderer.chunkForgotten(bob, world, 0, 0);
        assertThat(renderer.isObserved(later)).isFalse();
    }

    @Test
    void playersWithPreviewsOffReceiveNothingAndTogglingSendsImmediately() {
        renderer.chunkSent(alice, world, 0, 0);
        show(1, 1);
        sender.clear();

        renderer.applyPreference(alice, false);
        assertThat(sender.sent).containsExactly("destroy:alice:1000");
        sender.clear();

        show(2, 2); // new preview while hidden
        renderer.show(null, world, 3, 64, 3, diamond, "", 0.5f);
        assertThat(sender.sent).isEmpty();
        renderer.chunkSent(alice, world, 1, 1);
        renderer.chunkForgotten(alice, world, 1, 1);
        assertThat(sender.sent).isEmpty();

        renderer.applyPreference(alice, true);
        assertThat(sender.sent).containsExactly("spawn:alice:1000", "spawn:alice:1001", "spawn:alice:1002");
        sender.clear();
        renderer.applyPreference(alice, true); // already visible: nothing to do
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void preferenceSurvivesRespawnButNotQuit() {
        renderer.chunkSent(alice, world, 0, 0);
        renderer.applyPreference(alice, false);
        renderer.forgetPlayer(alice);
        renderer.chunkSent(alice, world, 0, 0);
        show(1, 1);
        assertThat(sender.sent).doesNotContain("spawn:alice:1000");

        renderer.playerQuit(alice);
        sender.clear();
        renderer.chunkSent(alice, world, 0, 0);
        assertThat(sender.sent).containsExactly("spawn:alice:1000");
    }

    @Test
    void quitStopsFurtherPacketsToThatPlayer() {
        renderer.chunkSent(alice, world, 0, 0);
        PreviewRenderer.Handle handle = show(1, 1);
        renderer.playerQuit(alice);
        sender.clear();
        renderer.show(handle, world, 1, 64, 1, diamond, "again", 0.5f);
        show(2, 2);
        renderer.hide(handle);
        assertThat(sender.sent).isEmpty();
        assertThat(renderer.isObserved(handle)).isFalse();
    }

    @Test
    void worldChangeForgetsOnlyThePreviousWorldWithoutPackets() {
        renderer.chunkSent(alice, world, 0, 0);
        renderer.chunkSent(alice, other, 0, 0);
        sender.clear();
        renderer.worldLeft(alice, world);
        assertThat(sender.sent).isEmpty();
        show(1, 1); // in the world alice left
        assertThat(sender.sent).isEmpty();
        renderer.show(null, other, 1, 64, 1, diamond, "", 0.5f);
        assertThat(sender.sent).containsExactly("spawn:alice:1001");
    }

    @Test
    void respawnResendsPreviewsWhenTheChunksComeAgain() {
        renderer.chunkSent(alice, world, 0, 0);
        show(1, 1);
        renderer.forgetPlayer(alice);
        sender.clear();
        show(2, 2); // alice holds nothing now
        assertThat(sender.sent).isEmpty();
        renderer.chunkSent(alice, world, 0, 0);
        assertThat(sender.sent).containsExactly("spawn:alice:1000", "spawn:alice:1001");
    }

    @Test
    void resizeUpdatesViewersWithTheNewScale() {
        renderer.chunkSent(alice, world, 0, 0);
        PreviewRenderer.Handle handle = show(1, 1);
        sender.clear();
        renderer.resize(handle, 0.9f);
        assertThat(sender.sent).containsExactly("update:alice:1000");
        assertThat(((PacketPreview) handle).scale()).isEqualTo(0.9f);
    }

    @Test
    void aPreviewIsEncodedOnceHoweverOftenItsChunkIsSent() {
        show(1, 1);
        renderer.chunkSent(alice, world, 0, 0);
        renderer.chunkSent(bob, world, 0, 0);
        renderer.chunkForgotten(alice, world, 0, 0);
        renderer.chunkSent(alice, world, 0, 0); // walks away and comes back
        assertThat(sender.metadata)
                .containsExactly(
                        "alice:1000:DIAMOND|name|0.5", "bob:1000:DIAMOND|name|0.5", "alice:1000:DIAMOND|name|0.5");
        assertThat(sender.encodings).isEqualTo(1);
    }

    @Test
    void aChangedPreviewIsEncodedAgainOnceAndNobodyIsSentTheOldPacket() {
        renderer.chunkSent(alice, world, 0, 0);
        renderer.chunkSent(bob, world, 0, 0);
        PreviewRenderer.Handle handle = show(1, 1);
        sender.clear();

        renderer.show(handle, world, 1, 64, 1, new ItemStack(Material.EMERALD), "n2", 0.5f);
        assertThat(sender.metadata).containsExactlyInAnyOrder("alice:1000:EMERALD|n2|0.5", "bob:1000:EMERALD|n2|0.5");
        assertThat(sender.encodings).isEqualTo(1);
        sender.clear();

        renderer.resize(handle, 0.9f);
        assertThat(sender.metadata).containsExactlyInAnyOrder("alice:1000:EMERALD|n2|0.9", "bob:1000:EMERALD|n2|0.9");
        assertThat(sender.encodings).isEqualTo(1);
        sender.clear();

        renderer.chunkSent(player("carol"), world, 0, 0); // a later arrival gets the current packet from the cache
        assertThat(sender.metadata).containsExactly("carol:1000:EMERALD|n2|0.9");
        assertThat(sender.encodings).isZero();
    }

    @Test
    void previewsInTheSameChunkKeepSeparatePackets() {
        show(1, 1);
        renderer.show(null, world, 2, 64, 2, new ItemStack(Material.EMERALD), "other", 0.5f);
        renderer.chunkSent(alice, world, 0, 0);
        renderer.chunkSent(bob, world, 0, 0);
        assertThat(sender.metadata)
                .containsExactly(
                        "alice:1000:DIAMOND|name|0.5",
                        "alice:1001:EMERALD|other|0.5",
                        "bob:1000:DIAMOND|name|0.5",
                        "bob:1001:EMERALD|other|0.5");
        assertThat(sender.encodings).isEqualTo(2);
    }

    @Test
    void clearDestroysForViewersAndForgetsEverything() {
        renderer.chunkSent(alice, world, 0, 0);
        renderer.chunkSent(bob, world, 0, 0);
        renderer.applyPreference(bob, false);
        show(1, 1);
        show(2, 2);
        sender.clear();
        renderer.clear();
        assertThat(sender.sent).containsExactly("destroy:alice:1000,1001");
        sender.clear();
        renderer.chunkSent(alice, world, 0, 0);
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void largeDestroysAreSplitIntoBatches() {
        renderer.chunkSent(alice, world, 0, 0);
        for (int i = 0; i < 300; i++) renderer.show(null, world, i % 16, 64, 1, diamond, "", 0.5f);
        sender.clear();
        renderer.chunkForgotten(alice, world, 0, 0);
        assertThat(sender.sent).hasSize(2);
    }

    @Test
    void seedPlayerLearnsAlreadySentChunks() {
        show(33, 0); // chunk (2, 0)
        long key = 2L & 0xFFFFFFFFL;
        when(alice.getWorld()).thenReturn(world);
        when(alice.getSentChunkKeys()).thenReturn(Set.of(key));
        renderer.seedPlayer(alice);
        assertThat(sender.sent).containsExactly("spawn:alice:1000");
    }

    @Test
    void foreignHandlesAreIgnored() {
        PreviewRenderer.Handle foreign = new PreviewRenderer.Handle() {};
        assertThat(renderer.isValid(foreign)).isFalse();
        assertThat(renderer.isObserved(foreign)).isFalse();
        renderer.hide(foreign);
        renderer.resize(foreign, 1f);
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void hidingOnePreviewLeavesTheOthersInItsChunk() {
        renderer.chunkSent(alice, world, 0, 0);
        PreviewRenderer.Handle first = show(1, 1);
        show(2, 2);
        renderer.hide(first);
        sender.clear();
        renderer.hide(first);
        assertThat(sender.sent).isEmpty();
        renderer.chunkForgotten(alice, world, 0, 0);
        assertThat(sender.sent).containsExactly("destroy:alice:1001");
    }

    @Test
    void hidingAPreviewDoesNotSendToViewersWithPreviewsOff() {
        renderer.chunkSent(alice, world, 0, 0);
        PreviewRenderer.Handle handle = show(1, 1);
        renderer.applyPreference(alice, false);
        sender.clear();
        renderer.hide(handle);
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void turningPreviewsOffTwiceSendsNothingTheSecondTime() {
        renderer.chunkSent(alice, world, 0, 0);
        show(1, 1);
        renderer.applyPreference(alice, false);
        sender.clear();
        renderer.applyPreference(alice, false);
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void playersTheRendererNeverHeardOfAreHarmlesslyForgotten() {
        renderer.chunkForgotten(bob, world, 0, 0);
        renderer.worldLeft(bob, world);
        renderer.forgetPlayer(bob);
        renderer.playerQuit(bob);
        assertThat(sender.sent).isEmpty();
    }
}
