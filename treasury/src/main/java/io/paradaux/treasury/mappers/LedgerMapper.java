package io.paradaux.treasury.mappers;

import io.paradaux.treasury.model.economy.LedgerPosting;
import io.paradaux.treasury.model.economy.LedgerTxn;
import io.paradaux.treasury.model.economy.TransactionEntry;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface LedgerMapper {

    @Select("""
      SELECT txn_id, trade_time, settlement_time, message,
             initiator_uuid_bin, authorizer_uuid_bin, plugin_system, client_dedup_key
        FROM ledger_txns
       WHERE client_dedup_key = #{key}
       LIMIT 1
      """)
    @Results(id = "txnMap")
    @ConstructorArgs({
        @Arg(column = "txn_id", javaType = long.class, id = true),
        @Arg(column = "trade_time", javaType = java.time.Instant.class),
        @Arg(column = "settlement_time", javaType = java.time.Instant.class),
        @Arg(column = "message", javaType = String.class),
        @Arg(column = "initiator_uuid_bin", javaType = java.util.UUID.class),
        @Arg(column = "authorizer_uuid_bin", javaType = java.util.UUID.class),
        @Arg(column = "plugin_system", javaType = String.class),
        @Arg(column = "client_dedup_key", javaType = byte[].class)
    })
    LedgerTxn findByDedupKey(@Param("key") byte[] clientKey);

    /**
     * Current-read variant of {@link #findByDedupKey} (LOCK IN SHARE MODE). Treasury runs at the
     * MariaDB-default REPEATABLE READ, so after a concurrent identical-dedup-key insert
     * trips {@code uq_ledger_dedup} a plain re-SELECT would still see the pre-race
     * snapshot and miss the committed row. A locking read forces the latest committed
     * version so the racing transaction id can be returned instead of propagating the
     * duplicate-key error. Use a shared lock: failed duplicate INSERTs already hold
     * shared locks on the unique index. Concurrent recovery reads must not upgrade
     * those locks to exclusive locks and deadlock with each other (DEMOCRACYCRAFT-3C).
     */
    @Select("""
      SELECT txn_id, trade_time, settlement_time, message,
             initiator_uuid_bin, authorizer_uuid_bin, plugin_system, client_dedup_key
        FROM ledger_txns
       WHERE client_dedup_key = #{key}
       LIMIT 1
       LOCK IN SHARE MODE
      """)
    @ResultMap("txnMap")
    LedgerTxn findByDedupKeyLocking(@Param("key") byte[] clientKey);

    @Select("""
      SELECT txn_id, trade_time, settlement_time, message,
             initiator_uuid_bin, authorizer_uuid_bin, plugin_system, client_dedup_key
        FROM ledger_txns
       WHERE txn_id = #{txnId}
      """)
    @ResultMap("txnMap")
    LedgerTxn findTxnById(@Param("txnId") long txnId);

    @Insert("""
      INSERT INTO ledger_txns(
          trade_time,
          settlement_time,
          message,
          initiator_uuid_bin,
          authorizer_uuid_bin,
          plugin_system,
          client_dedup_key
      ) VALUES (
          CURRENT_TIMESTAMP,
          CURRENT_TIMESTAMP,
          #{value.message},
          #{value.initiatorUuid},
          #{value.authorizerUuid},
          #{value.pluginSystem},
          #{value.clientDedupKey}
      )
      """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "txn_id")
    int insertTxnEntityRow(GeneratedKey<LedgerTxn> row);

    /** Inserts a snapshot and returns its generated ID without mutating it. */
    default long insertTxnEntity(LedgerTxn value) {
        GeneratedKey<LedgerTxn> row = new GeneratedKey<>(value);
        insertTxnEntityRow(row);
        return row.getId();
    }

    /**
     * Whether {@code accountId} has ever been paid from {@code sourceAccountId}. STRAIGHT_JOIN
     * starts from the receiving account, because the source can hold tens of thousands of postings.
     */
    @Select("""
      SELECT EXISTS (
        SELECT 1
          FROM ledger_postings received
          STRAIGHT_JOIN ledger_postings paid
                     ON paid.txn_id = received.txn_id
                    AND paid.account_id = #{sourceAccountId}
         WHERE received.account_id = #{accountId}
           AND received.amount > 0
      )
      """)
    boolean hasReceivedFrom(@Param("accountId") int accountId, @Param("sourceAccountId") int sourceAccountId);

    /** Records the tax classification of a txn; settlement_time is copied from the txn row. */
    @Insert("""
      INSERT INTO ledger_txn_tax (txn_id, tax_kind, bracket_key, settlement_time)
      SELECT txn_id, #{taxKind}, #{bracketKey,jdbcType=VARCHAR}, settlement_time FROM ledger_txns WHERE txn_id = #{txnId}
      """)
    int insertTxnTax(
            @Param("txnId") long txnId, @Param("taxKind") String taxKind, @Param("bracketKey") String bracketKey);

    @Insert(
            "INSERT INTO ledger_postings(txn_id, account_id, amount, memo) VALUES(#{txnId}, #{accountId}, #{amount}, #{memo})")
    int insertPosting(LedgerPosting posting);

    /**
     * Inserts both legs of a transfer in a single multi-row statement (one round-trip).
     * Rows fire the per-row balance trigger in VALUES order, so callers pass them in
     * ascending account_id order to keep balance-row lock acquisition globally ordered.
     */
    @Insert("""
            <script>
            INSERT INTO ledger_postings(txn_id, account_id, amount, memo) VALUES
            <foreach item='p' collection='list' separator=','>
                (#{p.txnId}, #{p.accountId}, #{p.amount}, #{p.memo})
            </foreach>
            </script>
            """)
    int insertPostings(@Param("list") List<LedgerPosting> postings);

    // ---- Paginated transaction history for an account ----

    @Select("""
      SELECT p.posting_id, p.txn_id, p.account_id, p.amount, p.memo,
             t.settlement_time, t.message, t.initiator_uuid_bin,
             t.authorizer_uuid_bin, t.plugin_system
        FROM ledger_postings p
        JOIN ledger_txns t ON p.txn_id = t.txn_id
       WHERE p.account_id = #{accountId}
       -- posting_id (PK, auto-increment) is monotonic with insert time, so DESC is
       -- reverse-chronological and served by idx_postings_account (account_id, posting_id)
       -- with no filesort or join-for-sort. Do not revert to ORDER BY t.settlement_time.
       ORDER BY p.posting_id DESC
       LIMIT #{limit} OFFSET #{offset}
      """)
    @Results(id = "txnEntryMap")
    @ConstructorArgs({
        @Arg(column = "posting_id", javaType = long.class, id = true),
        @Arg(column = "txn_id", javaType = long.class),
        @Arg(column = "account_id", javaType = int.class),
        @Arg(column = "amount", javaType = java.math.BigDecimal.class),
        @Arg(column = "memo", javaType = String.class),
        @Arg(column = "settlement_time", javaType = java.time.Instant.class),
        @Arg(column = "message", javaType = String.class),
        @Arg(column = "initiator_uuid_bin", javaType = java.util.UUID.class),
        @Arg(column = "authorizer_uuid_bin", javaType = java.util.UUID.class),
        @Arg(column = "plugin_system", javaType = String.class)
    })
    List<TransactionEntry> findTransactionsByAccount(
            @Param("accountId") int accountId, @Param("limit") int limit, @Param("offset") int offset);

    @Select("""
      SELECT COUNT(*)
        FROM ledger_postings
       WHERE account_id = #{accountId}
      """)
    int countTransactionsByAccount(@Param("accountId") int accountId);

    // ---- Merged paginated history across several accounts ----

    @Select("""
      <script>
      SELECT p.posting_id, p.txn_id, p.account_id, p.amount, p.memo,
             t.settlement_time, t.message, t.initiator_uuid_bin,
             t.authorizer_uuid_bin, t.plugin_system
        FROM (
          SELECT u.posting_id
            FROM (
              <foreach item='id' collection='ids' separator=' UNION ALL '>
              (SELECT posting_id FROM ledger_postings
                WHERE account_id = #{id}
                ORDER BY posting_id DESC
                LIMIT #{bound})
              </foreach>
            ) u
           -- posting_id (PK, auto-increment) is globally monotonic, so DESC merges the
           -- accounts in reverse-chronological order. Each account contributes at most
           -- offset + limit ids from idx_postings_account (account_id, posting_id); the
           -- page rows alone are then joined to the postings and ledger_txns.
           ORDER BY u.posting_id DESC
           LIMIT #{limit} OFFSET #{offset}
        ) pg
        JOIN ledger_postings p ON p.posting_id = pg.posting_id
        JOIN ledger_txns t ON t.txn_id = p.txn_id
       ORDER BY p.posting_id DESC
      </script>
      """)
    @ResultMap("txnEntryMap")
    List<TransactionEntry> findTransactionsByAccountsBounded(
            @Param("ids") List<Integer> ids,
            @Param("limit") int limit,
            @Param("offset") int offset,
            @Param("bound") int bound);

    /** Merged history page; each account contributes at most {@code offset + limit} ids. */
    default List<TransactionEntry> findTransactionsByAccounts(List<Integer> ids, int limit, int offset) {
        int bound = (int) Math.min((long) offset + limit, Integer.MAX_VALUE);
        return findTransactionsByAccountsBounded(ids, limit, offset, bound);
    }

    @Select("""
      <script>
      SELECT COUNT(*)
        FROM ledger_postings
       WHERE account_id IN
       <foreach item='id' collection='ids' open='(' separator=',' close=')'>#{id}</foreach>
      </script>
      """)
    int countTransactionsByAccounts(@Param("ids") List<Integer> ids);

    @Select("""
      SELECT p.posting_id, p.txn_id, p.account_id, p.amount, p.memo,
             t.settlement_time, t.message, t.initiator_uuid_bin,
             t.authorizer_uuid_bin, t.plugin_system
        FROM ledger_postings p
        JOIN ledger_txns t ON p.txn_id = t.txn_id
       WHERE p.account_id = #{accountId}
       -- posting_id (PK, auto-increment) is monotonic with insert time, so DESC is
       -- reverse-chronological and served by idx_postings_account (account_id, posting_id)
       -- with no filesort or join-for-sort. Do not revert to ORDER BY t.settlement_time.
       ORDER BY p.posting_id DESC
       LIMIT #{maxRows}
      """)
    @ResultMap("txnEntryMap")
    List<TransactionEntry> findAllTransactionsByAccount(
            @Param("accountId") int accountId, @Param("maxRows") int maxRows);

    // ---- Postings for a single transaction ----

    @Select("""
      SELECT posting_id, txn_id, account_id, amount, memo
        FROM ledger_postings
       WHERE txn_id = #{txnId}
       ORDER BY posting_id
      """)
    @ConstructorArgs({
        @Arg(column = "posting_id", javaType = Long.class, id = true),
        @Arg(column = "txn_id", javaType = long.class),
        @Arg(column = "account_id", javaType = int.class),
        @Arg(column = "amount", javaType = java.math.BigDecimal.class),
        @Arg(column = "memo", javaType = String.class)
    })
    List<LedgerPosting> findPostingsByTxnId(@Param("txnId") long txnId);
}
