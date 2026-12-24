package io.paradaux.chestshop.listeners;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.StockCounterService;
import io.paradaux.chestshop.utils.QuantityUtil;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.block.Sign;

/**
 * Bukkit entrypoint that refreshes shop-sign stock counters when a container is closed. The counter
 * maths lives in {@link StockCounterService} (chestshop/structure/0002); this class stays a thin
 * listener.
 *
 * @author bricefrisco
 */
@Singleton
@Slf4j
public class StockCounterListener {

    private final ChestShopConfiguration config;
    private final SignService signService;

    private final StockCounterService stockCounter;

    @Inject
    public StockCounterListener(
            ChestShopConfiguration config, SignService signService, StockCounterService stockCounter) {
        this.config = config;
        this.signService = signService;

        this.stockCounter = stockCounter;
    }

    void update(java.util.List<Sign> signs, org.bukkit.inventory.Inventory inventory) {
        for (Sign shopSign : signs) {
            if (!config.isUseStockCounter()
                    || (config.isForceUnlimitedAdminShop() && signService.isAdminShop(shopSign))) {
                if (QuantityUtil.quantityLineContainsCounter(SignService.getQuantityLine(shopSign))) {
                    stockCounter.removeCounterFromQuantityLine(shopSign);
                }
                continue;
            }

            if (config.getMaxShopAmount() > 99999) {
                log.warn("Stock counter cannot be used if MAX_SHOP_AMOUNT is over 5 digits");
                if (QuantityUtil.quantityLineContainsCounter(SignService.getQuantityLine(shopSign))) {
                    stockCounter.removeCounterFromQuantityLine(shopSign);
                }
                return;
            }

            stockCounter.updateCounterOnQuantityLine(shopSign, inventory);
        }
    }
}
