package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.mappers.ItemCodeMapper;
import io.paradaux.chestshop.model.Item;
import io.paradaux.chestshop.services.ItemCodeService;
import io.paradaux.chestshop.services.MaterialService;
import io.paradaux.chestshop.utils.MaterialUtil;
import io.paradaux.chestshop.utils.SimpleCache;
import io.paradaux.chestshop.utils.StringUtil;
import io.paradaux.chestshop.utils.encoding.Base62;
import io.paradaux.chestshop.utils.encoding.StableItemRepresenter;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.file.YamlConstructor;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.AbstractConstruct;
import org.yaml.snakeyaml.constructor.Construct;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.Tag;

/**
 * Owns the item-code <em>logic</em>: serialising an {@link ItemStack} to/from the
 * short Base62 code shops put on signs, the find-or-create that keeps the store
 * deduplicated, and the one-time re-serialisation when the server's item data
 * version changes. All persistence is delegated to the {@link ItemCodeMapper}.
 *
 * <p>This is the service half of the {@code ItemDatabase} split: the old class
 * mixed YAML/Base64 encoding, find-or-create business rules, and raw SQLite access in
 * one place; that DB access now lives in the MyBatis mapper, leaving this a pure,
 * testable service.
 */
@Singleton
@Slf4j
public class ItemCodeServiceImpl implements ItemCodeService {

    private final ItemCodeMapper items;
    private final MaterialService materialService;
    private final java.io.File dataFolder;

    // Item-code rows are append-only: an id never changes meaning and a blob never moves to another id.
    // The only rewrite is the startup migration (migrateIfNeeded), which clears these. They spare the
    // main thread an SQL round trip (plus a YAML parse) per sign read in a trade or stock count
    // (PAR-616). Only hits are cached: an unknown id/blob may be created later. Bounded LRU; stacks are
    // cloned in and out because ItemStack is mutable.
    private static final int CODE_CACHE_SIZE = 512;
    private final SimpleCache<Integer, ItemStack> stackById = new SimpleCache<>(CODE_CACHE_SIZE);
    private final SimpleCache<String, Integer> idByBlob = new SimpleCache<>(CODE_CACHE_SIZE);
    // Items a read-only lookup found no row for. Unlike the hits above this can go stale, so every
    // row creation clears it; the counter stops a lookup that started before a creation from
    // storing its (by then wrong) answer afterwards. Names are also computed off the main thread,
    // so "compare the counter, then store" and "count, then clear" each run under one lock.
    private final SimpleCache<ItemStack, Boolean> unregistered = new SimpleCache<>(CODE_CACHE_SIZE);
    private final java.util.concurrent.atomic.AtomicLong creations = new java.util.concurrent.atomic.AtomicLong();
    private final Object unregisteredLock = new Object();
    // SnakeYAML instances are not thread-safe, and codes are also decoded off the main
    // thread (the /find suggestion refresh), so each thread gets its own.
    private final ThreadLocal<Yaml> yamls = ThreadLocal.withInitial(() -> yaml(false));
    // Reads an item only if all of it can be read. Bukkit otherwise hands back what is left, such as a
    // full shulker box without its contents, and the rewrite would store that in the item's place.
    private final ThreadLocal<Yaml> strictYamls = ThreadLocal.withInitial(() -> yaml(true));

    private static Yaml yaml(boolean strict) {
        return new Yaml(new YamlBukkitConstructor(strict), new StableItemRepresenter(), new DumperOptions());
    }

    private final java.util.function.IntSupplier maxCodeLength;

    @Inject
    public ItemCodeServiceImpl(
            ItemCodeMapper items,
            MaterialService materialService,
            @com.google.inject.name.Named("dataFolder") java.io.File dataFolder,
            io.paradaux.chestshop.model.config.ChestShopConfiguration config) {
        this(items, materialService, dataFolder, config::getItemRegistrationMaxCodeLength);
    }

    /** No size cap. */
    public ItemCodeServiceImpl(ItemCodeMapper items, MaterialService materialService, java.io.File dataFolder) {
        this(items, materialService, dataFolder, () -> 0);
    }

    ItemCodeServiceImpl(
            ItemCodeMapper items,
            MaterialService materialService,
            java.io.File dataFolder,
            java.util.function.IntSupplier maxCodeLength) {
        this.items = items;
        this.materialService = materialService;
        this.dataFolder = dataFolder;
        this.maxCodeLength = maxCodeLength;
    }

    @Override
    public boolean migrateIfNeeded() {
        try {
            return runMigrations();
        } finally {
            // The migrations rewrite blobs in place, so nothing read before them can be trusted.
            stackById.clear();
            idByBlob.clear();
            forgetUnregistered();
        }
    }

    private boolean runMigrations() {
        File versionFile = new File(dataFolder, "version");
        YamlConfiguration versionConfig = YamlConfiguration.loadConfiguration(versionFile);

        // One-time: rewrite legacy Java-serialized item-code blobs to plain Base64
        // (PAR-290 / ADT-136) before anything reads or dedups them, so the find-or-create
        // key (the blob itself) is consistent across old and new rows. Gated to run once.
        if (versionConfig.getInt("blob-encoding", 0) < BLOB_ENCODING_PLAIN && migrateBlobEncoding()) {
            versionConfig.set("blob-encoding", BLOB_ENCODING_PLAIN);
            try {
                versionConfig.save(versionFile);
            } catch (IOException e) {
                log.error("Error while recording the item-code blob-encoding version", e);
            }
        }

        int previousVersion = versionConfig.getInt("metadata-version", -1);
        int newVersion = Bukkit.getUnsafe().getDataVersion();
        // Rows written before the text of an item had a fixed order are rewritten once, whatever their version.
        boolean unordered = versionConfig.getInt("item-order", 0) < ITEM_ORDER_SORTED;
        if (previousVersion >= newVersion && !unordered) {
            return false;
        }
        if (backUpStore(newVersion) && reserialiseAll(previousVersion, newVersion, unordered)) {
            versionConfig.set("metadata-version", Math.max(previousVersion, newVersion));
            versionConfig.set("item-order", ITEM_ORDER_SORTED);
            try {
                versionConfig.save(versionFile);
            } catch (IOException e) {
                log.error("Error while updating metadata-version from " + previousVersion + " to " + newVersion, e);
            }
        } else {
            log.warn(
                    "The item codes in items.db were not brought up to date. Shops keep trading, but some may be missing from /find. This is tried again at the next start.");
        }
        return true;
    }

    /**
     * Copies items.db next to itself before its rows are rewritten. An existing copy is kept: it is from
     * an earlier attempt that stopped part way, so it is the older of the two.
     */
    private boolean backUpStore(int newVersion) {
        Path store = dataFolder.toPath().resolve("items.db");
        Path backup = dataFolder.toPath().resolve("items-before-" + newVersion + ".db");
        if (!Files.exists(store) || Files.exists(backup)) {
            return true;
        }
        Path partial = dataFolder.toPath().resolve(backup.getFileName() + ".part");
        try {
            Files.copy(store, partial, StandardCopyOption.REPLACE_EXISTING);
            Files.move(partial, backup, StandardCopyOption.ATOMIC_MOVE);
            log.info("Copied items.db to " + backup.getFileName() + " before updating the stored items");
            return true;
        } catch (IOException e) {
            partial.toFile().delete();
            log.error(
                    "Could not copy items.db to " + backup.getFileName() + ", so the stored items are left as they are",
                    e);
            return false;
        }
    }

    /** The short Base62 code of an item that already has a store row, or {@code null}. Never writes. */
    @Override
    public String findItemCode(ItemStack item) {
        try {
            long generation = creations.get();
            ItemStack key = item.clone();
            key.setAmount(1);
            if (unregistered.contains(key)) {
                return null;
            }
            Integer id = findId(blobOf(item));
            if (id == null) {
                synchronized (unregisteredLock) {
                    // Only trust "no row" if no row was created while this lookup ran.
                    if (generation == creations.get()) {
                        unregistered.put(key, Boolean.TRUE);
                    }
                }
                return null;
            }
            return Base62.encode(id);
        } catch (RuntimeException e) {
            log.error("Unable to look up the code of item " + item, e);
            return null;
        }
    }

    /** The short Base62 code for an item, creating a store row for it if new. */
    @Override
    public String getOrCreateItemCode(ItemStack item) {
        try {
            String blob = blobOf(item);
            Integer existing = findId(blob);
            int id;
            if (existing != null) {
                id = existing;
            } else {
                if (overCap(blob)) {
                    log.warn("Not storing the code of item " + item + ": " + blob.length()
                            + " characters is over ITEM_REGISTRATION_MAX_CODE_LENGTH");
                    return null;
                }
                Item row = new Item(blob);
                items.insert(row); // generated id set back onto the row
                id = row.getId();
                // A code now exists that an earlier "no row" answer must not hide.
                forgetUnregistered();
            }
            return Base62.encode(id);
        } catch (RuntimeException e) {
            log.error("Unable to get code of item " + item, e);
            return null;
        }
    }

    @Override
    public Storage storageOf(ItemStack item) {
        try {
            String blob = blobOf(item);
            if (findId(blob) != null) {
                return Storage.STORED;
            }
            return overCap(blob) ? Storage.TOO_LARGE : Storage.NEW;
        } catch (RuntimeException e) {
            log.error("Unable to check the stored code of item " + item, e);
            return Storage.NEW;
        }
    }

    private boolean overCap(String blob) {
        int cap = maxCodeLength.getAsInt();
        return cap > 0 && blob.length() > cap;
    }

    /** Drops every remembered "no row" answer and keeps lookups already running from storing theirs. */
    private void forgetUnregistered() {
        synchronized (unregisteredLock) {
            creations.incrementAndGet();
            unregistered.clear();
        }
    }

    /** The store key for an item: its single-amount YAML, Base64-encoded. */
    private String blobOf(ItemStack item) {
        ItemStack clone = new ItemStack(item);
        clone.setAmount(1);

        // Preserved verbatim from the old ItemDatabase: this resets damage on a
        // throwaway meta copy and never re-applies it, so it is effectively a
        // no-op. Kept as-is so item codes are byte-identical to existing shops —
        // actually applying it would change the generated code for damaged items.
        ItemMeta meta = clone.getItemMeta();
        if (meta instanceof Damageable damageable && damageable.hasDamage()) {
            damageable.setDamage(0);
        }

        String dumped = yamls.get().dump(clone);
        ItemStack loadedItem = yamls.get().loadAs(dumped, ItemStack.class);
        if (!loadedItem.isSimilar(item)) {
            dumped = yamls.get().dump(loadedItem);
        }
        return encodeBlob(dumped);
    }

    private Integer findId(String blob) {
        Integer existing = idByBlob.get(blob);
        if (existing == null) {
            existing = items.findIdByBlob(blob);
            if (existing != null) idByBlob.put(blob, existing);
        }
        return existing;
    }

    /** The {@link ItemStack} a code refers to, or {@code null} if unknown/corrupt. */
    @Override
    public ItemStack getFromCode(String code) {
        if (code == null) {
            return null;
        }
        int id;
        try {
            id = Base62.decode(code);
        } catch (IllegalArgumentException notACode) {
            return null;
        }
        ItemStack cached = stackById.get(id);
        if (cached != null) {
            return cached.clone();
        }
        String blob = items.findBlobById(id);
        if (blob == null) {
            return null;
        }
        try {
            ItemStack loaded = yamls.get().loadAs(decodeBlob(blob), ItemStack.class);
            if (loaded != null) {
                stackById.put(id, loaded.clone());
            }
            return loaded;
        } catch (YAMLException e) {
            log.error("YAML of the item with ID " + code + " (" + id + ") is corrupted: \n" + blob);
        } catch (IOException | ClassNotFoundException e) {
            log.error("Unable to load item with ID " + code + " (" + id + ")", e);
        } catch (StackOverflowError e) {
            log.error("Item with ID " + code + " (" + id + ") is corrupted. Sorry :(");
        }
        return null;
    }

    // ---- canonical item ↔ sign-code (MATERIAL:durability#NNN) ----
    // The vanilla (no custom-item/alias) conversion ChestShop puts on signs. The custom-data
    // suffix (#NNN) round-trips through the item-code store above (getItemCode/getFromCode →
    // ItemCodeMapper) — was the static MaterialUtil.getName/getItem reaching the DB via the
    // ChestShop.itemCodes() locator (PAR-282). MaterialUtil keeps only the pure helpers.

    /** The canonical sign string for {@code item} (material + durability + #code), within {@code maxWidth} (0 = unlimited). */
    @Override
    public String encode(ItemStack item, int maxWidth) {
        return encode(item, maxWidth, false);
    }

    @Override
    public String encodeAndRegister(ItemStack item, int maxWidth) {
        return encode(item, maxWidth, true);
    }

    private String encode(ItemStack item, int maxWidth, boolean register) {
        String itemName = item.getType().toString();

        String durability = "";
        ItemMeta meta = item.getItemMeta();
        if (meta instanceof Damageable damageable && damageable.hasDamage()) {
            durability = ":" + damageable.getDamage();
        }

        String metaData = "";
        if (MaterialUtil.hasCustomData(item)) {
            String code = register ? getOrCreateItemCode(item) : findItemCode(item);
            // An item with no stored code has no "#" part: the name is the bare material.
            metaData = code == null ? "" : "#" + code;
        }

        String code = StringUtil.capitalizeFirstLetter(itemName, '_');
        if (maxWidth > 0) {
            int codeWidth = StringUtil.getMinecraftStringWidth(code + durability + metaData);
            if (codeWidth > maxWidth) {
                int exceeding = codeWidth - maxWidth;
                code = MaterialUtil.getShortenedName(code, StringUtil.getMinecraftStringWidth(code) - exceeding);
            }
        }

        return code + durability + metaData;
    }

    /** The {@link ItemStack} for a canonical sign string (material + durability + #code), or {@code null}. */
    @Override
    public ItemStack decode(String itemName) {
        if (itemName == null) {
            return null;
        }
        if (itemName != null && itemName.matches("#[0-9a-zA-Z]+")) {
            return getFromCode(itemName.substring(1));
        }
        String[] split = itemName.split("[:#]");
        if (split.length == 0 || split[0].isBlank()) {
            return null;
        }
        for (int i = 0; i < split.length; i++) {
            split[i] = split[i].trim();
        }

        Integer durability = MaterialUtil.getDurability(itemName);
        Material material = materialService.getMaterial(split[0]);
        if (material == null || !material.isItem()) {
            return null;
        }

        ItemStack itemStack = new ItemStack(material);

        ItemMeta meta = metadataFromCode(itemName);

        if (durability != null) {
            if (meta == null) {
                meta = itemStack.getItemMeta();
            }
            if (meta instanceof Damageable) {
                ((Damageable) meta).setDamage(durability);
            }
        }

        if (meta != null) {
            itemStack.setItemMeta(meta);
        }

        return itemStack;
    }

    /** The {@link ItemMeta} encoded by the #code suffix of {@code itemName}, or {@code null} if none. */
    private ItemMeta metadataFromCode(String itemName) {
        String group = MaterialUtil.parseMetadata(itemName);
        if (group == null) {
            return null;
        }
        ItemStack item = getFromCode(group);
        return item == null ? null : item.getItemMeta();
    }

    private static final int REWRITE_BATCH = 500;

    /** Rewrites every stored item that is not at {@code newVersion}, or every one if {@code all}. */
    private boolean reserialiseAll(int previousVersion, int newVersion, boolean all) {
        if (previousVersion > -1) {
            log.info("Data version change detected! Previous version was " + previousVersion);
        }
        log.info("Updating Item Metadata database to data version " + newVersion + "...");

        int seen = 0;
        int updated = 0;
        int kept = 0;
        List<Item> changed = new ArrayList<>();
        long start = System.currentTimeMillis();
        try {
            // Stream the ids, then fetch + re-serialise each blob by id, so the whole
            // store never has to be held in memory for the one-time migration.
            for (int id : items.findAllIds()) {
                seen++;
                String blob = items.findBlobById(id);
                if (blob == null) {
                    continue;
                }
                try {
                    String serialized = decodeBlob(blob);
                    // Cheap version sniff: re-serialise only items not already at newVersion.
                    if (all || !serialized.contains("\nDataVersion: " + newVersion + "\n")) {
                        try {
                            ItemStack itemStack = strictYamls.get().loadAs(serialized, ItemStack.class);
                            String fresh = encodeBlob(yamls.get().dump(itemStack));
                            if (!fresh.equals(blob)) {
                                Item row = new Item(fresh);
                                row.setId(id);
                                changed.add(row);
                                updated++;
                            }
                        } catch (RuntimeException e) {
                            kept++;
                            log.error("The item with ID "
                                    + Base62.encode(id) + " (" + id
                                    + ") could not be read in full and is left as it is: \n"
                                    + serialized + "\n" + e.getMessage());
                        }
                    }
                } catch (IOException | ClassNotFoundException e) {
                    log.error("Unable to convert item with ID " + Base62.encode(id) + " (" + id + ")", e);
                } catch (StackOverflowError e) {
                    log.error("Item with ID " + Base62.encode(id) + " (" + id + ") is corrupted. Sorry :(");
                }
                if (changed.size() == REWRITE_BATCH) {
                    items.updateBlobs(changed);
                    changed.clear();
                }
                if (seen % 1000 == 0) {
                    log.info("Checked " + seen + " items. Updated " + updated + "...");
                }
            }
            if (!changed.isEmpty()) {
                items.updateBlobs(changed);
            }
        } catch (RuntimeException e) {
            log.error(
                    "Unable to update metadata version of all items from " + previousVersion + " to " + newVersion, e);
            return false;
        }

        log.info("Finished updating database in " + (System.currentTimeMillis() - start) / 1000.0 + "s. " + updated
                + " items out of " + seen + " were updated, and " + kept
                + " could not be read and were left as they are.");
        return true;
    }

    // ---- item-code blob codec (PAR-290 / ADT-136) ----
    // New rows store the YAML string as plain Base64 of its UTF-8 bytes
    // (java.util.Base64). Legacy rows are a Java-serialized String produced by the
    // vendored Base64#encodeObject — the native-deserialization sink ADT-136 flagged, now
    // gross overkill for a plain string. decodeBlob reads both (plain first, falling back
    // to the legacy object decoder), and migrateBlobEncoding() rewrites every legacy row
    // to plain, so the legacy path is transitional; readObject is String-filtered regardless.

    private static final int BLOB_ENCODING_PLAIN = 1;

    /** Items are stored with their components and hidden component lists sorted ({@link StableItemRepresenter}). */
    private static final int ITEM_ORDER_SORTED = 1;

    /** Encode a YAML string as plain Base64 of its UTF-8 bytes (the PAR-290 format). */
    static String encodeBlob(String yamlString) {
        return java.util.Base64.getEncoder().encodeToString(yamlString.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Decode a stored item-code blob back to its YAML string, reading either the plain
     * Base64 format or a legacy Java-serialized {@code String}. A legacy blob's bytes
     * begin with the {@code ObjectOutputStream} stream header (0xAC 0xED), which plain
     * UTF-8 YAML never does; blobs the strict {@link java.util.Base64} decoder rejects
     * (e.g. line-broken legacy output) can only be legacy too.
     */
    static String decodeBlob(String blob) throws IOException, ClassNotFoundException {
        byte[] raw;
        try {
            raw = java.util.Base64.getDecoder().decode(blob);
        } catch (IllegalArgumentException notStandardBase64) {
            // Line-broken legacy Base64 the strict decoder rejects: the MIME decoder ignores
            // the wrapping newlines (byte-identical to the old vendored decoder for this data),
            // then a String-only filter guards readObject.
            return deserializeLegacyString(java.util.Base64.getMimeDecoder().decode(blob));
        }
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xAC && (raw[1] & 0xFF) == 0xED) {
            return deserializeLegacyString(raw);
        }
        return new String(raw, StandardCharsets.UTF_8);
    }

    /**
     * Deserialize a legacy Java-serialized {@code String} blob through an {@link ObjectInputFilter}
     * that permits only {@code String} — closing the native-deserialization RCE sink ADT-136 flagged
     * while still reading pre-PAR-290 rows (the migration rewrites them to plain Base64 so this path
     * is transitional). Any other class in the stream is rejected before it can be constructed.
     */
    private static String deserializeLegacyString(byte[] serialized) throws IOException, ClassNotFoundException {
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(serialized))) {
            ois.setObjectInputFilter(info -> {
                Class<?> c = info.serialClass();
                return (c == null || c == String.class)
                        ? ObjectInputFilter.Status.ALLOWED
                        : ObjectInputFilter.Status.REJECTED;
            });
            return (String) ois.readObject();
        }
    }

    /** Rewrite every stored blob into the plain Base64 format. Idempotent; returns false on a fatal error. */
    private boolean migrateBlobEncoding() {
        log.info("Migrating item-code blobs to plain Base64 (PAR-290)...");
        int seen = 0;
        int updated = 0;
        long start = System.currentTimeMillis();
        try {
            for (int id : items.findAllIds()) {
                seen++;
                String blob = items.findBlobById(id);
                if (blob == null) {
                    continue;
                }
                try {
                    String plain = encodeBlob(decodeBlob(blob));
                    if (!plain.equals(blob)) {
                        items.updateBlob(id, plain);
                        updated++;
                    }
                } catch (IOException | ClassNotFoundException | RuntimeException e) {
                    log.error("Unable to re-encode item-code blob " + Base62.encode(id) + " (" + id + ")", e);
                }
                if (seen % 1000 == 0) {
                    log.info("Re-encoded " + seen + " blobs (" + updated + " rewritten)...");
                }
            }
        } catch (RuntimeException e) {
            log.error("Item-code blob encoding migration failed", e);
            return false;
        }
        log.info("Finished item-code blob encoding migration in " + (System.currentTimeMillis() - start) / 1000.0
                + "s. " + updated + " of " + seen + " rewritten.");
        return true;
    }

    private static final class YamlBukkitConstructor extends YamlConstructor {
        YamlBukkitConstructor(boolean strict) {
            if (strict) {
                this.yamlConstructors.put(Tag.MAP, refuseUnreadable(yamlConstructors.get(Tag.MAP)));
            }
            this.yamlConstructors.put(
                    new Tag(Tag.PREFIX + "org.bukkit.inventory.ItemStack"), yamlConstructors.get(Tag.MAP));
        }

        /** Bukkit logs a failure to build an object and gives {@code null} for it; this stops there. */
        private static Construct refuseUnreadable(Construct bukkit) {
            return new AbstractConstruct() {
                @Override
                public Object construct(Node node) {
                    Object built = bukkit.construct(node);
                    if (built == null) {
                        throw new YAMLException("Part of the item could not be read");
                    }
                    return built;
                }
            };
        }
    }
}
