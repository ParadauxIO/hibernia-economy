package io.paradaux.treasuryrestapi.util;

import io.paradaux.treasuryrestapi.security.ClientAddress;
import java.net.InetAddress;
import java.util.Arrays;

/**
 * An IP range in canonical form. Built only from IP literals: nothing here resolves a
 * hostname. See wiki/developer-apps.md for the accepted ranges.
 */
@SuppressWarnings("ArrayRecordComponent") // never compared or used as a key
public record Cidr(byte[] network, int prefix) {

    /** Largest ranges a developer may declare. */
    private static final int MIN_V4_PREFIX = 24;

    private static final int MIN_V6_PREFIX = 48;

    /** Parses {@code address} or {@code address/prefix}; host bits are cleared. {@code null} if malformed. */
    public static Cidr parse(String raw) {
        if (raw == null || raw.length() > 49) return null;
        String value = raw.trim();
        int slash = value.indexOf('/');
        String address = ClientAddress.canonical(slash < 0 ? value : value.substring(0, slash));
        if (address == null) return null;
        byte[] bytes = InetAddress.ofLiteral(address).getAddress();
        int bits = bytes.length * 8;
        int prefix = bits;
        if (slash >= 0) {
            String text = value.substring(slash + 1);
            if (!text.matches("[0-9]{1,3}")) return null;
            prefix = Integer.parseInt(text);
            // A mapped address is read as IPv4, so its IPv6 prefix would mean something else.
            if (prefix > bits) return null;
        }
        return new Cidr(mask(bytes, prefix), prefix);
    }

    /** Whether the range is small enough and lies in public unicast space. */
    public boolean isDeclarable() {
        boolean v4 = network.length == 4;
        if (prefix < (v4 ? MIN_V4_PREFIX : MIN_V6_PREFIX)) return false;
        // Every special-use IPv4 block is /24 or larger, so the network address decides.
        if (SsrfValidator.isBlocked(InetAddress.ofLiteral(address()))) return false;
        if (v4) return true;
        // Only global unicast (2000::/3), without the 3fff::/20 documentation block.
        if ((network[0] & 0xE0) != 0x20) return false;
        return !((network[0] & 0xFF) == 0x3F && (network[1] & 0xFF) == 0xFF && (network[2] & 0xF0) == 0);
    }

    public boolean contains(String literal) {
        String canonical = ClientAddress.canonical(literal);
        if (canonical == null) return false;
        byte[] other = InetAddress.ofLiteral(canonical).getAddress();
        return other.length == network.length && Arrays.equals(mask(other, prefix), network);
    }

    private String address() {
        try {
            return ClientAddress.canonical(InetAddress.getByAddress(network).getHostAddress());
        } catch (java.net.UnknownHostException e) {
            throw new IllegalStateException("Not an address", e);
        }
    }

    @Override
    public String toString() {
        return address() + "/" + prefix;
    }

    private static byte[] mask(byte[] bytes, int prefix) {
        byte[] masked = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            int keep = Math.min(8, Math.max(0, prefix - i * 8));
            masked[i] = (byte) (bytes[i] & (0xFF << (8 - keep)));
        }
        return masked;
    }
}
