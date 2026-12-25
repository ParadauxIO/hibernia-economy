package io.paradaux.common.flags;

import java.util.function.Predicate;

/** Release flags for the shared name namespace (PAR-501). Every module uses these constants. */
public final class NameNamespaceFlags {
    /** Record who holds each name and log clashes. Refuses nothing. */
    public static final String NAME_CLAIMS = "economy.name_claims";

    /** Also refuse a firm or government account that takes a held name. Needs {@link #NAME_CLAIMS}. */
    public static final String NAME_NAMESPACE = "economy.name_namespace";

    private NameNamespaceFlags() {}

    /** True only when both flags are on, which is the database's own definition of enforcing. */
    public static boolean isEnforcing(Predicate<String> isEnabled) {
        return isEnabled.test(NAME_CLAIMS) && isEnabled.test(NAME_NAMESPACE);
    }
}
