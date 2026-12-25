package io.paradaux.treasury.testsupport;

import io.paradaux.common.flags.NameNamespaceFlags;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;

/**
 * A release-flag provider the integration tests switch on and off. Every flag starts off.
 *
 * <p>The database triggers read the two name flags from {@code feature_flags} themselves, so a
 * test sets those with {@link #setNameFlags}, which changes this object and the table together,
 * or with {@link #writeNameFlags}, which changes only the table. The harness restores
 * {@code feature_flags} before every test.
 */
public final class TestFeatureFlags implements FeatureFlagApi {

    private final Set<String> enabled = ConcurrentHashMap.newKeySet();

    public void set(String key, boolean on) {
        if (on) {
            enabled.add(key);
        } else {
            enabled.remove(key);
        }
    }

    @Override
    public boolean isEnabled(String key) {
        return enabled.contains(key);
    }

    /** Sets both name flags in this object and in the {@code feature_flags} table. */
    public void setNameFlags(DataSource dataSource, boolean claims, boolean namespace) throws SQLException {
        set(NameNamespaceFlags.NAME_CLAIMS, claims);
        set(NameNamespaceFlags.NAME_NAMESPACE, namespace);
        writeNameFlags(dataSource, claims, namespace);
    }

    /** Writes only the database rows, as an operator would, leaving the Java side as it was. */
    public static void writeNameFlags(DataSource dataSource, boolean claims, boolean namespace) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE feature_flags SET enabled = " + (claims ? 1 : 0) + " WHERE name = '"
                    + NameNamespaceFlags.NAME_CLAIMS + "'");
            s.executeUpdate("UPDATE feature_flags SET enabled = " + (namespace ? 1 : 0) + " WHERE name = '"
                    + NameNamespaceFlags.NAME_NAMESPACE + "'");
        }
    }

    /** Both flags on: the database refuses, and the Java side behaves as enforcing. */
    public void enforce(DataSource dataSource) throws SQLException {
        setNameFlags(dataSource, true, true);
    }

    /** Only recording on. */
    public void record(DataSource dataSource) throws SQLException {
        setNameFlags(dataSource, true, false);
    }

    public void off(DataSource dataSource) throws SQLException {
        setNameFlags(dataSource, false, false);
    }
}
