package io.paradaux.treasury.api;

import java.math.BigDecimal;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/** Memory-only, eventually consistent balances for displays, never payment authorization.
 * Registered by Treasury as a Bukkit service, shared by placeholders and consumers such as ChestShop.
 */
public interface BalanceDisplayApi {
    /**
     * Registers interest and returns the last snapshot, or null until loaded (or at capacity).
     * Safe on any thread: never performs or waits for database I/O. Active entries refresh
     * about every five seconds; failures retain the previous value. Uses Vault-compatible
     * personal/government UUID routing. A loaded missing account has a zero balance.
     */
    @Nullable
    BigDecimal getCachedBalance(UUID playerUuid);
}
