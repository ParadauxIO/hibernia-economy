package net.democracycraft.inttests.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.time.Duration;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.Test;

/**
 * {@code /pay} target completion (PAR-592): online players come from the lock-free roster mirror,
 * government account names from an in-memory pool that is refreshed in the background (the first
 * request on a cold pool answers without them and warms it).
 */
class PayTabCompletionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final Duration REFRESH_WINDOW = Duration.ofSeconds(30);

    @Test
    void onlinePlayersAreSuggestedImmediatelyAndGovernmentAccountsOnceTheirPoolIsWarm() {
        String payer = Usernames.fresh("PcA"), other = Usernames.fresh("PcB");
        try (MockPlayer a = MockPlayer.connectLocal(payer); MockPlayer b = MockPlayer.connectLocal(other)) {
            Ledger.waitForPersonalBalance(a.getUuid(), TIMEOUT);
            Ledger.waitForPersonalBalance(b.getUuid(), TIMEOUT);
            Barrier.settle(a, b);

            assertThat(a.suggest("/pay " + other.substring(0, 5), TIMEOUT))
                    .as("an online player, on the first request").contains(other);
            assertThat(a.suggest("/pay " + Usernames.fresh("Zz"), TIMEOUT)).as("no match: only the argument hint")
                    .containsExactly("<target>");

            // The first request above (and any earlier) warmed the government pool; it lands within the window.
            Await.until("the government account in /pay completion", () -> a.suggest("/pay DCGov", TIMEOUT),
                    names -> names.contains("DCGovernment"), REFRESH_WINDOW);
        }
    }

    @Test
    void aPlayerWhoLeavesIsNoLongerSuggested() {
        String payer = Usernames.fresh("PdA"), leaver = Usernames.fresh("PdB");
        try (MockPlayer a = MockPlayer.connectLocal(payer)) {
            Ledger.waitForPersonalBalance(a.getUuid(), TIMEOUT);
            try (MockPlayer b = MockPlayer.connectLocal(leaver)) {
                Ledger.waitForPersonalBalance(b.getUuid(), TIMEOUT);
                Barrier.settle(a, b);
                assertThat(a.suggest("/pay " + leaver.substring(0, 5), TIMEOUT)).contains(leaver);
            }
            Await.until("the departed player to leave /pay completion",
                    () -> a.suggest("/pay " + leaver.substring(0, 5), TIMEOUT),
                    names -> !names.contains(leaver), TIMEOUT);
        }
    }
}
