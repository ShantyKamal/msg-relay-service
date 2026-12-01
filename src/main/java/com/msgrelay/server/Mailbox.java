package com.msgrelay.server;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Optional;

/**
 * Represents a (recipient) Client's  mailbox.
 */
final class Mailbox {

    private final int capacity;
    private final LinkedHashMap<String, MailboxEntry> entries = new LinkedHashMap<>();

    Mailbox(int capacity) {
        this.capacity = capacity;
    }

    synchronized SendOutcome trySend(String messageId, String senderId, String payload) {
        if (entries.containsKey(messageId)) {
            return SendOutcome.DUPLICATE;
        }
        if (entries.size() >= capacity) {
            return SendOutcome.REJECTED_FULL;
        }
        entries.put(messageId, new MailboxEntry(messageId, senderId, payload));
        return SendOutcome.ACCEPTED;
    }

    /**
     * Atomically checks the oldest entry is still eligible (ACCEPTED, not already
     * in flight) and marks it DELIVERY_ATTEMPTED in the same synchronized call.
     *
     * Caveat: marking it attempted here only records intent to deliver. If the
     * caller's enqueue onto the connection's outbound queue fails, or the
     * connection dies before the write actually reaches the wire, this entry is
     * DELIVERY_ATTEMPTED but was never truly sent. Not fixed here, see if-time-allowed.md
     */
    synchronized Optional<MailboxEntry> tryClaimNextForDelivery() {
        Iterator<MailboxEntry> it = entries.values().iterator();
        if (!it.hasNext()) {
            return Optional.empty();
        }
        MailboxEntry head = it.next();
        if (head.state() != MessageState.ACCEPTED) {
            return Optional.empty();
        }
        head.markAttempted();
        return Optional.of(head);
    }

    synchronized void acknowledge(String messageId) {
        MailboxEntry entry = entries.get(messageId);
        if (entry != null && entry.state() == MessageState.DELIVERY_ATTEMPTED) {
            entries.remove(messageId);
        }
        // Stale/repeated ack (unknown id, or already removed): silently ignored.
    }

    synchronized void revertInFlightToPending() {
        for (MailboxEntry entry : entries.values()) {
            if (entry.state() == MessageState.DELIVERY_ATTEMPTED) {
                entry.revertToAccepted();
            }
        }
    }

}
