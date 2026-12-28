package io.paradaux.treasuryrestapi.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientAddressTest {

    private static final VerifiedToken PLAYER = new VerifiedToken(1, UUID.randomUUID(), "PERSONAL", 1L, null);
    private static final VerifiedToken SERVICE = new VerifiedToken(2, UUID.randomUUID(), "SERVICE", null, null);

    @Test
    void literalsAreCanonicalised() {
        assertThat(ClientAddress.canonical(" 203.0.113.7 ")).isEqualTo("203.0.113.7");
        assertThat(ClientAddress.canonical("2001:0DB8:0000:0000:0001:0000:0000:0001"))
                .isEqualTo("2001:db8::1:0:0:1");
        assertThat(ClientAddress.canonical("2001:db8:0:1:1:1:1:1")).isEqualTo("2001:db8:0:1:1:1:1:1");
        assertThat(ClientAddress.canonical("::")).isEqualTo("::");
        assertThat(ClientAddress.canonical("1::")).isEqualTo("1::");
        assertThat(ClientAddress.canonical("::ffff:203.0.113.7")).isEqualTo("203.0.113.7");
    }

    @Test
    void anythingElseIsDropped() {
        for (String raw : new String[] {
            "",
            "localhost",
            "example.com",
            "203.0.113",
            "3405803783",
            "203.0.113.256",
            "010.0.0.1",
            "203.0.113.7, 198.51.100.1",
            "203.0.113.7:80",
            "[2001:db8::1]",
            "fe80::1%eth0",
            "1:2:3",
            "::g"
        }) {
            assertThat(ClientAddress.canonical(raw)).as(raw).isNull();
        }
        assertThat(ClientAddress.canonical(null)).isNull();
    }

    @Test
    void onlyTheGatewayHeaderCountsForAPlayerKey() {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("198.51.100.9");
        request.addHeader("X-Forwarded-For", "198.51.100.1");
        request.addHeader(ClientAddress.ACTING_PLAYER_HEADER, "198.51.100.2");
        assertThat(ClientAddress.resolve(request, PLAYER)).isNull();
        request.addHeader(ClientAddress.GATEWAY_HEADER, "203.0.113.7");
        assertThat(ClientAddress.resolve(request, PLAYER)).isEqualTo("203.0.113.7");
    }

    @Test
    void aServiceKeySuppliesItsPlayersAddressAndNeverItsOwn() {
        var request = new MockHttpServletRequest();
        request.addHeader(ClientAddress.GATEWAY_HEADER, "203.0.113.7");
        assertThat(ClientAddress.resolve(request, SERVICE)).isNull();
        request.addHeader(ClientAddress.ACTING_PLAYER_HEADER, "198.51.100.2");
        assertThat(ClientAddress.resolve(request, SERVICE)).isEqualTo("198.51.100.2");
    }
}
