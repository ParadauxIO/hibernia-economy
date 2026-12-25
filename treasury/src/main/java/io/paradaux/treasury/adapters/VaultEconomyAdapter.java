package io.paradaux.treasury.adapters;

import com.google.inject.Inject;
import io.paradaux.treasury.api.TaxApi;
import io.paradaux.treasury.internal.model.config.EconomyConfiguration;
import io.paradaux.treasury.internal.utils.CallingPluginDetector;
import io.paradaux.treasury.internal.utils.TreasuryConstants;
import io.paradaux.treasury.model.tax.TaxResult;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.services.PlayerDirectoryService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Full Vault Economy implementation that bridges to the domain services.
 *
 * Vault calls are attributed to the actual plugin calling Vault
 * via CallingPluginDetector – so each plugin can get its own SYSTEM account.
 *
 * After a successful personal-wallet deposit, source income tax is applied
 * via {@link TaxApi#applySourceIncomeTax} if enabled. Redirected deposits skip
 * that PERSONAL-only tax path because the player wallet did not receive the income.
 */
@Slf4j
public class VaultEconomyAdapter implements Economy {

    private static final String NAME = "TreasuryEconomy";
    private static final String FALLBACK_PLUGIN_NAME = "TreasuryVaultBridge";
    private static final int FRACTIONAL_DIGITS = 2;

    private final AccountService accountService;
    private final LedgerService ledgerService;
    private final EconomyConfiguration economyConfiguration;
    private final TaxApi taxApi;
    private final PlayerDirectoryService playerDirectory;
    // DecimalFormat is not thread-safe; use a ThreadLocal so each thread gets its own instance.
    private final ThreadLocal<DecimalFormat> formatter;

    @Setter
    private volatile boolean enabled = true;

    @Inject
    public VaultEconomyAdapter(
            AccountService accountService,
            LedgerService ledgerService,
            EconomyConfiguration economyConfiguration,
            TaxApi taxApi,
            PlayerDirectoryService playerDirectory) {
        this.accountService = Objects.requireNonNull(accountService, "accountService");
        this.ledgerService = Objects.requireNonNull(ledgerService, "ledgerService");
        this.economyConfiguration = Objects.requireNonNull(economyConfiguration, "economyConfiguration");
        this.taxApi = Objects.requireNonNull(taxApi, "taxApi");
        this.playerDirectory = Objects.requireNonNull(playerDirectory, "playerDirectory");

        String pattern = "###,##0." + "0".repeat(FRACTIONAL_DIGITS);
        this.formatter = ThreadLocal.withInitial(() -> {
            DecimalFormat fmt = new DecimalFormat(pattern);
            fmt.setRoundingMode(RoundingMode.HALF_EVEN);
            return fmt;
        });
    }

    /* ========================= Economy identity / config ========================= */

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public @NotNull String getName() {
        return NAME;
    }

    @Override
    public boolean hasBankSupport() {
        return false;
    }

    @Override
    public int fractionalDigits() {
        return FRACTIONAL_DIGITS;
    }

    @Override
    public @NotNull String format(double amount) {
        BigDecimal bd = BigDecimal.valueOf(amount).setScale(FRACTIONAL_DIGITS, RoundingMode.HALF_EVEN);
        return formatter.get().format(bd);
    }

    @Override
    public @NotNull String currencyNamePlural() {
        return economyConfiguration.getCurrencyNamePlural();
    }

    @Override
    public @NotNull String currencyNameSingular() {
        return economyConfiguration.getCurrencyNameSingular();
    }

    /* ========================= Account existence ========================= */

    @Override
    public boolean hasAccount(@NotNull String playerName) {
        return hasAccount(resolveUuid(playerName));
    }

    @Override
    public boolean hasAccount(@NotNull OfflinePlayer player) {
        return hasAccount(player.getUniqueId());
    }

    @Override
    public boolean hasAccount(@NotNull String playerName, @NotNull String worldName) {
        return hasAccount(playerName);
    }

    @Override
    public boolean hasAccount(@NotNull OfflinePlayer player, @NotNull String worldName) {
        return hasAccount(player);
    }

    private boolean hasAccount(@Nullable UUID uuid) {
        if (uuid == null) return false;
        // Redirected UUIDs (legacy "player" DCGovernment / GovReserve / etc.)
        // count as having an account even if no PERSONAL row exists for them
        // — the redirect points at the GOVERNMENT account that fields their
        // Vault calls.
        if (accountService.findRedirectedAccount(uuid).isPresent()) return true;
        if (accountService.hasGovernmentNameCollision(uuid)) return false;
        return accountService.hasPersonalAccount(uuid);
    }

    /* ========================= Balance ========================= */

    @Override
    public double getBalance(@NotNull String playerName) {
        return getBalance(resolveUuid(playerName));
    }

    @Override
    public double getBalance(@NotNull OfflinePlayer player) {
        return getBalance(player.getUniqueId());
    }

    @Override
    public double getBalance(@NotNull String playerName, @NotNull String world) {
        return getBalance(playerName);
    }

    @Override
    public double getBalance(@NotNull OfflinePlayer player, @NotNull String world) {
        return getBalance(player);
    }

    private double getBalance(@Nullable UUID uuid) {
        if (uuid == null) return 0.0D;
        // Redirected UUIDs read from the GOVERNMENT account they point at,
        // not from a PERSONAL account they don't have. Redirect and personal IDs
        // are cached; the collision check reads the live directory so player
        // renames cannot leave a cached permission to fall back to PERSONAL.
        Integer accountId = accountService.findRedirectedAccount(uuid).orElse(null);
        if (accountId == null) {
            if (accountService.hasGovernmentNameCollision(uuid)) return 0D;
            accountId = accountService.findPersonalAccountId(uuid);
            if (accountId == null) return 0.0D;
        }
        return accountService
                .getBalanceReadOnly(accountId)
                .setScale(FRACTIONAL_DIGITS, RoundingMode.HALF_EVEN)
                .doubleValue();
    }

    /* ========================= Has funds ========================= */

    @Override
    public boolean has(@NotNull String playerName, double amount) {
        return has(resolveUuid(playerName), amount);
    }

    @Override
    public boolean has(@NotNull OfflinePlayer player, double amount) {
        return has(player.getUniqueId(), amount);
    }

    @Override
    public boolean has(@NotNull String playerName, @NotNull String worldName, double amount) {
        return has(playerName, amount);
    }

    @Override
    public boolean has(@NotNull OfflinePlayer player, @NotNull String worldName, double amount) {
        return has(player, amount);
    }

    private boolean has(@Nullable UUID uuid, double amount) {
        if (uuid == null || !Double.isFinite(amount)) return false;
        if (isAmbiguous(uuid)) return false;
        BigDecimal need = BigDecimal.valueOf(amount).setScale(FRACTIONAL_DIGITS, RoundingMode.HALF_EVEN);
        return BigDecimal.valueOf(getBalance(uuid)).compareTo(need) >= 0;
    }

    /* ========================= Withdraw ========================= */

    @Override
    public @NotNull EconomyResponse withdrawPlayer(@NotNull String playerName, double amount) {
        return withdraw(resolveUuid(playerName), amount, null);
    }

    @Override
    public @NotNull EconomyResponse withdrawPlayer(@NotNull OfflinePlayer player, double amount) {
        return withdraw(player.getUniqueId(), amount, null);
    }

    @Override
    public @NotNull EconomyResponse withdrawPlayer(
            @NotNull String playerName, @NotNull String worldName, double amount) {
        return withdrawPlayer(playerName, amount);
    }

    @Override
    public @NotNull EconomyResponse withdrawPlayer(
            @NotNull OfflinePlayer player, @NotNull String worldName, double amount) {
        return withdrawPlayer(player, amount);
    }

    private @NotNull EconomyResponse withdraw(@Nullable UUID playerUuid, double amount, @Nullable String memo) {
        if (playerUuid == null) return failure(amount, 0D, "Unknown player");
        if (!isPayable(amount)) return failure(amount, balanceForResponse(playerUuid), "Amount must be at least 0.01");
        String pluginKey = resolveCallingPluginKey();
        try {
            BigDecimal bd = BigDecimal.valueOf(amount).setScale(FRACTIONAL_DIGITS, RoundingMode.HALF_EVEN);
            if (isAmbiguous(playerUuid))
                return failure(amount, 0D, "Ambiguous player/government account; configure a Vault redirect");
            ledgerService.vaultWithdraw(
                    pluginKey,
                    playerUuid,
                    bd,
                    memo != null ? memo : "Vault withdraw (" + pluginKey + ")",
                    TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                    null,
                    null);
        } catch (Exception e) {
            return failureFor("withdraw", pluginKey, playerUuid, amount, e);
        }
        // Committed: like a deposit, the outcome must be reported truthfully even if
        // the follow-up balance read fails.
        return success(amount, balanceForResponse(playerUuid), "OK");
    }

    /* ========================= Deposit ========================= */

    @Override
    public @NotNull EconomyResponse depositPlayer(@NotNull String playerName, double amount) {
        return deposit(resolveUuid(playerName), amount, null);
    }

    @Override
    public @NotNull EconomyResponse depositPlayer(@NotNull OfflinePlayer player, double amount) {
        return deposit(player.getUniqueId(), amount, null);
    }

    @Override
    public @NotNull EconomyResponse depositPlayer(
            @NotNull String playerName, @NotNull String worldName, double amount) {
        return depositPlayer(playerName, amount);
    }

    @Override
    public @NotNull EconomyResponse depositPlayer(
            @NotNull OfflinePlayer player, @NotNull String worldName, double amount) {
        return depositPlayer(player, amount);
    }

    private @NotNull EconomyResponse deposit(@Nullable UUID playerUuid, double amount, @Nullable String memo) {
        if (playerUuid == null) return failure(amount, 0D, "Unknown player");
        if (!isPayable(amount)) return failure(amount, balanceForResponse(playerUuid), "Amount must be at least 0.01");
        String pluginKey = resolveCallingPluginKey();
        BigDecimal bd = BigDecimal.valueOf(amount).setScale(FRACTIONAL_DIGITS, RoundingMode.HALF_EVEN);

        // The Vault economy API carries no caller-supplied idempotency token, so
        // deposits are intentionally at-least-once: two identical deposits are a
        // legitimate pattern, not a duplicate, so we deliberately pass no dedupKey.
        // The critical invariant is therefore to report the deposit TRUTHFULLY — a
        // committed deposit must never return FAILURE, or an at-least-once Vault
        // caller will retry and double-credit (money creation, ADT-8).
        try {
            if (isAmbiguous(playerUuid))
                return failure(amount, 0D, "Ambiguous player/government account; configure a Vault redirect");
            ledgerService.vaultDeposit(
                    pluginKey,
                    playerUuid,
                    bd,
                    memo != null ? memo : "Vault deposit (" + pluginKey + ")",
                    TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                    null,
                    null);
        } catch (Exception e) {
            return failureFor("deposit", pluginKey, playerUuid, amount, e);
        }

        // Source income tax runs only after the deposit has committed and must not
        // affect the deposit's reported outcome. It returns its own result and logs
        // its own failures, so neither a Failed result nor a thrown exception can
        // turn a successful deposit into a FAILURE (which previously triggered the
        // double-credit retry above).
        try {
            // This API taxes a PERSONAL wallet. Redirected deposits went to an
            // explicitly configured wallet, so never charge the operator's personal account.
            TaxResult taxResult =
                    accountService.findRedirectedAccount(playerUuid).isPresent()
                            ? new TaxResult.Skipped("Vault deposit used an explicit account redirect")
                            : taxApi.applySourceIncomeTax(playerUuid, bd, pluginKey);
            if (taxResult instanceof TaxResult.Failed f) {
                log.warn(
                        "Source income tax failed for player {} (plugin={}, amount={}): {}",
                        playerUuid,
                        pluginKey,
                        bd,
                        f.errorMessage());
            }
        } catch (Exception e) {
            log.warn(
                    "Source income tax threw for player {} (plugin={}, amount={}) after a committed deposit",
                    playerUuid,
                    pluginKey,
                    bd,
                    e);
        }

        // The balance read is informational. It runs after the commit, so it must not
        // be able to throw either: an exception here would reach the Vault caller as
        // a failed deposit and invite the same double-credit retry.
        return success(amount, balanceForResponse(playerUuid), "OK");
    }

    /**
     * The balance to report in an {@link EconomyResponse}. Never throws — the money
     * movement it accompanies has already committed (or already failed), and a
     * failed read must not change that reported outcome. Falls back to 0 when the
     * balance can't be read.
     */
    private double balanceForResponse(@NotNull UUID playerUuid) {
        try {
            return getBalance(playerUuid);
        } catch (Exception e) {
            log.warn("Balance read failed for player {} while building a Vault response", playerUuid, e);
            return 0.0D;
        }
    }

    /* ========================= Bank (not supported) ========================= */

    @Override
    public @NotNull EconomyResponse createBank(@NotNull String name, @NotNull String player) {
        return notSupported();
    }

    @Override
    public @NotNull EconomyResponse createBank(@NotNull String name, @NotNull OfflinePlayer player) {
        return notSupported();
    }

    @Override
    public @NotNull EconomyResponse deleteBank(@NotNull String name) {
        return notSupported();
    }

    @Override
    public @NotNull EconomyResponse bankBalance(@NotNull String name) {
        return notSupported();
    }

    @Override
    public @NotNull EconomyResponse bankHas(@NotNull String name, double amount) {
        return notSupported();
    }

    @Override
    public @NotNull EconomyResponse bankWithdraw(@NotNull String name, double amount) {
        return notSupported();
    }

    @Override
    public @NotNull EconomyResponse bankDeposit(@NotNull String name, double amount) {
        return notSupported();
    }

    @Override
    public @NotNull EconomyResponse isBankOwner(@NotNull String name, @NotNull String playerName) {
        return notSupported();
    }

    @Override
    public @NotNull EconomyResponse isBankOwner(@NotNull String name, @NotNull OfflinePlayer player) {
        return notSupported();
    }

    @Override
    public @NotNull EconomyResponse isBankMember(@NotNull String name, @NotNull String playerName) {
        return notSupported();
    }

    @Override
    public @NotNull EconomyResponse isBankMember(@NotNull String name, @NotNull OfflinePlayer player) {
        return notSupported();
    }

    @Override
    public @NotNull List<String> getBanks() {
        return Collections.emptyList();
    }

    /* ========================= Create player accounts ========================= */

    @Override
    public boolean createPlayerAccount(@NotNull String playerName) {
        UUID uuid = resolveUuid(playerName);
        return uuid != null && createPlayerAccount(uuid);
    }

    @Override
    public boolean createPlayerAccount(@NotNull String playerName, @NotNull String worldName) {
        return createPlayerAccount(playerName);
    }

    @Override
    public boolean createPlayerAccount(@NotNull OfflinePlayer player, @NotNull String worldName) {
        return createPlayerAccount(player);
    }

    @Override
    public boolean createPlayerAccount(@NotNull OfflinePlayer player) {
        return createPlayerAccount(player.getUniqueId());
    }

    private boolean createPlayerAccount(UUID uuid) {
        // Redirected UUIDs already have a target (GOVERNMENT) account.
        // Don't create a PERSONAL row for them — that would defeat the
        // redirect by leaving an unused empty account around.
        if (accountService.findRedirectedAccount(uuid).isPresent()) {
            return false;
        }
        if (accountService.hasGovernmentNameCollision(uuid)) return false;
        boolean existed = accountService.hasPersonalAccount(uuid);
        ledgerService.resolveOrCreatePersonal(uuid);
        return !existed;
    }

    /* ========================= Helpers ========================= */

    private @Nullable UUID resolveUuid(@NotNull String playerName) {
        // The directory lookup is also the existence guard: never ask Mojang about names.
        return playerDirectory.resolveUuidByName(playerName).orElse(null);
    }

    private boolean isAmbiguous(UUID uuid) {
        return accountService.hasGovernmentNameCollision(uuid)
                && accountService.findRedirectedAccount(uuid).isEmpty();
    }

    /**
     * At least one cent, and a real number: Vault callers pass doubles, and NaN /
     * Infinity used to slip past the {@code < 0.01} check (every comparison with
     * NaN is false) into {@code BigDecimal.valueOf}, which threw straight out of
     * depositPlayer instead of returning a FAILURE response.
     */
    private static boolean isPayable(double amount) {
        return Double.isFinite(amount) && amount >= 0.01D;
    }

    private static EconomyResponse success(double amount, double balance, String msg) {
        return new EconomyResponse(amount, balance, EconomyResponse.ResponseType.SUCCESS, msg);
    }

    /**
     * Failure response for a ledger exception. An insufficient-funds refusal is an
     * ordinary outcome and is not logged; anything else is logged at WARN with its
     * cause. The response message is never null or blank.
     */
    private @NotNull EconomyResponse failureFor(
            String operation, String pluginKey, UUID playerUuid, double amount, Exception e) {
        String reason = e.getMessage();
        if (!"Insufficient funds".equals(reason)) {
            log.warn(
                    "Vault {} failed for player {} (plugin={}, amount={})",
                    operation,
                    playerUuid,
                    pluginKey,
                    amount,
                    e);
        }
        if (reason == null || reason.isBlank()) reason = "Transaction failed";
        return failure(amount, balanceForResponse(playerUuid), reason);
    }

    private static EconomyResponse failure(double amount, double balance, String msg) {
        return new EconomyResponse(amount, balance, EconomyResponse.ResponseType.FAILURE, msg == null ? "error" : msg);
    }

    private static EconomyResponse notSupported() {
        return new EconomyResponse(
                0D, 0D, EconomyResponse.ResponseType.NOT_IMPLEMENTED, "Bank operations are not supported");
    }

    private static String resolveCallingPluginKey() {
        return CallingPluginDetector.currentPluginKeyOrDefault(FALLBACK_PLUGIN_NAME);
    }
}
