package io.paradaux.treasury.integration;

import io.paradaux.treasury.api.BalanceDisplayApi;
import org.bukkit.plugin.java.JavaPlugin;

/** Isolates optional PlaceholderAPI classes from Treasury's reflected members. */
public final class TreasuryPlaceholderHook {
    private TreasuryPlaceholderHook() {}

    public static Runnable register(JavaPlugin plugin, BalanceDisplayApi balances) {
        if (!plugin.getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) return () -> {};
        var expansion = new TreasuryPlaceholderExpansion(
                balances, plugin.getPluginMeta().getVersion());
        if (!expansion.register()) {
            plugin.getLogger().warning("Could not register Treasury placeholders: identifier already in use.");
            return () -> {};
        }
        return expansion;
    }
}
