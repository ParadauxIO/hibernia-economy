package net.democracycraft.inttests.chestshop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.paradaux.mockclient.MockPlayer;
import io.paradaux.mockclient.MockPlayer.EntityEvent;
import io.paradaux.mockclient.MockPlayer.TrackedEntity;
import java.time.Duration;
import java.util.List;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Market;
import net.democracycraft.inttests.support.Perms;
import net.democracycraft.inttests.support.Previews;
import net.democracycraft.inttests.support.RconClient;
import net.democracycraft.inttests.support.Usernames;
import org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ChestShop previews as client-side packet entities (PAR-591). Everything is observed the way a
 * client does: the entity table built from the spawn, metadata and destroy packets the server
 * sends. Needs the server to run PacketEvents (the default stack); the fallback renderer is
 * covered by {@link EntityPreviewFallbackTest} under the {@code no-packetevents} profile.
 */
class PacketPreviewTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void requirePacketEvents() {
        assumeTrue(Previews.packetEvents(), "PacketEvents is not installed on this stack");
    }

    @AfterEach
    void resetPreviewName() {
        RconClient.send("diag config previewNameFormat");
    }

    @Test
    void anApproachingClientReceivesAnItemDisplayWithTheShopsItemNameScaleBillboardAndContext() {
        RconClient.send("diag config previewNameFormat Stall@%x%@%z%");
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("PvO"));
                MockPlayer visitor = MockPlayer.connectLocal(Usernames.fresh("PvV"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            createShop(owner, shop, "DIAMOND");
            int diamond = Previews.protocolItemId(visitor, "DIAMOND");
            assertThat(Previews.displays(visitor)).as("nothing is shown before the visitor is near").isEmpty();

            shop.positionClicker(visitor, visitor.getUsername());
            TrackedEntity preview = Previews.awaitAt(visitor, shop, TIMEOUT);

            assertThat(preview.type()).isEqualTo(EntityType.ITEM_DISPLAY);
            Previews.View view = Previews.view(preview);
            assertThat(view.itemId()).as("the shop's item").isEqualTo(diamond);
            assertThat(view.itemCount()).isEqualTo(1);
            assertThat(view.name()).isEqualTo("Stall@" + shop.signPos().x() + "@" + shop.signPos().z());
            assertThat(view.nameVisible()).isTrue();
            assertThat(view.scale()).as("shop-preview-scale default").isEqualTo(0.5f);
            assertThat(view.billboard()).as("billboard CENTER").isEqualTo(Previews.BILLBOARD_CENTER);
            assertThat(view.context()).as("item display context GROUND").isEqualTo(Previews.CONTEXT_GROUND);
            assertThat(Previews.displays(visitor)).hasSize(1);
            assertThat(Previews.realDisplays(shop)).as("a packet preview is not a server entity").isZero();
        }
    }

    @Test
    void anUnnamedShopSendsNoVisibleName() {
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("PnO"));
                MockPlayer visitor = MockPlayer.connectLocal(Usernames.fresh("PnV"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            createShop(owner, shop, "DIRT");
            shop.positionClicker(visitor, visitor.getUsername());
            Previews.View view = Previews.view(Previews.awaitAt(visitor, shop, TIMEOUT));
            assertThat(view.name()).isEmpty();
            assertThat(view.nameVisible()).isFalse();
        }
    }

    @Test
    void thePreviewToggleDestroysAndResendsForThatPlayerOnlyAndIsIndependentPerPlayer() {
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("PtO"));
                MockPlayer first = MockPlayer.connectLocal(Usernames.fresh("Pt1"));
                MockPlayer second = MockPlayer.connectLocal(Usernames.fresh("Pt2"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            createShop(owner, shop, "DIRT");
            for (MockPlayer p : List.of(first, second)) {
                Perms.grant(p.getUsername(), "chestshop.find");
                Perms.grant(p.getUsername(), "griefprevention.spam");
                shop.positionClicker(p, p.getUsername());
            }
            TrackedEntity shown = Previews.awaitAt(first, shop, TIMEOUT);
            Previews.awaitAt(second, shop, TIMEOUT);
            int firstMark = first.entityEventMark(), secondMark = second.entityEventMark();

            toggle(first, false);
            Previews.awaitNone(first, shop, TIMEOUT);
            Barrier.sync(second);
            assertThat(Previews.at(second, shop)).as("the other player still sees it").isPresent();
            assertThat(second.entityEventsSince(secondMark).stream().filter(e -> e.id() == shown.id()))
                    .as("nothing about this preview was sent to the other player").isEmpty();
            assertThat(first.entityEventsSince(firstMark))
                    .anySatisfy(e -> {
                        assertThat(e.kind()).isEqualTo(EntityEvent.Kind.REMOVE);
                        assertThat(e.id()).isEqualTo(shown.id());
                    });

            int hiddenMark = first.entityEventMark();
            toggle(first, true);
            TrackedEntity back = Previews.awaitAt(first, shop, TIMEOUT);
            assertThat(first.entityEventsSince(hiddenMark)).extracting(EntityEvent::kind)
                    .contains(EntityEvent.Kind.SPAWN, EntityEvent.Kind.DATA);
            assertThat(Previews.view(back)).isEqualTo(Previews.view(shown));
            assertThat(Previews.displays(first)).hasSize(1);
        }
    }

    @Test
    void creatingAShopWithRealPacketsSpawnsItAndBreakingItDestroysIt() {
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("PlO"));
                MockPlayer visitor = MockPlayer.connectLocal(Usernames.fresh("PlV"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(owner.getUuid(), TIMEOUT);
            shop.positionClicker(visitor, visitor.getUsername());
            assertThat(Previews.at(visitor, shop)).isEmpty();

            String created = shop.createSellShop(owner.getUsername(), owner.getUsername(), 5, 100, "dirt");
            assertThat(created).contains("cancelled=false");
            TrackedEntity preview = Previews.awaitAt(visitor, shop, TIMEOUT);

            shop.positionClicker(owner, owner.getUsername());
            RconClient.send("gamemode creative " + owner.getUsername());
            Barrier.sync(owner);
            owner.breakBlock(shop.signPos());
            Barrier.sync(owner);
            Previews.awaitNone(visitor, shop, TIMEOUT);
            assertThat(visitor.entity(preview.id())).isEmpty();
        }
    }

    @Test
    void anEditedShopUpdatesItsPreviewInPlaceWithoutRespawningIt() {
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("PeO"));
                MockPlayer visitor = MockPlayer.connectLocal(Usernames.fresh("PeV"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            createShop(owner, shop, "DIRT");
            shop.positionClicker(visitor, visitor.getUsername());
            TrackedEntity before = Previews.awaitAt(visitor, shop, TIMEOUT);
            assertThat(Previews.view(before).name()).isEmpty();
            int mark = visitor.entityEventMark();

            // The owner opens and closes the chest (a registry refresh); the preview picks up the new name format.
            RconClient.send("diag config previewNameFormat Renamed");
            shop.positionClicker(owner, owner.getUsername());
            ownerOpensAndClosesTheChest(owner, shop);

            Await.until("the preview name to update in place",
                    () -> Previews.at(visitor, shop).map(e -> Previews.view(e).name()).orElse("<gone>"),
                    "Renamed"::equals, TIMEOUT);
            assertThat(visitor.entityEventsSince(mark).stream().filter(e -> e.id() == before.id()))
                    .extracting(EntityEvent::kind)
                    .as("a metadata update of the same entity, not a respawn")
                    .contains(EntityEvent.Kind.DATA)
                    .doesNotContain(EntityEvent.Kind.SPAWN, EntityEvent.Kind.REMOVE);
            assertThat(Previews.at(visitor, shop).orElseThrow().id()).isEqualTo(before.id());
        }
    }

    @Test
    void aPacketAnotherPluginRewritesForOneViewerDoesNotChangeWhatTheOthersReceive() {
        // The metadata packet is encoded once and its bytes go to every viewer (PAR-620). PacketEvents
        // rewrites a packet in place once a listener has decoded it, so each viewer needs its own copy.
        // "Marked" is as long as "Shared": a rewrite would fit exactly over bytes shared between viewers.
        RconClient.send("diag config previewNameFormat Shared");
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("PrO"));
                MockPlayer rewritten = MockPlayer.connectLocal(Usernames.fresh("PrR"));
                MockPlayer second = MockPlayer.connectLocal(Usernames.fresh("Pr2"));
                MockPlayer third = MockPlayer.connectLocal(Usernames.fresh("Pr3"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            createShop(owner, shop, "DIAMOND");
            int diamond = Previews.protocolItemId(second, "DIAMOND");
            assertThat(RconClient.send("diag metadatarewrite " + rewritten.getUsername() + " Marked"))
                    .contains("marker=Marked");

            shop.positionClicker(rewritten, rewritten.getUsername());
            Previews.View marked = Previews.view(Previews.awaitAt(rewritten, shop, TIMEOUT));
            assertThat(marked.name()).as("the listener decoded and renamed this viewer's packet").isEqualTo("Marked");

            for (MockPlayer other : List.of(second, third)) {
                shop.positionClicker(other, other.getUsername());
                Previews.View view = Previews.view(Previews.awaitAt(other, shop, TIMEOUT));
                assertThat(view.name()).as("%s receives the packet as it was encoded", other.getUsername())
                        .isEqualTo("Shared");
                assertThat(view).isEqualTo(new Previews.View(diamond, 1, "Shared", true, 0.5f,
                        Previews.BILLBOARD_CENTER, Previews.CONTEXT_GROUND));
            }
            assertThat(Previews.view(Previews.at(rewritten, shop).orElseThrow())).isEqualTo(marked);
        } finally {
            RconClient.send("diag metadatarewrite off");
        }
    }

    @Test
    void teleportingFarAwayForgetsThePreviewAndComingBackResendsIt() {
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("PfO"));
                MockPlayer visitor = MockPlayer.connectLocal(Usernames.fresh("PfV"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            createShop(owner, shop, "DIRT");
            shop.positionClicker(visitor, visitor.getUsername());
            TrackedEntity near = Previews.awaitAt(visitor, shop, TIMEOUT);

            RconClient.send("tp " + visitor.getUsername() + " " + (shop.signPos().x() + 320) + " 201 " + (shop.signPos().z() + 320));
            Previews.awaitNone(visitor, shop, TIMEOUT);
            assertThat(visitor.entity(near.id())).isEmpty();

            shop.positionClicker(visitor, visitor.getUsername());
            TrackedEntity again = Previews.awaitAt(visitor, shop, TIMEOUT);
            assertThat(Previews.view(again)).isEqualTo(Previews.view(near));
            assertThat(Previews.displays(visitor)).as("exactly one preview, not a duplicate").hasSize(1);
        }
    }

    @Test
    void quittingAndRejoiningNearTheShopResendsThePreview() {
        String visitorName = Usernames.fresh("PqV");
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("PqO"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            createShop(owner, shop, "DIRT");
            Previews.View seen;
            try (MockPlayer visitor = MockPlayer.connectLocal(visitorName)) {
                // GriefPrevention otherwise refuses a login within 60 s of the last logout.
                Perms.grant(visitorName, "griefprevention.spam");
                shop.positionClicker(visitor, visitorName);
                seen = Previews.view(Previews.awaitAt(visitor, shop, TIMEOUT));
                RconClient.send("save-all flush");
            }
            Await.until(visitorName + " to be offline", () -> Perms.check(visitorName, "chestshop.find"),
                    "offline"::equals, TIMEOUT);

            // The player is saved where they stood: the shop's chunk is sent with the login.
            try (MockPlayer visitor = MockPlayer.connectLocal(visitorName)) {
                TrackedEntity rejoined = Previews.awaitAt(visitor, shop, TIMEOUT);
                assertThat(Previews.view(rejoined)).isEqualTo(seen);
                assertThat(Previews.displays(visitor)).hasSize(1);
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    /** A real shop (created through the sign-change flow, so it is registered) with its preview enabled. */
    private static void createShop(MockPlayer owner, ChestShopFixture shop, String material) {
        Ledger.waitForPersonalBalance(owner.getUuid(), TIMEOUT);
        String created = shop.createSellShop(owner.getUsername(), owner.getUsername(), 5, 100, material);
        assertThat(created).contains("cancelled=false");
        var sign = shop.signPos();
        Await.until("the shop registered with its hologram on",
                () -> Market.shopAt("world", sign.x(), sign.y(), sign.z()).orElse(null),
                row -> row != null && row.hologram() && row.active(), TIMEOUT);
    }

    private static void toggle(MockPlayer player, boolean visible) {
        player.drainMessages();
        player.chatCommand("/chestshop toggle preview " + visible);
        player.awaitMessageContaining("holograms are now", TIMEOUT);
        Barrier.settle(player);
    }

    private static void ownerOpensAndClosesTheChest(MockPlayer owner, ChestShopFixture shop) {
        var opened = owner.collectClientboundDuring(
                () -> owner.useBlock(shop.chestPos(), io.paradaux.mockclient.BlockFace.SOUTH),
                org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundOpenScreenPacket.class,
                TIMEOUT);
        assertThat(opened).as("the owner's right-click opens the shop chest").hasSize(1);
        owner.closeContainer(opened.get(0).getContainerId());
        Barrier.sync(owner);
    }
}
