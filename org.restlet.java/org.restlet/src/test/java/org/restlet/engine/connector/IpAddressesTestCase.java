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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.representation.StringRepresentation;

/**
 * Tests the IP addresses given by the internal HTTP connectors: the client
 * address on the server and the server address on the client are given without
 * brackets for an IPv6 address (#1949).
 */
class IpAddressesTestCase {

	/** The client address of the last request, as seen by the server. */
	private volatile String clientAddress;

	private Server server;

	@BeforeEach
	void setUp() throws Exception {
		Engine.clearThreadLocalVariables();
		Engine.register(false);
		Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
		Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));

		server = new Server(new Context(), Protocol.HTTP, 0, new Restlet() {
			@Override
			public void handle(Request request, Response response) {
				clientAddress = request.getClientInfo().getAddress();
				response.setEntity(new StringRepresentation("ok"));
			}
		});
		server.start();
	}

	@AfterEach
	void tearDown() throws Exception {
		try {
			if (server != null) {
				server.stop();
			}
		} finally {
			Engine.clearThreadLocalVariables();
			// Back to the default engine, with its discovered plug-ins
			Engine.register();
		}
	}

	/** Skips the test when the server cannot be reached on the IPv6 loopback address. */
	private void assumeIpv6Loopback() {
		try (Socket socket = new Socket()) {
			socket.connect(new InetSocketAddress(InetAddress.getByName("::1"),
					server.getEphemeralPort()), 2000);
		} catch (IOException e) {
			assumeTrue(false, "IPv6 loopback unavailable: " + e);
		}
	}

	/** Sends a GET request to the given host and returns the response. */
	private Response get(String host) throws Exception {
		Client client = new Client(new Context(), Protocol.HTTP);
		client.start();
		try {
			Response response = client.handle(new Request(Method.GET,
					"http://" + host + ":" + server.getEphemeralPort() + "/"));
			assertEquals(200, response.getStatus().getCode());
			response.getEntity().exhaust();
			return response;
		} finally {
			client.stop();
		}
	}

	@Test
	void ipv4Addresses() throws Exception {
		Response response = get("127.0.0.1");

		assertEquals("127.0.0.1", response.getServerInfo().getAddress());
		assertEquals("127.0.0.1", clientAddress);
	}

	@Test
	void ipv6AddressesWithoutBrackets() throws Exception {
		assumeIpv6Loopback();

		Response response = get("[::1]");

		assertEquals("::1", response.getServerInfo().getAddress());
		String loopback = InetAddress.getByName("::1").getHostAddress();
		assertEquals(loopback, clientAddress);
	}
}
