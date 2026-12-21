/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.connector;

import java.io.Serial;
import java.net.ConnectException;
import java.net.InetSocketAddress;

/**
 * Thrown by a client connector when the address filter refuses the address of a connection, which
 * is then not opened. The call fails with a {@link
 * org.restlet.data.Status#CONNECTOR_ERROR_CONNECTION} status holding this exception.
 *
 * @see AddressFilters
 */
public class AddressRefusedException extends ConnectException {

    @Serial private static final long serialVersionUID = 1L;

    /** The refused address. */
    private final transient InetSocketAddress address;

    /**
     * Constructor.
     *
     * @param host The host name, as requested.
     * @param address The refused address.
     */
    public AddressRefusedException(String host, InetSocketAddress address) {
        super(
                "The address "
                        + format(address)
                        + " of "
                        + host
                        + " is refused by the address filter of the client");
        this.address = address;
    }

    /**
     * Formats an address without its host name.
     *
     * @param address The address.
     * @return The formatted address.
     */
    private static String format(InetSocketAddress address) {
        if ((address == null) || address.isUnresolved()) {
            return String.valueOf(address);
        }
        String ip = address.getAddress().getHostAddress();
        return (ip.indexOf(':') >= 0)
                ? "[" + ip + "]:" + address.getPort()
                : ip + ":" + address.getPort();
    }

    /**
     * Returns the refused address.
     *
     * @return The refused address.
     */
    public InetSocketAddress getAddress() {
        return address;
    }
}
