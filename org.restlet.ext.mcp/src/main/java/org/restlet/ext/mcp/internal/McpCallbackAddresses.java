/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * Whether an address is globally routable, per the IANA IPv4 and IPv6 special-purpose address
 * registries, for the SSRF rule of MCP Events webhooks: callbacks to other addresses are refused
 * unless their origin is explicitly allowed. Internal to the MCP extension.
 */
public final class McpCallbackAddresses {

    private McpCallbackAddresses() {}

    /**
     * Whether an address is globally routable.
     *
     * @param address The address.
     * @return False for loopback, private, link-local, shared, documentation, benchmarking,
     *     multicast, reserved and unspecified addresses.
     */
    public static boolean isGlobal(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            return isGlobal4(bytes);
        }
        if (address instanceof Inet6Address) {
            return isGlobal6(bytes);
        }
        return false;
    }

    private static boolean isGlobal4(byte[] b) {
        int a = b[0] & 0xff;
        int s = b[1] & 0xff;
        int t = b[2] & 0xff;
        return !(a == 0 // this network
                || a == 10
                || a == 127
                || (a == 100 && (s & 0xc0) == 64) // shared address space 100.64/10
                || (a == 169 && s == 254)
                || (a == 172 && (s & 0xf0) == 16)
                || (a == 192 && s == 0 && t == 0) // IETF protocol assignments
                || (a == 192 && s == 0 && t == 2) // TEST-NET-1
                || (a == 192 && s == 88 && t == 99) // 6to4 relay anycast
                || (a == 192 && s == 168)
                || (a == 198 && (s & 0xfe) == 18) // benchmarking 198.18/15
                || (a == 198 && s == 51 && t == 100) // TEST-NET-2
                || (a == 203 && s == 0 && t == 113) // TEST-NET-3
                || a >= 224); // multicast, reserved, broadcast
    }

    private static boolean isGlobal6(byte[] b) {
        int first = b[0] & 0xff;
        if ((first & 0xfe) == 0xfc // unique local fc00::/7
                || (first == 0xfe && (b[1] & 0xc0) == 0x80) // link-local fe80::/10
                || first == 0xff) { // multicast
            return false;
        }
        boolean zeroPrefix = true;
        for (int i = 0; i < 10; i++) {
            zeroPrefix &= b[i] == 0;
        }
        if (zeroPrefix && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
            // IPv4-mapped ::ffff:0:0/96
            return isGlobal4(new byte[] {b[12], b[13], b[14], b[15]});
        }
        if (zeroPrefix && b[10] == 0 && b[11] == 0) {
            // ::/96, including ::, ::1 and the deprecated IPv4-compatible addresses
            return false;
        }
        int second = b[1] & 0xff;
        // 64:ff9b::/32 NAT64 (well-known and local-use prefixes), 100::/64 discard, 2001:db8::/32
        // and 3fff::/20 documentation, 2001::/23 IETF protocol assignments, 2002::/16 6to4.
        return !((first == 0x00 && second == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b)
                || (first == 0x3f && second == 0xff && (b[2] & 0xf0) == 0)
                || (first == 0x01 && second == 0x00 && b[2] == 0 && b[3] == 0)
                || (first == 0x20
                        && second == 0x01
                        && (b[2] & 0xff) == 0x0d
                        && (b[3] & 0xff) == 0xb8)
                || (first == 0x20 && second == 0x01 && (b[2] & 0xfe) == 0)
                || (first == 0x20 && second == 0x02));
    }
}
