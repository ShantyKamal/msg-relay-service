package com.msgrelay.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Exercises RelayServer itself (every other test in this package bypasses it, testing
 * Connection/Mailbox/Registration directly) — the accept loop's capacity rejection and
 * a real end-to-end shutdown(), req 11 and req 16 respectively.
 */
class RelayServerTest {

    @Test
    @Timeout(5)
    void acceptLoop_overActiveConnectionsCap_rejectsExtraConnectionWithServerFull() throws Exception {
        // connectionMemoryBudgetBytes=2, threadStackBytes=1 -> maxActiveConnections() == 1
        RelayConfig config = new RelayConfig(0, 10, 2, 1, 100, 4096, 300, 2000, 5000);
        RelayServer server = new RelayServer(0, config);
        runInBackground(server);

        try {
            int port = awaitBoundPort(server);

            try (Socket first = connect(port)) {
                write(first, "REGISTER clientA\n");
                assertEquals("REGISTERED clientA", readLine(first));

                try (Socket second = connect(port)) {
                    assertEquals(
                            "ERROR SERVER_FULL Server is at its active connections limit: 1",
                            readLine(second));
                }
            }
        } finally {
            server.shutdown();
        }
    }

    @Test
    @Timeout(5)
    void shutdown_withLiveConnection_sendsNoticeThenClosesConnection() throws Exception {
        RelayServer server = new RelayServer(0, new RelayConfig());
        runInBackground(server);

        int port = awaitBoundPort(server);
        try (Socket client = connect(port)) {
            write(client, "REGISTER clientA\n");
            assertEquals("REGISTERED clientA", readLine(client));

            server.shutdown();

            assertEquals("ERROR SERVER_SHUTDOWN Server is shutting down", readLine(client));
            assertEquals(-1, client.getInputStream().read(), "connection should be closed after shutdown");
        }
    }

    private static void runInBackground(RelayServer server) {
        Thread serverThread = new Thread(() -> {
            try {
                server.start();
            } catch (IOException ignored) {
                // expected once shutdown() closes the listening socket out from under accept()
            }
        }, "test-relay-server");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private static int awaitBoundPort(RelayServer server) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        int port;
        while ((port = server.boundPort()) == 0) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("server did not bind a port in time");
            }
            Thread.sleep(10);
        }
        return port;
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket("localhost", port);
        socket.setSoTimeout(2000);
        return socket;
    }

    private static void write(Socket socket, String text) throws IOException {
        OutputStreamWriter out = new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8);
        out.write(text);
        out.flush();
    }

    private static String readLine(Socket socket) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        return in.readLine();
    }
}
