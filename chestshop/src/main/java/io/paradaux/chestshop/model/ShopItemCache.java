package io.paradaux.chestshop.model;

import java.util.LinkedHashMap;
import java.util.Map;
import org.bukkit.inventory.ItemStack;

/**
 * Preview item cache shared by the preview pump's worker, which decodes ahead (PAR-586), and the
 * main thread, which renders. Decoding runs outside the lock, so a render never waits on a worker.
 * Content keys prevent stale metadata; callers receive independent stacks.
 */
public final class ShopItemCache {
    private record Key(String material, String data) {}

    // Sized to hold every distinct item on sale at once (PAR-621): production had 4,449 of them, 4.8 million
    // characters in total, across 38,283 active shops in December 2026. A smaller cache evicts items whose
    // shops are still loaded, and each one is parsed from YAML again the next time its chunk loads.
    private static final int MAX_ENTRIES = 8_192;
    private static final int MAX_DATA_CHARS = 16 * 1024 * 1024;
    private static final int MAX_ENTRY_CHARS = 64 * 1024;
    private final Map<Key, ItemStack> items = new LinkedHashMap<>(16, 0.75f, true);
    private int dataChars;

    public ItemStack decode(String material, String data) {
        // Plain materials are cheap; very large custom items should not occupy the cache.
        if (data == null || data.length() > MAX_ENTRY_CHARS) return ShopItem.decode(material, data);
        Key key = new Key(material, data);
        synchronized (this) {
            ItemStack cached = items.get(key);
            if (cached != null) return cached.clone();
        }
        ItemStack decoded = ShopItem.decode(material, data);
        if (decoded == null) return null;
        synchronized (this) {
            if (items.putIfAbsent(key, decoded.clone()) == null) {
                dataChars += data.length();
                while (items.size() > MAX_ENTRIES || dataChars > MAX_DATA_CHARS) {
                    var eldest = items.entrySet().iterator();
                    dataChars -= eldest.next().getKey().data().length();
                    eldest.remove();
                }
            }
        }
        return decoded;
    }

    public synchronized void clear() {
        items.clear();
        dataChars = 0;
    }
}
