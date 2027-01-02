/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.websocket.internal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.Test;

/**
 * Checks what a "wss" connection reports when the server does not complete a TLS handshake (#1980).
 */
class NettyWebSocketConnectorNotTlsTestCase {

    @Test
    void answerThatIsNotTls_isReportedWithoutItsBytes() throws Exception {
        IOException failure = failure("HTTP/1.1 400 Bad Request\r\n\r\n");

        SSLException cause = assertInstanceOf(SSLException.class, failure.getCause());
        assertTrue(cause.getMessage().startsWith("Not a TLS record"), failure.toString());
        assertTrue(failure.getMessage().contains(cause.getMessage()), failure.toString());
        // Netty's own message is the bytes received, in hex. No exception of the chain has them.
        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace, true));
        assertFalse(trace.toString().contains("485454502f"), trace.toString());
    }

    @Test
    void connectionClosedDuringTheHandshake_isNotReportedAsNotTls() throws Exception {
        IOException failure = failure("");

        assertFalse(failure.toString().contains("Not a TLS record"), failure.toString());
        assertFalse(failure.toString().contains("timed out"), failure.toString());
    }

    /** Connects to a server that reads the first TLS record, sends an answer and closes. */
    private static IOException failure(String answer) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                NettyWebSocketConnector connector =
                        new NettyWebSocketConnector(
                                null,
                                null,
                                10000,
                                0,
                                65536,
                                65536,
                                false,
                                true,
                                null,
                                Logger.getLogger(
                                        NettyWebSocketConnectorNotTlsTestCase.class.getName()))) {
            Thread.ofVirtual().start(() -> answer(listener, answer));
            URI uri =
                    URI.create(
                            "wss://"
                                    + listener.getInetAddress().getHostAddress()
                                    + ":"
                                    + listener.getLocalPort()
                                    + "/");
            return assertThrows(
                    IOException.class, () -> connector.connect(uri, List.of(), Map.of()));
        }
    }

    private static void answer(ServerSocket listener, String answer) {
        try (Socket socket = listener.accept()) {
            InputStream in = socket.getInputStream();
            byte[] header = in.readNBytes(5);
            in.readNBytes(((header[3] & 0xff) << 8) | (header[4] & 0xff));
            socket.getOutputStream().write(answer.getBytes(StandardCharsets.US_ASCII));
        } catch (IOException e) {
            // The test fails on the client's side.
        }
    }
}
