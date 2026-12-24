package net.democracycraft.inttests.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

/**
 * Parks a ChestShop trade at a chosen stage by making the database wait, so a test can act while
 * the trade is between stages (disconnect the buyer, empty the chest, stop the server). The gate is
 * the injected latency of a slow database: the server's own query simply does not return until the
 * test releases it. Loopback, runner-owned databases only, like {@link LedgerFaults}.
 *
 * <ul>
 *   <li>{@link #holdSettlement}: the money leg's debit posting waits. By then the goods have been
 *       taken from their source and are held by the trade (stage 3), so the trade is parked after
 *       the goods left and before the money moves.</li>
 *   <li>{@link #holdBalanceReads}: reads of the materialised balances wait. The ledger check of
 *       stage 2 reads them, so the trade is parked before any goods move.</li>
 * </ul>
 */
public final class DbGate implements AutoCloseable {

    private final Connection holder;
    private final String triggerName;
    private final String lockName;
    private final boolean tableLock;
    private boolean released;

    private DbGate(Connection holder, String triggerName, String lockName, boolean tableLock) {
        this.holder = holder;
        this.triggerName = triggerName;
        this.lockName = lockName;
        this.tableLock = tableLock;
    }

    /** Park the debit posting of {@code accountId}: the money leg of that account's next trade waits. */
    public static DbGate holdSettlement(int accountId) {
        requireDisposable(accountId);
        String suffix = Long.toUnsignedString(System.nanoTime(), 36);
        String lock = "it_gate_" + suffix;
        String trigger = "it_gate_trg_" + suffix;
        Connection holder = open();
        try (Statement s = holder.createStatement()) {
            try (var rs = s.executeQuery("SELECT GET_LOCK('" + lock + "', 0)")) {
                rs.next();
                if (rs.getInt(1) != 1) throw new IllegalStateException("could not take gate lock " + lock);
            }
            s.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON ledger_postings FOR EACH ROW BEGIN "
                    + "IF NEW.account_id = " + accountId + " AND NEW.amount < 0 THEN "
                    + "DO GET_LOCK('" + lock + "', 120); DO RELEASE_LOCK('" + lock + "'); "
                    + "END IF; END");
        } catch (SQLException e) {
            closeQuietly(holder);
            throw new RuntimeException("Could not install the settlement gate", e);
        }
        return new DbGate(holder, trigger, lock, false);
    }

    /** Park every read of the materialised balances (the ledger checks of a trade's economy stage). */
    public static DbGate holdBalanceReads() {
        requireDisposable(1);
        Connection holder = open();
        try (Statement s = holder.createStatement()) {
            s.execute("LOCK TABLES account_balances_mat WRITE");
        } catch (SQLException e) {
            closeQuietly(holder);
            throw new RuntimeException("Could not install the balance-read gate", e);
        }
        return new DbGate(holder, null, null, true);
    }

    /** Wait until a server session is actually parked at the gate (not merely until we closed the door). */
    public void awaitParked(Duration timeout) {
        String state = tableLock ? "Waiting for table%" : "User lock%";
        Await.until("a server session parked at the database gate", () -> {
            try (Connection c = open();
                 Statement s = c.createStatement();
                 var rs = s.executeQuery("SELECT COUNT(*) FROM information_schema.PROCESSLIST "
                         + "WHERE STATE LIKE '" + state + "' AND ID <> CONNECTION_ID()")) {
                rs.next();
                return rs.getInt(1);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }, n -> n > 0, timeout);
    }

    /** Open the gate: the parked query proceeds. Idempotent. */
    public void release() {
        if (released) return;
        released = true;
        try (Statement s = holder.createStatement()) {
            s.execute(tableLock ? "UNLOCK TABLES" : "DO RELEASE_LOCK('" + lockName + "')");
        } catch (SQLException e) {
            throw new RuntimeException("Could not release the database gate", e);
        } finally {
            closeQuietly(holder);
            // Dropping the trigger waits for the released trade's transaction, which is the point:
            // when this returns, the parked query has gone through.
            if (!tableLock) dropTrigger();
        }
    }

    private void dropTrigger() {
        try (Connection c = open(); Statement s = c.createStatement()) {
            s.execute("DROP TRIGGER IF EXISTS " + triggerName);
        } catch (SQLException e) {
            throw new RuntimeException("Could not drop the settlement gate trigger", e);
        }
    }

    @Override
    public void close() {
        release();
    }

    private static Connection open() {
        try {
            return DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
        } catch (SQLException e) {
            throw new RuntimeException("Could not open a gate connection", e);
        }
    }

    private static void closeQuietly(Connection c) {
        try {
            c.close();
        } catch (SQLException ignored) {
            // nothing useful to do
        }
    }

    private static void requireDisposable(int accountId) {
        if (accountId <= 0 || System.getenv("IT_SERVER_DIR") == null
                || !DevServer.DB_URL.matches("jdbc:mariadb://(127\\.0\\.0\\.1|localhost):[0-9]+/.*")) {
            throw new IllegalStateException("Database gates require the disposable runner and a loopback database");
        }
    }
}
