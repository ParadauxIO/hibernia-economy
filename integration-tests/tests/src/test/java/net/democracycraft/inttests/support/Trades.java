package net.democracycraft.inttests.support;

import java.time.Duration;

/**
 * Observing ChestShop's staged trades (PAR-590). A click is handled on the main thread, but the
 * trade then hops to ChestShop's own worker pool and back, so balances and stock are final only
 * once the trade has left flight. The pool is not a Bukkit scheduler task, so
 * {@code /diag asyncidle} cannot see it; DcDiag reads ChestShop's in-flight counter instead.
 */
public final class Trades {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    /** Trades between their first and last stage right now. */
    public static int inFlight() {
        String reply = RconClient.send("diag tradeflights").trim();
        if (!reply.startsWith("flights=")) {
            throw new IllegalStateException("unexpected /diag tradeflights reply: " + reply);
        }
        return Integer.parseInt(reply.substring("flights=".length()));
    }

    /**
     * Wait until every trade ChestShop has accepted has finished (settled, rejected or reversed).
     * Call it after the click has been handled ({@code MockPlayer#sync}): admission happens on the
     * main thread inside the click, so by then a trade that will ever start is already counted.
     */
    public static void awaitSettled() {
        Await.until("ChestShop trades to leave flight", Trades::inFlight, n -> n == 0, TIMEOUT);
    }

    /** Wait until exactly {@code expected} trades are in flight (a held trade is parked, not finished). */
    public static void awaitInFlight(int expected, Duration timeout) {
        Await.untilEquals("ChestShop trades in flight", Trades::inFlight, expected, timeout);
    }

    private static final java.util.regex.Pattern RECOVERY_ROWS = java.util.regex.Pattern.compile("rows=(\\d+)");

    /** Rows in ChestShop's {@code trade_recovery} log: goods or outcomes left for staff. */
    public static int recoveryRows() {
        java.util.regex.Matcher m = RECOVERY_ROWS.matcher(RconClient.send("diag traderecovery"));
        if (!m.find()) {
            throw new IllegalStateException("unexpected /diag traderecovery reply");
        }
        return Integer.parseInt(m.group(1));
    }

    /** The newest {@code trade_recovery} row's evidence, on one line. */
    public static String latestRecoveryEvidence() {
        String[] lines = RconClient.send("diag traderecovery").split("\n");
        return lines[lines.length - 1];
    }

    private Trades() {}
}
