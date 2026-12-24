package io.paradaux.chestshop.commands.resolvers;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.services.FindAliases;
import io.paradaux.chestshop.services.ItemCodeService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.impl.ShorthandItemCodec;
import io.paradaux.hibernia.framework.commander.spi.ParameterResolver;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Suggestions use an immutable snapshot; command completion never queries the database.
 *
 * <p>Live shop codes that stand for a plain potion or single-enchant book are grouped under
 * that item's readable name ({@code Bk Mending}). The name is suggested instead of its codes,
 * and {@link #keysNamed} lets a search reach every code in the group: one book can be stored
 * under several codes, for example with and without an anvil repair cost.
 */
@Singleton
public final class FindItemResolver implements ParameterResolver<FindItem> {
    private final JavaPlugin plugin;
    private final MarketService market;
    private final FindAliases aliases;
    private final ItemCodeService itemCodes;
    private final ShorthandItemCodec shorthands;
    /** A stored code always decodes to the same item, so each is decoded once. */
    private final Map<String, Optional<ItemStack>> decoded = new ConcurrentHashMap<>();

    private volatile Snapshot snapshot = Snapshot.EMPTY;

    /** Suggestions, and the live codes behind each readable name (keyed lower-case). */
    private record Snapshot(List<String> suggestions, Map<String, Set<String>> keysByName) {
        static final Snapshot EMPTY = new Snapshot(List.of(), Map.of());
    }

    @Inject
    public FindItemResolver(
            JavaPlugin plugin,
            MarketService market,
            FindAliases aliases,
            ItemCodeService itemCodes,
            ShorthandItemCodec shorthands) {
        this.plugin = plugin;
        this.market = market;
        this.aliases = aliases;
        this.itemCodes = itemCodes;
        this.shorthands = shorthands;
    }

    public void start() {
        plugin.getServer().getScheduler().runTaskTimerAsynchronously(plugin, this::refresh, 1L, 600L);
    }

    void refresh() {
        try {
            var api = market.shopQuery();
            if (api != null) snapshot = index(api.matchingItemKeys("", Integer.MAX_VALUE));
        } catch (RuntimeException e) {
            plugin.getLogger().warning("Cannot refresh finder item suggestions: " + e.getMessage());
        }
    }

    private Snapshot index(List<String> codes) {
        Map<String, String> displayNames = new LinkedHashMap<>();
        Map<String, Set<String>> keysByName = new LinkedHashMap<>();
        List<String> suggestions = new ArrayList<>();
        for (String code : codes) {
            String name = readableName(code);
            if (name == null) {
                suggestions.add(code);
                continue;
            }
            String key = name.toLowerCase(Locale.ROOT);
            displayNames.putIfAbsent(key, name);
            keysByName.computeIfAbsent(key, ignored -> new HashSet<>()).add(code);
        }
        decoded.keySet().retainAll(new HashSet<>(codes));
        suggestions.addAll(displayNames.values());
        Map<String, Set<String>> frozen = new LinkedHashMap<>();
        keysByName.forEach((name, keys) -> frozen.put(name, Set.copyOf(keys)));
        return new Snapshot(List.copyOf(suggestions), Map.copyOf(frozen));
    }

    /** The readable name a stored code's item goes by, or {@code null} if it has none. */
    private String readableName(String code) {
        int hash = code.indexOf('#');
        if (hash <= 0) return null; // a plain material code carries no potion or enchantment
        Material material = Material.matchMaterial(code.substring(0, hash));
        if (material == null || !ShorthandItemCodec.names(material)) return null;
        ItemStack item = decoded.computeIfAbsent(code, this::decode).orElse(null);
        return item == null ? null : shorthands.encode(item);
    }

    private Optional<ItemStack> decode(String code) {
        try {
            return Optional.ofNullable(itemCodes.decode(code));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Every live shop code whose item goes by {@code readableName}, matched case-insensitively;
     * empty if no live shop sells it or the name is not a shorthand.
     */
    public Set<String> keysNamed(String readableName) {
        if (readableName == null) return Set.of();
        return snapshot.keysByName().getOrDefault(readableName.toLowerCase(Locale.ROOT), Set.of());
    }

    @Override
    public Class<FindItem> type() {
        return FindItem.class;
    }

    @Override
    public Optional<FindItem> resolve(String token, CommandSender sender) {
        return token == null || token.isBlank() ? Optional.empty() : Optional.of(new FindItem(token));
    }

    @Override
    public List<String> suggestions(String prefix, CommandSender sender) {
        String input = prefix.toLowerCase(Locale.ROOT);
        return Stream.concat(snapshot.suggestions().stream(), aliases.names().stream())
                .filter(code -> code.toLowerCase(Locale.ROOT).contains(input))
                .sorted(Comparator.<String>comparingInt(s -> s.equalsIgnoreCase(input)
                                ? 0
                                : s.toLowerCase(Locale.ROOT).startsWith(input) ? 1 : 2)
                        .thenComparing(String.CASE_INSENSITIVE_ORDER))
                .filter(new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER)::add)
                .limit(20)
                .toList();
    }
}
