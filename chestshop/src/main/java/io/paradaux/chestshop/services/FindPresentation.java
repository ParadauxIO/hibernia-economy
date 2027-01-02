package io.paradaux.chestshop.services;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import io.paradaux.chestshop.model.FoundShop;
import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/** Native finder presentation; imports the old add-on settings once, without overwriting edits. */
@lombok.extern.slf4j.Slf4j
@Singleton
public final class FindPresentation {
    private YamlConfiguration settings = new YamlConfiguration();
    private final File folder;
    private final Function<BigDecimal, String> money;

    public FindPresentation() {
        folder = null;
        money = BigDecimal::toPlainString;
    }

    /** Amounts use the economy's own format, so they match the rest of the server. */
    @Inject
    public FindPresentation(@Named("dataFolder") File folder, EconomyService economy) {
        this.folder = folder;
        this.money = economy::format;
        reload();
    }

    /**
     * Re-read the finder settings. An unreadable file is logged and the previous settings stay.
     * Returns whether the settings were loaded.
     */
    public boolean reload() {
        if (folder == null) return true;
        try {
            File target = new File(folder, "find.yml");
            YamlConfiguration loaded = load(target);
            if (!target.exists()) {
                File legacy = new File(folder.getParentFile(), "ChestShopDatabase/settings.yml");
                loaded = load(legacy);
                if (!loaded.isSet("shop-preview-scale")) loaded.set("shop-preview-scale", 0.5);
                if (!loaded.isSet("shop-preview-default-visibility"))
                    loaded.set("shop-preview-default-visibility", true);
                if (!loaded.isSet("shop-icon-left-click-command"))
                    loaded.set("shop-icon-left-click-command", "compass transit <x> <y> <z>");
                if (!loaded.isSet("shop-icon-right-click-command"))
                    loaded.set("shop-icon-right-click-command", "compass <x> <y> <z>");
                settings = loaded;
                try {
                    loaded.save(target);
                } catch (IOException e) {
                    throw new IllegalStateException("Cannot save finder settings", e);
                }
            }
            settings = loaded;
            return true;
        } catch (IllegalStateException e) {
            log.error("Cannot load finder settings; keeping the previous settings and leaving the files untouched", e);
            return false;
        }
    }

    public float previewScale() {
        double scale = settings.getDouble("shop-preview-scale", 0.5);
        return Double.isFinite(scale) && scale > 0 && scale <= 4 ? (float) scale : 0.5f;
    }

    public boolean defaultVisible() {
        return settings.getBoolean("shop-preview-default-visibility", true);
    }

    public String command(FoundShop shop, boolean transit) {
        String template = settings.getString(
                transit ? "shop-icon-left-click-command" : "shop-icon-right-click-command",
                transit ? "compass transit <x> <y> <z>" : "compass <x> <y> <z>");
        return template.replace("<x>", Integer.toString(shop.x()))
                .replace("<y>", Integer.toString(shop.y()))
                .replace("<z>", Integer.toString(shop.z()));
    }

    public void navigate(Player player, FoundShop shop, boolean transit) {
        // A configured command runs with the customer's permissions, never as console.
        if (!player.getWorld().getName().equals(shop.world())) return;
        String command = command(shop, transit).strip();
        if (command.startsWith("/")) command = command.substring(1);
        if (!command.isEmpty() && command.indexOf('\n') < 0 && command.indexOf('\r') < 0)
            player.performCommand(command);
    }

    private String prefix(FoundShop shop) {
        return "shop-template-" + shop.shopType().name().toLowerCase(java.util.Locale.ROOT);
    }

    public ItemStack icon(FoundShop shop) {
        Material material = Material.matchMaterial(settings.getString(prefix(shop) + ".material", ""));
        return material != null && material.isItem() && !material.isAir() ? new ItemStack(material) : null;
    }

    public Component title(FoundShop shop, ShopDisplayService displays) {
        return render(
                settings.getString(prefix(shop) + ".display-name", "<aqua>%owner%</aqua>"),
                new Values(shop, displays, money));
    }

    public List<Component> lore(FoundShop shop, ShopDisplayService displays) {
        Values values = new Values(shop, displays, money);
        return loreTemplates(shop).stream().map(line -> render(line, values)).toList();
    }

    private List<String> loreTemplates(FoundShop shop) {
        List<String> lines = new ArrayList<>(settings.getStringList(prefix(shop) + ".lore"));
        if (lines.isEmpty())
            lines.addAll(List.of(
                    "Buy: %buy-price% (%buy-price-unit%/ea) | Sell: %sell-price% (%sell-price-unit%/ea)",
                    "Quantity: %quantity% | Stock: %stock% | Remaining capacity: %capacity%",
                    "%world%: %x%, %y%, %z%"));
        // Existing/custom templates must also expose buying power without requiring a config rewrite.
        if (shop.sellPrice() != null) {
            if (lines.stream().noneMatch(line -> line.contains("%account-balance%")))
                lines.add("Account balance: %account-balance%");
            if (lines.stream().noneMatch(line -> line.contains("%affordable-batches%")))
                lines.add("Affordable batches: %affordable-batches% | Items: %affordable-items%");
        }
        return lines;
    }

    public Component details(FoundShop shop, ShopDisplayService displays) {
        String name = settings.getString(prefix(shop) + ".display-name", "<aqua>%owner%</aqua>");
        return render(name + "\n" + String.join("\n", loreTemplates(shop)), new Values(shop, displays, money));
    }

    /**
     * Substitutes escaped placeholder values into the template text, then parses it. Text substitution
     * (rather than tag resolvers) keeps placeholders working inside tag arguments such as click or hover
     * text. Placeholders are applied in {@link #PLACEHOLDERS} order, as before.
     */
    private static Component render(String template, Values values) {
        for (String key : PLACEHOLDERS) {
            String token = "%" + key + "%";
            if (template.contains(token)) template = template.replace(token, values.escaped(key));
        }
        return MINI.deserialize(template);
    }

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private static final List<String> PLACEHOLDERS = List.of(
            "owner",
            "quantity",
            "stock",
            "capacity",
            "buy-price",
            "sell-price",
            "buy-price-unit",
            "sell-price-unit",
            "account-balance",
            "affordable-batches",
            "affordable-items",
            "distance",
            "world",
            "x",
            "y",
            "z",
            "region-name");

    /**
     * One shop's placeholder values, each computed and escaped at most once and only when a template
     * uses it. Escaping and the WorldGuard region lookup dominated {@code /find} results rendering when
     * every value was rebuilt for every lore line (PAR-602).
     */
    private static final class Values {
        private final FoundShop shop;
        private final ShopDisplayService displays;
        private final Function<BigDecimal, String> money;
        private final Map<String, String> escaped = new HashMap<>();

        Values(FoundShop shop, ShopDisplayService displays, Function<BigDecimal, String> money) {
            this.shop = shop;
            this.displays = displays;
            this.money = money;
        }

        String escaped(String key) {
            return escaped.computeIfAbsent(key, k -> {
                String value = raw(k);
                return MINI.escapeTags(value == null ? "" : value);
            });
        }

        private String raw(String key) {
            return switch (key) {
                case "owner" -> shop.ownerName() == null ? "Admin Shop" : shop.ownerName();
                case "quantity" -> Integer.toString(shop.batchQty());
                case "stock" -> shop.stock() == null ? "∞" : shop.stock().toString();
                case "capacity" ->
                    shop.capacity() == null ? "∞" : shop.capacity().toString();
                case "buy-price" -> price(shop.buyPriceValue());
                case "sell-price" -> price(shop.sellPriceValue());
                case "buy-price-unit" -> price(shop.unitBuyPrice());
                case "sell-price-unit" -> price(shop.unitSellPrice());
                case "account-balance" ->
                    shop.unlimitedFunds()
                            ? "Unlimited"
                            : shop.accountBalance() == null ? "Unknown" : money.apply(shop.accountBalance());
                case "affordable-batches" -> {
                    BigInteger batches = shop.affordableBatches();
                    yield batches == null ? unbounded() : batches.toString();
                }
                case "affordable-items" -> {
                    BigInteger batches = shop.affordableBatches();
                    yield batches == null
                            ? unbounded()
                            : batches.multiply(BigInteger.valueOf(shop.batchQty()))
                                    .toString();
                }
                case "distance" -> shop.distanceBlocks() < 0 ? "∞" : shop.distanceBlocks() + "m";
                case "world" -> shop.world();
                case "x" -> Integer.toString(shop.x());
                case "y" -> Integer.toString(shop.y());
                case "z" -> Integer.toString(shop.z());
                case "region-name" -> displays.format("%region-name%", shop.world(), shop.x(), shop.y(), shop.z());
                default -> throw new IllegalArgumentException("Unknown placeholder " + key);
            };
        }

        private String price(Double value) {
            return value == null ? "—" : money.apply(BigDecimal.valueOf(value));
        }

        private String unbounded() {
            return shop.unlimitedAffordableBatches() ? "Unlimited" : "Unknown";
        }
    }

    private static YamlConfiguration load(File file) {
        YamlConfiguration config = new YamlConfiguration();
        if (!file.exists()) return config;
        try {
            config.load(file);
        } catch (IOException | org.bukkit.configuration.InvalidConfigurationException e) {
            throw new IllegalStateException("Cannot read finder settings; original file preserved", e);
        }
        return config;
    }
}
