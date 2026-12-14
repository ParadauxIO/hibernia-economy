package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.mappers.TradeRecoveryMapper;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Location;
import org.bukkit.block.Sign;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

/** Records evidence only: reconciliation must not automatically repeat goods or money moves. */
@Singleton
@Slf4j
public class TradeRecoveryService {
    private final TradeRecoveryMapper mapper;

    @Inject
    public TradeRecoveryService(TradeRecoveryMapper mapper) {
        this.mapper = mapper;
    }

    public void record(Transaction trade, RuntimeException reversalFailure) {
        String evidence = "<snapshot unavailable>";
        try {
            YamlConfiguration snapshot = new YamlConfiguration();
            snapshot.set("version", 1);
            snapshot.set("reason", "GOODS_REVERSAL_FAILED_AFTER_SETTLEMENT_FAILURE");
            describe(
                    snapshot,
                    trade.getClient(),
                    trade.getOwnerAccount(),
                    trade.getTransactionType(),
                    trade.isUnlimitedOwner(),
                    trade.getExactPrice(),
                    trade.getStock(),
                    trade.getSign());
            snapshot.set("settlement-txn-id", trade.getSettlementTxnId());
            if (reversalFailure != null) {
                snapshot.set("exception", reversalFailure.toString());
            }
            evidence = snapshot.saveToString();
            mapper.insert(trade.getTradeId().toString(), Instant.now().toString(), evidence);
            log.warn(
                    "ChestShop recovery required: tradeId={} audit=users.db/trade_recovery",
                    trade.getTradeId(),
                    reversalFailure);
        } catch (RuntimeException auditFailure) {
            // Persistence must not prevent cancellation. Preserve evidence in the server log as a last resort.
            log.error(
                    "ChestShop recovery audit write failed: tradeId={} evidence=\n{}",
                    trade.getTradeId(),
                    evidence,
                    auditFailure);
        }
    }

    /**
     * Where a trade was when the plugin shut down on it. Only {@link #MONEY_IN_FLIGHT} and
     * {@link #REACTIONS_PENDING} follow a goods move; the earlier states are recorded for
     * completeness, so staff can see that nothing needed reconciling.
     */
    public static final String ECONOMY_CHECK = "ECONOMY_CHECK";

    public static final String GOODS_PENDING = "GOODS_PENDING";
    public static final String MONEY_IN_FLIGHT = "MONEY_IN_FLIGHT";
    public static final String REACTIONS_PENDING = "REACTIONS_PENDING";

    /**
     * Record a trade that was still between its stages when the plugin shut down and the drain timed
     * out: the goods may have moved without the money settling (or settled without the goods being
     * reversed), and nothing will finish the trade now. The evidence carries the settlement's
     * idempotency keys so staff can look the legs up in the ledger and reconcile by hand; like
     * {@link #record}, nothing here repeats a move automatically.
     *
     * <p>Called from the disabling thread, after the scheduler has stopped: it reads only the trade's
     * own state and writes through the mapper, and never throws.
     *
     * @param settlementTxnId the ledger transaction id if the money leg had already reported one
     */
    public void recordInFlight(
            UUID tradeId,
            String state,
            boolean goodsMoved,
            boolean moneySettled,
            PendingTransaction pending,
            @Nullable Long settlementTxnId) {
        String evidence = "<snapshot unavailable>";
        try {
            YamlConfiguration snapshot = new YamlConfiguration();
            snapshot.set("version", 1);
            snapshot.set("reason", "SHUTDOWN_TIMED_OUT_WITH_TRADE_IN_FLIGHT");
            snapshot.set("state", state);
            snapshot.set("trade-id", tradeId.toString());
            snapshot.set("goods-moved", goodsMoved);
            snapshot.set("money-settled", moneySettled);
            snapshot.set("dedup-key", "chestshop:settle:" + tradeId);
            snapshot.set("tax-dedup-key", "chestshop:tax:" + tradeId);
            describe(
                    snapshot,
                    pending.getClient(),
                    pending.getOwnerAccount(),
                    pending.getTransactionType(),
                    pending.isUnlimitedOwner(),
                    pending.getExactPrice(),
                    pending.getStock(),
                    pending.getSign());
            snapshot.set("settlement-txn-id", settlementTxnId);
            evidence = snapshot.saveToString();
            mapper.insert(tradeId.toString(), Instant.now().toString(), evidence);
            log.warn("ChestShop recovery required: tradeId={} state={} audit=users.db/trade_recovery", tradeId, state);
        } catch (RuntimeException auditFailure) {
            log.error(
                    "ChestShop recovery audit write failed: tradeId={} evidence=\n{}", tradeId, evidence, auditFailure);
        }
    }

    private static void describe(
            YamlConfiguration snapshot,
            Player client,
            Account owner,
            Transaction.TransactionType direction,
            boolean unlimitedOwner,
            BigDecimal price,
            ItemStack[] stock,
            Sign sign) {
        snapshot.set("player.uuid", client.getUniqueId().toString());
        snapshot.set("player.name", client.getName());
        snapshot.set("owner.uuid", owner.getUuid().toString());
        snapshot.set("owner.name", owner.getName());
        snapshot.set("direction", direction.name());
        snapshot.set("unlimited-owner", unlimitedOwner);
        snapshot.set("price", price.toPlainString());
        if (sign != null) {
            Location location = sign.getLocation();
            if (location.getWorld() != null) {
                snapshot.set("sign.world-uuid", location.getWorld().getUID().toString());
                snapshot.set("sign.world-name", location.getWorld().getName());
            }
            snapshot.set("sign.x", location.getBlockX());
            snapshot.set("sign.y", location.getBlockY());
            snapshot.set("sign.z", location.getBlockZ());
        }
        // Bukkit serialization preserves stack counts and item metadata, not just material names.
        snapshot.set("items", Arrays.asList(stock));
    }
}
