package io.github.gmshield.accounts.service;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * The visitor's network address as the frontend reports it in {@code X-Client-Address} (Story 8.5), trusted only beside
 * the frontend's service credential, which every {@code /api/v1} call carries. Only a literal IPv4 or IPv6 address is
 * read, never a name (no lookup happens); anything else means no address. An IPv6 address counts by its /64, the block
 * one subscriber usually holds; an IPv4-mapped IPv6 address counts as its IPv4 address. Its {@code toString} hides the
 * address.
 */
public final class ClientAddress {

    /** The header the frontend sets; never one a browser can supply (the frontend builds its headers from a list). */
    public static final String HEADER = "X-Client-Address";
    private static final Pattern LITERAL = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
    /** An IPv4 address in four dotted decimal parts only: not the shorter forms some parsers also read. */
    private static final Pattern DOTTED_QUAD = Pattern.compile("\\d{1,3}(?:\\.\\d{1,3}){3}");
    private static final int IPV6_PREFIX_BYTES = 8;

    private final String counted;

    private ClientAddress(String counted) {
        this.counted = counted;
    }

    /** The address of a header value, or null when it is absent or not a literal IP address. */
    public static ClientAddress of(String header) {
        if (header == null) {
            return null;
        }
        String value = header.strip();
        if (!LITERAL.matcher(value).matches() || (value.indexOf(':') < 0 && !DOTTED_QUAD.matcher(value).matches())) {
            return null;
        }
        InetAddress address;
        try {
            address = InetAddress.ofLiteral(value);
        } catch (IllegalArgumentException notLiteral) {
            return null;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            return new ClientAddress("4:" + HexFormat.of().formatHex(bytes));
        }
        return new ClientAddress("6:" + HexFormat.of().formatHex(Arrays.copyOf(bytes, IPV6_PREFIX_BYTES)));
    }

    /** What the counters hash: the IPv4 address, or the IPv6 /64, as text. Never logged or stored as it is. */
    String counted() {
        return counted;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ClientAddress address && address.counted.equals(counted);
    }

    @Override
    public int hashCode() {
        return counted.hashCode();
    }

    @Override
    public String toString() {
        return "ClientAddress[hidden]";
    }
}
