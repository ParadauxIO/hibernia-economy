package io.paradaux.chestshop.services.impl;

import static io.paradaux.chestshop.utils.MaterialUtil.MAXIMUM_SIGN_WIDTH;
import static io.paradaux.chestshop.utils.StringUtil.getMinecraftStringWidth;

import com.google.common.collect.BiMap;
import com.google.common.collect.HashBiMap;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.services.CustomItemResolver;
import io.paradaux.chestshop.services.InventoryService;
import io.paradaux.chestshop.services.ItemCodeService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.MaterialService;
import io.paradaux.chestshop.utils.MaterialUtil;
import io.paradaux.chestshop.utils.SimpleCache;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

/**
 * Resolves the item/sign strings ChestShop puts on signs. Replaces the
 * {@code ItemParseEvent} / {@code ItemStringQueryEvent} / {@code MaterialParseEvent} /
 * {@code SignValidationEvent} carriers and their resolver "listeners" with direct,
 * ordered service methods (PAR-282). The resolution order is:
 * <ul>
 *   <li>{@link #parse}: custom-item resolver (if registered) → configured alias
 *       → potion/enchanted-book shorthand → vanilla material (the alias step overrides a custom-item match,
 *       as before);</li>
 *   <li>{@link #queryString}: custom-item key (if registered) → configured vanilla-code alias
 *       → potion/enchanted-book shorthand (sign-width requests only) → vanilla name,
 *       followed by the legacy event and alias override;</li>
 *   <li>{@link #parseMaterial}: a single resolver.</li>
 * </ul>
 *
 * <p>Sign-format validation is pure and lives on {@code SignService.validateSign}.</p>
 *
 * <p>The optional custom-item integration (a softdepend such as Nexo) registers a
 * {@link CustomItemResolver} when it hooks — this service never references the integration's
 * classes directly, keeping them off the call path when the plugin is absent (PAR-314).
 */
@Singleton
@Slf4j
public class ItemServiceImpl implements ItemService {

    private final ItemCodeService itemCodes;
    private final MaterialService materialService;
    private final InventoryService inventoryService;
    private final ShorthandItemCodec shorthands;
    private volatile CustomItemResolver customItems;
    private final java.io.File dataFolder;

    /** Distinct items whose names are kept; one entry per item variant and width requested. */
    static final int NAME_CACHE_SIZE = 4096;

    // Excluded attributes decide which items share a shorthand, and can change at runtime.
    private record NameKey(ItemStack item, int maxWidth, java.util.Set<String> excludedAttributes) {}

    /** {@link NameKey#maxWidth} for {@link #wildcardName}, which no real width can collide with. */
    private static final int WILDCARD_NAME = Integer.MIN_VALUE;

    // An item's name only changes with aliases or the custom-item resolver, which clear
    // this, or with the excluded attributes, which are part of the key. A stored code never
    // changes for an item, but one can appear later (shop creation), so only names built on a
    // stored code, or on none being needed, are kept; a fallback is recomputed each time.
    private final SimpleCache<NameKey, String> names = new SimpleCache<>(NAME_CACHE_SIZE);
    private final AtomicLong namesComputed = new AtomicLong();

    // Configurable item-code ↔ alias mapping (itemAliases.yml), absorbed from the former
    // ItemAliasModule (PAR-316) — it was ItemService's own config with no other consumer.
    private BiMap<String, String> aliases;

    private final ItemRegistrationBudget budget;

    /** Without a per-player budget for new codes. */
    public ItemServiceImpl(
            ItemCodeService itemCodes,
            MaterialService materialService,
            InventoryService inventoryService,
            ShorthandItemCodec shorthands,
            java.io.File dataFolder) {
        this(itemCodes, materialService, inventoryService, shorthands, dataFolder, ItemRegistrationBudget.unlimited());
    }

    @Inject
    public ItemServiceImpl(
            ItemCodeService itemCodes,
            MaterialService materialService,
            InventoryService inventoryService,
            ShorthandItemCodec shorthands,
            @com.google.inject.name.Named("dataFolder") java.io.File dataFolder,
            ItemRegistrationBudget budget) {
        this.budget = budget;
        this.itemCodes = itemCodes;
        this.materialService = materialService;
        this.inventoryService = inventoryService;
        this.shorthands = shorthands;
        this.dataFolder = dataFolder;
        loadAliases();
    }

    /** Register a custom-item resolver (a soft-dependency integration hooks itself in here). */
    @Override
    public void registerCustomItemResolver(CustomItemResolver resolver) {
        this.customItems = resolver;
        names.clear();
    }

    /** Reload the configurable item aliases (and the custom-item resolver's config, if any). */
    @Override
    public void reloadAliases() {
        loadAliases();
        CustomItemResolver resolver = customItems;
        if (resolver != null) {
            resolver.reload();
        }
        names.clear();
    }

    /** Parse a sign item string into an {@link ItemStack} (custom / alias / vanilla material), or {@code null}. */
    @Override
    public ItemStack parse(String itemString) {
        // A bare database code is an exact escape from custom names and alias collisions.
        if (itemString != null && itemString.matches("#[0-9a-zA-Z]+")) {
            return itemCodes.decode(itemString);
        }
        CustomItemResolver resolver = customItems;
        ItemStack item = resolver != null ? resolver.parseItem(itemString) : null;
        com.Acrobot.ChestShop.Events.ItemParseEvent event = new com.Acrobot.ChestShop.Events.ItemParseEvent(itemString);
        io.paradaux.chestshop.integration.LegacyCompatibility.fire(event);
        if (event.getItem() != null) item = event.getItem();
        // An exact alias overrides a custom-item match; a partial one applies only when no custom
        // item or vanilla material has this exact name (ADT-265).
        ItemStack alias = resolveAlias(itemString, item == null && !namesVanillaMaterial(itemString));
        if (alias != null) {
            item = alias;
        }
        if (item == null) {
            item = shorthands.decode(itemString);
        }
        if (item == null) {
            item = itemCodes.decode(itemString); // vanilla fallback
        }
        return item;
    }

    /** The sign string for an item (custom / vanilla name / configured alias), within {@code maxWidth}. */
    @Override
    public String queryString(ItemStack item, int maxWidth) {
        return queryString(item, maxWidth, false);
    }

    private String queryString(ItemStack item, int maxWidth, boolean register) {
        CustomItemResolver resolver = customItems;
        String result = resolver == null
                ? null
                : register ? resolver.registerString(item, maxWidth) : resolver.queryString(item, maxWidth);
        if (result == null) {
            result = register ? itemCodes.encodeAndRegister(item, maxWidth) : itemCodes.encode(item, maxWidth);
            if (findAlias(result, maxWidth) == null) {
                String shorthand = signShorthand(item, maxWidth);
                if (shorthand != null) {
                    // Aliases are configured using /iteminfo's full code, which may be
                    // wider than the sign. Keep that key until the final alias override.
                    String fullCode = register ? itemCodes.encodeAndRegister(item, 0) : itemCodes.encode(item, 0);
                    result = findAlias(fullCode, maxWidth) != null ? fullCode : shorthand;
                }
            }
        }
        com.Acrobot.ChestShop.Events.ItemStringQueryEvent event =
                new com.Acrobot.ChestShop.Events.ItemStringQueryEvent(item);
        io.paradaux.chestshop.integration.LegacyCompatibility.fire(event);
        if (event.getItemString() != null
                && (maxWidth <= 0 || getMinecraftStringWidth(event.getItemString()) <= maxWidth))
            result = event.getItemString();
        return applyAlias(result, maxWidth); // configured alias override
    }

    /**
     * The potion/enchanted-book shorthand, for sign-width requests only. An unlimited-width name
     * stays the stored code: it is the market item key and what wildcard signs match against,
     * so it must not change for shops that already exist. Creation permissions use ItemCodeService
     * directly to avoid display aliases hiding the stored identity.
     */
    private String signShorthand(ItemStack item, int maxWidth) {
        if (maxWidth <= 0) {
            return null;
        }
        String shorthand = shorthands.encode(item);
        return shorthand != null && getMinecraftStringWidth(shorthand) <= maxWidth ? shorthand : null;
    }

    @Override
    public String wildcardName(ItemStack item) {
        // Also cached: wildcard stock counts ask this for every slot, and the custom-item
        // lookup costs about as much as the code itself.
        // A name that is only a fallback (no stored code) is not cached: a code created a moment
        // later must show up.
        return cachedName(item, WILDCARD_NAME, single -> {
                    String id = customItemId(single);
                    return id != null ? new Name(id, true) : readOnlyName(single, 0);
                })
                .value();
    }

    @Override
    public String customItemId(ItemStack item) {
        CustomItemResolver resolver = customItems;
        return resolver != null ? resolver.itemId(item) : null;
    }

    /** Resolve the material part of an item code (vanilla material lookup), or {@code null}. */
    @Override
    public Material parseMaterial(String materialString, short data) {
        return materialService.getMaterial(materialString); // the legacy data value is ignored on modern materials
    }

    // ---- item display names (were the static ItemUtil helpers; PAR-282) ---------

    /** A comma-joined "count name" list for a set of stacks (used in trade/give messages). */
    @Override
    public String getItemList(ItemStack[] items) {
        Map<ItemStack, Integer> itemCounts = inventoryService.getItemCounts(items);

        List<String> itemText = new ArrayList<>();
        for (Map.Entry<ItemStack, Integer> entry : itemCounts.entrySet()) {
            itemText.add(entry.getValue() + " " + getDisplayName(entry.getKey()));
        }

        return String.join(", ", itemText);
    }

    /** The item's full (untruncated) ChestShop name/code. */
    @Override
    public String getName(ItemStack itemStack) {
        return getName(itemStack, 0);
    }

    /**
     * Cached per distinct item and width. Computing a name encodes the item's stored code
     * (YAML and an item-database lookup) and decodes it again to check it; the stock counter
     * does this for every slot of a wildcard shop's chest after each trade.
     */
    @Override
    public String getName(ItemStack itemStack, int maxWidth) {
        return readOnlyName(itemStack, maxWidth).value();
    }

    @Override
    public String registerName(ItemStack itemStack, int maxWidth) {
        ItemStack single = itemStack.clone();
        single.setAmount(1);
        // Never served from the cache: the point is that the code exists afterwards.
        Name name = computeName(single, maxWidth, true);
        if (name.value() != null) {
            names.put(nameKey(single, maxWidth), name.value());
        }
        return name.value();
    }

    @Override
    public java.util.Optional<RegistrationRefusal> checkRegistration(java.util.UUID player, ItemStack itemStack) {
        return admit(player, itemStack, false);
    }

    @Override
    public java.util.Optional<RegistrationRefusal> claimRegistration(java.util.UUID player, ItemStack itemStack) {
        return admit(player, itemStack, true);
    }

    private java.util.Optional<RegistrationRefusal> admit(java.util.UUID player, ItemStack itemStack, boolean claim) {
        // Only a code that would be new uses the budget or meets the cap; an exact name costs nothing.
        if (!needsCodeStored(itemStack)) {
            return java.util.Optional.empty();
        }
        if (itemCodes.storageOf(itemStack) == ItemCodeService.Storage.TOO_LARGE) {
            return java.util.Optional.of(RegistrationRefusal.TOO_LARGE);
        }
        if (player == null) {
            return java.util.Optional.empty();
        }
        boolean allowed = claim ? budget.tryAcquire(player) : budget.hasRoom(player);
        return allowed ? java.util.Optional.empty() : java.util.Optional.of(RegistrationRefusal.LIMIT_REACHED);
    }

    @Override
    public boolean needsCodeStored(ItemStack itemStack) {
        if (!MaterialUtil.hasCustomData(itemStack)) {
            return false;
        }
        // A custom item a resolver names by id has a row only for a variant of it that has no code yet.
        if (customItemId(itemStack) != null) {
            return hasFallbackName(itemStack);
        }
        return itemCodes.storageOf(itemStack) != ItemCodeService.Storage.STORED;
    }

    @Override
    public boolean hasFallbackName(ItemStack itemStack) {
        try {
            return !readOnlyName(itemStack, 0).exact();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Name readOnlyName(ItemStack itemStack, int maxWidth) {
        return cachedName(itemStack, maxWidth, single -> computeName(single, maxWidth, false));
    }

    /** A computed name; {@code exact} is false for a fallback that stands in for a missing stored code. */
    private record Name(String value, boolean exact) {}

    private NameKey nameKey(ItemStack single, int kind) {
        return new NameKey(single, kind, materialService.excludedAttributes());
    }

    /** Only exact names are kept: a fallback must not hide a code created after it was computed. */
    private Name cachedName(ItemStack itemStack, int kind, java.util.function.Function<ItemStack, Name> compute) {
        ItemStack single = itemStack.clone();
        single.setAmount(1);
        NameKey key = nameKey(single, kind);
        String cached = names.get(key);
        if (cached != null) {
            return new Name(cached, true);
        }
        namesComputed.incrementAndGet();
        Name name = compute.apply(single); // failures are not cached
        if (name.exact() && name.value() != null) {
            names.put(key, name.value());
        }
        return name;
    }

    /** How many names {@link #getName(ItemStack, int)} has actually computed, cache hits excluded. */
    long namesComputed() {
        return namesComputed.get();
    }

    private Name computeName(ItemStack itemStack, int maxWidth, boolean register) {
        String code = queryString(itemStack, maxWidth, register);
        if (code != null) {
            if (maxWidth > 0) {
                int codeWidth = getMinecraftStringWidth(code);
                if (codeWidth > maxWidth) {
                    int exceeding = codeWidth - maxWidth;

                    int poundIndex = code.indexOf('#');
                    int colonIndex = code.indexOf(':');
                    String material = code;
                    String rest = "";
                    if (poundIndex > 0 && (colonIndex < 0 || poundIndex < colonIndex)) {
                        material = code.substring(0, poundIndex);
                        rest = code.substring(poundIndex);
                    } else if (colonIndex > 0 && (poundIndex < 0 || colonIndex < poundIndex)) {
                        material = code.substring(0, colonIndex);
                        rest = code.substring(colonIndex);
                    }
                    code = MaterialUtil.getShortenedName(material, getMinecraftStringWidth(material) - exceeding)
                            + rest;
                }
            }

            ItemStack codeItem = parse(code);
            if (!materialService.equals(itemStack, codeItem)) {
                String stored = register ? itemCodes.getOrCreateItemCode(itemStack) : itemCodes.findItemCode(itemStack);
                String exact = stored == null ? null : "#" + stored;
                if (exact != null
                        && (maxWidth <= 0 || getMinecraftStringWidth(exact) <= maxWidth)
                        && materialService.equals(itemStack, parse(exact))) {
                    return new Name(exact, true);
                }
                if (stored == null && !register) {
                    // No stored code, and a read must not create one: the custom id or the
                    // plain material name stands in (not an alias, which names one exact item).
                    // It is shared with other items, so it is never cached or used as a key
                    // (see hasFallbackName).
                    String id = customItemId(itemStack);
                    return new Name(id != null ? id : itemCodes.encode(itemStack, maxWidth), false);
                }
                throw new IllegalArgumentException("Cannot generate code for item " + itemStack
                        + " with maximum length of " + maxWidth
                        + " (code " + code + " results in item " + codeItem + ")");
            }
        }
        return new Name(code, true);
    }

    /** The item's name as it appears on a sign (constrained to the sign width). */
    @Override
    public String getSignName(ItemStack itemStack) {
        return getName(itemStack, MAXIMUM_SIGN_WIDTH);
    }

    @Override
    public String registerSignName(ItemStack itemStack) {
        return registerName(itemStack, MAXIMUM_SIGN_WIDTH);
    }

    /**
     * Uses the shorthand exactly when the sign would, so a configured alias or custom item
     * keeps the precedence it has on signs (PAR-569).
     */
    @Override
    public String getDisplayName(ItemStack itemStack) {
        String name = getName(itemStack);
        String shorthand = shorthands.encode(itemStack);
        if (shorthand == null) {
            return name;
        }
        try {
            return shorthand.equals(getSignName(itemStack)) ? shorthand : name;
        } catch (IllegalArgumentException e) {
            return name; // no sign-width name; the full name is what a player could type
        }
    }

    // ---- configurable item aliases (was ItemAliasModule; PAR-316) ----------------

    /** (Re)load the item-code → alias map from itemAliases.yml, writing a defaulted file if absent. */
    private void loadAliases() {
        File file = new File(dataFolder, "itemAliases.yml");
        YamlConfiguration configuration = YamlConfiguration.loadConfiguration(file);
        configuration
                .options()
                .header(
                        "This file specified optional aliases for certain item codes. (Use the full name from /iteminfo)"
                                + "\nPlease note that these aliases should fit on a sign for it to work properly!");

        if (!file.exists()) {
            configuration.addDefault("Item String#3d", "My Cool Item");
            configuration.addDefault("Other Material#Eg", "Some other Item");
            try {
                configuration.options().copyDefaults(true);
                configuration.save(file);
            } catch (IOException e) {
                log.error("Error while saving item aliases config", e);
            }
        }

        BiMap<String, String> loaded =
                HashBiMap.create(configuration.getKeys(false).size());
        for (String key : configuration.getKeys(false)) {
            if (configuration.isString(key)) {
                loaded.put(key, configuration.getString(key));
            }
        }
        this.aliases = loaded;
        for (String collision : io.paradaux.chestshop.utils.ItemNameCollisions.collisions(loaded.values())) {
            log.warn("Item alias collision: {} (also resolves as a vanilla material)", collision);
        }
    }

    /** Resolve a configured alias for {@code itemString} to an {@link ItemStack}, or {@code null}. */
    // Compiled once: parse runs for every hopper refresh, and String.replaceAll/split with these
    // patterns compiled them on each call (PAR-523).
    private static final java.util.regex.Pattern WORD_BREAK = java.util.regex.Pattern.compile("(?<!^)([A-Z1-9])");

    private static final java.util.regex.Pattern NAME_SEPARATORS = java.util.regex.Pattern.compile("[ _\\-]");

    /** Whether the material part of a sign item string is exactly a vanilla material name. */
    private static boolean namesVanillaMaterial(String itemString) {
        String[] parts = itemString.split("[:#]", 2);
        return !parts[0].isBlank() && Material.matchMaterial(parts[0].trim()) != null;
    }

    private ItemStack resolveAlias(String itemString, boolean allowPrefix) {
        String code = aliases.inverse().get(itemString);
        if (code == null && allowPrefix && !aliases.isEmpty()) {
            String[] typeParts = NAME_SEPARATORS.split(
                    WORD_BREAK.matcher(itemString).replaceAll("_$1").toUpperCase(Locale.ROOT));
            int length = Short.MAX_VALUE;
            String upper = itemString.toUpperCase(Locale.ROOT);
            for (Map.Entry<String, String> entry : aliases.entrySet()) {
                if (entry.getValue().length() < length
                        && entry.getValue().toUpperCase(Locale.ROOT).startsWith(upper)) {
                    length = (short) entry.getValue().length();
                    code = entry.getKey();
                } else if (typeParts.length > 1) {
                    String[] nameParts = NAME_SEPARATORS.split(entry.getValue().toUpperCase(Locale.ROOT));
                    if (typeParts.length == nameParts.length) {
                        boolean matched = true;
                        for (int i = 0; i < nameParts.length; i++) {
                            if (!nameParts[i].startsWith(typeParts[i])) {
                                matched = false;
                                break;
                            }
                        }
                        if (matched) {
                            code = entry.getKey();
                            break;
                        }
                    }
                }
            }
        }
        return code != null ? itemCodes.decode(code) : null;
    }

    /** Apply a configured alias to {@code itemString} if one fits {@code maxWidth}, else the input. */
    private String applyAlias(String itemString, int maxWidth) {
        String alias = findAlias(itemString, maxWidth);
        return alias != null ? alias : itemString;
    }

    /** A configured alias that fits the requested width, or null. */
    private String findAlias(String itemString, int maxWidth) {
        if (itemString == null) {
            return null;
        }
        String newCode;
        if (aliases.containsKey(itemString)) {
            newCode = aliases.get(itemString);
        } else if (!itemString.contains("#")) {
            newCode = aliases.get(itemString.toLowerCase(Locale.ROOT));
        } else {
            String[] parts = itemString.split("#", 2);
            String lowercaseCode = parts[0].toLowerCase(Locale.ROOT) + "#" + parts[1];
            newCode = aliases.containsKey(lowercaseCode) ? aliases.get(lowercaseCode) : null;
        }

        if (newCode == null) {
            return null;
        }
        if (maxWidth > 0) {
            int width = getMinecraftStringWidth(newCode);
            if (width > maxWidth) {
                log.warn("Can't use configured alias " + newCode + " as its width (" + width
                        + ") was wider than the allowed max width of " + maxWidth);
                return null;
            }
        }
        return newCode;
    }
}
