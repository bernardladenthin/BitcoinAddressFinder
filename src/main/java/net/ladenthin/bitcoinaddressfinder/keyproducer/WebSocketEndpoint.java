// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.keyproducer;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import lombok.ToString;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One embedded WebSocket server, usable in both directions.
 *
 * <p>Extracted so incoming secrets and outgoing results can share a single server on a single port.
 * That is what makes a browser page a complete user interface with one connection: it feeds ranges in
 * and watches the outcome come back, without a second endpoint to configure.
 *
 * <p>The binding type {@link WebSocket} deliberately does not appear in this class's public API.
 * Callers register a handler for inbound messages and a greeting for new connections; nothing above
 * has to know which library moves the bytes.
 */
@ToString
public class WebSocketEndpoint {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebSocketEndpoint.class);

    /**
     * How long {@link #start()} waits for the server to report whether it is listening. Binding is
     * immediate; the bound only keeps a server that never reports (stopped before its selector thread
     * ran) from blocking the start forever.
     */
    private static final long START_TIMEOUT_MILLIS = 10_000L;

    /** Receives binary messages arriving from a connected client. */
    @FunctionalInterface
    public interface MessageHandler {

        /**
         * Called for every binary message.
         *
         * @param message the message payload
         */
        void onBinaryMessage(byte[] message);
    }

    private final int port;

    @ToString.Exclude
    private @Nullable WebSocketServer webSocketServer;

    @ToString.Exclude
    private @Nullable MessageHandler messageHandler;

    /** Set by {@link #stop()}; a message sent after it reaches no client. */
    private volatile boolean stopped;

    /** Set by the first message after {@link #stop()}, so that message is logged once and not per batch. */
    @ToString.Exclude
    private final AtomicBoolean broadcastAfterStopReported = new AtomicBoolean();

    /**
     * Set after the server started (the result broadcaster is built after the key producer) and read in
     * {@code onOpen} on Java-WebSocket's worker thread, so the write needs a happens-before edge to the
     * read: with a plain field a client could, under the memory model, never see the greeting.
     */
    @ToString.Exclude
    private final AtomicReference<@Nullable Supplier<@Nullable String>> greetingSupplier = new AtomicReference<>();

    /**
     * Creates an endpoint bound to the given port. The server is not started here.
     *
     * @param port the TCP port to serve on
     */
    public WebSocketEndpoint(int port) {
        this.port = port;
    }

    /**
     * Registers the handler for inbound binary messages.
     *
     * @param messageHandler the handler, replacing any previous one
     */
    public void setMessageHandler(MessageHandler messageHandler) {
        this.messageHandler = messageHandler;
    }

    /**
     * Registers a greeting sent to every client right after it connects.
     *
     * <p>A supplier rather than a fixed string because the greeting describes the running
     * configuration, which is only fully known once the producers have been configured — later than
     * the moment this server starts accepting connections. Clients that connect before then simply
     * receive nothing; {@link #greetAll()} catches them up.
     *
     * @param greetingSupplier produces the greeting; it may itself return {@code null} while the
     *                         greeting is not yet known, in which case nothing is sent
     */
    public void setGreetingSupplier(@Nullable Supplier<@Nullable String> greetingSupplier) {
        this.greetingSupplier.set(greetingSupplier);
    }

    /**
     * Sends the current greeting to every connected client.
     *
     * <p>Used once the greeting becomes available, so clients that connected earlier are not left
     * without it.
     */
    public void greetAll() {
        final String greeting = currentGreeting();
        if (greeting != null) {
            broadcast(greeting);
        }
    }

    /**
     * Returns the greeting to send right now.
     *
     * @return the greeting, or {@code null} while none is available
     */
    private @Nullable String currentGreeting() {
        final Supplier<@Nullable String> localSupplier = greetingSupplier.get();
        if (localSupplier == null) {
            return null;
        }
        final String greeting = localSupplier.get();
        // An empty greeting is treated as absent: a client must never have to parse a blank message
        // just because it connected before the configuration was known.
        return greeting == null || greeting.isEmpty() ? null : greeting;
    }

    /**
     * Starts the server on a background thread and waits until it listens. Calling this more than once
     * replaces the server; the intended usage is a single invocation.
     *
     * <p>Java-WebSocket binds on its own selector thread and reports the outcome only through
     * {@code onStart} or {@code onError}; waiting for it here is what makes a port that cannot be bound
     * a start failure, as it is for the socket key producer. Without the wait the start returned
     * normally, and a key producer with {@code timeoutMillis -1} then waited for a secret forever.
     *
     * @throws IllegalStateException if the server cannot listen on the port, does not report within
     *                               {@link #START_TIMEOUT_MILLIS}, or the wait is interrupted
     */
    public void start() {
        final CompletableFuture<Void> started = new CompletableFuture<>();
        final WebSocketServer localServer = new WebSocketServer(new InetSocketAddress(port)) {
            @Override
            public void onOpen(WebSocket conn, ClientHandshake handshake) {
                LOGGER.info("WebSocket connection opened from: {}", conn.getRemoteSocketAddress());
                final String greeting = currentGreeting();
                if (greeting != null) {
                    conn.send(greeting);
                }
            }

            @Override
            public void onClose(WebSocket conn, int code, String reason, boolean remote) {
                LOGGER.info("WebSocket closed: {}", conn.getRemoteSocketAddress());
            }

            @Override
            public void onMessage(WebSocket conn, ByteBuffer message) {
                final MessageHandler localHandler = messageHandler;
                if (localHandler == null) {
                    return;
                }
                final byte[] payload = new byte[message.remaining()];
                message.get(payload);
                localHandler.onBinaryMessage(payload);
            }

            @Override
            public void onError(@Nullable WebSocket conn, Exception ex) {
                LOGGER.error("WebSocket error", ex);
                if (conn == null) {
                    // A server-level error, e.g. the port could not be bound. Once the server started,
                    // the future is already complete and this completion has no effect.
                    started.completeExceptionally(ex);
                }
            }

            @Override
            public void onStart() {
                LOGGER.info("WebSocket server started on port: {}", getPort());
                started.complete(null);
            }

            @Override
            public void onMessage(WebSocket ws, String string) {
                LOGGER.info("onMessage: {}", string);
            }
        };
        webSocketServer = localServer;

        // WebSocketServer.start() only starts the server's own selector thread and returns, so it needs
        // no executor of ours -- the one it used to be submitted to left a non-daemon worker thread
        // behind that kept the JVM alive after stop().
        localServer.start();
        awaitListening(localServer, started);
    }

    /**
     * Waits until the server reported that it listens, and fails the start otherwise.
     *
     * @param localServer the server just started
     * @param started     completed by {@code onStart}, completed exceptionally by a server-level error
     * @throws IllegalStateException if the server does not listen
     */
    private void awaitListening(WebSocketServer localServer, Future<Void> started) {
        try {
            started.get(START_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            final Throwable cause = e.getCause() != null ? e.getCause() : e;
            stopServer(localServer);
            throw new IllegalStateException(
                    "The WebSocket key producer cannot listen on port " + port + ": " + cause.getMessage(), cause);
        } catch (TimeoutException e) {
            stopServer(localServer);
            throw new IllegalStateException(
                    "The WebSocket key producer did not start listening on port " + port + " within "
                            + START_TIMEOUT_MILLIS + " ms.",
                    e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopServer(localServer);
            throw new IllegalStateException(
                    "Interrupted while the WebSocket key producer was starting on port " + port + ".", e);
        }
    }

    /**
     * Stops a server, keeping the interrupt flag if the stop is interrupted.
     *
     * @param localServer the server to stop
     */
    private static void stopServer(WebSocketServer localServer) {
        try {
            localServer.stop();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Sends a text message to every connected client.
     *
     * <p>Never throws: this is called from the consumer's worker threads, where a transport failure
     * must not disturb the scan.
     *
     * @param message the message to send
     */
    public void broadcast(String message) {
        if (stopped) {
            if (broadcastAfterStopReported.compareAndSet(false, true)) {
                LOGGER.warn(
                        "The WebSocket server on port {} is already stopped; messages sent from now on reach no"
                                + " client.",
                        port);
            }
            return;
        }
        final WebSocketServer localServer = webSocketServer;
        if (localServer == null) {
            return;
        }
        try {
            localServer.broadcast(message);
        } catch (RuntimeException e) {
            LOGGER.warn("Broadcast failed; continuing.", e);
        }
    }

    /** Stops the server, if it was started. */
    public void stop() {
        stopped = true;
        final WebSocketServer localServer = webSocketServer;
        if (localServer != null) {
            stopServer(localServer);
        }
    }
}
