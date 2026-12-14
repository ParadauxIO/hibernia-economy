package net.democracycraft.inttests.chestshop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.paradaux.mockclient.MockPlayer;
import io.paradaux.mockclient.MockPlayer.TrackedEntity;
import java.time.Duration;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Market;
import net.democracycraft.inttests.support.Perms;
import net.democracycraft.inttests.support.Previews;
import net.democracycraft.inttests.support.RconClient;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Without PacketEvents (the {@code no-packetevents} profile) ChestShop falls back to a real,
 * non-persistent {@code ItemDisplay} per preview (PAR-591). Clients see the same item_display and
 * metadata as with packet previews, but the server holds a real entity for each.
 */
class EntityPreviewFallbackTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void requireNoPacketEvents() {
        assumeFalse(Previews.packetEvents(), "PacketEvents is installed on this stack");
    }

    @Test
    void previewsAreRealItemDisplaysThatClientsSeeWithTheSameMetadataAndHonourTheToggle() {
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("EpO"));
                MockPlayer first = MockPlayer.connectLocal(Usernames.fresh("Ep1"));
                MockPlayer second = MockPlayer.connectLocal(Usernames.fresh("Ep2"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(owner.getUuid(), TIMEOUT);
            String created = shop.createSellShop(owner.getUsername(), owner.getUsername(), 5, 100, "diamond");
            assertThat(created).contains("cancelled=false");
            var sign = shop.signPos();
            Await.until("the shop registered with its hologram on",
                    () -> Market.shopAt("world", sign.x(), sign.y(), sign.z()).orElse(null),
                    row -> row != null && row.hologram() && row.active(), TIMEOUT);
            int diamond = Previews.protocolItemId(first, "DIAMOND");
            for (MockPlayer p : new MockPlayer[] {first, second}) {
                Perms.grant(p.getUsername(), "chestshop.find");
                Perms.grant(p.getUsername(), "griefprevention.spam");
                shop.positionClicker(p, p.getUsername());
            }

            Await.until("one real ItemDisplay above the shop", () -> Previews.realDisplays(shop), n -> n == 1, TIMEOUT);
            TrackedEntity seen = Previews.awaitAt(first, shop, TIMEOUT);
            Previews.View view = Previews.view(seen);
            assertThat(view.itemId()).isEqualTo(diamond);
            assertThat(view.scale()).isEqualTo(0.5f);
            assertThat(view.billboard()).isEqualTo(Previews.BILLBOARD_CENTER);
            assertThat(view.context()).isEqualTo(Previews.CONTEXT_GROUND);
            Previews.awaitAt(second, shop, TIMEOUT);

            // Per-player visibility: hidden for one client only, the entity itself stays.
            first.drainMessages();
            first.chatCommand("/chestshop toggle preview false");
            first.awaitMessageContaining("holograms are now", TIMEOUT);
            Previews.awaitNone(first, shop, TIMEOUT);
            Barrier.sync(second);
            assertThat(Previews.at(second, shop)).isPresent();
            assertThat(Previews.realDisplays(shop)).isEqualTo(1);

            first.drainMessages();
            first.chatCommand("/chestshop toggle preview true");
            first.awaitMessageContaining("holograms are now", TIMEOUT);
            Previews.awaitAt(first, shop, TIMEOUT);

            // Breaking the shop removes the real entity.
            shop.positionClicker(owner, owner.getUsername());
            RconClient.send("gamemode creative " + owner.getUsername());
            Barrier.sync(owner);
            owner.breakBlock(shop.signPos());
            Barrier.sync(owner);
            Await.until("the preview entity to be removed", () -> Previews.realDisplays(shop), n -> n == 0, TIMEOUT);
            Previews.awaitNone(second, shop, TIMEOUT);
        }
    }
}
