package io.paradaux.treasuryrestapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class KeyTypeTest {

    @ParameterizedTest
    @EnumSource(KeyType.class)
    void parse_roundTripsEveryConstantName(KeyType type) {
        assertThat(KeyType.parse(type.name())).isEqualTo(type);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "UNKNOWN", "personal", "Business", " SERVICE", "SERVICE "})
    void parse_rejectsUnknownNullAndMiscasedValues(String raw) {
        assertThatThrownBy(() -> KeyType.parse(raw)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void matches_isExactAgainstTheStoredName() {
        assertThat(KeyType.GOVERNMENT.matches("GOVERNMENT")).isTrue();
        assertThat(KeyType.GOVERNMENT.matches("government")).isFalse();
        assertThat(KeyType.GOVERNMENT.matches("BUSINESS")).isFalse();
        assertThat(KeyType.GOVERNMENT.matches(null)).isFalse();
    }

    @Test
    void verifiedToken_parsesTheKeyTypeAndRejectsAnUnknownOne() {
        VerifiedToken token = new VerifiedToken(1L, UUID.randomUUID(), "SERVICE", null, null);
        assertThat(token.keyType()).isEqualTo(KeyType.SERVICE);
        assertThatThrownBy(() -> new VerifiedToken(1L, UUID.randomUUID(), "ROOT", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VerifiedToken(1L, UUID.randomUUID(), (KeyType) null, null, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void authorityFor_namesTheKeyType() {
        assertThat(JwtAuthFilter.authorityFor(KeyType.SERVICE)).isEqualTo("KEY_TYPE_SERVICE");
    }
}
