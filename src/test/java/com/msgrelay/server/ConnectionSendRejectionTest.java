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

/**
 * test-plan.md #5: SEND failure cases.
 */
class ConnectionSendRejectionTest {

    @Test
    @Timeout(5)
    void send_whenRecipientMailboxFull_rejectsNewSendAndKeepsAcceptedMessage() throws IOException, InterruptedException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(1));

            try (Socket clientA = connectAndRegister(serverSocket, registration, 1, "clientA")) {
                Socket clientB1 = connectAndRegister(serverSocket, registration, 2, "clientB");
                LogicalClient recipient = registration.get("clientB");
                clientB1.close();
                awaitTrue(() -> recipient.connection().isEmpty());

                write(clientA, "SEND msg1 clientB hello\n");
                assertEquals("SEND_ACCEPTED msg1", readLine(clientA));

                write(clientA, "SEND msg2 clientB world\n");
                assertEquals("SEND_REJECTED msg2 MAILBOX_FULL", readLine(clientA));

                // the already-accepted msg1 must not have been evicted to make room for msg2
                try (Socket clientB2 = connectAndRegister(serverSocket, registration, 3, "clientB")) {
                    assertEquals("DELIVER msg1 clientA hello", readLine(clientB2));
                }
            }
        }
    }

    @Test
    @Timeout(5)
    void send_toUnregisteredRecipient_rejectsWithUnknownRecipient() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));

            try (Socket clientA = connectAndRegister(serverSocket, registration, 1, "clientA")) {
                write(clientA, "SEND msg1 clientGhost hello\n");
                assertEquals("SEND_REJECTED msg1 UNKNOWN_RECIPIENT", readLine(clientA));
            }
        }
    }

    @Test
    @Timeout(5)
    void send_payloadOverMaxLength_rejectsWithPayloadTooLarge() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            Registration registration = new Registration(new RelayConfig(10));

            try (Socket clientA = connectAndRegister(serverSocket, registration, 1, "clientA");
                 Socket clientB = connectAndRegister(serverSocket, registration, 2, "clientB")) {

                // Connection's no-config constructor defaults maxPayloadChars to 300
                String oversizedPayload = "x".repeat(301);
                write(clientA, "SEND msg1 clientB " + oversizedPayload + "\n");
                assertEquals("SEND_REJECTED msg1 PAYLOAD_TOO_LARGE", readLine(clientA));

                // rejected before a mailbox entry is ever created — nothing to deliver
                write(clientA, "SEND msg2 clientB hello\n");
                assertEquals("SEND_ACCEPTED msg2", readLine(clientA));
                assertEquals("DELIVER msg2 clientA hello", readLine(clientB));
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
