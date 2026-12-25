package io.paradaux.treasuryrestapi.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.paradaux.treasuryrestapi.exception.ApiException;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

/**
 * SSRF guard tests. Uses literal IPs (no DNS) so they're deterministic offline.
 */
class SsrfValidatorTest {

    @Test
    void acceptsHttpsPublicAddress() {
        assertThat(SsrfValidator.validate("https://93.184.216.34/hook").getHost())
                .isEqualTo("93.184.216.34");
    }

    @Test
    void rejectsNonHttps() {
        assertThatThrownBy(() -> SsrfValidator.validate("http://93.184.216.34/hook"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getStatus())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void rejectsBlankAndMalformed() {
        assertThatThrownBy(() -> SsrfValidator.validate(null)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> SsrfValidator.validate("  ")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> SsrfValidator.validate("https://")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> SsrfValidator.validate("not a url")).isInstanceOf(ApiException.class);
    }

    @Test
    void rejectsUserInfo() {
        assertThatThrownBy(() -> SsrfValidator.validate("https://user@93.184.216.34/hook"))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void rejectsNonStandardPort() {
        assertThatThrownBy(() -> SsrfValidator.validate("https://93.184.216.34:22/x"))
                .as("off-port reaches non-HTTP internal services")
                .isInstanceOf(ApiException.class);
        // The default port and an explicit :443 are both fine.
        assertThat(SsrfValidator.validate("https://93.184.216.34/x").getPort()).isEqualTo(-1);
        assertThat(SsrfValidator.validate("https://93.184.216.34:443/x").getPort())
                .isEqualTo(443);
    }

    @Test
    void rejectsInternalLiteralIps() {
        for (String url : new String[] {
            "https://127.0.0.1/x", // loopback
            "https://10.0.0.5/x", // site-local
            "https://192.168.1.1/x", // site-local
            "https://172.16.0.1/x", // site-local
            "https://169.254.169.254/x", // link-local / cloud metadata
            "https://100.64.0.1/x", // CGNAT
            "https://0.0.0.0/x", // any-local
            "https://[::1]/x", // loopback v6
            "https://[fc00::1]/x" // unique-local v6
        }) {
            assertThatThrownBy(() -> SsrfValidator.validate(url))
                    .as("should reject %s", url)
                    .isInstanceOf(ApiException.class);
        }
    }

    @Test
    void isBlockedClassifiesAddresses() throws Exception {
        assertThat(SsrfValidator.isBlocked(InetAddress.getByName("127.0.0.1"))).isTrue();
        assertThat(SsrfValidator.isBlocked(InetAddress.getByName("169.254.169.254")))
                .isTrue();
        assertThat(SsrfValidator.isBlocked(InetAddress.getByName("100.127.255.255")))
                .isTrue();
        assertThat(SsrfValidator.isBlocked(InetAddress.getByName("fc00::1"))).isTrue();
        assertThat(SsrfValidator.isBlocked(InetAddress.getByName("93.184.216.34")))
                .isFalse();
        assertThat(SsrfValidator.isBlocked(InetAddress.getByName("8.8.8.8"))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "192.0.0.1",
                "192.0.2.1",
                "198.18.0.1",
                "198.19.255.255",
                "198.51.100.1",
                "203.0.113.1",
                "240.0.0.1",
                "255.255.255.255",
                "::7f00:1",
                "::a9fe:a9fe",
                "::ffff:7f00:1",
                "0:0:0:0:0:ffff:a9fe:a9fe",
                "64:ff9b::7f00:1",
                "64:ff9b::a9fe:a9fe",
                "64:ff9b:1::1",
                "64:ff9b:1:ffff::1",
                "2002:7f00:1::",
                "2002:a9fe:a9fe::1",
                "2001::1",
                "2001:0:4136:e378:8000:63bf:3fff:fdd2",
                "2001:db8::1",
                "fe80::1",
                "fe90::1",
                "febf::1",
                "fec0::1",
                "feff::1",
                "fd00::1",
                "ff02::1"
            })
    void blocksSpecialPurposeRanges(String literal) throws Exception {
        assertThat(SsrfValidator.isBlocked(InetAddress.getByName(literal))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "93.184.216.34",
                "198.17.255.255",
                "198.20.0.0",
                "192.0.1.1",
                "192.0.3.1",
                "223.255.255.255",
                "2606:4700:4700::1111",
                "2002:5db8:d822::1",
                "64:ff9b::5db8:d822",
                "2001:4860:4860::8888"
            })
    void allowsPublicAddresses(String literal) throws Exception {
        assertThat(SsrfValidator.isBlocked(InetAddress.getByName(literal))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://[::ffff:7f00:1]/x",
                "https://[64:ff9b::7f00:1]/x",
                "https://[2002:7f00:1::]/x",
                "https://[fec0::1]/x",
                "https://[2001:db8::1]/x",
                "https://198.18.0.1/x",
                "https://255.255.255.255/x"
            })
    void validateRejectsSpecialPurposeLiteralUrls(String url) {
        assertThatThrownBy(() -> SsrfValidator.validate(url)).isInstanceOf(ApiException.class);
    }
}
