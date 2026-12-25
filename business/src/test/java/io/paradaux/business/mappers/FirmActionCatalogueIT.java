package io.paradaux.business.mappers;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.business.model.RolePermission;
import io.paradaux.business.testsupport.IntegrationTestBase;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The {@code firm_action} rows (V61) are a second copy of {@link RolePermission}.
 * This pins them together: one row per granular permission, and the legacy bundle
 * columns equal to {@link RolePermission#actions()} of the three bundles (ADT-299).
 */
class FirmActionCatalogueIT extends IntegrationTestBase {

    private static final Set<RolePermission> BUNDLES =
            EnumSet.of(RolePermission.ADMIN, RolePermission.FINANCIAL, RolePermission.CHESTSHOP);

    @Test
    void firmActionRowsAreTheGranularPermissions() throws Exception {
        Set<String> expected = Arrays.stream(RolePermission.values())
                .filter(p -> !BUNDLES.contains(p) && p != RolePermission.DEFAULT)
                .map(RolePermission::getNode)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        assertThat(column("permission", "1=1")).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void bundleColumnsMatchTheBundleExpansions() throws Exception {
        assertThat(column("permission", "legacy_admin"))
                .containsExactlyInAnyOrderElementsOf(nodes(RolePermission.ADMIN));
        assertThat(column("permission", "legacy_financial"))
                .containsExactlyInAnyOrderElementsOf(nodes(RolePermission.FINANCIAL));
        assertThat(column("permission", "legacy_shop"))
                .containsExactlyInAnyOrderElementsOf(nodes(RolePermission.CHESTSHOP));
    }

    private static Set<String> nodes(RolePermission bundle) {
        return bundle.actions().stream().map(RolePermission::getNode).collect(Collectors.toSet());
    }

    private Set<String> column(String name, String where) throws Exception {
        Set<String> values = new LinkedHashSet<>();
        try (Connection conn = dataSource.getConnection();
                Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SELECT " + name + " FROM firm_action WHERE " + where)) {
            while (rs.next()) values.add(rs.getString(1));
        }
        return values;
    }
}
