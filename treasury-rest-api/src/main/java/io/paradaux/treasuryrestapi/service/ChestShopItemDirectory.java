package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.dto.ChestShopItemResponse;
import io.paradaux.treasuryrestapi.model.ChestShopItemVariantRow;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The item directory, prepared from the per-variant aggregate of
 * {@code chestshop_sale} and then read by every request (ADT-237). Immutable.
 *
 * <p>For a given {@code search} it returns what the former {@code GROUP BY item_key}
 * query returned:
 * <ul>
 *   <li>the search is {@code LIKE CONCAT('%', search, '%')} on {@code item_name},
 *       {@code material} and {@code item_key}, applied to sales before grouping, so
 *       an item's totals count only the sales whose label matched. The aggregate
 *       keeps that grain, one variant per {@code (item_key, material, item_name,
 *       item_custom)}, and the search is applied per variant ({@link LikePattern});</li>
 *   <li>{@code material}, {@code item_name} and {@code item_custom} are the greatest
 *       over the matched variants, and the order is trade count descending, then
 *       {@code item_name}. Grouping, "greatest" and the order use the database's own
 *       sort keys, so they follow the column collation;</li>
 *   <li>one exception to that: a key that carries a {@code #} code is grouped byte for
 *       byte. The code is base 62, so two that differ only by letter case are two
 *       items, which the collation would merge (PAR-673);</li>
 *   <li>items equal on both trade count and name are ordered by {@code item_key}.
 *       The query left their order to the database.</li>
 * </ul>
 */
public final class ChestShopItemDirectory {

    private static final Comparator<Item> ORDER = Comparator.comparingLong((Item i) -> i.trades)
            .reversed()
            .thenComparing(i -> i.nameKey)
            .thenComparing(i -> i.itemKey);

    /**
     * Totals over every sale: what {@code COUNT(*)}, {@code SUM(total_price)} and
     * {@code COUNT(DISTINCT item_key)} return for the whole table, with codes that
     * differ only by letter case counted separately.
     */
    public record Totals(long sales, BigDecimal volume, long distinctItems) {}

    /** {@code COALESCE(SUM(total_price), 0.00)} of no rows. */
    private static final BigDecimal NO_VOLUME = new BigDecimal("0.00");

    private final List<Variant> variants;
    private final List<ChestShopItemResponse> everyItem;
    private final Totals totals;

    private ChestShopItemDirectory(List<Variant> variants) {
        this.variants = variants;
        this.everyItem = collapse(variants);
        long sales = 0;
        BigDecimal volume = NO_VOLUME;
        for (Variant v : variants) {
            sales += v.trades;
            volume = volume.add(v.volume);
        }
        this.totals = new Totals(sales, volume, everyItem.size());
    }

    public static ChestShopItemDirectory of(List<ChestShopItemVariantRow> rows) {
        List<Variant> variants = new ArrayList<>(rows.size());
        for (ChestShopItemVariantRow row : rows) {
            variants.add(new Variant(row));
        }
        return new ChestShopItemDirectory(List.copyOf(variants));
    }

    /** Totals over every sale in the directory. */
    public Totals totals() {
        return totals;
    }

    /** Items matching {@code search} ({@code null} for all), in directory order. Unmodifiable. */
    public List<ChestShopItemResponse> items(String search) {
        if (search == null) {
            return everyItem;
        }
        LikePattern pattern = LikePattern.containing(search);
        List<Variant> matched = new ArrayList<>();
        for (Variant v : variants) {
            if (pattern.matches(v.foldedName) || pattern.matches(v.foldedMaterial) || pattern.matches(v.foldedKey)) {
                matched.add(v);
            }
        }
        return collapse(matched);
    }

    private static List<ChestShopItemResponse> collapse(List<Variant> variants) {
        Map<ItemId, Item> byKey = new HashMap<>();
        for (Variant v : variants) {
            Item item = byKey.get(v.id);
            if (item == null) {
                byKey.put(v.id, new Item(v));
            } else {
                item.add(v);
            }
        }
        List<Item> items = new ArrayList<>(byKey.values());
        items.sort(ORDER);
        List<ChestShopItemResponse> out = new ArrayList<>(items.size());
        for (Item item : items) {
            out.add(item.toResponse());
        }
        return List.copyOf(out);
    }

    /** A sort key from the database ({@code WEIGHT_STRING}): equal and ordered as the collation says. */
    private static final class SortKey implements Comparable<SortKey> {
        private static final byte[] EMPTY = new byte[0];
        private final byte[] bytes;

        SortKey(byte[] bytes) {
            this.bytes = bytes != null ? bytes : EMPTY;
        }

        @Override
        public int compareTo(SortKey other) {
            return Arrays.compareUnsigned(bytes, other.bytes);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof SortKey key && Arrays.equals(bytes, key.bytes);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(bytes);
        }
    }

    /**
     * What makes two variants the same item: the exact key if it carries a code, else the
     * key's sort key. Exactly one of the two is set, so the kinds never equal each other.
     */
    private record ItemId(String exactKey, SortKey collatedKey) {
        static ItemId of(String itemKey, byte[] weight) {
            return itemKey.indexOf('#') >= 0
                    ? new ItemId(itemKey.stripTrailing(), null) // the collation pads, so trailing spaces never count
                    : new ItemId(null, new SortKey(weight));
        }
    }

    /** One {@code (item_key, material, item_name, item_custom)} group, with its search and sort forms. */
    private static final class Variant {
        final String itemKey;
        final String material;
        final String itemName;
        final boolean custom;
        final long trades;
        final long quantity;
        final BigDecimal volume;
        final ItemId id;
        final SortKey materialKey;
        final SortKey nameKey;
        final String foldedKey;
        final String foldedMaterial;
        final String foldedName;

        Variant(ChestShopItemVariantRow row) {
            this.itemKey = row.getItemKey();
            this.material = row.getMaterial();
            this.itemName = row.getItemName();
            this.custom = row.isItemCustom();
            this.trades = row.getTradeCount();
            this.quantity = row.getTotalQuantity();
            this.volume = row.getTotalVolume() != null ? row.getTotalVolume() : BigDecimal.ZERO;
            this.id = ItemId.of(itemKey, row.getItemKeyWeight());
            this.materialKey = new SortKey(row.getMaterialWeight());
            this.nameKey = new SortKey(row.getItemNameWeight());
            this.foldedKey = LikePattern.fold(itemKey);
            this.foldedMaterial = LikePattern.fold(material);
            this.foldedName = LikePattern.fold(itemName);
        }
    }

    /** One item being summed from its matched variants. */
    private static final class Item {
        private String itemKey;
        private String material;
        private SortKey materialKey;
        private String itemName;
        private SortKey nameKey;
        private boolean custom;
        private long trades;
        private long quantity;
        private BigDecimal volume;

        Item(Variant v) {
            this.itemKey = v.itemKey;
            this.material = v.material;
            this.materialKey = v.materialKey;
            this.itemName = v.itemName;
            this.nameKey = v.nameKey;
            this.custom = v.custom;
            this.trades = v.trades;
            this.quantity = v.quantity;
            this.volume = v.volume;
        }

        void add(Variant v) {
            // Spellings that the collation treats as equal: keep one by a fixed rule,
            // so the label does not depend on the order the rows arrived in.
            if (v.itemKey.compareTo(itemKey) < 0) {
                itemKey = v.itemKey;
            }
            if (greater(v.materialKey, v.material, materialKey, material)) {
                material = v.material;
                materialKey = v.materialKey;
            }
            if (greater(v.nameKey, v.itemName, nameKey, itemName)) {
                itemName = v.itemName;
                nameKey = v.nameKey;
            }
            custom |= v.custom;
            trades += v.trades;
            quantity += v.quantity;
            volume = volume.add(v.volume);
        }

        private static boolean greater(SortKey key, String text, SortKey thanKey, String thanText) {
            int byKey = key.compareTo(thanKey);
            return byKey > 0 || (byKey == 0 && text.compareTo(thanText) > 0);
        }

        ChestShopItemResponse toResponse() {
            return new ChestShopItemResponse(
                    itemKey, material, itemName, custom, trades, quantity, volume.toPlainString());
        }
    }
}
