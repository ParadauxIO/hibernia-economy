package io.paradaux.business.model;

import java.util.Locale;

/**
 * Permissions a firm role can hold. {@link #getNode()} is the stored identity: role
 * permissions are persisted as these node strings, so renaming or removing a constant
 * changes what existing roles hold. Add constants freely; keep existing names stable.
 */
public enum RolePermission {
    STAFF_INVITE,
    STAFF_RESCIND,
    STAFF_REMOVE,
    STAFF_ASSIGN,
    STAFF_PROMOTE,
    STAFF_DEMOTE,
    ROLES_MANAGE,
    PROFILE_HQ,
    PROFILE_DISCORD,
    FINANCE_BALANCE,
    FINANCE_HISTORY,
    FINANCE_READ,
    MONEY_SPEND,
    MONEY_AUTHORIZE,
    ACCOUNT_CREATE,
    ACCOUNT_ALIAS,
    ACCOUNT_DEFAULT,
    ACCOUNT_ARCHIVE,
    CHESTSHOP_CREATE,
    CHESTSHOP_DESTROY,
    CHESTSHOP_STOCK,
    SALES_READ,
    SALES_SUMMARY,
    SALES_EXPORT,
    SALES_CONFIGURE,
    WEBHOOK_MANAGE,

    // Legacy aliases are accepted at the command boundary.
    ADMIN,
    FINANCIAL,
    CHESTSHOP,
    DEFAULT;

    public String getNode() {
        return name().contains("_") ? name().toLowerCase(Locale.ROOT).replace('_', '.') : name();
    }

    @Override
    public String toString() {
        return getNode();
    }

    public java.util.Set<RolePermission> actions() {
        return switch (this) {
            case ADMIN ->
                java.util.EnumSet.of(
                        STAFF_INVITE,
                        STAFF_RESCIND,
                        STAFF_REMOVE,
                        STAFF_ASSIGN,
                        STAFF_PROMOTE,
                        STAFF_DEMOTE,
                        ROLES_MANAGE,
                        PROFILE_HQ,
                        PROFILE_DISCORD,
                        FINANCE_READ,
                        MONEY_SPEND,
                        MONEY_AUTHORIZE,
                        SALES_READ,
                        SALES_SUMMARY,
                        SALES_EXPORT,
                        SALES_CONFIGURE,
                        WEBHOOK_MANAGE);
            case FINANCIAL ->
                java.util.EnumSet.of(
                        FINANCE_READ, MONEY_SPEND, SALES_READ, SALES_SUMMARY, SALES_EXPORT, WEBHOOK_MANAGE);
            case CHESTSHOP -> java.util.EnumSet.of(CHESTSHOP_CREATE, CHESTSHOP_DESTROY, CHESTSHOP_STOCK);
            default -> java.util.EnumSet.of(this);
        };
    }

    public boolean grants(RolePermission requested) {
        if (requested == FINANCE_BALANCE || requested == FINANCE_HISTORY) {
            return this == requested || grants(FINANCE_READ);
        }
        return this == requested
                || actions().contains(requested)
                || (this == MONEY_AUTHORIZE && requested == MONEY_SPEND)
                || ((this == MONEY_SPEND || this == MONEY_AUTHORIZE) && requested == FINANCE_READ);
    }

    public static RolePermission fromString(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Permission value cannot be null or blank");
        }

        // Locale.ROOT: a locale-sensitive toUpperCase() (e.g. Turkish "i" → "İ")
        // would corrupt the comparison on some servers (ADT-35).
        String normalized = value.trim().replace('.', '_').toUpperCase(Locale.ROOT);

        // Alias handling for backward compatibility
        if ("CHEST_SHOP".equals(normalized)) {
            return CHESTSHOP;
        }
        if ("ADMINISTRATOR".equals(normalized)) {
            return ADMIN;
        }

        // Match enum names
        for (RolePermission permission : values()) {
            if (permission.name().equalsIgnoreCase(normalized)) {
                return permission;
            }
        }

        throw new IllegalArgumentException("No permission matched value: " + value);
    }
}
