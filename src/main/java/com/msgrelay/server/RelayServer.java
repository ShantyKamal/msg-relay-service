package com.msgrelay.server;

import com.msgrelay.protocol.ErrorFrame;
import com.msgrelay.protocol.FrameCodec;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Represents the entrance door to the Relay Server. It listens for new client connections and spawns a new Connection
 * object and completely hands off handling of the accepted client's traffic, and goes straight back to listening.
 */
public final class RelayServer {

    private final int port;
    private final RelayConfig config;
    private final Registration registration;
    private final AtomicInteger connectionIdCounter = new AtomicInteger();
    private final AtomicInteger activeConnections = new AtomicInteger();
    private final Map<Integer, Connection> liveConnections = new ConcurrentHashMap<>();
    private final ScheduledExecutorService ackTimeoutSchedulerForAllConnections = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ack-timeout-scheduler");
        t.setDaemon(true);
        return t;
    });
    private volatile ServerSocket serverSocket;

    public RelayServer(RelayConfig config) {
        this(config.port(), config);
    }

    public RelayServer(int port, RelayConfig config) {
        this.port = port;
        this.config = config;
        this.registration = new Registration(config);
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket(port);
        System.out.println("\nRelay Server is up, listening for connections on port " + port + "...");
        acceptLoop();
    }

    /**
     * Test-only: the actual bound port once start() has set up the listening socket on
     * another thread (start() blocks in the accept loop), 0 before that. Lets a test
     * start the server with port 0 (OS-assigned, avoids port collisions) and still
     * learn which port to connect to.
     */
    int boundPort() {
        ServerSocket socket = serverSocket;
        return socket == null ? 0 : socket.getLocalPort();
    }

    public void shutdown() {
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // nothing to act on; we're shutting down regardless
            }
        }
        for (Connection connection : liveConnections.values()) {
            connection.shutdownWithNotice();
        }
        awaitDrain(config.shutdownGracePeriodMillis());
        ackTimeoutSchedulerForAllConnections.shutdownNow();
    }

    /**
     * Bounded wait for SERVER_SHUTDOWN notices to actually flush and connections to
     * close (each closed Connection removes itself from liveConnections via onClose).
     * Bounded, not indefinite: a slow or stuck client's TCP receive window must never
     * be allowed to hang process exit. Whatever hasn't drained by the deadline is left
     * for the socket close in the caller (or the OS, on process exit) to tear down.
     */
    private void awaitDrain(long graceMillis) {
        long deadline = System.currentTimeMillis() + graceMillis;
        while (!liveConnections.isEmpty() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                if (activeConnections.incrementAndGet() > config.maxActiveConnections()) {
                    activeConnections.decrementAndGet();
                    rejectServerFull(socket);
                    continue;
                }
                // Relies on the OS's own TCP keepalive probing (not an app-level heartbeat)
                // to eventually notice a peer that vanished without a clean FIN (slow but better than nothing, didn't want to implement heartbeats)
                socket.setKeepAlive(true);
                int id = connectionIdCounter.incrementAndGet();
                Connection connection = new Connection(id, socket, registration, config.outboundQueueCapacity(),
                        config.maxFrameLineChars(), config.maxPayloadChars(), ackTimeoutSchedulerForAllConnections,
                        config.deliveryAckTimeoutMillis(), () -> {
                            activeConnections.decrementAndGet();
                            liveConnections.remove(id);
                        });
                liveConnections.put(id, connection);
                connection.start();
            } catch (IOException e) {
                if (serverSocket.isClosed()) {
                    break;
                }
                System.err.println("Accepting new socket connection failed: " + e.getMessage());
            }
        }
    }

    /** Over the active-connections cap: reject immediately, no reader/writer threads, never registered. */
    private void rejectServerFull(Socket socket) {
        try (socket) {
            PrintWriter out = new PrintWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), false);
            out.print(FrameCodec.encode(new ErrorFrame("SERVER_FULL", "Server is at its active connections limit: " + config.maxActiveConnections())));
            out.print('\n');
            out.flush();
        } catch (IOException e) {
            System.err.println("Rejecting over-capacity connection failed: " + e.getMessage());
        }
    }
}
