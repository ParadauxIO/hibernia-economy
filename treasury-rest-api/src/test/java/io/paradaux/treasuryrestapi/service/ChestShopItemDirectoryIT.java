package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.paradaux.treasuryrestapi.dto.ChestShopItemResponse;
import io.paradaux.treasuryrestapi.dto.ChestShopItemsResponse;
import io.paradaux.treasuryrestapi.dto.ChestShopMarketStatsResponse;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Pins the item directory's ordering and {@code search} semantics (ADT-237).
 *
 * <p>{@code REFERENCE_SQL} is the grouped query the directory used before its
 * aggregate was held in memory: the database decides the expected rows (including
 * the {@code utf8mb4_unicode_ci} collation, {@code LIKE} wildcards and per-row
 * filtering), and the service's in-memory filter and paging must return exactly
 * those rows for every search, page and limit. {@code REFERENCE_TOTALS_SQL} does
 * the same for the market totals, which are summed from the same aggregate.
 */
class ChestShopItemDirectoryIT extends EmbeddedDbIT {

    private static final String REFERENCE_SQL = """
            SELECT item_key,
                   MAX(material)    AS material,
                   MAX(item_name)   AS item_name,
                   MAX(item_custom) AS item_custom,
                   COUNT(*)                       AS trade_count,
                   COALESCE(SUM(quantity), 0)     AS total_quantity,
                   COALESCE(SUM(total_price), 0.00) AS total_volume
            FROM chestshop_sale
            WHERE (? IS NULL
                   OR item_name LIKE CONCAT('%', ?, '%')
                   OR material  LIKE CONCAT('%', ?, '%')
                   OR item_key  LIKE CONCAT('%', ?, '%'))
            GROUP BY item_key
            ORDER BY trade_count DESC, item_name ASC
            """;

    private static final String REFERENCE_TOTALS_SQL = """
            SELECT COUNT(*)                         AS total_sales,
                   COALESCE(SUM(total_price), 0.00) AS total_volume,
                   COUNT(DISTINCT item_key)         AS distinct_items
            FROM chestshop_sale
            """;

    private static final UUID CUST = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID SELLER = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Autowired
    private ChestShopService service;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private ChestShopAggregates aggregates;

    @BeforeEach
    void clearCaches() {
        cacheManager.getCacheNames().forEach(n -> {
            var c = cacheManager.getCache(n);
            if (c != null) c.clear();
        });
        aggregates.clearItemDirectory();
    }

    /** The market totals the service returns must be what the table aggregates say. */
    private void assertMarketTotalsMatchTheTable() {
        ChestShopMarketStatsResponse actual = service.marketStats();
        new JdbcTemplate(dataSource).query(REFERENCE_TOTALS_SQL, rs -> {
            assertThat(actual.totalSales()).isEqualTo(rs.getLong("total_sales"));
            assertThat(actual.totalVolume())
                    .isEqualTo(rs.getBigDecimal("total_volume").toPlainString());
            assertThat(actual.distinctItems()).isEqualTo(rs.getLong("distinct_items"));
        });
    }

    private void sale(String material, String key, String name, int qty, String total) {
        insertSale(
                "BUY",
                CUST,
                "PERSONAL",
                null,
                SELLER,
                false,
                material,
                key,
                name,
                qty,
                total,
                LocalDateTime.now(ZoneOffset.UTC));
    }

    /** Distinct trade counts per item (no ordering ties), with renamed and accented variants. */
    private void seed() {
        // 7 sales: dirt, one of them under an older label
        for (int i = 0; i < 6; i++) sale("DIRT", "minecraft:dirt", "Dirt", 2 + i, "10.50");
        sale("DIRT", "minecraft:dirt", "Coarse Dirt", 1, "0.25");
        // 5 sales: diamond sword (underscore in material, space in name)
        for (int i = 0; i < 5; i++) sale("DIAMOND_SWORD", "minecraft:diamond_sword", "Diamond Sword", 1, "100.00");
        // 4 sales: accented custom name
        for (int i = 0; i < 4; i++) sale("PAPER", "custom:menu", "Café Menu", 3, "7.00");
        // 3 sales: diamond, one under a different label
        for (int i = 0; i < 2; i++) sale("DIAMOND", "minecraft:diamond", "Diamond", 1, "50.00");
        sale("DIAMOND", "minecraft:diamond", "Shiny Diamond", 4, "200.00");
        // 2 sales, 1 sale
        sale("OAK_LOG", "minecraft:oak_log", "Oak Log", 64, "12.00");
        sale("OAK_LOG", "minecraft:oak_log", "Oak Log", 64, "12.00");
        sale("STONE", "minecraft:stone", "Stone", 1, "1.00");
        // custom item flag on one variant only
        new JdbcTemplate(dataSource)
                .update("UPDATE chestshop_sale SET item_custom = 1 WHERE item_key = 'custom:menu' AND sale_id % 2 = 0");
    }

    private List<ChestShopItemResponse> reference(String search) {
        return new JdbcTemplate(dataSource)
                .query(
                        REFERENCE_SQL,
                        (rs, n) -> new ChestShopItemResponse(
                                rs.getString("item_key"),
                                rs.getString("material"),
                                rs.getString("item_name"),
                                rs.getBoolean("item_custom"),
                                rs.getLong("trade_count"),
                                rs.getLong("total_quantity"),
                                rs.getBigDecimal("total_volume").toPlainString()),
                        search,
                        search,
                        search,
                        search);
    }

    @Test
    void listItems_matchesGroupedSql_forEverySearchPageAndLimit() {
        seed();
        // Searches as the service sees them (already trimmed): case, accents, both LIKE
        // wildcards, an escaped wildcard, a substring of item_key only, and no match.
        List<String> searches = new ArrayList<>();
        searches.add(null);
        searches.addAll(List.of(
                "diamond",
                "DIAMOND",
                "DiAmOnD",
                "cafe",
                "CAFÉ",
                "café menu",
                "di_mond",
                "d%d",
                "%%",
                "__",
                "minecraft:",
                "log",
                "Coarse",
                "sword",
                "diamond_sword",
                "diamond\\_sword",
                "paper",
                "zzz",
                "OAK LOG",
                "_%",
                "\\%",
                "dirt\\",
                "d%d%d",
                "_iamond",
                "iamond_",
                "__amon%",
                "sword%diamond",
                "fé",
                "E_",
                "coarse dirt"));

        int checked = 0;
        for (String search : searches) {
            List<ChestShopItemResponse> expected = reference(search);
            for (int limit : new int[] {1, 2, 3, 50, 100}) {
                int pages = Math.max(1, (int) Math.ceil(expected.size() / (double) limit)) + 1;
                for (int page = 1; page <= pages; page++) {
                    ChestShopItemsResponse actual = service.listItems(search, page, limit);
                    int from = Math.min((page - 1) * limit, expected.size());
                    int to = Math.min(from + limit, expected.size());
                    assertThat(actual.items())
                            .as("search=%s page=%d limit=%d", search, page, limit)
                            .isEqualTo(expected.subList(from, to));
                    assertThat(actual.totalItems())
                            .as("totalItems search=%s", search)
                            .isEqualTo(expected.size());
                    assertThat(actual.totalPages())
                            .as("totalPages search=%s limit=%d", search, limit)
                            .isEqualTo((int) Math.ceil(expected.size() / (double) limit));
                    assertThat(actual.page()).isEqualTo(page);
                    checked++;
                }
            }
        }
        assertThat(checked).isGreaterThan(300);
    }

    @Test
    void marketStats_matchTheTableAggregates() {
        seed();
        // Three spellings of one key, with and without a trailing space: one item.
        sale("PAPER", "custom:Menu", "Menu", 1, "1.05");
        sale("PAPER", "custom:MENU ", "Menu", 2, "3.10");

        assertMarketTotalsMatchTheTable();
        assertThat(service.marketStats().totalSales()).isEqualTo(24);
        assertThat(service.marketStats().distinctItems()).isEqualTo(6);
    }

    @Test
    void marketStats_ofAnEmptyTable_matchTheTableAggregates() {
        assertMarketTotalsMatchTheTable();
        assertThat(service.marketStats().totalVolume()).isEqualTo("0.00");
    }

    /**
     * Items with the same trade count are ordered by name under the column
     * collation, where spaces and punctuation come before digits and digits
     * before letters, whatever their code points are.
     */
    @Test
    void listItems_ordersEqualTradeCountsByNameAsTheDatabaseDoes() {
        List<String> names = List.of(
                "Alpha 1",
                "Alpha-1",
                "Alpha_1",
                "Alpha.1",
                "Alpha:1",
                "Alpha[1]",
                "Alpha1",
                "Alpha~1",
                "alphA2",
                "Älpha3",
                "alphb",
                "ALPHC",
                "100 Emeralds",
                "20 Emeralds",
                "_Under",
                "~Tilde",
                "éclair",
                "Eclair 2",
                "Zeta",
                "zeta 2",
                "Ünder",
                "[Rare] Sword",
                "(Rare) Sword",
                "§6Gold Name",
                "Ωmega");
        for (int i = 0; i < names.size(); i++) {
            sale("PAPER", "custom:name_" + i, names.get(i), 1, "1.00");
        }

        List<ChestShopItemResponse> expected = reference(null);
        assertThat(expected).hasSize(names.size());
        assertThat(service.listItems(null, 1, 100).items()).isEqualTo(expected);
        // A search that keeps most of them still returns them in that order.
        assertThat(service.listItems("a%", 1, 100).items()).isEqualTo(reference("a%"));
    }

    /** Spellings of one key that the collation treats as equal are one item. */
    @Test
    void listItems_groupsKeysThatTheCollationTreatsAsEqual() {
        sale("PAPER", "custom:Menu", "Menu", 1, "1.00");
        sale("PAPER", "custom:menu", "Menu", 2, "3.00");
        sale("PAPER", "custom:MENU", "Lunch Menu", 3, "5.50");

        assertThat(reference(null)).hasSize(1);
        assertThat(service.listItems(null, 1, 50).items()).singleElement().satisfies(i -> {
            assertThat(i.itemKey()).isEqualTo("custom:MENU");
            assertThat(i.itemName()).isEqualTo("Menu");
            assertThat(i.tradeCount()).isEqualTo(3);
            assertThat(i.totalQuantity()).isEqualTo(6);
            assertThat(i.totalVolume()).isEqualTo("9.50");
        });
    }

    /**
     * The code after {@code #} is base 62, so letter case tells two items apart there,
     * even when they share a name (PAR-673).
     */
    @Test
    void listItems_keepsCodesThatDifferOnlyByCaseApart() {
        sale("POTION", "Potion#9FC", "Fireball Elixir", 1, "9.00");
        for (int i = 0; i < 2; i++) sale("POTION", "Potion#9fC", "Pot Invis Ext", 1, "1.50");
        for (int i = 0; i < 3; i++) sale("WHITE_BANNER", "White Banner#a6C", "White Banner", 1, "2.00");
        for (int i = 0; i < 4; i++) sale("WHITE_BANNER", "White Banner#a6c", "White Banner", 1, "3.00");

        assertThat(service.listItems(null, 1, 50).items())
                .extracting(
                        ChestShopItemResponse::itemKey,
                        ChestShopItemResponse::itemName,
                        ChestShopItemResponse::tradeCount,
                        ChestShopItemResponse::totalVolume)
                .containsExactly(
                        tuple("White Banner#a6c", "White Banner", 4L, "12.00"),
                        tuple("White Banner#a6C", "White Banner", 3L, "6.00"),
                        tuple("Potion#9fC", "Pot Invis Ext", 2L, "3.00"),
                        tuple("Potion#9FC", "Fireball Elixir", 1L, "9.00"));
        assertThat(service.marketStats().distinctItems()).isEqualTo(4);
        // Free-text search still ignores case.
        assertThat(service.listItems("potion#9fc", 1, 50).items())
                .extracting(ChestShopItemResponse::itemKey)
                .containsExactly("Potion#9fC", "Potion#9FC");
    }

    @Test
    void listItems_ordersByTradeCountThenName_andFiltersPerSaleRow() {
        seed();

        assertThat(service.listItems(null, 1, 50).items())
                .extracting(ChestShopItemResponse::itemKey)
                .containsExactly(
                        "minecraft:dirt",
                        "minecraft:diamond_sword",
                        "custom:menu",
                        "minecraft:diamond",
                        "minecraft:oak_log",
                        "minecraft:stone");

        // A search that only matches one label of an item counts only the matching sales,
        // and the label is the greatest matching one.
        ChestShopItemsResponse coarse = service.listItems("coarse", 1, 50);
        assertThat(coarse.items()).singleElement().satisfies(i -> {
            assertThat(i.itemKey()).isEqualTo("minecraft:dirt");
            assertThat(i.itemName()).isEqualTo("Coarse Dirt");
            assertThat(i.tradeCount()).isEqualTo(1);
            assertThat(i.totalVolume()).isEqualTo("0.25");
        });

        // Case- and accent-insensitive, like the column collation.
        assertThat(service.listItems("CAFE", 1, 50).items())
                .extracting(ChestShopItemResponse::itemKey)
                .containsExactly("custom:menu");

        // LIKE wildcards are honoured; an escaped underscore is literal.
        assertThat(service.listItems("di_mond", 1, 50).items())
                .extracting(ChestShopItemResponse::itemKey)
                .containsExactly("minecraft:diamond_sword", "minecraft:diamond");
        assertThat(service.listItems("diamond\\_sword", 1, 50).items())
                .extracting(ChestShopItemResponse::itemKey)
                .containsExactly("minecraft:diamond_sword");
    }
}
