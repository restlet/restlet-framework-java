/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.connector;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.function.Predicate;

/**
 * Address filters of client connectors, which check the resolved address of each connection before
 * it is opened, so that a client calling URLs supplied by others, such as webhook callbacks, can't
 * be made to reach internal services (server-side request forgery).
 *
 * <p>A filter is a {@code Predicate<InetSocketAddress>} accepting the addresses that may be
 * connected to. Set it on a client before it starts, in the {@value #ATTRIBUTE} attribute of its
 * context, or name the built-in one with the {@value #PARAMETER} parameter. See the client
 * connector for where it applies.
 */
public final class AddressFilters {

    /** The name of the client context attribute holding an address filter. */
    public static final String ATTRIBUTE = "org.restlet.engine.connector.addressFilter";

    /**
     * The name of the client parameter naming a built-in address filter: {@value
     * #GLOBALLY_REACHABLE_NAME} or {@code none}.
     */
    public static final String PARAMETER = "addressFilter";

    /** The name of the {@link #GLOBALLY_REACHABLE} filter in the {@value #PARAMETER} parameter. */
    public static final String GLOBALLY_REACHABLE_NAME = "globallyReachable";

    /**
     * Accepts the addresses that are globally reachable: see {@link
     * #isGloballyReachable(InetAddress)}. An unresolved address is refused.
     */
    public static final Predicate<InetSocketAddress> GLOBALLY_REACHABLE =
            address -> !address.isUnresolved() && isGloballyReachable(address.getAddress());

    /**
     * The IPv4 ranges that are not globally reachable, as {address, prefix length} pairs: "this"
     * network, private, shared (CGNAT), loopback, link-local (cloud metadata services), IETF
     * protocol assignments, documentation, benchmarking, multicast, reserved and broadcast (IANA
     * IPv4 Special-Purpose Address Registry).
     */
    private static final int[][] IPV4_RANGES = {
        {0x00000000, 8}, // 0.0.0.0/8 "this" network
        {0x0A000000, 8}, // 10.0.0.0/8 private
        {0x64400000, 10}, // 100.64.0.0/10 shared address space (CGNAT)
        {0x7F000000, 8}, // 127.0.0.0/8 loopback
        {0xA9FE0000, 16}, // 169.254.0.0/16 link-local
        {0xAC100000, 12}, // 172.16.0.0/12 private
        {0xC0000000, 24}, // 192.0.0.0/24 IETF protocol assignments
        {0xC0000200, 24}, // 192.0.2.0/24 documentation
        {0xC0A80000, 16}, // 192.168.0.0/16 private
        {0xC6120000, 15}, // 198.18.0.0/15 benchmarking
        {0xC6336400, 24}, // 198.51.100.0/24 documentation
        {0xCB007100, 24}, // 203.0.113.0/24 documentation
        {0xE0000000, 4}, // 224.0.0.0/4 multicast
        {0xF0000000, 4}, // 240.0.0.0/4 reserved, and 255.255.255.255 broadcast
    };

    /**
     * The IPv6 ranges that are not globally reachable, as {address, prefix length} pairs (IANA IPv6
     * Special-Purpose Address Registry). The ranges embedding an IPv4 address are handled apart.
     */
    private static final Ipv6Range[] IPV6_RANGES = {
        new Ipv6Range(
                bytes(0x00, 0x00), 96), // ::/96 unspecified, loopback, IPv4-compatible (deprecated)
        new Ipv6Range(
                bytes(0x00, 0x64, 0xff, 0x9b, 0x00, 0x01), 48), // 64:ff9b:1::/48 local-use NAT64
        new Ipv6Range(bytes(0x01, 0x00), 64), // 100::/64 discard-only
        new Ipv6Range(bytes(0x20, 0x01, 0x00, 0x00), 23), // 2001::/23 IETF protocol assignments
        new Ipv6Range(bytes(0x20, 0x01, 0x0d, 0xb8), 32), // 2001:db8::/32 documentation
        new Ipv6Range(bytes(0x3f, 0xff), 20), // 3fff::/20 documentation
        new Ipv6Range(bytes(0x5f, 0x00), 16), // 5f00::/16 segment routing (SRv6) SIDs
        new Ipv6Range(bytes(0xfc), 7), // fc00::/7 unique local
        new Ipv6Range(bytes(0xfe, 0x80), 10), // fe80::/10 link-local
        new Ipv6Range(bytes(0xfe, 0xc0), 10), // fec0::/10 site-local (deprecated)
        new Ipv6Range(bytes(0xff), 8), // ff00::/8 multicast
    };

    /** An IPv6 range: its first address and its prefix length. */
    private static final class Ipv6Range {

        /** The 16 bytes of the first address. */
        private final byte[] start;

        /** The prefix length. */
        private final int prefix;

        Ipv6Range(byte[] start, int prefix) {
            this.start = start;
            this.prefix = prefix;
        }
    }

    /**
     * Returns a byte array of up to 16 bytes, padded with zeros.
     *
     * @param values The first bytes.
     * @return The byte array.
     */
    private static byte[] bytes(int... values) {
        byte[] result = new byte[16];
        for (int i = 0; i < values.length; i++) {
            result[i] = (byte) values[i];
        }
        return result;
    }

    /**
     * Indicates whether an IPv4 address, as an int, is in a range.
     *
     * @param address The address.
     * @param range The first address of the range.
     * @param prefix The prefix length of the range.
     * @return True if the address is in the range.
     */
    private static boolean inRange(int address, int range, int prefix) {
        int mask = -1 << (32 - prefix);
        return (address & mask) == (range & mask);
    }

    /**
     * Indicates whether an IPv6 address is in a range.
     *
     * @param address The 16 bytes of the address.
     * @param range The 16 bytes of the first address of the range.
     * @param prefix The prefix length of the range.
     * @return True if the address is in the range.
     */
    private static boolean inRange(byte[] address, byte[] range, int prefix) {
        int full = prefix / 8;
        for (int i = 0; i < full; i++) {
            if (address[i] != range[i]) {
                return false;
            }
        }
        int rest = prefix % 8;
        if (rest == 0) {
            return true;
        }
        int mask = (0xff << (8 - rest)) & 0xff;
        return (address[full] & mask) == (range[full] & mask);
    }

    /**
     * Returns the IPv4 address, as an int, of 4 bytes of an array.
     *
     * @param bytes The array.
     * @param offset The offset of the 4 bytes.
     * @return The IPv4 address.
     */
    private static int ipv4(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xff) << 24)
                | ((bytes[offset + 1] & 0xff) << 16)
                | ((bytes[offset + 2] & 0xff) << 8)
                | (bytes[offset + 3] & 0xff);
    }

    /**
     * Indicates whether an IPv4 address, as an int, is globally reachable.
     *
     * @param address The address.
     * @return True if it is globally reachable.
     */
    private static boolean isGloballyReachable(int address) {
        for (int[] range : IPV4_RANGES) {
            if (inRange(address, range[0], range[1])) {
                return false;
            }
        }
        return true;
    }

    /**
     * Indicates whether an address is globally reachable, that is neither the unspecified address,
     * a loopback, link-local, site-local (private), unique local, shared (CGNAT, 100.64.0.0/10) nor
     * multicast address, nor one of the other IPv4 and IPv6 special-purpose addresses that IANA
     * does not list as globally reachable (documentation, benchmarking, reserved...). An IPv6
     * address embedding an IPv4 address (IPv4-mapped {@code ::ffff:0:0/96}, NAT64 {@code
     * 64:ff9b::/96} and 6to4 {@code 2002::/16}) is checked by its IPv4 address.
     *
     * <p>It is a little stricter than the IANA registry: whole special-purpose blocks are refused,
     * even where the registry lists a few of their addresses as globally reachable, such as some
     * anycast services in {@code 192.0.0.0/24} and {@code 2001::/23}.
     *
     * @param address The address.
     * @return True if it is globally reachable.
     */
    public static boolean isGloballyReachable(InetAddress address) {
        if (address == null) {
            return false;
        }

        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            return isGloballyReachable(ipv4(bytes, 0));
        }

        if (!(address instanceof Inet6Address) || (bytes.length != 16)) {
            return false;
        }

        if (inRange(bytes, bytes(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff), 96)
                || inRange(bytes, bytes(0x00, 0x64, 0xff, 0x9b), 96)) {
            // IPv4-mapped or NAT64.
            return isGloballyReachable(ipv4(bytes, 12));
        }

        if (inRange(bytes, bytes(0x20, 0x02), 16)) {
            // 6to4.
            return isGloballyReachable(ipv4(bytes, 2));
        }

        for (Ipv6Range range : IPV6_RANGES) {
            if (inRange(bytes, range.start, range.prefix)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Indicates whether an address passes a filter. A filter that fails is taken as a refusal.
     *
     * @param filter The filter, or null to accept every address.
     * @param address The address.
     * @return True if the address passes the filter.
     */
    public static boolean test(Predicate<InetSocketAddress> filter, InetSocketAddress address) {
        if (filter == null) {
            return true;
        }

        try {
            return filter.test(address);
        } catch (RuntimeException _) {
            return false;
        }
    }

    /**
     * Returns the built-in address filter of a name.
     *
     * @param name The name: {@value #GLOBALLY_REACHABLE_NAME}, or {@code none} or null for no
     *     filter.
     * @return The filter, or null.
     * @throws IllegalArgumentException If the name is unknown.
     */
    public static Predicate<InetSocketAddress> valueOf(String name) {
        if ((name == null) || name.isEmpty() || "none".equals(name)) {
            return null;
        } else if (GLOBALLY_REACHABLE_NAME.equals(name)) {
            return GLOBALLY_REACHABLE;
        }

        throw new IllegalArgumentException(
                "'"
                        + name
                        + "' is not one of the supported address filters: "
                        + GLOBALLY_REACHABLE_NAME
                        + ", none");
    }

    /** Private constructor of this utility class. */
    private AddressFilters() {}
}
