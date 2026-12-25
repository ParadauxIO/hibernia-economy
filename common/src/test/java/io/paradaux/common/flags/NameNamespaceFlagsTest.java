package io.paradaux.common.flags;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import org.junit.jupiter.api.Test;

class NameNamespaceFlagsTest {
    @Test
    void enforcingNeedsBothFlags() {
        assertFalse(NameNamespaceFlags.isEnforcing(k -> false));
        assertFalse(NameNamespaceFlags.isEnforcing(Set.of(NameNamespaceFlags.NAME_CLAIMS)::contains));
        assertFalse(NameNamespaceFlags.isEnforcing(Set.of(NameNamespaceFlags.NAME_NAMESPACE)::contains));
        assertTrue(NameNamespaceFlags.isEnforcing(
                Set.of(NameNamespaceFlags.NAME_CLAIMS, NameNamespaceFlags.NAME_NAMESPACE)::contains));
    }

    @Test
    void namesMatchTheMigration() {
        assertEquals("economy.name_claims", NameNamespaceFlags.NAME_CLAIMS);
        assertEquals("economy.name_namespace", NameNamespaceFlags.NAME_NAMESPACE);
    }
}
