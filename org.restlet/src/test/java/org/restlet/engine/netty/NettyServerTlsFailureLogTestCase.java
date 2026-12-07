/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.netty;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.engine.Engine;
import org.restlet.engine.connector.HttpsServerHelper;

/**
 * Checks that a TLS failure on an HTTPS server is a client error, logged at FINE at most: a plain
 * HTTP request sent to the TLS port, whose bytes Netty puts in the message of its exception, and a
 * handshake the client abandons (#1809).
 */
class NettyServerTlsFailureLogTestCase {

    private static final String SECRET = "Bearer s3cr3t-t0k3n";

    private final Logger logger = Logger.getLogger(getClass().getName());

    private final List<LogRecord> records = new CopyOnWriteArrayList<>();

    private final Handler capture =
            new Handler() {
                @Override
                public void publish(LogRecord record) {
                    records.add(record);
                }

                @Override
                public void flush() {}

                @Override
                public void close() {}
            };

    @TempDir Path tempDir;

    private Server server;

    @BeforeEach
    void startServer() throws Exception {
        Path keyStore = tempDir.resolve("server.p12");
        Process keytool =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "keytool")
                                        .toString(),
                                "-genkeypair",
                                "-alias",
                                "restlet",
                                "-keyalg",
                                "EC",
                                "-groupname",
                                "secp256r1",
                                "-dname",
                                "CN=localhost",
                                "-validity",
                                "1",
                                "-storetype",
                                "PKCS12",
                                "-keystore",
                                keyStore.toString(),
                                "-storepass",
                                "changeit")
                        .redirectErrorStream(true)
                        .start();
        keytool.getInputStream().readAllBytes();
        assertTrue(keytool.waitFor(30, TimeUnit.SECONDS) && keytool.exitValue() == 0);
        assertTrue(Files.exists(keyStore));

        Engine.register(false);
        Engine.getInstance().getRegisteredServers().add(new HttpsServerHelper(null));
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);

        Context context = new Context();
        context.setLogger(logger);
        context.getParameters().add("keyStorePath", keyStore.toString());
        context.getParameters().add("keyStoreType", "PKCS12");
        context.getParameters().add("keyStorePassword", "changeit");
        context.getParameters().add("keyPassword", "changeit");
        server =
                new Server(
                        context,
                        Protocol.HTTPS,
                        0,
                        new Restlet() {
                            @Override
                            public void handle(Request request, Response response) {
                                response.setEntity("ok", MediaType.TEXT_PLAIN);
                            }
                        });
        server.start();
        // Only what the failures log is of interest, not the start of the server.
        records.clear();
    }

    @AfterEach
    void stopServer() throws Exception {
        logger.removeHandler(capture);
        if (server != null) {
            server.stop();
        }
        Engine.clearThreadLocalVariables();
    }

    @Test
    void logsAPlainHttpRequestToATlsPortAtFineWithoutItsBytes() throws Exception {
        try (Socket socket = new Socket("localhost", server.getActualPort())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream()
                    .write(
                            ("GET /greeting HTTP/1.1\r\nHost: localhost\r\nAuthorization: "
                                            + SECRET
                                            + "\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            // The server closes the connection once it has seen the bytes are not a TLS record.
            while (socket.getInputStream().read() != -1) {
                // drain
            }
        } catch (IOException e) {
            // A reset is as good as a clean close.
        }

        awaitRecord("Not a TLS record");

        assertNothingAboveFine();
        String all = describeAll();
        assertFalse(all.contains(SECRET), all);
        assertFalse(all.contains(hex(SECRET)), all);
        assertFalse(all.contains("greeting"), all);
        assertFalse(all.contains(hex("GET /greeting")), all);
    }

    @Test
    void logsAHandshakeTheClientAbandonsAtFine() throws Exception {
        try {
            // The default trust store does not hold the self-signed certificate of the server.
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            try (SSLSocket socket =
                    (SSLSocket) factory.createSocket("localhost", server.getActualPort())) {
                socket.setSoTimeout(5000);
                socket.startHandshake();
            }
        } catch (IOException expected) {
            // The client refuses the certificate.
        }

        awaitRecord("TLS handshake with");

        assertNothingAboveFine();
    }

    private void awaitRecord(String startOfMessage) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (records.stream().anyMatch(r -> format(r).startsWith(startOfMessage))) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError(
                "No log record starting with \"" + startOfMessage + "\", got: " + describeAll());
    }

    private void assertNothingAboveFine() {
        for (LogRecord record : records) {
            assertTrue(
                    record.getLevel().intValue() <= Level.FINE.intValue(),
                    "Unexpected " + record.getLevel() + " record: " + format(record));
        }
    }

    private String describeAll() {
        StringBuilder all = new StringBuilder();
        for (LogRecord record : records) {
            all.append(record.getLevel()).append(' ').append(format(record));
            Throwable thrown = record.getThrown();
            if (thrown != null) {
                all.append(" | ").append(thrown).append(" | ").append(thrown.getCause());
            }
            all.append('\n');
        }
        return all.toString();
    }

    private static String format(LogRecord record) {
        return record.getParameters() == null
                ? record.getMessage()
                : MessageFormat.format(record.getMessage(), record.getParameters());
    }

    private static String hex(String text) {
        StringBuilder out = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.US_ASCII)) {
            out.append(String.format("%02x", b));
        }
        return out.toString();
    }
}
