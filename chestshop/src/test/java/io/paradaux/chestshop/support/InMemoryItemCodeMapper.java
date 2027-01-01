package io.paradaux.chestshop.support;

import io.paradaux.chestshop.mappers.ItemCodeMapper;
import io.paradaux.chestshop.model.Item;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** An in-memory item store that counts the rows written to it. */
public final class InMemoryItemCodeMapper implements ItemCodeMapper {
    private final Map<Integer, String> rows = new HashMap<>();
    private int sequence;
    private int inserts;
    private Runnable afterNextRead;

    /** How many rows have been inserted through this mapper. */
    public int inserts() {
        return inserts;
    }

    @Override
    public void createTable() {}

    @Override
    public void createCodeIndex() {}

    /** Runs {@code action} once, after the next lookup has read the rows and before it returns. */
    public void afterNextRead(Runnable action) {
        afterNextRead = action;
    }

    @Override
    public Integer findIdByBlob(String blob) {
        Integer found = rows.entrySet().stream()
                .filter(e -> e.getValue().equals(blob))
                .map(Map.Entry::getKey)
                .min(Integer::compare)
                .orElse(null);
        Runnable action = afterNextRead;
        if (action != null) {
            afterNextRead = null;
            action.run();
        }
        return found;
    }

    @Override
    public void insert(Item item) {
        int id = ++sequence;
        inserts++;
        rows.put(id, item.getBase64ItemCode());
        item.setId(id);
    }

    @Override
    public String findBlobById(int id) {
        return rows.get(id);
    }

    @Override
    public void updateBlob(int id, String blob) {
        rows.put(id, blob);
    }

    @Override
    public void updateBlobs(List<Item> changed) {
        changed.forEach(row -> rows.put(row.getId(), row.getBase64ItemCode()));
    }

    @Override
    public List<Integer> findAllIds() {
        return new ArrayList<>(rows.keySet());
    }

    @Override
    public long count() {
        return rows.size();
    }
}
