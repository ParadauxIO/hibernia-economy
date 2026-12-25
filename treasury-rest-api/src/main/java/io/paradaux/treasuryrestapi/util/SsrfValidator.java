package io.paradaux.treasuryrestapi.util;

import io.paradaux.treasuryrestapi.exception.ApiException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import org.springframework.http.HttpStatus;

/**
 * SSRF guard for player-supplied webhook URLs. The dispatcher POSTs to these
 * from inside the cluster, so a URL resolving to a private/internal address
 * could be used to reach internal services or the cloud metadata endpoint.
 *
 * <p>Enforced both at registration time and again immediately before each
 * delivery (DNS can be re-pointed after registration — a "DNS rebinding"
 * attack). Requires {@code https}, an explicit host, the standard https port
 * (443), and that <b>every</b> resolved address is a public unicast address.
 *
 * <p><b>Residual (ADT-27):</b> the delivery-time re-check is the rebinding
 * mitigation, but a narrow TOCTOU remains — the JDK {@code HttpClient} re-resolves
 * DNS at connect with no resolver hook, so it cannot be pinned to the address this
 * validator vetted. Eliminating it entirely needs a custom transport that connects
 * to the vetted literal IP while preserving Host/SNI; the re-check keeps the window
 * to milliseconds.
 *
 * <p>The Explorer's {@code lib/util/ssrf.ts} ({@code assertPublicHttpsUrl}) blocks
 * the same address set; keep the two lists identical. This class is the enforcement
 * point (registration and every delivery); the Explorer check is an early reject.
 *
 * <p>Blocked IPv4: 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16,
 * 172.16.0.0/12, 192.0.0.0/24, 192.0.2.0/24, 192.168.0.0/16, 198.18.0.0/15,
 * 198.51.100.0/24, 203.0.113.0/24 and 224.0.0.0/3 (multicast, reserved, broadcast).
 * Blocked IPv6: ::/96 and ::ffff:0:0/96, 64:ff9b::/96 and 2002::/16 (each judged by
 * its embedded IPv4 address), 64:ff9b:1::/48, 2001::/32, 2001:db8::/32, fc00::/7,
 * fe80::/10, fec0::/10 and ff00::/8.
 */
public final class SsrfValidator {

    private SsrfValidator() {}

    /**
     * Validates the URL for registration. Throws {@link ApiException} (400) if
     * the URL is malformed, not https, or resolves to a non-public address.
     *
     * @return the parsed {@link URI}
     */
    public static URI validate(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw bad("Webhook url is required.");
        }
        URI uri;
        try {
            uri = new URI(rawUrl.trim());
        } catch (URISyntaxException e) {
            throw bad("Webhook url is not a valid URL.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw bad("Webhook url must use https.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw bad("Webhook url must include a host.");
        }
        if (uri.getUserInfo() != null) {
            throw bad("Webhook url must not contain user info.");
        }
        int port = uri.getPort();
        if (port != -1 && port != 443) {
            // Enforce the standard https port (ADT-27). A public host on an
            // off-port (e.g. :22, :6379) is a route to reach a non-HTTP internal
            // service the resolved-address checks below don't catch.
            throw bad("Webhook url must use the default https port (443).");
        }
        if (!isPublicHost(host)) {
            throw bad("Webhook url must resolve to a public address.");
        }
        return uri;
    }

    /**
     * Re-checks at delivery time. Returns false (rather than throwing) so the
     * dispatcher can mark the delivery failed instead of erroring.
     */
    public static boolean isPublicHost(String host) {
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs.length == 0) return false;
            for (InetAddress a : addrs) {
                if (isBlocked(a)) return false;
            }
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /** True if the address is anything other than a routable public unicast address. */
    public static boolean isBlocked(InetAddress a) {
        if (a.isLoopbackAddress()
                || a.isAnyLocalAddress()
                || a.isLinkLocalAddress()
                || a.isSiteLocalAddress()
                || a.isMulticastAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        if (b.length == 4) {
            return isBlockedV4(b[0] & 0xFF, b[1] & 0xFF, b[2] & 0xFF);
        }
        return b.length != 16 || isBlockedV6(b);
    }

    private static boolean isBlockedV4(int o0, int o1, int o2) {
        if (o0 == 0) return true; // 0.0.0.0/8
        if (o0 == 10) return true; // 10.0.0.0/8
        if (o0 == 100 && o1 >= 64 && o1 <= 127) return true; // 100.64.0.0/10
        if (o0 == 127) return true; // 127.0.0.0/8
        if (o0 == 169 && o1 == 254) return true; // 169.254.0.0/16
        if (o0 == 172 && o1 >= 16 && o1 <= 31) return true; // 172.16.0.0/12
        if (o0 == 192 && o1 == 0 && o2 == 0) return true; // 192.0.0.0/24
        if (o0 == 192 && o1 == 0 && o2 == 2) return true; // 192.0.2.0/24
        if (o0 == 192 && o1 == 168) return true; // 192.168.0.0/16
        if (o0 == 198 && (o1 == 18 || o1 == 19)) return true; // 198.18.0.0/15
        if (o0 == 198 && o1 == 51 && o2 == 100) return true; // 198.51.100.0/24
        if (o0 == 203 && o1 == 0 && o2 == 113) return true; // 203.0.113.0/24
        return o0 >= 224; // 224.0.0.0/3
    }

    private static boolean isBlockedV6(byte[] b) {
        int g0 = group(b, 0), g1 = group(b, 1), g2 = group(b, 2);
        boolean zeroPrefix = true;
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                zeroPrefix = false;
                break;
            }
        }
        int g5 = group(b, 5);
        if (zeroPrefix && (g5 == 0 || g5 == 0xFFFF)) { // ::/96 and ::ffff:0:0/96
            return embeddedV4Blocked(b, 12);
        }
        if (g0 == 0x0064 && g1 == 0xFF9B) {
            if (g2 == 0 && group(b, 3) == 0 && group(b, 4) == 0 && g5 == 0) {
                return embeddedV4Blocked(b, 12); // 64:ff9b::/96
            }
            if (g2 == 1) return true; // 64:ff9b:1::/48
        }
        if (g0 == 0x2002) return embeddedV4Blocked(b, 2); // 2002::/16
        if (g0 == 0x2001 && g1 == 0) return true; // 2001::/32
        if (g0 == 0x2001 && g1 == 0x0DB8) return true; // 2001:db8::/32
        if ((b[0] & 0xFE) == 0xFC) return true; // fc00::/7
        if ((b[0] & 0xFF) == 0xFE && (b[1] & 0x80) != 0) return true; // fe80::/10, fec0::/10
        return (b[0] & 0xFF) == 0xFF; // ff00::/8
    }

    private static int group(byte[] b, int i) {
        return ((b[2 * i] & 0xFF) << 8) | (b[2 * i + 1] & 0xFF);
    }

    private static boolean embeddedV4Blocked(byte[] b, int at) {
        return isBlockedV4(b[at] & 0xFF, b[at + 1] & 0xFF, b[at + 2] & 0xFF);
    }

    private static ApiException bad(String msg) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL", msg);
    }
}
