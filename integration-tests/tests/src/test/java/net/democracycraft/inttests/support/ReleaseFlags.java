package net.democracycraft.inttests.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * Switches a release flag in the disposable server's database for the length of a test.
 *
 * <pre>{@code
 * try (var flag = ReleaseFlags.enable("business.direct_debits")) {
 *     ... the feature is on ...
 * }
 * }</pre>
 *
 * <p>The database reads a flag on every statement. The plugins and the REST API read a copy that
 * they refresh every few seconds, so wait for the behaviour to change rather than assume it has.
 * Flags are global: every test in the shard sees them, which is safe only because test classes run
 * one after another.
 */
public final class ReleaseFlags {

    /** Turns the flag on. Closing the result turns it off again. */
    public static Flag enable(String name) throws SQLException {
        Flag flag = new Flag(name);
        flag.set(true);
        return flag;
    }

    /** A flag this test switched on. */
    public record Flag(String name) implements AutoCloseable {
        // Each change expects the opposite state, so a flag another test left on fails here.
        void set(boolean enabled) throws SQLException {
            try (var db = DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
                 var update = db.prepareStatement("UPDATE feature_flags SET enabled=? WHERE name=? AND enabled=?")) {
                update.setBoolean(1, enabled);
                update.setString(2, name);
                update.setBoolean(3, !enabled);
                assertThat(update.executeUpdate()).as(name).isOne();
            }
        }

        @Override
        public void close() throws SQLException {
            set(false);
        }
    }

    private ReleaseFlags() {}
}
