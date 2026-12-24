package io.paradaux.common;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;

class NameReservationErrorsTest {
    @Test
    void fallbackIsOnlyAllowedForReservedNames() {
        assertTrue(NameReservationErrors.isConflict(
                new RuntimeException(new SQLException("GLOBAL_NAME_CONFLICT:", "45000", 1644))));
        assertFalse(NameReservationErrors.isConflict(new SQLException("GLOBAL_NAME_INVALID:", "45000", 1644)));
        assertFalse(NameReservationErrors.isConflict(new SQLException("connection failed", "08001")));
        assertFalse(NameReservationErrors.isConflict(new RuntimeException("GLOBAL_NAME_CONFLICT:")));
    }

    @Test
    void recognizesOnlyTheDatabaseSignalsAndDoesNotExposeSql() {
        var cause = new SQLException("GLOBAL_NAME_CONFLICT: private SQL and names", "45000", 1644);
        String message =
                NameReservationErrors.userMessage(new RuntimeException(cause)).orElseThrow();
        assertTrue(message.contains("reserved"));
        assertFalse(message.contains("private SQL"));
        assertTrue(NameReservationErrors.userMessage(new SQLException("GLOBAL_NAME_CONFLICT:", "42000"))
                .isEmpty());
        assertTrue(NameReservationErrors.userMessage(new RuntimeException("GLOBAL_NAME_CONFLICT:"))
                .isEmpty());
        assertTrue(NameReservationErrors.userMessage(new SQLException("unrelated error", "45000"))
                .isEmpty());
        assertTrue(NameReservationErrors.userMessage(
                        new SQLException("Duplicate key uq_firm_reserved_display_name", "23000", 1062))
                .isPresent());
        assertTrue(NameReservationErrors.userMessage(new SQLException("Duplicate key another_index", "23000", 1062))
                .isEmpty());
        assertTrue(NameReservationErrors.userMessage(new SQLException("GLOBAL_NAME_INVALID:", "45000"))
                .orElseThrow()
                .contains("nonblank"));
    }

    @Test
    void recognizesShopAliasConstraintButRequiresDuplicateKeyErrorCode() {
        assertTrue(
                NameReservationErrors.userMessage(new SQLException("Duplicate key uq_firm_shop_alias", "23000", 1062))
                        .isPresent());
        for (String constraint : new String[] {"uq_firm_shop_alias", "uq_firm_reserved_display_name"}) {
            assertTrue(NameReservationErrors.userMessage(new SQLException(constraint, "23000", 1048))
                    .isEmpty());
        }
    }

    @Test
    void ignoresSqlErrorsWithoutMessages() {
        assertTrue(NameReservationErrors.userMessage(new SQLException(null, "23000", 1062))
                .isEmpty());
        assertTrue(NameReservationErrors.userMessage(new SQLException(null, "45000", 1644))
                .isEmpty());
    }

    @Test
    void boundsCauseTraversalWithoutMissingTheLastAllowedCause() {
        Throwable withinLimit = new SQLException("GLOBAL_NAME_CONFLICT:", "45000", 1644);
        for (int i = 0; i < 31; i++) withinLimit = new RuntimeException(withinLimit);
        assertTrue(NameReservationErrors.userMessage(withinLimit).isPresent());
        assertTrue(NameReservationErrors.userMessage(new RuntimeException(withinLimit))
                .isEmpty());
    }

    private static SQLException refusal(String text) {
        return new SQLException(text, "45000", 1644);
    }

    @Test
    void namesTheHolderKindInTheSentence() {
        assertEquals(
                "That name is a player's name. Choose another name or ask an administrator.",
                NameReservationErrors.userMessage(
                                refusal("GLOBAL_NAME_CONFLICT: name held by PLAYER 0123456789ABCDEF0123456789ABCDEF"))
                        .orElseThrow());
        assertEquals(
                "That name is a firm's name. Choose another name or ask an administrator.",
                NameReservationErrors.userMessage(refusal("GLOBAL_NAME_CONFLICT: name held by FIRM 42"))
                        .orElseThrow());
        assertEquals(
                "That name is a government account's name. Choose another name or ask an administrator.",
                NameReservationErrors.userMessage(refusal("GLOBAL_NAME_CONFLICT: name held by GOVERNMENT 7"))
                        .orElseThrow());
    }

    @Test
    void givesTheReasonAloneThroughNestedCauses() {
        var error =
                new RuntimeException(new IllegalStateException(refusal("GLOBAL_NAME_CONFLICT: name held by FIRM 42")));
        assertEquals(
                "That name is a firm's name.",
                NameReservationErrors.conflictReason(error).orElseThrow());
        assertTrue(NameReservationErrors.isConflict(error));
    }

    @Test
    void legacyAndUnparsedConflictsKeepTheOldSentence() {
        for (String text : new String[] {
            "GLOBAL_NAME_CONFLICT:",
            "GLOBAL_NAME_CONFLICT: name held by ROBOT 1",
            "GLOBAL_NAME_CONFLICT: name held by FIRMAMENT 1",
            "GLOBAL_NAME_CONFLICT: something"
        }) {
            var error = refusal(text);
            assertTrue(NameReservationErrors.isConflict(error), text);
            assertEquals(
                    "That name is reserved by another identity. Choose another name or ask an administrator.",
                    NameReservationErrors.userMessage(error).orElseThrow(),
                    text);
            assertEquals(
                    "That name is reserved by another identity.",
                    NameReservationErrors.conflictReason(error).orElseThrow(),
                    text);
        }
        var duplicate = new SQLException("Duplicate key uq_firm_shop_alias", "23000", 1062);
        assertTrue(NameReservationErrors.isConflict(duplicate));
        assertEquals(
                "That name is reserved by another identity.",
                NameReservationErrors.conflictReason(duplicate).orElseThrow());
    }

    @Test
    void invalidNamesAndUnrelatedErrorsAreNotConflicts() {
        var invalid = refusal("GLOBAL_NAME_INVALID: blank");
        assertFalse(NameReservationErrors.isConflict(invalid));
        assertTrue(NameReservationErrors.conflictReason(invalid).isEmpty());
        assertEquals(
                "Choose a nonblank name.",
                NameReservationErrors.userMessage(invalid).orElseThrow());
        var unrelated = new SQLException("deadlock", "40001", 1213);
        assertFalse(NameReservationErrors.isConflict(unrelated));
        assertTrue(NameReservationErrors.conflictReason(unrelated).isEmpty());
        assertTrue(NameReservationErrors.userMessage(unrelated).isEmpty());
        assertFalse(NameReservationErrors.isConflict(new SQLException("Duplicate key other", "23000", 1062)));
    }
}
