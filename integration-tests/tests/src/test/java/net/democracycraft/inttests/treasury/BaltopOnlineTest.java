package net.democracycraft.inttests.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.democracycraft.inttests.support.*;
import org.junit.jupiter.api.Test;

/** {@code /baltop online} ranks only the players who are online (PAR-658). */
class BaltopOnlineTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    void ranksOnlyOnlinePlayersWhileTheFullLeaderboardKeepsTheOfflineLeader() {
        List<MockPlayer> players = new ArrayList<>();
        List<BigDecimal> balances = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                MockPlayer player = MockPlayer.connectLocal(Usernames.fresh("OnTop"));
                players.add(player);
                Ledger.waitForPersonalBalance(player.getUuid(), TIMEOUT);
            }
            // Put all three above every existing balance; index 2 is the richest.
            try (MockPlayer admin = MockPlayer.connectLocal(Usernames.fresh("OnAdm"))) {
                Ledger.waitForPersonalBalance(admin.getUuid(), TIMEOUT);
                BigDecimal highest = Ledger.topPersonalBalances(1).get(0);
                Ops.run(admin.getUsername(), () -> {
                    for (int i = 0; i < players.size(); i++) {
                        BigDecimal amount = highest.add(new BigDecimal("100.25").multiply(BigDecimal.valueOf(i + 1)));
                        balances.add(amount);
                        String set = "/eco set " + players.get(i).getUsername() + " " + amount.toPlainString();
                        admin.drainMessages();
                        admin.chatCommand(set);
                        admin.awaitMessageContaining("confirm", TIMEOUT);
                        admin.chatCommand(set + " confirm");
                        admin.awaitMessageContaining("Set", TIMEOUT);
                        Ledger.waitForPersonalBalance(players.get(i).getUuid(), amount, TIMEOUT);
                    }
                });
            }
            MockPlayer viewer = players.get(0);
            MockPlayer offlineLeader = players.get(2);
            Perms.grant(viewer.getUsername(), "treasury.baltop");
            offlineLeader.close();
            Await.until(
                    "richest player disconnects",
                    () -> Perms.check(offlineLeader.getUsername(), "treasury.baltop"),
                    "offline"::equals,
                    TIMEOUT);

            NumberFormat currency = NumberFormat.getCurrencyInstance(Locale.US);
            var online = command(viewer, "/baltop online");
            assertThat(online).anyMatch(m -> m.contains("Top Balances Online") && m.contains("Page 1/"));
            assertThat(rows(online))
                    .startsWith(
                            "1. " + players.get(1).getUsername() + " - " + currency.format(balances.get(1)),
                            "2. " + viewer.getUsername() + " - " + currency.format(balances.get(0)));
            assertThat(online).noneMatch(m -> m.contains(offlineLeader.getUsername()));
            assertThat(rows(command(viewer, "/baltop online 1"))).isEqualTo(rows(online));

            // The full leaderboard still ranks the offline player first.
            assertThat(rows(command(viewer, "/baltop")))
                    .startsWith("1. " + offlineLeader.getUsername() + " - " + currency.format(balances.get(2)));
        } finally {
            players.forEach(MockPlayer::close);
        }
    }

    private static List<String> command(MockPlayer player, String command) {
        // Let vanilla's command-spam budget recover between queries.
        try {
            Thread.sleep(1100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        player.drainMessages();
        player.chatCommand(command);
        Barrier.settle();
        return player.collectedMessages();
    }

    private static List<String> rows(List<String> messages) {
        return messages.stream().filter(m -> m.matches("\\d+\\. .* - .*")).toList();
    }
}
