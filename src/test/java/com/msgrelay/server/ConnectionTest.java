package com.msgrelay.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * test-plan.md #0: client registration test.
 */
class ConnectionTest {

    @Test
    @Timeout(5)
    void register_newClientId_registersLogicalClient() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));

            try (Socket clientSocket = connectAndRegister(serverSocket, registration, 1, "clientA")) {
                LogicalClient client = registration.get("clientA");
                assertNotNull(client);
                assertTrue(client.connection().isPresent());
            }
        }
    }

    @Test
    @Timeout(5)
    void register_sameClientIdReconnectsAfterDisconnect_reattachesSameLogicalClient() throws IOException, InterruptedException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));

            Socket clientSocket1 = connectAndRegister(serverSocket, registration, 1, "clientA");
            LogicalClient first = registration.get("clientA");
            assertNotNull(first);
            assertTrue(first.connection().isPresent());

            // clientA goes offline
            clientSocket1.close();
            awaitTrue(() -> first.connection().isEmpty());

            // clientA reconnects
            try (Socket clientSocket2 = connectAndRegister(serverSocket, registration, 2, "clientA")) {
                LogicalClient second = registration.get("clientA");

                assertSame(first, second, "reconnecting must reattach the same logical client, not create a new one");
                assertTrue(second.connection().isPresent());
            }
        }
    }

    @Test
    @Timeout(5)
    void register_sameClientIdWhileFirstConnectionStillOpen_evictsPreviousConnectionAndRedeliversInFlightMessage() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));

            Socket clientSocket1 = connectAndRegister(serverSocket, registration, 1, "clientA");
            LogicalClient first = registration.get("clientA");
            assertNotNull(first);

            try (Socket sender = connectAndRegister(serverSocket, registration, 2, "clientB")) {
                write(sender, "SEND msg1 clientA hello\n");
                assertEquals("SEND_ACCEPTED msg1", readLine(sender));
                // clientA's first connection receives it but never acks — in flight at eviction time
                assertEquals("DELIVER msg1 clientB hello", readLine(clientSocket1));

                // clientA registers again from a second connection, without ever disconnecting or acking the first
                try (Socket clientSocket2 = connectAndRegister(serverSocket, registration, 3, "clientA")) {
                    LogicalClient second = registration.get("clientA");
                    assertSame(first, second, "re-registration must reuse the same logical client");

                    // the first connection must have been evicted (closed) by the second's registration
                    assertEquals(-1, clientSocket1.getInputStream().read(), "old connection should be closed");

                    // the in-flight, unacked message must be reverted and redelivered to the new connection —
                    // without LogicalClient.attach()'s revertInFlightToPending() call, this would hang/time out
                    assertEquals("DELIVER msg1 clientB hello", readLine(clientSocket2));
                }
            }
            clientSocket1.close();
        }
    }

    @Test
    @Timeout(5)
    void send_duplicateMessageId_isReacceptedWithoutRedeliveryButResendAfterAckIsTreatedAsNew() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));

            try (Socket clientA = connectAndRegister(serverSocket, registration, 1, "clientA");
                 Socket clientB = connectAndRegister(serverSocket, registration, 2, "clientB")) {

                // first send: accepted, delivered, left unacked (DELIVERY_ATTEMPTED)
                write(clientA, "SEND msg1 clientB hello\n");
                assertEquals("SEND_ACCEPTED msg1", readLine(clientA));
                assertEquals("DELIVER msg1 clientA hello", readLine(clientB));

                // same messageId resent while still pending — recognized as a duplicate of the
                // existing entry, re-accepted, but no second entry created and nothing redelivered
                // (the existing entry is already DELIVERY_ATTEMPTED, head-of-line blocked on its ack)
                write(clientA, "SEND msg1 clientB hello\n");
                assertEquals("SEND_ACCEPTED msg1", readLine(clientA));

                // ack the original — the entry is now fully removed from the mailbox
                write(clientB, "DELIVER_ACK msg1\n");

                // same messageId sent again, now that the original was acked and removed — the
                // server has no memory of a removed message, so this is treated as brand-new
                write(clientA, "SEND msg1 clientB hello\n");
                assertEquals("SEND_ACCEPTED msg1", readLine(clientA));
                assertEquals("DELIVER msg1 clientA hello", readLine(clientB));
            }
        }
    }

    @Test
    @Timeout(5)
    void send_toOnlineRecipient_deliversImmediately() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));

            try (Socket clientA = connectAndRegister(serverSocket, registration, 1, "clientA");
                 Socket clientB = connectAndRegister(serverSocket, registration, 2, "clientB")) {

                write(clientA, "SEND msg1 clientB hello\n");

                assertEquals("SEND_ACCEPTED msg1", readLine(clientA));
                assertEquals("DELIVER msg1 clientA hello", readLine(clientB));
            }
        }
    }

    private static Socket connectAndRegister(
            ServerSocket serverSocket, Registration registration, int connectionId, String clientId)
            throws IOException {
        Socket clientSocket = new Socket("localhost", serverSocket.getLocalPort());
        Socket acceptedSocket = serverSocket.accept();
        new Connection(connectionId, acceptedSocket, registration).start();

        clientSocket.setSoTimeout(2000);
        write(clientSocket, "REGISTER " + clientId + "\n");
        assertEquals("REGISTERED " + clientId, readLine(clientSocket));
        return clientSocket;
    }

    private static void write(Socket socket, String text) throws IOException {
        OutputStreamWriter out = new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8);
        out.write(text);
        out.flush();
    }

    // One BufferedReader per socket, reused across calls: a fresh BufferedReader per
    // call can buffer more than one line in a single underlying read(), and the extra
    // line is lost when that reader goes out of scope — see ConnectionDeliveryAckTest.
    private static final Map<Socket, BufferedReader> READERS = new HashMap<>();

    private static String readLine(Socket socket) throws IOException {
        BufferedReader in = READERS.get(socket);
        if (in == null) {
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            READERS.put(socket, in);
        }
        return in.readLine();
    }

    private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("condition not met within timeout");
            }
            Thread.sleep(10);
        }
    }
}
