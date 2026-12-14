package net.democracycraft.inttests.chestshop;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.BlockFace;
import io.paradaux.mockclient.MockPlayer;
import java.math.BigDecimal;
import java.time.Duration;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.BusinessLedger;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.Inv;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Ops;
import net.democracycraft.inttests.support.RconClient;
import net.democracycraft.inttests.support.Trades;
import net.democracycraft.inttests.support.Usernames;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundOpenScreenPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundOpenSignEditorPacket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * What an owner or staff member can do at their own shop sign, driven by real clicks. The access
 * decision (owner, staff access, closed shop) is made away from the main thread, so the outcome of a
 * click lands a few ticks after it: every assertion waits on the packet or state it expects.
 */
class OwnerSignInteractionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final BigDecimal STARTING = new BigDecimal("10000");
    private static final String ACCESS_DENIAL = "cannot trade with shops that you have access to";

    @AfterEach
    void restoreConfig() {
        RconClient.send("diag config allowSignChestOpen false");
    }

    @Test
    void ownerRightClickOnTheSignOpensTheChestWhenSignChestOpeningIsOn() {
        RconClient.send("diag config allowSignChestOpen true");
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("OwC"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(owner.getUuid(), STARTING, TIMEOUT);
            shop.setupSellShop(owner.getUsername(), 5, 100, "dirt");
            RconClient.send("diag warmname " + owner.getUsername());
            shop.positionClicker(owner, owner.getUsername());

            var window = owner.awaitClientboundAfter(() -> owner.useBlock(shop.signPos(), BlockFace.SOUTH),
                    ClientboundOpenScreenPacket.class, p -> true, TIMEOUT);

            assertThat(window.getContainerId()).isPositive();
            owner.closeContainer(window.getContainerId());
            Barrier.settle(owner);
            assertThat(Ledger.personalBalance(owner.getUuid()).orElseThrow()).as("opening is not a trade")
                    .isEqualByComparingTo(STARTING);
        }
    }

    @Test
    void ownerHoldingASignGetsTheSignEditor() {
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("OwE"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(owner.getUuid(), STARTING, TIMEOUT);
            shop.setupSellShop(owner.getUsername(), 5, 100, "dirt");
            RconClient.send("diag warmname " + owner.getUsername());
            shop.positionClicker(owner, owner.getUsername());
            RconClient.send("gamemode survival " + owner.getUsername());
            RconClient.send("item replace entity " + owner.getUsername() + " hotbar.0 with minecraft:oak_sign 1");
            owner.selectHotbarSlot(0);
            Barrier.sync(owner);

            var editor = owner.awaitClientboundAfter(() -> owner.useBlock(shop.signPos(), BlockFace.SOUTH),
                    ClientboundOpenSignEditorPacket.class,
                    p -> p.getPosition().equals(shop.signPos().toVector3i()), TIMEOUT);

            // (The fixture sign faces away from the standing spot, so the editor is for its back text.)
            assertThat(Inv.playerCount(owner.getUsername(), "OAK_SIGN")).as("opening the editor keeps the item").isEqualTo(1);
            assertThat(Ledger.personalBalance(owner.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
        }
    }

    @Test
    void ownerDyesAndGlowsTheirSignAndTheItemsAreConsumed() {
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("OwD"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(owner.getUuid(), STARTING, TIMEOUT);
            shop.setupSellShop(owner.getUsername(), 5, 100, "dirt");
            RconClient.send("diag warmname " + owner.getUsername());
            shop.positionClicker(owner, owner.getUsername());
            RconClient.send("gamemode survival " + owner.getUsername());
            Inv.clear(owner.getUsername());
            RconClient.send("item replace entity " + owner.getUsername() + " hotbar.0 with minecraft:red_dye 1");
            RconClient.send("item replace entity " + owner.getUsername() + " hotbar.1 with minecraft:glow_ink_sac 1");
            owner.selectHotbarSlot(0);
            Barrier.sync(owner);
            assertThat(signData(shop, "color")).doesNotContain("\"red\"");
            shop.startBuyInPlace(owner, owner.getUsername()); // honours the click throttle, owners included
            Await.until("the sign to turn red", () -> signData(shop, "color"), c -> c.contains("\"red\""), TIMEOUT);
            Await.until("the dye to be consumed", () -> Inv.playerCount(owner.getUsername(), "RED_DYE"), n -> n == 0, TIMEOUT);

            owner.selectHotbarSlot(1);
            Barrier.sync(owner);
            shop.startBuyInPlace(owner, owner.getUsername());
            Await.until("the sign to glow", () -> signData(shop, "has_glowing_text"),
                    g -> g.contains("1b"), TIMEOUT);
            Await.until("the ink to be consumed", () -> Inv.playerCount(owner.getUsername(), "GLOW_INK_SAC"),
                    n -> n == 0, TIMEOUT);
            Trades.awaitSettled();
            assertThat(Ledger.personalBalance(owner.getUuid()).orElseThrow()).as("no trade happened").isEqualByComparingTo(STARTING);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(60);
        }
    }

    @Test
    void anOwnerClickingTheirOwnShopGetsTheAccessDenialInsteadOfTrading() {
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("OwT"));
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(owner.getUuid(), STARTING, TIMEOUT);
            shop.setupSellShop(owner.getUsername(), 5, 100, "dirt");
            RconClient.send("diag warmname " + owner.getUsername());

            shop.startBuy(owner, owner.getUsername());

            assertThat(owner.awaitMessageContaining(ACCESS_DENIAL, TIMEOUT)).contains(ACCESS_DENIAL);
            Trades.awaitSettled();
            assertThat(Ledger.personalBalance(owner.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(60);
            assertThat(Inv.playerCount(owner.getUsername(), "DIRT")).isZero();
        }
    }

    @Test
    void staffWithShopAccessAreDeniedTradingAndRevokedAccessTakesEffectOnTheNextClick() {
        String proprietor = Usernames.fresh("OsP"), staff = Usernames.fresh("OsS");
        String firm = Usernames.fresh("OsF");
        try (MockPlayer p = MockPlayer.connectLocal(proprietor);
                MockPlayer e = MockPlayer.connectLocal(staff);
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(p.getUuid(), STARTING, TIMEOUT);
            Ledger.waitForPersonalBalance(e.getUuid(), STARTING, TIMEOUT);
            int firmId = createFirm(p, proprietor, firm);
            int account = BusinessLedger.firmDefaultAccountId(firmId).orElseThrow();
            shop.setupSellShop("B:" + Integer.toString(account, 36).toUpperCase(), 5, 100, "dirt");
            Ops.run(proprietor, () -> {
                p.drainMessages();
                Barrier.settle();
                p.chatCommand("/business offer " + firm + " " + staff);
                p.awaitMessageContaining("job offer has sent", TIMEOUT);
            });
            Ops.run(staff, () -> {
                e.drainMessages();
                e.chatCommand("/business offer accept " + firm);
                e.awaitMessageContaining("accepted a job offer", TIMEOUT);
            });
            BusinessLedger.waitForEmployeeCount(firmId, 1, TIMEOUT);
            String role = BusinessLedger.currentEmployeeRoleName(firmId, e.getUuid()).orElseThrow();
            Ops.run(proprietor, () -> {
                p.drainMessages();
                Barrier.settle();
                p.chatCommand("/business staff role permission add " + firm + " " + role + " CHESTSHOP");
                p.awaitMessageContaining("has been added", TIMEOUT);
                Barrier.settle();
            });

            // With access, the staff member is told they cannot trade here; nothing moves.
            shop.startBuy(e, staff);
            assertThat(e.awaitMessageContaining(ACCESS_DENIAL, TIMEOUT)).contains(ACCESS_DENIAL);
            Trades.awaitSettled();
            assertThat(Ledger.personalBalance(e.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
            assertThat(Inv.playerCount(staff, "DIRT")).isZero();

            // Revoke: the very next click is an ordinary purchase.
            Ops.run(proprietor, () -> {
                p.drainMessages();
                Barrier.settle();
                p.chatCommand("/business staff role permission remove " + firm + " " + role + " CHESTSHOP");
                p.awaitMessageContaining("has been removed", TIMEOUT);
                Barrier.settle();
            });
            e.drainMessages();
            shop.clickBuy(e, staff);
            assertThat(Ledger.personalBalance(e.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            assertThat(BusinessLedger.firmDefaultBalance(firmId).orElseThrow()).isEqualByComparingTo("100");
            assertThat(Inv.playerCount(staff, "DIRT")).isEqualTo(5);
            assertThat(e.collectedMessages()).noneMatch(m -> m.contains(ACCESS_DENIAL));
        }
    }

    @Test
    void ownerBreaksTheirOwnShopSignByHandAndAnOutsiderCannot() {
        String owner = Usernames.fresh("OwB"), outsider = Usernames.fresh("OwX");
        try (MockPlayer o = MockPlayer.connectLocal(owner);
                MockPlayer x = MockPlayer.connectLocal(outsider);
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(o.getUuid(), STARTING, TIMEOUT);
            Ledger.waitForPersonalBalance(x.getUuid(), STARTING, TIMEOUT);
            shop.setupSellShop(owner, 5, 100, "dirt");
            RconClient.send("diag warmname " + owner);
            var sign = shop.signPos();
            String check = "diag checksign world " + sign.x() + " " + sign.y() + " " + sign.z();

            // A left-click is not cancelled, so mining proceeds: the outsider's dig is stopped by the
            // break protection, the owner's goes through.
            shop.positionClicker(x, outsider);
            RconClient.send("gamemode creative " + outsider);
            Barrier.sync(x);
            shop.digBlock(x, sign);
            assertThat(RconClient.send(check)).doesNotContain("type=AIR");

            shop.positionClicker(o, owner);
            RconClient.send("gamemode creative " + owner);
            Barrier.sync(o);
            shop.digBlock(o, sign);
            Await.until("the owner's hand-break to remove the sign", () -> RconClient.send(check),
                    r -> r.contains("type=AIR"), TIMEOUT);
            assertThat(Ledger.personalBalance(o.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
        }
    }

    @Test
    void aNonOwnerStillTrades() {
        String owner = Usernames.fresh("OnO"), buyer = Usernames.fresh("OnB");
        try (MockPlayer o = MockPlayer.connectLocal(owner);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(o.getUuid(), STARTING, TIMEOUT);
            Ledger.waitForPersonalBalance(b.getUuid(), STARTING, TIMEOUT);
            shop.setupSellShop(owner, 5, 100, "dirt");
            RconClient.send("diag warmname " + owner);

            shop.clickBuy(b, buyer);

            assertThat(Ledger.personalBalance(b.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            assertThat(Ledger.personalBalance(o.getUuid()).orElseThrow()).isEqualByComparingTo("10100");
            assertThat(Inv.playerCount(buyer, "DIRT")).isEqualTo(5);
        }
    }

    /** One text property of both sides of the sign (the click lands on whichever side faces the player). */
    private static String signData(ChestShopFixture shop, String property) {
        var p = shop.signPos();
        return RconClient.send(String.format("data get block %d %d %d front_text.%s", p.x(), p.y(), p.z(), property))
                + " | " + RconClient.send(String.format("data get block %d %d %d back_text.%s", p.x(), p.y(), p.z(), property));
    }

    private static int createFirm(MockPlayer p, String proprietor, String firm) {
        final int[] id = new int[1];
        Ops.run(proprietor, () -> {
            p.chatCommand("/business create " + firm);
            p.awaitMessageContaining("Successfully created", TIMEOUT);
            id[0] = BusinessLedger.waitForFirm(firm, TIMEOUT);
        });
        BusinessLedger.waitForFirmProprietor(id[0], p.getUuid(), TIMEOUT);
        return id[0];
    }
}
