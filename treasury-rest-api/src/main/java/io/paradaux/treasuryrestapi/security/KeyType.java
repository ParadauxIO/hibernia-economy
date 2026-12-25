package io.paradaux.treasuryrestapi.security;

/**
 * The kinds of API key the REST API accepts. The enum constant name is the wire
 * and database representation ({@code api_keys.key_type}, the JWT {@code type}
 * claim).
 */
public enum KeyType {
    PERSONAL,
    BUSINESS,
    GOVERNMENT,
    SERVICE;

    /**
     * Parses a stored or claimed key type. The match is exact and case sensitive.
     *
     * @throws IllegalArgumentException for {@code null} or an unknown value
     */
    public static KeyType parse(String raw) {
        if (raw != null) {
            for (KeyType type : values()) {
                if (type.name().equals(raw)) return type;
            }
        }
        throw new IllegalArgumentException("Unknown key type: " + raw);
    }

    /** True when {@code raw} (for example a database column) names this type. */
    public boolean matches(String raw) {
        return name().equals(raw);
    }
}
