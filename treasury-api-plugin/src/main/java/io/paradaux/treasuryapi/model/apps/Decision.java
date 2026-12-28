package io.paradaux.treasuryapi.model.apps;

/** The result of confirming or declining a grant; {@code appName} is set only on success. */
public record Decision(Outcome outcome, String appName) {

    public enum Outcome {
        CONFIRMED,
        DECLINED,
        /** The feature is not open to this player. */
        UNAVAILABLE,
        /** No such grant, or it is someone else's. */
        NOT_FOUND,
        ALREADY_CONFIRMED,
        ALREADY_DECLINED,
        /** Revoked or expired by someone else. */
        CLOSED,
        EXPIRED,
        APP_UNAVAILABLE,
        ACCOUNT_UNAVAILABLE
    }

    public static Decision of(Outcome outcome) {
        return new Decision(outcome, null);
    }
}
