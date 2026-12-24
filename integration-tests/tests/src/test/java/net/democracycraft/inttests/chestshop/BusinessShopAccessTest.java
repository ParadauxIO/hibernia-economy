package net.democracycraft.inttests.chestshop;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.BlockFace;
import io.paradaux.mockclient.MockPlayer;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.BusinessLedger;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.Inv;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Ops;
import net.democracycraft.inttests.support.Perms;
import net.democracycraft.inttests.support.RconClient;
import net.democracycraft.inttests.support.Trades;
import net.democracycraft.inttests.support.Usernames;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundOpenScreenPacket;
import org.junit.jupiter.api.Test;

/**
 * Business-owned shops after PAR-592 cached the immutable Business lookups on the trade path:
 * an alias sign still routes the trade to the firm's wallet, a renamed firm shows its new name once
 * the display-name entry refreshes, and the access decision itself stays live: revoking a staff
 * member's {@code CHESTSHOP} permission blocks their next interaction at once.
 */
class BusinessShopAccessTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    /** Display names refresh after 60 s (stale-while-revalidate), then the refresh itself runs. */
    private static final Duration RENAME_VISIBLE = Duration.ofSeconds(120);
    private static final BigDecimal STARTING = new BigDecimal("10000");

    @Test
    void aShopSignedWithAFirmAliasTradesIntoTheFirmsWallet() {
        String proprietor = Usernames.fresh("AlP"), buyer = Usernames.fresh("AlB");
        String firm = Usernames.fresh("AlF");
        String alias = letters(8);
        try (MockPlayer p = MockPlayer.connectLocal(proprietor);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(p.getUuid(), STARTING, TIMEOUT);
            Ledger.waitForPersonalBalance(b.getUuid(), STARTING, TIMEOUT);
            int firmId = createFirm(p, proprietor, firm);
            int account = BusinessLedger.firmDefaultAccountId(firmId).orElseThrow();
            Ops.run(proprietor, () -> {
                p.drainMessages();
                p.chatCommand("/business account alias " + firm + " " + account + " " + alias);
                p.awaitMessageContaining("alias", TIMEOUT);
            });
            shop.setupSellShop("A:" + alias, 5, 100, "dirt");
            int stock = Inv.chestCount(shop.chestPos(), "DIRT");

            shop.clickBuy(b, buyer);

            assertThat(Ledger.personalBalance(b.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            assertThat(BusinessLedger.firmDefaultBalance(firmId).orElseThrow()).isEqualByComparingTo("100");
            assertThat(Ledger.personalBalance(p.getUuid()).orElseThrow())
                    .as("the proprietor's own balance is not the firm's").isEqualByComparingTo(STARTING);
            assertThat(Inv.playerCount(buyer, "DIRT")).isEqualTo(5);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(stock - 5);
        }
    }

    @Test
    void aRenamedFirmShowsItsNewNameOnItsShopsOnceTheDisplayNameRefreshes() {
        String proprietor = Usernames.fresh("RnP"), admin = Usernames.fresh("RnA");
        String original = Usernames.fresh("RnOld"), renamed = Usernames.fresh("RnNew");
        try (MockPlayer p = MockPlayer.connectLocal(proprietor);
                MockPlayer a = MockPlayer.connectLocal(admin);
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(p.getUuid(), STARTING, TIMEOUT);
            Ledger.waitForPersonalBalance(a.getUuid(), STARTING, TIMEOUT);
            int firmId = createFirm(p, proprietor, original);
            int account = BusinessLedger.firmDefaultAccountId(firmId).orElseThrow();
            shop.setupSellShop("B:" + Integer.toString(account, 36).toUpperCase(), 5, 100, "dirt");

            // The first resolution on the main thread is cold and answers with the wallet label while the
            // firm's name loads in the background; the next one is served from memory.
            Await.until("the shop owner to show the firm's name", () -> shopOwner(shop), original::equals, TIMEOUT);

            RconClient.send("op " + admin);
            Perms.grant(admin, "business.admin.rename");
            try {
                a.drainMessages();
                a.chatCommand("/business admin rename " + original + " " + renamed);
                a.awaitMessageContaining(renamed, TIMEOUT);
            } finally {
                RconClient.send("deop " + admin);
            }
            assertThat(BusinessLedger.firmDisplayName(firmId)).hasValue(renamed);

            // Served from the cache until its entry refreshes: bounded, then the new name appears.
            Await.until("the shop owner to show the renamed firm", () -> shopOwner(shop), renamed::equals, RENAME_VISIBLE);
        }
    }

    @Test
    void revokingAStaffMembersChestshopPermissionBlocksTheirNextShopInteraction() {
        String proprietor = Usernames.fresh("RvP"), employee = Usernames.fresh("RvE");
        String firm = Usernames.fresh("RvF");
        try (MockPlayer p = MockPlayer.connectLocal(proprietor);
                MockPlayer e = MockPlayer.connectLocal(employee);
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(p.getUuid(), STARTING, TIMEOUT);
            Ledger.waitForPersonalBalance(e.getUuid(), STARTING, TIMEOUT);
            int firmId = createFirm(p, proprietor, firm);
            int account = BusinessLedger.firmDefaultAccountId(firmId).orElseThrow();
            shop.setupSellShop("B:" + Integer.toString(account, 36).toUpperCase(), 5, 100, "dirt");

            Ops.run(proprietor, () -> {
                p.drainMessages();
                Barrier.settle();
                p.chatCommand("/business offer " + firm + " " + employee);
                p.awaitMessageContaining("job offer has sent", TIMEOUT);
            });
            Ops.run(employee, () -> {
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

            // With CHESTSHOP the employee may open the shop's chest.
            shop.positionClicker(e, employee);
            assertThat(opensChest(e, shop)).as("staff with CHESTSHOP open the chest").isTrue();

            // Revoke it: the very next interaction is refused (no cache lag on the access decision).
            Ops.run(proprietor, () -> {
                p.drainMessages();
                Barrier.settle();
                p.chatCommand("/business staff role permission remove " + firm + " " + role + " CHESTSHOP");
                p.awaitMessageContaining("has been removed", TIMEOUT);
                Barrier.settle();
            });
            assertThat(opensChest(e, shop)).as("the revoked member is refused at once").isFalse();
        }
    }

    /** Right-click the shop's chest as seen by a real client; whether the chest window opened. */
    private static boolean opensChest(MockPlayer player, ChestShopFixture shop) {
        List<ClientboundOpenScreenPacket> opened = player.collectClientboundDuring(
                () -> {
                    player.useBlock(shop.chestPos(), BlockFace.SOUTH);
                    Barrier.sync(player);
                    Trades.awaitSettled();
                }, ClientboundOpenScreenPacket.class, TIMEOUT);
        opened.forEach(window -> player.closeContainer(window.getContainerId()));
        Barrier.sync(player);
        return !opened.isEmpty();
    }

    private static String shopOwner(ChestShopFixture shop) {
        String reply = RconClient.send("diag shopowner world " + shop.signPos().x() + " "
                + shop.signPos().y() + " " + shop.signPos().z()).trim();
        return reply.startsWith("name=") ? reply.substring("name=".length()) : reply;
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

    private static String letters(int n) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < n; i++) s.append((char) ('a' + ThreadLocalRandom.current().nextInt(26)));
        return s.toString();
    }
}
