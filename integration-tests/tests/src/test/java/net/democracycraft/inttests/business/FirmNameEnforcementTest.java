package net.democracycraft.inttests.business;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.BusinessLedger;
import net.democracycraft.inttests.support.DevServer;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Ops;
import net.democracycraft.inttests.support.Perms;
import net.democracycraft.inttests.support.ReleaseFlags;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.Test;

/**
 * The name namespace enforced on a live server: a firm cannot take a player's name, a government
 * account cannot take a firm's name, and a firm moves aside for a player who joins with its name.
 */
class FirmNameEnforcementTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    // The sweep runs once a minute, and the plugins read the flags every five seconds.
    private static final Duration SWEEP = Duration.ofSeconds(150);
    private static final String HELD_BY_A_PLAYER =
            "That name is a player's name. Choose another name or ask an administrator.";
    private static final String HELD_BY_A_FIRM =
            "That name is a firm's name. Choose another name or ask an administrator.";

    @Test
    void aFirmMovesAsideForAPlayerWhoJoinsWithItsName() throws SQLException {
        String proprietorName = Usernames.fresh("Own");
        String staffName = Usernames.fresh("Adm");
        String name = Usernames.fresh("Nm"); // a firm's name first, then a player's
        String renamed = name + "-Firm";
        String told = "Your firm " + name + " is now called " + renamed + ".";
        // Only a firm that loses its name after enforcement was switched on is renamed, so the flags go on first.
        try (var claims = ReleaseFlags.enable("economy.name_claims");
             var namespace = ReleaseFlags.enable("economy.name_namespace")) {
            try (MockPlayer proprietor = MockPlayer.connectLocal(proprietorName);
                 MockPlayer staff = MockPlayer.connectLocal(staffName)) {
                Ledger.waitForPersonalBalance(proprietor.getUuid(), TIMEOUT);
                Ledger.waitForPersonalBalance(staff.getUuid(), TIMEOUT);
                // The proprietor joins a second time below. GriefPrevention otherwise refuses a login
                // within 60 s of the last one.
                Perms.grant(proprietorName, "griefprevention.spam");
                Ops.run(proprietorName, () -> command(proprietor, "/business create " + name, "Successfully created"));
                int firmId = BusinessLedger.waitForFirm(name, TIMEOUT);
                int account = BusinessLedger.firmDefaultAccountId(firmId).orElseThrow();
                assertThat(accountLabel(account)).isEqualTo(name + " Corporate Account");

                Ops.run(staffName, () -> {
                    command(staff, "/business create " + proprietorName, HELD_BY_A_PLAYER);
                    command(staff, "/gov account create " + name, HELD_BY_A_FIRM);
                });
                assertThat(BusinessLedger.firmId(proprietorName)).isEmpty();
                assertThat(Ledger.governmentAccountId(name)).isEmpty();

                try (MockPlayer newcomer = MockPlayer.connectLocal(name)) {
                    Ledger.waitForPersonalBalance(newcomer.getUuid(), TIMEOUT);
                    assertThat(proprietor.awaitMessageContaining(told, SWEEP))
                            .contains("A player called " + name + " joined");
                    assertThat(BusinessLedger.firmDisplayName(firmId)).hasValue(renamed);
                    Await.untilEquals("label of account " + account, () -> accountLabel(account),
                            renamed + " Corporate Account", TIMEOUT);

                    // The player holds the name now, so staff cannot give it back to the firm.
                    Ops.run(staffName, () -> command(staff, "/business admin rename " + firmId + " " + name,
                            HELD_BY_A_PLAYER));
                    assertThat(BusinessLedger.firmDisplayName(firmId)).hasValue(renamed);
                }
            }
            // A proprietor who was away when it happened is told when they next join.
            Await.until(proprietorName + " to be offline", () -> Perms.check(proprietorName, "business.create"),
                    "offline"::equals, TIMEOUT);
            try (MockPlayer proprietor = MockPlayer.connectLocal(proprietorName)) {
                assertThat(proprietor.awaitMessageContaining(told, TIMEOUT))
                        .contains("A player called " + name + " joined");
            }
        }
    }

    private static String command(MockPlayer player, String command, String reply) {
        return player.awaitMessageAfter(() -> player.chatCommand(command), line -> line.contains(reply), TIMEOUT);
    }

    private static String accountLabel(int accountId) {
        try (var db = DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
             var query = db.prepareStatement("SELECT display_name FROM accounts WHERE account_id=?")) {
            query.setInt(1, accountId);
            try (var rows = query.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
