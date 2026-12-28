package io.paradaux.treasuryrestapi.security;

import jakarta.servlet.http.HttpServletRequest;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.regex.Pattern;

/**
 * The source address of a request, as far as it can be trusted (see wiki/developer-apps.md).
 * Only the gateway's header counts, because the gateway overwrites it; there is no fallback
 * to the socket address or forwarding headers.
 */
public final class ClientAddress {

    /** Written by the gateway, replacing any value the client sent. */
    public static final String GATEWAY_HEADER = "X-Envoy-External-Address";

    /** The address the Explorer saw for its signed-in player; accepted only with a SERVICE key. */
    public static final String ACTING_PLAYER_HEADER = "X-Acting-Player-Address";

    private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
    private static final Pattern IPV4 = Pattern.compile("(?:" + OCTET + "\\.){3}" + OCTET);
    /** No zone ids or brackets. */
    private static final Pattern IPV6_CHARS = Pattern.compile("[0-9a-fA-F.]*:[0-9a-fA-F:.]*");

    private ClientAddress() {}

    /**
     * The address to attribute to {@code request}. For a SERVICE key this is the address it
     * supplies for the acting player, never its own; for everyone else the gateway's.
     *
     * @param principal the authenticated principal
     * @return canonical address text, or {@code null} when none can be trusted
     */
    public static String resolve(HttpServletRequest request, Object principal) {
        boolean service = principal instanceof VerifiedToken token && token.keyType() == KeyType.SERVICE;
        return canonical(request.getHeader(service ? ACTING_PLAYER_HEADER : GATEWAY_HEADER));
    }

    /**
     * Canonical text for an IP literal (dotted quad, or RFC 5952 for IPv6), without any DNS
     * lookup. An IPv4-mapped IPv6 address is returned as IPv4.
     *
     * @return {@code null} when {@code raw} is not an IP literal
     */
    public static String canonical(String raw) {
        if (raw == null) return null;
        String value = raw.trim();
        if (value.length() > 45) return null;
        if (IPV4.matcher(value).matches()) return value;
        if (!IPV6_CHARS.matcher(value).matches()) return null;
        try {
            InetAddress address = InetAddress.ofLiteral(value);
            return address instanceof Inet6Address v6 ? compress(v6.getAddress()) : address.getHostAddress();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** RFC 5952: lower-case hex groups, the first longest run of two or more zero groups as "::". */
    private static String compress(byte[] bytes) {
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) groups[i] = ((bytes[2 * i] & 0xff) << 8) | (bytes[2 * i + 1] & 0xff);
        int bestStart = -1;
        int bestLength = 1;
        for (int i = 0; i < 8; i++) {
            int j = i;
            while (j < 8 && groups[j] == 0) j++;
            if (j - i > bestLength) {
                bestStart = i;
                bestLength = j - i;
            }
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                text.append("::");
                i += bestLength - 1;
                continue;
            }
            if (!text.isEmpty() && text.charAt(text.length() - 1) != ':') text.append(':');
            text.append(Integer.toHexString(groups[i]));
        }
        return text.toString();
    }
}
