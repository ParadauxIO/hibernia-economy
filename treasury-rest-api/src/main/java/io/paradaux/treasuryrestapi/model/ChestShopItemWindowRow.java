package io.paradaux.treasuryrestapi.model;

import java.math.BigDecimal;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Trade totals for one item over a reporting window (the item-detail endpoint's {@code days}). */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChestShopItemWindowRow {
    private long tradeCount;
    private long totalQuantity;
    private BigDecimal totalVolume;
}
