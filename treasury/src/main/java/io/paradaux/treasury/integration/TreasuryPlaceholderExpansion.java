package io.paradaux.treasury.integration;

import io.paradaux.treasury.api.BalanceDisplayApi;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.NotNull;

/** Display-only placeholders; even cold requests never query SQL. */
public final class TreasuryPlaceholderExpansion extends PlaceholderExpansion implements Runnable {
    private final BalanceDisplayApi balances;
    private final String version;

    public TreasuryPlaceholderExpansion(BalanceDisplayApi balances, String version) {
        this.balances = balances;
        this.version = version;
    }

    @Override
    public @NotNull String getIdentifier() {
        return "treasury";
    }

    @Override
    public @NotNull String getAuthor() {
        return "ParadauxIO";
    }

    @Override
    public @NotNull String getVersion() {
        return version;
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, @NotNull String params) {
        if (!params.equals("balance") && !params.equals("balance_commas")) return null;
        if (player == null) return "";
        var balance = balances.getCachedBalance(player.getUniqueId());
        if (balance == null) return "";
        balance = balance.setScale(2, RoundingMode.HALF_EVEN);
        if (params.equals("balance")) return balance.toPlainString();
        return new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.US)).format(balance);
    }

    @Override
    public void run() {
        unregister();
    }
}
