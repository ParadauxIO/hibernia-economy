package io.paradaux.treasuryapi.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class KeycloakAdminClientImplUrlTest {

    @Test
    void uuidSubjectIsUnchanged() {
        assertThat(KeycloakAdminClientImpl.userUrl(
                        "https://kc.example", "hibernia", "0b6f1a52-1c3e-4f6e-9a0a-1a2b3c4d5e6f"))
                .isEqualTo("https://kc.example/admin/realms/hibernia/users/0b6f1a52-1c3e-4f6e-9a0a-1a2b3c4d5e6f");
    }

    @Test
    void subjectAndRealmAreEncodedAsSinglePathSegments() {
        assertThat(KeycloakAdminClientImpl.userUrl("https://kc.example", "a b", "x/../y?z"))
                .isEqualTo("https://kc.example/admin/realms/a%20b/users/x%2F..%2Fy%3Fz");
    }
}
