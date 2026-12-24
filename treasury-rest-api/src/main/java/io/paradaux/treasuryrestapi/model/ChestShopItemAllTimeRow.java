package io.paradaux.treasuryrestapi.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * All-time facts for one item key, independent of any reporting window: the
 * informational label ({@code MAX(...)} over every sale of the item) and the
 * lifetime trade count, which tells "no recent activity" from "no such item"
 * (404). Cached once per item so every {@code days} window reuses it.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChestShopItemAllTimeRow {
    private String itemKey;
    private String material;
    private String itemName;
    private boolean itemCustom;
    private long allTimeTrades;
}
