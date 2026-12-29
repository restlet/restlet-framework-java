/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpClientHelper;
import org.restlet.engine.connector.HttpServerHelper;
import org.restlet.representation.OutputRepresentation;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;

/**
 * Writes response entities through the Jetty server connector, whose response stream fails any
 * flush or close once closed.
 */
class JettyServerCallTestCase {

    /** The log records of the server, from the FINE level. */
    private final List<LogRecord> records = new CopyOnWriteArrayList<>();

    /** Collects the log records of the server. */
    private final Handler recorder =
            new Handler() {
                @Override
                public void close() {}

                @Override
                public void flush() {}

                @Override
                public void publish(LogRecord record) {
                    records.add(record);
                }
            };

    /** The logger of the server. */
    private Logger logger;

    /** The previous level of the logger of the server. */
    private Level previousLevel;

    /** The entity to send in the next response. */
    private volatile Representation entity;

    /** The client address of the last request, as seen by the server. */
    private volatile String clientAddress;

    /** The server address of the last request, as seen by the server. */
    private volatile String serverAddress;

    /** Counted down once the next response is sent and logged. */
    private volatile CountDownLatch sent;

    /** The tested server. */
    private Server server;

    @BeforeEach
    void startServer() throws Exception {
        Engine.clearThreadLocalVariables();
        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpServerHelper(null));
        Engine.getInstance().getRegisteredClients().add(new HttpClientHelper(null));

        Restlet restlet =
                new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        clientAddress = request.getClientInfo().getAddress();
                        serverAddress = response.getServerInfo().getAddress();
                        response.setEntity(entity);
                        // Called by the server adapter after any error is logged
                        response.setOnSent((req, resp) -> sent.countDown());
                    }
                };
        this.server = new Server(new Context(), Protocol.HTTP, 0, restlet);
        this.logger = this.server.getContext().getLogger();
        this.previousLevel = this.logger.getLevel();
        this.logger.setLevel(Level.FINE);
        this.logger.addHandler(this.recorder);
        // The client keeps its connection open: do not wait for it on stop
        this.server.getContext().getParameters().add("shutdown.gracefully", "false");
        this.server.start();
    }

    @AfterEach
    void stopServer() throws Exception {
        try {
            this.server.stop();
        } finally {
            this.logger.removeHandler(this.recorder);
            this.logger.setLevel(this.previousLevel);
            Engine.clearThreadLocalVariables();
            // Back to the default engine, with its discovered plug-ins
            Engine.register();
        }
    }

    /** Sends a GET request and returns the response, once the server has finished with it. */
    private HttpResponse<String> get() throws Exception {
        return get("localhost");
    }

    /**
     * Sends a GET request to the given host and returns the response, once the server has finished
     * with it.
     */
    private HttpResponse<String> get(String host) throws Exception {
        this.sent = new CountDownLatch(1);
        HttpResponse<String> result;
        try (HttpClient client = HttpClient.newHttpClient()) {
            result =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://"
                                                            + host
                                                            + ":"
                                                            + this.server.getEphemeralPort()
                                                            + "/"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
        }
        assertTrue(this.sent.await(10, TimeUnit.SECONDS), "The response was not sent");
        return result;
    }

    /** Asserts that the server logged no exception. */
    private void assertNoException() {
        for (LogRecord record : this.records) {
            assertNull(
                    record.getThrown(),
                    "Unexpected log: " + record.getLevel() + " " + record.getMessage());
        }
    }

    @Test
    void entityClosingTheStream() throws Exception {
        this.entity =
                new OutputRepresentation(MediaType.TEXT_PLAIN) {
                    @Override
                    public void write(OutputStream outputStream) throws IOException {
                        outputStream.write(
                                "closed by the entity".getBytes(StandardCharsets.US_ASCII));
                        outputStream.close();
                    }
                };

        HttpResponse<String> response = get();

        assertEquals(200, response.statusCode());
        assertEquals("closed by the entity", response.body());
        assertNoException();
    }

    @Test
    void entityClosingTheStreamTwice() throws Exception {
        this.entity =
                new OutputRepresentation(MediaType.TEXT_PLAIN) {
                    @Override
                    public void write(OutputStream outputStream) throws IOException {
                        outputStream.write("closed twice".getBytes(StandardCharsets.US_ASCII));
                        outputStream.close();
                        outputStream.flush();
                        outputStream.close();
                    }
                };

        HttpResponse<String> response = get();

        assertEquals(200, response.statusCode());
        assertEquals("closed twice", response.body());
        assertNoException();
    }

    @Test
    void entityLeavingTheStreamOpen() throws Exception {
        this.entity = new StringRepresentation("left open");

        HttpResponse<String> response = get();

        assertEquals(200, response.statusCode());
        assertEquals("left open", response.body());
        assertNoException();
    }

    @Test
    void entityWritingAfterClosingTheStream() throws Exception {
        this.entity =
                new OutputRepresentation(MediaType.TEXT_PLAIN) {
                    @Override
                    public void write(OutputStream outputStream) throws IOException {
                        outputStream.write("written".getBytes(StandardCharsets.US_ASCII));
                        outputStream.close();
                        outputStream.write('!');
                    }
                };

        get();

        // A write after the close still fails
        LogRecord severe =
                this.records.stream()
                        .filter(r -> r.getLevel() == Level.SEVERE)
                        .findFirst()
                        .orElse(null);
        assertNotNull(severe, "The write after the close did not fail");
        assertEquals("An exception occurred writing the response entity", severe.getMessage());
        assertInstanceOf(IOException.class, severe.getThrown());
    }

    /** Skips the test when the server cannot be reached on the IPv6 loopback address. */
    private void assumeIpv6Loopback() {
        try (Socket socket = new Socket()) {
            socket.connect(
                    new InetSocketAddress(
                            InetAddress.getByName("::1"), this.server.getEphemeralPort()),
                    2000);
        } catch (IOException e) {
            assumeTrue(false, "IPv6 loopback unavailable: " + e);
        }
    }

    @Test
    void ipv4Addresses() throws Exception {
        this.entity = new StringRepresentation("ok");

        assertEquals(200, get("127.0.0.1").statusCode());

        assertEquals("127.0.0.1", this.clientAddress);
        assertEquals("127.0.0.1", this.serverAddress);
    }

    @Test
    void ipv6AddressesWithoutBrackets() throws Exception {
        assumeIpv6Loopback();
        this.entity = new StringRepresentation("ok");

        assertEquals(200, get("[::1]").statusCode());

        // The textual form of InetAddress, as given by the other connectors
        String loopback = InetAddress.getByName("::1").getHostAddress();
        assertEquals(loopback, this.clientAddress);
        assertEquals(loopback, this.serverAddress);
        assertTrue(InetAddress.getByName(this.clientAddress).isLoopbackAddress());
    }

    @Test
    void ipv6ServerAddressWithoutBracketsOnTheClient() throws Exception {
        assumeIpv6Loopback();
        this.entity = new StringRepresentation("ok");
        this.sent = new CountDownLatch(1);
        Client client = new Client(new Context(), Protocol.HTTP);
        client.start();

        Response response = null;

        try {
            response =
                    client.handle(
                            new Request(
                                    Method.GET,
                                    "http://[::1]:" + this.server.getEphemeralPort() + "/"));

            assertEquals(200, response.getStatus().getCode());
            assertEquals("::1", response.getServerInfo().getAddress());
            assertTrue(this.sent.await(10, TimeUnit.SECONDS), "The response was not sent");
        } finally {
            if (response != null) {
                response.release();
            }
            client.stop();
        }
    }
}
