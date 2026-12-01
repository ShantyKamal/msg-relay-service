package com.msgrelay.server;

import com.msgrelay.protocol.DeliverAckFrame;
import com.msgrelay.protocol.DeliverFrame;
import com.msgrelay.protocol.ErrorFrame;
import com.msgrelay.protocol.Frame;
import com.msgrelay.protocol.FrameCodec;
import com.msgrelay.protocol.FrameDecodeException;
import com.msgrelay.protocol.RegisterFrame;
import com.msgrelay.protocol.RegisteredFrame;
import com.msgrelay.protocol.SendAcceptedFrame;
import com.msgrelay.protocol.SendFrame;
import com.msgrelay.protocol.SendRejectedFrame;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * One live TCP connection: a reader thread that blocks on readLine() and a writer
 * thread that is the sole owner of the socket's OutputStream.
 */
final class Connection {

    // Mirrors RelayConfig's own defaults; used only by the no-config convenience constructor.
    private static final int DEFAULT_OUTBOUND_QUEUE_CAPACITY = 100;
    private static final int DEFAULT_MAX_FRAME_LINE_CHARS = 4096;
    private static final int DEFAULT_MAX_PAYLOAD_CHARS = 300;

    private final int id;
    private final Socket socket;
    private final Registration registration;
    private final Runnable onClose;
    private final int maxFrameLineChars;
    private final int maxPayloadChars;
    private final BlockingQueue<OutboundItem> outbound;
    private final ScheduledExecutorService ackTimeoutScheduler;
    private final long ackTimeoutMillis;

    private Thread readerThread;
    private Thread writerThread;
    private volatile boolean closed = false;
    private volatile LogicalClient logicalClient;

    Connection(int id, Socket socket, Registration registration) {
        this(id, socket, registration, DEFAULT_OUTBOUND_QUEUE_CAPACITY, DEFAULT_MAX_FRAME_LINE_CHARS,
                DEFAULT_MAX_PAYLOAD_CHARS, null, 0, () -> { });
    }

    /**
     * onClose: invoked exactly once, when this connection actually closes (e.g. to
     * decrement an active-connections counter).
     */
    Connection(int id, Socket socket, Registration registration, int outboundQueueCapacity, int maxFrameLineChars,
            int maxPayloadChars, ScheduledExecutorService ackTimeoutScheduler, long ackTimeoutMillis,
            Runnable onClose) {
        this.id = id;
        this.socket = socket;
        this.registration = registration;
        this.maxFrameLineChars = maxFrameLineChars;
        this.maxPayloadChars = maxPayloadChars;
        this.outbound = new LinkedBlockingQueue<>(outboundQueueCapacity);
        this.ackTimeoutScheduler = ackTimeoutScheduler;
        this.ackTimeoutMillis = ackTimeoutMillis;
        this.onClose = onClose;
    }

    void start() {
        readerThread = new Thread(this::readLoop, "reader-" + id);
        writerThread = new Thread(this::writeLoop, "writer-" + id);
        readerThread.setDaemon(true);
        writerThread.setDaemon(true);
        readerThread.start();
        writerThread.start();
    }

    private void readLoop() {
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = readBoundedLine(in)) != null) {
                handleLine(line);
            }
        } catch (IOException e) {
            if (!closed) {
                System.err.println("Connection " + id + " read error: " + e.getMessage());
            }
        } finally {
            close();
        }
    }


    private String readBoundedLine(BufferedReader in) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                if (line.length() > 0 && line.charAt(line.length() - 1) == '\r') {
                    line.setLength(line.length() - 1);
                }
                return line.toString();
            }
            if (line.length() >= maxFrameLineChars) {
                reply(new ErrorFrame("FRAME_TOO_LARGE", "line exceeded " + maxFrameLineChars + " characters without a terminator"));
                outbound.offer(new ClosePill());
                drainUntilClosed(in);
                return null;
            }
            line.append((char) c);
        }
        return line.length() == 0 ? null : line.toString();
    }

    /** Blocks discarding input until the writer thread (draining the queued ClosePill) closes the socket. */
    private void drainUntilClosed(BufferedReader in) {
        try {
            while (in.read() != -1) {
                // discarded — the point is just to keep this thread blocked on real I/O
                // until the socket closes, not to parse anything further from this client.
            }
        } catch (IOException ignored) {
            // expected once the writer thread closes the socket out from under this read
        }
    }

    private void handleLine(String line) {
        Frame frame;
        try {
            frame = FrameCodec.decode(line);
        } catch (FrameDecodeException e) {
            reply(new ErrorFrame("MALFORMED_FRAME", e.getMessage()));
            return;
        }

        if (logicalClient == null) {
            if (frame instanceof RegisterFrame register) {
                handleRegister(register);
            } else {
                reply(new ErrorFrame("PROTOCOL_VIOLATION", "First frame must be REGISTER"));
                outbound.offer(new ClosePill());
            }
            return;
        }

        if (frame instanceof SendFrame send) {
            handleSend(send);
        } else if (frame instanceof DeliverAckFrame ack) {
            handleDeliverAck(ack);
        }
    }

    private void handleDeliverAck(DeliverAckFrame frame) {
        logicalClient.mailbox().acknowledge(frame.messageId());
        deliverNextIfPending(logicalClient);
    }

    private void handleSend(SendFrame frame) {
        if (frame.payload().length() > maxPayloadChars) {
            reply(new SendRejectedFrame(frame.messageId(), "PAYLOAD_TOO_LARGE"));
            return;
        }

        LogicalClient recipient = registration.get(frame.recipientId());
        if (recipient == null) {
            reply(new SendRejectedFrame(frame.messageId(), "UNKNOWN_RECIPIENT"));
            return;
        }

        SendOutcome outcome = recipient.mailbox().trySend(frame.messageId(), logicalClient.clientId(), frame.payload());
        switch (outcome) {
            case ACCEPTED, DUPLICATE -> {
                reply(new SendAcceptedFrame(frame.messageId()));
                recipient.connection().ifPresent(conn -> conn.deliverNextIfPending(recipient));
            }
            case REJECTED_FULL -> reply(new SendRejectedFrame(frame.messageId(), "MAILBOX_FULL"));
        }
    }

    private void handleRegister(RegisterFrame frame) {
        LogicalClient client = registration.getOrCreate(frame.clientId());
        client.attach(this).ifPresent(Connection::evict);
        logicalClient = client;
        reply(new RegisteredFrame(frame.clientId()));
        deliverNextIfPending(client);
    }

    /** Pushes the mailbox's next eligible message, if any, to this just-(re)attached connection. */
    private void deliverNextIfPending(LogicalClient client) {
        client.mailbox().tryClaimNextForDelivery().ifPresent(entry -> {
            reply(new DeliverFrame(entry.messageId(), entry.senderId(), entry.payload()));
            scheduleAckTimeout(client, entry);
        });
    }

    /**
     * Arms a DELIVER_ACK timeout for one delivery attempt: if still unacknowledged after
     * ackTimeoutMillis, reverts it to ACCEPTED and retries delivery (only to a
     * still-live connection).
     */
    private void scheduleAckTimeout(LogicalClient client, MailboxEntry entry) {
        if (ackTimeoutScheduler == null) {
            return;
        }
        ackTimeoutScheduler.schedule(() -> {
            if (client.mailbox().revertIfStillAttempted(entry.messageId(), entry)) {
                client.connection().ifPresent(conn -> conn.deliverNextIfPending(client));
            }
        }, ackTimeoutMillis, TimeUnit.MILLISECONDS);
    }

    private void reply(Frame frame) {
        outbound.offer(new Line(FrameCodec.encode(frame)));
    }

    private void writeLoop() {
        try (PrintWriter out = new PrintWriter(
                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), false)) {
            while (true) {
                OutboundItem item = outbound.take();
                if (item instanceof ClosePill) {
                    break;
                }
                String text = ((Line) item).text();
                out.print(text);
                out.print('\n');
                out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            if (!closed) {
                System.err.println("Connection " + id + " write error: " + e.getMessage());
            }
        } finally {
            close();
        }
    }

    /** Called on a connection being replaced by a newer registration for the same clientId. */
    void evict() {
        close();
    }

    /**Notify this client, then let the writer close it. */
    void shutdownWithNotice() {
        reply(new ErrorFrame("SERVER_SHUTDOWN", "Server is shutting down"));
        outbound.offer(new ClosePill());
    }

    private synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        onClose.run();
        try {
            socket.close();
        } catch (IOException ignored) {
            // nothing to act on; we're tearing this connection down regardless
        }
        if (logicalClient != null) {
            logicalClient.detach(this);
        }
        if (writerThread != null) {
            writerThread.interrupt();
        }
        if (readerThread != null && Thread.currentThread() != readerThread) {
            readerThread.interrupt();
        }
    }

    private sealed interface OutboundItem permits Line, ClosePill {
    }

    private record Line(String text) implements OutboundItem {
    }

    private record ClosePill() implements OutboundItem {
    }
}
