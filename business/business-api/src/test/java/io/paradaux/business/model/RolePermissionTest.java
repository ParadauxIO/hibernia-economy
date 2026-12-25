package io.paradaux.business.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Locale;
import org.junit.jupiter.api.Test;

class RolePermissionTest {

    /**
     * Role permissions are stored as these node strings, so a rename or removal of a
     * constant silently changes what existing roles hold. Every pair is persisted data.
     */
    @Test
    void storedNodesAreStable() {
        String[] expected = {
            "STAFF_INVITE", "staff.invite",
            "STAFF_RESCIND", "staff.rescind",
            "STAFF_REMOVE", "staff.remove",
            "STAFF_ASSIGN", "staff.assign",
            "STAFF_PROMOTE", "staff.promote",
            "STAFF_DEMOTE", "staff.demote",
            "ROLES_MANAGE", "roles.manage",
            "PROFILE_HQ", "profile.hq",
            "PROFILE_DISCORD", "profile.discord",
            "FINANCE_BALANCE", "finance.balance",
            "FINANCE_HISTORY", "finance.history",
            "FINANCE_READ", "finance.read",
            "MONEY_SPEND", "money.spend",
            "MONEY_AUTHORIZE", "money.authorize",
            "ACCOUNT_CREATE", "account.create",
            "ACCOUNT_ALIAS", "account.alias",
            "ACCOUNT_DEFAULT", "account.default",
            "ACCOUNT_ARCHIVE", "account.archive",
            "CHESTSHOP_CREATE", "chestshop.create",
            "CHESTSHOP_DESTROY", "chestshop.destroy",
            "CHESTSHOP_STOCK", "chestshop.stock",
            "SALES_READ", "sales.read",
            "SALES_SUMMARY", "sales.summary",
            "SALES_EXPORT", "sales.export",
            "SALES_CONFIGURE", "sales.configure",
            "WEBHOOK_MANAGE", "webhook.manage",
            "ADMIN", "ADMIN",
            "FINANCIAL", "FINANCIAL",
            "CHESTSHOP", "CHESTSHOP",
            "DEFAULT", "DEFAULT"
        };
        java.util.Map<String, String> actual = new java.util.LinkedHashMap<>();
        for (RolePermission p : RolePermission.values()) {
            actual.put(p.name(), p.getNode());
        }
        java.util.Map<String, String> golden = new java.util.LinkedHashMap<>();
        for (int i = 0; i < expected.length; i += 2) {
            golden.put(expected[i], expected[i + 1]);
        }
        assertThat(actual).containsExactlyEntriesOf(golden);
    }

    @Test
    void exactNameMatchesIgnoringCase() {
        assertThat(RolePermission.fromString("ADMIN")).isEqualTo(RolePermission.ADMIN);
        assertThat(RolePermission.fromString("admin")).isEqualTo(RolePermission.ADMIN);
        assertThat(RolePermission.fromString("Financial")).isEqualTo(RolePermission.FINANCIAL);
    }

    @Test
    void aliasChestUnderscoreShop() {
        assertThat(RolePermission.fromString("CHEST_SHOP")).isEqualTo(RolePermission.CHESTSHOP);
        assertThat(RolePermission.fromString("chest_shop")).isEqualTo(RolePermission.CHESTSHOP);
    }

    @Test
    void aliasAdministrator() {
        assertThat(RolePermission.fromString("ADMINISTRATOR")).isEqualTo(RolePermission.ADMIN);
        assertThat(RolePermission.fromString("Administrator")).isEqualTo(RolePermission.ADMIN);
    }

    @Test
    void leadingTrailingWhitespaceIsTrimmed() {
        assertThat(RolePermission.fromString("  ADMIN  ")).isEqualTo(RolePermission.ADMIN);
    }

    @Test
    void unknownPermissionThrows() {
        assertThatThrownBy(() -> RolePermission.fromString("MOON")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void blankStringThrows() {
        assertThatThrownBy(() -> RolePermission.fromString("   ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void emptyStringThrows() {
        assertThatThrownBy(() -> RolePermission.fromString("")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nullThrows() {
        assertThatThrownBy(() -> RolePermission.fromString(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void dottedLowercaseIResolvesLocaleIndependently() {
        // "financial" uppercased under a Turkish locale would yield "FİNANCİAL"
        // and fail to match. Locale.ROOT keeps it deterministic (ADT-35).
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            assertThat(RolePermission.fromString("financial")).isEqualTo(RolePermission.FINANCIAL);
            assertThat(RolePermission.fromString("admin")).isEqualTo(RolePermission.ADMIN);
        } finally {
            Locale.setDefault(previous);
        }
    }
}
