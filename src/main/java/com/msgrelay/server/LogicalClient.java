package com.msgrelay.server;

import java.util.Optional;

/**
 * Represents a registered Client.
 */
final class LogicalClient {

    private final String clientId;
    private final Mailbox mailbox;
    private Connection connection;

    LogicalClient(String clientId, Mailbox mailbox) {
        this.clientId = clientId;
        this.mailbox = mailbox;
    }

    String clientId() {
        return clientId;
    }

    Mailbox mailbox() {
        return mailbox;
    }

    synchronized Optional<Connection> connection() {
        return Optional.ofNullable(connection);
    }

    /**
     * Attaches a new connection. If a connection already existed for this Client, this method will return the connection previously attached
     * so the caller can evict it.
     */
    synchronized Optional<Connection> attach(Connection newConnection) {
        Connection previous = this.connection;
        this.connection = newConnection;
        // We must revert any in-flight (DELIVERY_ATTEMPTED) mailbox entry back to ACCEPTED here.
        mailbox.revertInFlightToPending();
        return Optional.ofNullable(previous);
    }

    /**
     * Detaches on disconnect. Reverts any in-flight (DELIVERY_ATTEMPTED) entry back to
     * ACCEPTED immediately.
     */
    synchronized void detach(Connection connection) {
        if (this.connection == connection) {
            this.connection = null;
            mailbox.revertInFlightToPending();
        }
    }
}
