package io.paradaux.hibernia.testsupport.db;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/**
 * Decides whether an externally supplied JDBC URL names a database the test harness may
 * migrate, clean and truncate (ADT-290). The decision fails closed: a URL that cannot be
 * parsed, names no schema, points at a host other than this machine, or names a schema
 * without the word {@code test} is refused.
 */
final class DisposableDatabase {

    private static final Pattern URL =
            Pattern.compile("^jdbc:(?:mariadb|mysql)://(\\[[0-9a-fA-F:]+]|[^/:?#]+)(?::\\d+)?/([^/?#]+)(?:[?#].*)?$");

    private DisposableDatabase() {}

    /** The reason the URL is refused, or {@code null} when the harness may use it. */
    static @Nullable String refusal(@Nullable String jdbcUrl) {
        if (jdbcUrl == null) {
            return "no JDBC URL";
        }
        Matcher m = URL.matcher(jdbcUrl.trim());
        if (!m.matches()) {
            return "the JDBC URL has no single host and schema that can be read";
        }
        String host = m.group(1).toLowerCase(Locale.ROOT);
        if (!(host.equals("localhost") || host.equals("[::1]") || host.matches("127(\\.\\d{1,3}){3}"))) {
            return "host '" + host + "' is not this machine";
        }
        return schemaRefusal(m.group(2));
    }

    /** The reason a schema name is refused, or {@code null} when it is a test schema. */
    static @Nullable String schemaRefusal(@Nullable String schema) {
        if (schema == null || !schema.toLowerCase(Locale.ROOT).contains("test")) {
            return "schema '" + schema + "' does not contain 'test'";
        }
        return null;
    }

    static void require(@Nullable String jdbcUrl) {
        String reason = refusal(jdbcUrl);
        if (reason != null) {
            throw new IllegalStateException("Refusing to use an external test database: " + reason);
        }
    }
}
