package com.msgrelay.server;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Represents the Client Registry.
 * (clientId -> LogicalClient)
 */
final class Registration {

    private final ConcurrentHashMap<String, LogicalClient> clients = new ConcurrentHashMap<>();
    private final RelayConfig config;

    Registration(RelayConfig config) {
        this.config = config;
    }

    LogicalClient get(String clientId) {
        return clients.get(clientId);
    }

    /**
     * First registration creates the LogicalClient (and its mailbox); re-registering
     * the same clientId after a disconnect returns the same instance, mailbox intact
     */
    LogicalClient getOrCreate(String clientId) {
        return clients.computeIfAbsent(clientId, id -> new LogicalClient(id, new Mailbox(config.mailboxCapacity())));
    }
}
