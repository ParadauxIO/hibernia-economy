package io.paradaux.treasury.internal.model.config;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.List;
import org.bukkit.configuration.file.FileConfiguration;

/**
 * Range and format checks for the {@code config.yml} settings that are applied in place
 * (everything outside the salary and tax-bracket sections, which validate themselves).
 * Used by {@code /treasury reload}, which refuses the whole reload on any problem and
 * keeps the running configuration, and once at startup, where problems are logged.
 * Each problem names the config key.
 */
public final class CoreConfigValidation {

    private CoreConfigValidation() {}

    /** Every problem found in {@code cfg}, each prefixed by its config key; empty if valid. */
    public static List<String> problems(FileConfiguration cfg) {
        List<String> problems = new ArrayList<>();
        check(problems, "economy.format", () -> format(cfg.get("economy.format")));
        check(problems, "economy.starting-balance", () -> startingBalance(cfg.get("economy.starting-balance")));
        check(problems, "tax.cycles.daily.hour", () -> integer(cfg, "tax.cycles.daily.hour", 0, 23));
        check(problems, "tax.cycles.weekly.hour", () -> integer(cfg, "tax.cycles.weekly.hour", 0, 23));
        check(problems, "tax.cycles.weekly.day-of-week", () -> integer(cfg, "tax.cycles.weekly.day-of-week", 1, 7));
        check(problems, "tax.cycles.monthly.hour", () -> integer(cfg, "tax.cycles.monthly.hour", 0, 23));
        check(
                problems,
                "tax.cycles.monthly.day-of-month",
                () -> integer(cfg, "tax.cycles.monthly.day-of-month", 1, 31));
        for (String key : List.of(
                "government.starting-balances-account", "government.tax-income-account", "government.fines-account")) {
            check(problems, key, () -> accountName(cfg.get(key)));
        }
        return problems;
    }

    /** Throws {@link IllegalArgumentException} naming every bad key, or returns if valid. */
    public static void validate(FileConfiguration cfg) {
        List<String> problems = problems(cfg);
        if (!problems.isEmpty()) throw new IllegalArgumentException(String.join("; ", problems));
    }

    private static void check(List<String> problems, String key, Runnable check) {
        try {
            check.run();
        } catch (IllegalArgumentException e) {
            problems.add(key + " " + e.getMessage());
        }
    }

    private static void format(Object value) {
        if (value == null) return;
        if (!(value instanceof String pattern) || pattern.isBlank()) {
            throw new IllegalArgumentException("must be a non-blank DecimalFormat pattern");
        }
        try {
            new DecimalFormat(pattern);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("is not a valid DecimalFormat pattern");
        }
    }

    private static void startingBalance(Object value) {
        if (value == null) return;
        try {
            if (new BigDecimal(value.toString().trim()).signum() >= 0) return;
        } catch (NumberFormatException ignored) {
            // Falls through to the message, which names the key without echoing the value.
        }
        throw new IllegalArgumentException("must be a number that is not negative");
    }

    private static void integer(FileConfiguration cfg, String key, int min, int max) {
        Object value = cfg.get(key);
        if (value == null) return;
        try {
            int parsed = new BigDecimal(value.toString().trim()).intValueExact();
            if (parsed >= min && parsed <= max) return;
        } catch (ArithmeticException | NumberFormatException ignored) {
            // Falls through to the message.
        }
        throw new IllegalArgumentException("must be a whole number from " + min + " to " + max);
    }

    private static void accountName(Object value) {
        if (value == null) return;
        if (!(value instanceof String name) || name.isBlank()) {
            throw new IllegalArgumentException("must be a non-blank account name");
        }
    }
}
