package com.msgrelay.server;

/**
 * Central location for configuration of Relay Server (mailbox limits, active connection caps, server port, etcetera)
 */
public record RelayConfig(
        int port,
        int mailboxCapacity,
        long connectionMemoryBudgetBytes,
        long threadStackBytes,
        int outboundQueueCapacity,
        int maxFrameLineChars,
        int maxPayloadChars,
        long shutdownGracePeriodMillis,
        long deliveryAckTimeoutMillis) {

    private static final int DEFAULT_PORT = 8000;
    private static final int DEFAULT_MAILBOX_CAPACITY = 100;
    private static final int THREADS_PER_CONNECTION = 2;
    private static final long DEFAULT_CONNECTION_MEMORY_BUDGET_BYTES = 64L * 1024 * 1024; // 64MB
    private static final long DEFAULT_THREAD_STACK_BYTES = 1024L * 1024; // 1MB
    private static final int DEFAULT_OUTBOUND_QUEUE_CAPACITY = 100;
    private static final int DEFAULT_MAX_FRAME_LINE_CHARS = 4096;
    private static final int DEFAULT_MAX_PAYLOAD_CHARS = 300;
    private static final long DEFAULT_SHUTDOWN_GRACE_PERIOD_MILLIS = 2000; // keep well under orchestrator SIGKILL deadlines (e.g. k8s terminationGracePeriodSeconds)
    private static final long DEFAULT_DELIVERY_ACK_TIMEOUT_MILLIS = 5000; // visibility-timeout-style redelivery for a connected-but-non-acking recipient

    /** Default configuration for the relay. */
    public RelayConfig() {
        this(DEFAULT_PORT, DEFAULT_MAILBOX_CAPACITY, DEFAULT_CONNECTION_MEMORY_BUDGET_BYTES,
                DEFAULT_THREAD_STACK_BYTES, DEFAULT_OUTBOUND_QUEUE_CAPACITY,
                DEFAULT_MAX_FRAME_LINE_CHARS, DEFAULT_MAX_PAYLOAD_CHARS, DEFAULT_SHUTDOWN_GRACE_PERIOD_MILLIS,
                DEFAULT_DELIVERY_ACK_TIMEOUT_MILLIS);
    }

    /** Convenience for call sites that customize only mailbox capacity. */
    public RelayConfig(int mailboxCapacity) {
        this(DEFAULT_PORT, mailboxCapacity, DEFAULT_CONNECTION_MEMORY_BUDGET_BYTES, DEFAULT_THREAD_STACK_BYTES,
                DEFAULT_OUTBOUND_QUEUE_CAPACITY, DEFAULT_MAX_FRAME_LINE_CHARS, DEFAULT_MAX_PAYLOAD_CHARS,
                DEFAULT_SHUTDOWN_GRACE_PERIOD_MILLIS, DEFAULT_DELIVERY_ACK_TIMEOUT_MILLIS);
    }

    /**
     * Derived, not configured directly: each Connection costs THREADS_PER_CONNECTION
     * platform threads (reader + writer), each with a real OS stack. Capping active
     * connections to what the configured memory budget can afford in thread stacks
     * alone, rather than picking an arbitrary number.
     */
    public int maxActiveConnections() {
        return (int) (connectionMemoryBudgetBytes / (threadStackBytes * THREADS_PER_CONNECTION));
    }
}
