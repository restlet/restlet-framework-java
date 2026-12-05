/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.grpc;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Relays TCP connections to a local port, so that a test can sever them as a lost network would,
 * without either peer closing them. New connections are accepted until it is closed.
 */
final class TcpRelay implements AutoCloseable {
    private final ServerSocket listener;
    private final int target;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();

    TcpRelay(int target) throws IOException {
        this.target = target;
        listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().name("test-relay-accept").start(this::accept);
    }

    /** Returns the local port to connect to instead of the target. */
    int getPort() {
        return listener.getLocalPort();
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                Socket inbound = listener.accept();
                Socket outbound;
                try {
                    outbound = new Socket(InetAddress.getLoopbackAddress(), target);
                } catch (IOException _) {
                    // The target refused the connection: the relayed one is closed too.
                    close(inbound);
                    continue;
                }
                sockets.add(inbound);
                sockets.add(outbound);
                pump(inbound, outbound);
                pump(outbound, inbound);
            } catch (IOException _) {
                // Closed: the loop ends.
            }
        }
    }

    private void pump(Socket from, Socket to) {
        Thread.ofVirtual()
                .name("test-relay-pump")
                .start(
                        () -> {
                            try {
                                from.getInputStream().transferTo(to.getOutputStream());
                            } catch (IOException _) {
                                // Severed.
                            } finally {
                                close(from);
                                close(to);
                            }
                        });
    }

    /** Resets every relayed connection at once, in both directions. */
    void sever() {
        for (Socket socket : List.copyOf(sockets)) {
            try {
                // An abortive close: the peers get a reset, not an orderly end of stream.
                socket.setSoLinger(true, 0);
            } catch (IOException _) {
                // Already closed.
            }
            close(socket);
        }
    }

    private void close(Socket socket) {
        sockets.remove(socket);
        try {
            socket.close();
        } catch (IOException _) {
            // Already closed.
        }
    }

    @Override
    public void close() throws IOException {
        listener.close();
        sever();
    }
}
