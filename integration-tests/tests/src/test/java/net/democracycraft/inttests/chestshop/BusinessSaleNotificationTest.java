package net.democracycraft.inttests.chestshop;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.math.BigDecimal;
import java.time.Duration;
import net.democracycraft.inttests.support.BusinessLedger;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Market;
import net.democracycraft.inttests.support.Ops;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.Test;

/**
 * The firm sale notification rides on Treasury's {@code ChestShopSaleEvent}. The sale is now
 * recorded on a ChestShop worker thread (PAR-590), and Treasury hops the event back to the main
 * thread before Business listens (it buffers the sale into a digest that flushes every
 * {@code sales.notify-flush-seconds}). The proprietor, online and opted in, must still receive it.
 */
class BusinessSaleNotificationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    /** Flush interval (15 s) plus slack. */
    private static final Duration DIGEST = Duration.ofSeconds(40);
    private static final BigDecimal STARTING = new BigDecimal("10000");

    @Test
    void firmStaffReceiveTheSaleNotificationForAnAsyncSettledTrade() {
        String proprietor = Usernames.fresh("NfP"), buyer = Usernames.fresh("NfB");
        String firm = Usernames.fresh("NfF");
        try (MockPlayer p = MockPlayer.connectLocal(proprietor);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(p.getUuid(), STARTING, TIMEOUT);
            Ledger.waitForPersonalBalance(b.getUuid(), STARTING, TIMEOUT);
            final int[] firmId = new int[1];
            Ops.run(proprietor, () -> {
                p.chatCommand("/business create " + firm);
                p.awaitMessageContaining("Successfully created", TIMEOUT);
                firmId[0] = BusinessLedger.waitForFirm(firm, TIMEOUT);
                p.drainMessages();
                p.chatCommand("/business sales toggle " + firm);
                p.awaitMessageContaining("are now", TIMEOUT);
            });
            int account = BusinessLedger.firmDefaultAccountId(firmId[0]).orElseThrow();
            shop.setupSellShop("B:" + Integer.toString(account, 36).toUpperCase(), 5, 100, "dirt");
            p.drainMessages();

            shop.clickBuy(b, buyer);

            assertThat(BusinessLedger.firmDefaultBalance(firmId[0]).orElseThrow()).isEqualByComparingTo("100");
            Market.Sale sale = Market.waitForSaleForCustomer(b.getUuid(), TIMEOUT);
            assertThat(sale.shopFirmId()).isEqualTo(firmId[0]);

            String line = p.awaitMessage(m -> m.contains(firm) && m.contains("5x") && m.contains(buyer), DIGEST);
            assertThat(line).contains("$100");
        }
    }
}
