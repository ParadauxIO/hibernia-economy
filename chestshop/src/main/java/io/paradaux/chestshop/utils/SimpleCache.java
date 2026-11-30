package io.paradaux.chestshop.utils;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;

public class SimpleCache<K, V> {
    private final Map<K, V> map;

    public SimpleCache(int cacheSize) {
        map = Collections.synchronizedMap(new LinkedHashMap<K, V>(cacheSize * 10 / 9, 0.7f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > cacheSize;
            }
        });
    }

    public V put(K key, V value) {
        return map.put(key, value);
    }

    public V get(K key) {
        return map.get(key);
    }

    public V get(K key, Callable<? extends V> loader) throws ExecutionException {
        V cached = map.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            V value = loader.call();
            if (value != null) {
                // Loading happens outside the map monitor. Prefer a value published
                // while this load was in flight; concurrent misses may load twice.
                synchronized (map) {
                    V existing = map.get(key);
                    if (existing != null) return existing;
                    map.put(key, value);
                }
            }
            return value;
        } catch (Exception e) {
            throw new ExecutionException(e);
        }
    }

    public void clear() {
        map.clear();
    }

    public boolean contains(K key) {
        return map.containsKey(key);
    }
}
