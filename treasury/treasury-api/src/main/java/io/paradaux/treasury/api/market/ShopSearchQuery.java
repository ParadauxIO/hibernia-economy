package io.paradaux.treasury.api.market;

import java.util.Set;
import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

/**
 * Read query over {@code chestshop_shop} for the in-game {@code /find} search
 * (PAR-5). Intentionally thin: it filters on the indexed, owner-visible axes
 * (item key, world) and leaves shop-type / hide-empty-full / sort / distance to
 * the ChestShop-side pipeline, which alone knows the querying player's position.
 *
 * <p>{@link #itemKey} is required. With {@link #fuzzy} off it matches exactly;
 * with it on it matches {@code item_key LIKE %itemKey%} (the legacy "include
 * similar items" behaviour — a substring match on the code, not semantic).
 * {@link #equivalentItemKeys} are further codes for the same item, always matched
 * exactly, in either mode. Letter case counts in a key that carries a {@code #} code,
 * because the code is base 62; it is ignored in any other key. Only
 * {@code active = 1 AND visible = 1} rows are returned. Build with
 * {@code ShopSearchQuery.builder()}.
 */
@Getter
@Builder
@ToString
public class ShopSearchQuery {

    /** The item code to search for (required). */
    private final String itemKey;

    /**
     * Other stored codes that stand for the same item, matched exactly alongside
     * {@link #itemKey}. One item can be stored under several codes, for example an
     * enchanted book with and without an anvil repair cost when the server treats
     * the two as the same item. Empty by default.
     */
    @Builder.Default
    private final Set<String> equivalentItemKeys = Set.of();

    /** Substring (LIKE) match instead of exact — "include similar items". */
    @Builder.Default
    private final boolean fuzzy = false;

    /** Restrict to one world by name; null = all worlds. */
    private final String world;

    /** Fetch every match before caller-side filtering and ranking (the native finder). */
    @Builder.Default
    private final boolean allMatches = false;

    /**
     * Default cap on rows returned. Callers ranking across all shops must use
     * allMatches so the cap cannot discard their best results. A
     * single item rarely has more than a few hundred shops; if the cap is hit
     * the caller logs it rather than silently truncating. Ignored when allMatches is true.
     */
    @Builder.Default
    private final int limit = 500;
}
