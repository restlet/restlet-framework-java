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
     * <p>The message names the host but not the refused address, so that a caller passing it on,
     * such as to the subscriber that supplied a webhook URL, doesn't tell which internal address a
     * name resolves to; {@link #getAddress()} gives it.
     *
     * @param host The host name, as requested.
     * @param address The refused address.
     */
    public AddressRefusedException(String host, InetSocketAddress address) {
        super("The address of " + host + " is refused by the address filter of the client");
        this.address = address;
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
