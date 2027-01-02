package io.paradaux.treasuryrestapi.mapper;

import io.paradaux.treasuryrestapi.model.ChestShopItemAllTimeRow;
import io.paradaux.treasuryrestapi.model.ChestShopItemVariantRow;
import io.paradaux.treasuryrestapi.model.ChestShopItemWindowRow;
import io.paradaux.treasuryrestapi.model.ChestShopPriceDayRow;
import io.paradaux.treasuryrestapi.model.ChestShopShopRow;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * Read-only access to the ChestShop analytics tables ({@code chestshop_shop},
 * {@code chestshop_sale}) that back the public market endpoints.
 *
 * <p>Every query is shaped to ride the V6 indexes:
 * <ul>
 *   <li>shop directory filters on {@code idx_shop_item}/{@code idx_shop_mat}
 *       ({@code item_key|material, active}) or {@code idx_shop_firm};</li>
 *   <li>item aggregates group by {@code item_key} (clustered into
 *       {@code idx_cs_item});</li>
 *   <li>item windows filter {@code (item_key, occurred_at)} on
 *       {@code idx_cs_item}.</li>
 * </ul>
 *
 * <p>Time windows are passed as a precomputed {@code since} timestamp rather than
 * an inline {@code INTERVAL ? DAY} so the value binds as a plain parameter
 * (portable across drivers) and the query plan stays stable.
 *
 * <p>A filter on {@code item_key} is followed by {@link #SAME_CODE}, because the
 * column's collation ignores letter case and item codes do not.
 *
 * <p>Nullable filter params use the {@code (#{p} IS NULL OR col = #{p})} idiom so
 * one prepared statement serves every filter combination.
 */
@Mapper
public interface ChestShopMapper {

    /**
     * Seconds {@link #itemVariants()} may run. It reads the whole of
     * {@code chestshop_sale}, so it gets more than the default statement time; it
     * runs on one background thread, not on a request thread.
     */
    int ITEM_VARIANTS_TIMEOUT_SECONDS = 120;

    /**
     * Narrows {@code item_key = #{itemKey}} to the very item asked for. The code after
     * {@code #} is base 62, so {@code Potion#9FC} and {@code Potion#9fC} are different
     * items that the {@code utf8mb4_unicode_ci} comparison treats as one (PAR-673). A key
     * without a code is a readable name or a custom id, and keeps ignoring case. Used next
     * to the plain comparison, never instead of it: only that one can use the indexes.
     */
    String SAME_CODE = """
              AND (#{itemKey} IS NULL OR #{itemKey} NOT LIKE '%#%'
                   OR item_key COLLATE utf8mb4_bin = #{itemKey})
            """;

    // ── live shop directory (chestshop_shop) ────────────────────────────────────

    /**
     * Active shops matching the (all-optional) filters, newest-priced first.
     * Ordering: in-stock before sold-out, then priced-to-buy before not, then
     * cheapest buy price, then most-recently-seen. Owner name is resolved from
     * {@code firm} (BUSINESS) or {@code economy_players} (PERSONAL); null otherwise.
     */
    @Select("""
            SELECT s.shop_id, s.world, s.sign_x, s.sign_y, s.sign_z,
                   s.is_admin_shop AS adminShop, s.shop_account_type, s.shop_firm_id,
                   s.shop_owner_uuid_bin AS shopOwnerUuid,
                   COALESCE(f.display_name, fp.current_name) AS ownerName,
                   s.material, s.item_key, s.item_name, s.item_custom,
                   s.buy_price, s.sell_price, s.batch_qty, s.current_stock, s.estimated_capacity AS currentSpace, s.stock_at, s.last_seen
            FROM chestshop_shop s
            LEFT JOIN firm f ON f.firm_id = s.shop_firm_id
            LEFT JOIN economy_players fp ON fp.player_uuid_bin = s.shop_owner_uuid_bin
            WHERE s.active = 1
              AND (#{itemKey}  IS NULL OR s.item_key = #{itemKey})
            """ + SAME_CODE + """
              AND (#{material} IS NULL OR s.material = #{material})
              AND (#{firmId}   IS NULL OR s.shop_firm_id = #{firmId})
              AND (#{buyable} = 0 OR s.buy_price IS NOT NULL)
              AND (#{inStock} = 0 OR s.is_admin_shop = 1 OR s.current_stock > 0)
              AND (#{search} IS NULL
                   OR s.item_name LIKE CONCAT('%', #{search}, '%')
                   OR s.material  LIKE CONCAT('%', #{search}, '%'))
            ORDER BY (s.current_stock IS NOT NULL AND s.current_stock = 0) ASC,
                     (s.buy_price IS NULL) ASC,
                     s.buy_price ASC,
                     s.last_seen DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<ChestShopShopRow> listShops(
            @Param("itemKey") String itemKey,
            @Param("material") String material,
            @Param("firmId") Integer firmId,
            @Param("buyable") int buyable,
            @Param("inStock") int inStock,
            @Param("search") String search,
            @Param("limit") int limit,
            @Param("offset") int offset);

    @Select("""
            SELECT COUNT(*)
            FROM chestshop_shop s
            WHERE s.active = 1
              AND (#{itemKey}  IS NULL OR s.item_key = #{itemKey})
            """ + SAME_CODE + """
              AND (#{material} IS NULL OR s.material = #{material})
              AND (#{firmId}   IS NULL OR s.shop_firm_id = #{firmId})
              AND (#{buyable} = 0 OR s.buy_price IS NOT NULL)
              AND (#{inStock} = 0 OR s.is_admin_shop = 1 OR s.current_stock > 0)
              AND (#{search} IS NULL
                   OR s.item_name LIKE CONCAT('%', #{search}, '%')
                   OR s.material  LIKE CONCAT('%', #{search}, '%'))
            """)
    long countShops(
            @Param("itemKey") String itemKey,
            @Param("material") String material,
            @Param("firmId") Integer firmId,
            @Param("buyable") int buyable,
            @Param("inStock") int inStock,
            @Param("search") String search);

    // ── item directory (chestshop_sale, grouped) ────────────────────────────────

    /**
     * One full-table aggregate: sales grouped by every attribute the item directory
     * can filter or label on ({@code item_key}, {@code material}, {@code item_name},
     * {@code item_custom}). Each text column also comes back as its
     * {@code WEIGHT_STRING}, the sort key under the column collation, so the
     * service groups and orders the rows as the database would. The service holds
     * the result in memory and derives every search and page of the directory, and
     * the market totals, from it (ADT-237), so no request reaches this scan.
     *
     * <p>{@code item_key} is grouped byte for byte, so that the service can tell codes
     * that differ only by case apart (PAR-673). It merges the spellings of a key that
     * has no code.
     *
     * <p>The sort keys are computed outside the grouping, once per group, and the
     * grouping is given room to stay in memory: the server's default limit for an
     * in-memory temporary table is below what the groups need, and on disk the same
     * grouping takes about twice as long.
     */
    @Select("""
            SET STATEMENT tmp_table_size = 67108864, max_heap_table_size = 67108864 FOR
            SELECT v.item_key, v.material, v.item_name, v.item_custom,
                   WEIGHT_STRING(RTRIM(v.item_key))  AS item_key_weight,
                   WEIGHT_STRING(RTRIM(v.material))  AS material_weight,
                   WEIGHT_STRING(RTRIM(v.item_name)) AS item_name_weight,
                   v.trade_count, v.total_quantity, v.total_volume
            FROM (SELECT item_key, material, item_name, item_custom,
                         COUNT(*)                         AS trade_count,
                         COALESCE(SUM(quantity), 0)       AS total_quantity,
                         COALESCE(SUM(total_price), 0.00) AS total_volume
                  FROM chestshop_sale
                  GROUP BY item_key COLLATE utf8mb4_bin, material, item_name, item_custom
                  ORDER BY NULL) v
            """)
    @Options(timeout = ITEM_VARIANTS_TIMEOUT_SECONDS)
    List<ChestShopItemVariantRow> itemVariants();

    // ── per-item detail (chestshop_sale) ────────────────────────────────────────

    /**
     * All-time facts for one item. Returns a row even when the item has no sales
     * at all (null label + 0 trades), so the service can distinguish "exists,
     * quiet" from "never traded".
     */
    @Select("""
            SELECT #{itemKey} AS item_key,
                   MAX(material)    AS material,
                   MAX(item_name)   AS item_name,
                   COALESCE(MAX(item_custom), 0) AS item_custom,
                   COUNT(*) AS all_time_trades
            FROM chestshop_sale
            WHERE item_key = #{itemKey}
            """ + SAME_CODE)
    ChestShopItemAllTimeRow itemAllTime(@Param("itemKey") String itemKey);

    /** Trade totals for one item since {@code since}; zeros when there are none. */
    @Select("""
            SELECT COUNT(*)                       AS trade_count,
                   COALESCE(SUM(quantity), 0)     AS total_quantity,
                   COALESCE(SUM(total_price), 0.00) AS total_volume
            FROM chestshop_sale
            WHERE item_key = #{itemKey} AND occurred_at >= #{since}
            """ + SAME_CODE)
    ChestShopItemWindowRow itemWindow(@Param("itemKey") String itemKey, @Param("since") LocalDateTime since);

    /** Count of active live shops trading this item (used for the 404 check). */
    @Select("SELECT COUNT(*) FROM chestshop_shop WHERE item_key = #{itemKey} AND active = 1\n" + SAME_CODE)
    long countActiveShopsForItem(@Param("itemKey") String itemKey);

    @Select("""
            SELECT DATE_FORMAT(DATE(occurred_at), '%Y-%m-%d') AS day,
                   COUNT(*)                       AS sales,
                   COALESCE(SUM(quantity), 0)     AS total_quantity,
                   COALESCE(SUM(total_price), 0.00) AS total_volume,
                   CASE WHEN SUM(quantity) > 0 THEN SUM(total_price) / SUM(quantity) ELSE 0 END AS avg_unit_price
            FROM chestshop_sale
            WHERE item_key = #{itemKey} AND occurred_at >= #{since}
            """ + SAME_CODE + """
            GROUP BY DATE(occurred_at)
            ORDER BY day ASC
            """)
    List<ChestShopPriceDayRow> itemPriceByDay(@Param("itemKey") String itemKey, @Param("since") LocalDateTime since);

    // ── global market stats ─────────────────────────────────────────────────────

    @Select("SELECT COUNT(*) FROM chestshop_shop WHERE active = 1")
    long countActiveShops();
}
