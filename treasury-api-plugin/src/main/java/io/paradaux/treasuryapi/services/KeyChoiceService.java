package io.paradaux.treasuryapi.services;

import com.google.inject.Inject;
import io.paradaux.treasuryapi.mappers.ApiKeyMapper;
import io.paradaux.treasuryapi.mappers.ExplorerUiMapper;
import java.util.*;

/** Read-only projections for command completion. Never returns credentials or confirmation tokens. */
public final class KeyChoiceService {
    private final ApiKeyMapper keys;
    private final ExplorerUiMapper ui;

    @Inject
    public KeyChoiceService(ApiKeyMapper keys, ExplorerUiMapper ui) {
        this.keys = keys;
        this.ui = ui;
    }

    public List<Integer> manageableIds(UUID actor, io.paradaux.treasuryapi.model.economy.KeyType type) {
        return keys.manageableIds(actor, type);
    }

    public List<String> roleKeys() {
        return ui.roleKeys();
    }

    public boolean roleExists(String role) {
        return ui.roleExists(role);
    }

    public List<UUID> holders(String role) {
        return ui.holders(role);
    }
}
