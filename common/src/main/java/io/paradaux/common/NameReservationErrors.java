package io.paradaux.common;

import java.sql.SQLException;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/** Safe user feedback for namespace errors nested by JDBC/MyBatis/Spring. */
public final class NameReservationErrors {
    private static final String ADVICE = " Choose another name or ask an administrator.";
    private static final String RESERVED = "That name is reserved by another identity.";
    private static final String INVALID = "Choose a nonblank name.";
    private static final String CONFLICT_MARKER = "GLOBAL_NAME_CONFLICT:";
    /** The name namespace names the holder's kind after the marker. Older signals and the unique indexes do not. */
    private static final Pattern HOLDER_KIND =
            Pattern.compile("GLOBAL_NAME_CONFLICT: name held by (PLAYER|FIRM|GOVERNMENT)\\b");

    private NameReservationErrors() {}

    private record Outcome(boolean conflict, String reason, String message) {
        static Outcome conflict(String reason) {
            return new Outcome(true, reason, reason + ADVICE);
        }
    }

    /** Classify across plugin classloaders using the preserved JDBC cause. */
    public static boolean isConflict(Throwable error) {
        return classify(error).filter(Outcome::conflict).isPresent();
    }

    /**
     * Why a name was refused as a clash, as one sentence: whose name it is when the database said,
     * and that it is reserved otherwise. {@link #userMessage} is this sentence followed by advice
     * for a player; a caller that gives its own advice starts from this one.
     */
    public static Optional<String> conflictReason(Throwable error) {
        return classify(error).filter(Outcome::conflict).map(Outcome::reason);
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
                    return Optional.of(Outcome.conflict(RESERVED));
                }
                if (!"45000".equals(sql.getSQLState()) || detail == null) continue;
                if (detail.contains(CONFLICT_MARKER)) {
                    Matcher holder = HOLDER_KIND.matcher(detail);
                    return Optional.of(Outcome.conflict(holder.find() ? heldBy(holder.group(1)) : RESERVED));
                }
                if (detail.contains("GLOBAL_NAME_INVALID:")) {
                    return Optional.of(new Outcome(false, INVALID, INVALID));
                }
            }
        }
        return Optional.empty();
    }

    private static String heldBy(String kind) {
        return switch (kind) {
            case "PLAYER" -> "That name is a player's name.";
            case "FIRM" -> "That name is a firm's name.";
            default -> "That name is a government account's name.";
        };
    }
}
