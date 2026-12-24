package io.paradaux.common;

import java.sql.SQLException;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/** Safe user feedback for namespace errors nested by JDBC/MyBatis/Spring. */
public final class NameReservationErrors {
    private static final String CONFLICT =
            "That name is reserved by another identity. Choose another name or ask an administrator.";
    private static final String INVALID = "Choose a nonblank name.";
    private static final String CONFLICT_MARKER = "GLOBAL_NAME_CONFLICT:";
    private static final Pattern HOLDER =
            Pattern.compile("GLOBAL_NAME_CONFLICT: name held by (PLAYER|FIRM|GOVERNMENT) (\\S+)");

    private NameReservationErrors() {}

    /** What kind of identity holds a name. */
    public enum Kind {
        PLAYER("a player's"),
        FIRM("a firm's"),
        GOVERNMENT("a government account's");

        private final String phrase;

        Kind(String phrase) {
            this.phrase = phrase;
        }

        String sentence() {
            return "That name is " + phrase + " name. Choose another name or ask an administrator.";
        }
    }

    /** Who holds the name a refused write asked for. {@code ref} is a player UUID in hex, a firm id or an account id. */
    public record Holder(Kind kind, String ref) {}

    private record Outcome(boolean conflict, @Nullable Holder holder, String message) {}

    /** Classify across plugin classloaders using the preserved JDBC cause. */
    public static boolean isConflict(Throwable error) {
        return classify(error).filter(Outcome::conflict).isPresent();
    }

    /** The holder named by a database refusal, when the message carries one. */
    public static Optional<Holder> holder(Throwable error) {
        return classify(error).map(Outcome::holder);
    }

    public static Optional<String> userMessage(Throwable error) {
        return classify(error).map(Outcome::message);
    }

    private static Optional<Outcome> classify(Throwable error) {
        @Nullable Throwable cause = error;
        for (int depth = 0; cause != null && depth < 32; depth++, cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                String detail = sql.getMessage();
                if (sql.getErrorCode() == 1062
                        && detail != null
                        && (detail.contains("uq_firm_reserved_display_name")
                                || detail.contains("uq_firm_shop_alias"))) {
                    return Optional.of(new Outcome(true, null, CONFLICT));
                }
                if (!"45000".equals(sql.getSQLState()) || detail == null) continue;
                if (detail.contains(CONFLICT_MARKER)) {
                    Matcher matcher = HOLDER.matcher(detail);
                    if (matcher.find()) {
                        Holder holder = new Holder(Kind.valueOf(matcher.group(1)), matcher.group(2));
                        return Optional.of(
                                new Outcome(true, holder, holder.kind().sentence()));
                    }
                    return Optional.of(new Outcome(true, null, CONFLICT));
                }
                if (detail.contains("GLOBAL_NAME_INVALID:")) {
                    return Optional.of(new Outcome(false, null, INVALID));
                }
            }
        }
        return Optional.empty();
    }
}
