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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * test-plan.md #2/#3 plus DELIVER_ACK-triggered redelivery: the "msg ack test" category.
 */
class ConnectionDeliveryAckTest {

    @Test
    @Timeout(5)
    void deliverAck_forHeadMessage_triggersNextQueuedDelivery() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));

            try (Socket clientA = connectAndRegister(serverSocket, registration, 1, "clientA");
                 Socket clientB = connectAndRegister(serverSocket, registration, 2, "clientB")) {

                write(clientA, "SEND msg1 clientB hello\n");
                assertEquals("SEND_ACCEPTED msg1", readLine(clientA));
                assertEquals("DELIVER msg1 clientA hello", readLine(clientB));

                // msg2 is accepted but head-of-line blocked behind msg1 (still DELIVERY_ATTEMPTED)
                write(clientA, "SEND msg2 clientB world\n");
                assertEquals("SEND_ACCEPTED msg2", readLine(clientA));

                write(clientB, "DELIVER_ACK msg1\n");
                assertEquals("DELIVER msg2 clientA world", readLine(clientB));
            }
        }
    }

    // TODO: deliverAck_forUnknownOrAlreadyAckedMessageId_isSilentlyIgnored
    // @Test
    // @Timeout(5)
    // void deliverAck_forUnknownMessageId_isSilentlyIgnored() throws IOException {
    //     // Ack a messageId that was never sent (or already acked and removed). Assert no
    //     // reply is sent and no exception/state corruption occurs — per assumptions.md's
    //     // "Stale/repeated DELIVER_ACK handling" decision.
    // }

    @Test
    @Timeout(5)
    void register_recipientOfflineWithQueuedMessage_deliversOnReconnect() throws IOException, InterruptedException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));

            try (Socket clientA = connectAndRegister(serverSocket, registration, 1, "clientA")) {
                Socket clientB1 = connectAndRegister(serverSocket, registration, 2, "clientB");
                LogicalClient recipient = registration.get("clientB");
                clientB1.close();
                awaitTrue(() -> recipient.connection().isEmpty());

                write(clientA, "SEND msg1 clientB hello\n");
                assertEquals("SEND_ACCEPTED msg1", readLine(clientA));

                try (Socket clientB2 = connectAndRegister(serverSocket, registration, 3, "clientB")) {
                    assertEquals("DELIVER msg1 clientA hello", readLine(clientB2));
                }
            }
        }
    }

    @Test
    @Timeout(5)
    void register_recipientDisconnectsAfterDeliveryAttemptBeforeAck_redeliversOnReconnect() throws IOException, InterruptedException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));

            try (Socket clientA = connectAndRegister(serverSocket, registration, 1, "clientA")) {
                Socket clientB1 = connectAndRegister(serverSocket, registration, 2, "clientB");
                LogicalClient recipient = registration.get("clientB");

                write(clientA, "SEND msg1 clientB hello\n");
                assertEquals("SEND_ACCEPTED msg1", readLine(clientA));
                assertEquals("DELIVER msg1 clientA hello", readLine(clientB1));

                // clientB disconnects before acking — entry reverts to ACCEPTED immediately
                // (detach(), not a lazy revert deferred until the next reconnect)
                clientB1.close();
                awaitTrue(() -> recipient.connection().isEmpty());

                try (Socket clientB2 = connectAndRegister(serverSocket, registration, 3, "clientB")) {
                    assertEquals("DELIVER msg1 clientA hello", readLine(clientB2));
                }
            }
        }
    }

    @Test
    @Timeout(5)
    void deliverAck_notReceivedWithinTimeout_redeliversToStillConnectedRecipient() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));
            ScheduledExecutorService ackTimeoutScheduler = Executors.newSingleThreadScheduledExecutor();
            try {
                try (Socket clientA = connectAndRegister(serverSocket, registration, 1, "clientA");
                     Socket clientB = connectAndRegister(
                             serverSocket, registration, 2, "clientB", ackTimeoutScheduler, 200)) {

                    write(clientA, "SEND msg1 clientB hello\n");
                    assertEquals("SEND_ACCEPTED msg1", readLine(clientA));
                    assertEquals("DELIVER msg1 clientA hello", readLine(clientB));

                    // clientB never acks; it's still connected, so after the 200ms ack
                    // timeout the server reverts msg1 to ACCEPTED and retries delivery
                    // on this same connection, without clientB ever disconnecting
                    assertEquals("DELIVER msg1 clientA hello", readLine(clientB));
                }
            } finally {
                ackTimeoutScheduler.shutdownNow();
            }
        }
    }

    private static Socket connectAndRegister(
            ServerSocket serverSocket, Registration registration, int connectionId, String clientId)
            throws IOException {
        return connectAndRegister(serverSocket, registration, connectionId, clientId, null, 0);
    }

    private static Socket connectAndRegister(
            ServerSocket serverSocket, Registration registration, int connectionId, String clientId,
            ScheduledExecutorService ackTimeoutScheduler, long ackTimeoutMillis)
            throws IOException {
        Socket clientSocket = new Socket("localhost", serverSocket.getLocalPort());
        Socket acceptedSocket = serverSocket.accept();
        new Connection(connectionId, acceptedSocket, registration, 100, 4096, 300,
                ackTimeoutScheduler, ackTimeoutMillis, () -> { }).start();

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
    // call can buffer more than one line in a single underlying read() (e.g. REGISTERED
    // immediately followed by a queued DELIVER land in the same TCP segment), and the
    // extra line is lost when that reader goes out of scope — the next call blocks on
    // an empty stream until SO_TIMEOUT fires.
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
