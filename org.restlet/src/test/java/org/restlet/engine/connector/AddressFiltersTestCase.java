/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.connector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Tests {@link AddressFilters}. */
class AddressFiltersTestCase {

    private static boolean reachable(String literal) throws UnknownHostException {
        return AddressFilters.isGloballyReachable(InetAddress.getByName(literal));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "0.0.0.0",
                "0.1.2.3",
                "10.0.0.1",
                "10.255.255.255",
                "100.64.0.1",
                "100.127.255.255",
                "127.0.0.1",
                "127.255.255.254",
                "169.254.169.254",
                "172.16.0.1",
                "172.31.255.255",
                "192.0.0.1",
                "192.0.2.1",
                "192.168.1.1",
                "198.18.0.1",
                "198.19.255.255",
                "198.51.100.1",
                "203.0.113.1",
                "224.0.0.1",
                "239.255.255.250",
                "240.0.0.1",
                "255.255.255.255",
                "::",
                "::1",
                "::7f00:1",
                "::ffff:127.0.0.1",
                "::ffff:10.0.0.1",
                "::ffff:169.254.169.254",
                "64:ff9b::a00:1",
                "64:ff9b:1::1",
                "100::1",
                "2001::1",
                "2001:db8::1",
                "2002:7f00:1::1",
                "2002:a00:1::",
                "3fff::1",
                "5f00::1",
                "fc00::1",
                "fd12:3456:789a::1",
                "fe80::1",
                "febf::1",
                "fec0::1",
                "ff02::1",
            })
    void notGloballyReachable(String literal) throws Exception {
        assertFalse(reachable(literal), literal);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "1.1.1.1",
                "8.8.8.8",
                "9.255.255.255",
                "11.0.0.1",
                "100.63.255.255",
                "100.128.0.1",
                "128.0.0.1",
                "169.253.255.255",
                "172.15.255.255",
                "172.32.0.1",
                "192.0.1.1",
                "192.167.255.255",
                "192.169.0.1",
                "198.17.255.255",
                "198.20.0.1",
                "223.255.255.255",
                "::ffff:8.8.8.8",
                "64:ff9b::808:808",
                "2002:808:808::1",
                "2001:4860:4860::8888",
                "2606:4700:4700::1111",
                "2a00:1450::1",
                "fbff::1",
                "fe7f::1",
            })
    void globallyReachable(String literal) throws Exception {
        assertTrue(reachable(literal), literal);
    }

    @Test
    void ipv4MappedIpv6Address_isCheckedByItsIpv4Address() throws Exception {
        // The JDK turns IPv4-mapped literals into IPv4 addresses: build a real IPv6 one.
        byte[] mapped = new byte[16];
        mapped[10] = (byte) 0xff;
        mapped[11] = (byte) 0xff;
        mapped[12] = 127;
        mapped[15] = 1;
        assertFalse(
                AddressFilters.isGloballyReachable(Inet6Address.getByAddress(null, mapped, -1)));
        mapped[12] = 8;
        mapped[13] = 8;
        mapped[14] = 8;
        mapped[15] = 8;
        assertTrue(AddressFilters.isGloballyReachable(Inet6Address.getByAddress(null, mapped, -1)));
    }

    @Test
    void nullAddress_isNotGloballyReachable() {
        assertFalse(AddressFilters.isGloballyReachable(null));
    }

    @Test
    void globallyReachableFilter_refusesUnresolvedAddresses() throws Exception {
        assertFalse(
                AddressFilters.GLOBALLY_REACHABLE.test(
                        InetSocketAddress.createUnresolved("example.com", 443)));
        assertFalse(
                AddressFilters.GLOBALLY_REACHABLE.test(
                        new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 443)));
        assertTrue(
                AddressFilters.GLOBALLY_REACHABLE.test(
                        new InetSocketAddress(InetAddress.getByName("8.8.8.8"), 443)));
    }

    @Test
    void test_withoutFilter_accepts_andAFailingFilter_refuses() throws Exception {
        InetSocketAddress address = new InetSocketAddress(InetAddress.getByName("8.8.8.8"), 443);
        assertTrue(AddressFilters.test(null, address));
        assertFalse(
                AddressFilters.test(
                        a -> {
                            throw new IllegalStateException("broken");
                        },
                        address));
    }

    @Test
    void valueOf_namesTheBuiltInFilters() {
        assertSame(AddressFilters.GLOBALLY_REACHABLE, AddressFilters.valueOf("globallyReachable"));
        assertNull(AddressFilters.valueOf("none"));
        assertNull(AddressFilters.valueOf(""));
        assertNull(AddressFilters.valueOf(null));
        assertThrows(IllegalArgumentException.class, () -> AddressFilters.valueOf("private"));
    }

    @Test
    void refusal_describesTheAddress() throws Exception {
        AddressRefusedException e =
                new AddressRefusedException(
                        "localhost", new InetSocketAddress(InetAddress.getByName("::1"), 8080));
        assertEquals(
                "The address [0:0:0:0:0:0:0:1]:8080 of localhost is refused by the address filter"
                        + " of the client",
                e.getMessage());
        assertEquals(8080, e.getAddress().getPort());
        assertTrue(
                new AddressRefusedException(
                                "example",
                                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 80))
                        .getMessage()
                        .startsWith("The address 127.0.0.1:80 of example is refused"));
    }
}
