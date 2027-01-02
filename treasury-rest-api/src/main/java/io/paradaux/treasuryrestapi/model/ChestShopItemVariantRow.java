package io.paradaux.treasuryrestapi.model;

import java.math.BigDecimal;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Sales of one item under one label: {@code chestshop_sale} grouped by
 * {@code (item_key, material, item_name, item_custom)}, with {@code item_key} taken
 * byte for byte. The item directory sums these per item in memory.
 *
 * <p>The {@code *Weight} fields are {@code WEIGHT_STRING} of the text columns,
 * their sort keys under the column collation: two values the collation treats as
 * equal have equal weights, and weights order byte by byte as the values do.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChestShopItemVariantRow {
    private String itemKey;
    private String material;
    private String itemName;
    private boolean itemCustom;
    private byte[] itemKeyWeight;
    private byte[] materialWeight;
    private byte[] itemNameWeight;
    private long tradeCount;
    private long totalQuantity;
    private BigDecimal totalVolume;
}
