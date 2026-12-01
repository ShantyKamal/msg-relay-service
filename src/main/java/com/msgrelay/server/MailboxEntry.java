package com.msgrelay.server;

/**
 * Represents a message (msgId senderId payload state).
 * State is mutable by design, and thread safe only because every access goes
 * through Mailbox's synchronized methods; this class has no locking of its own.
 */
final class MailboxEntry {

    private final String messageId;
    private final String senderId;
    private final String payload;
    private MessageState state;

    MailboxEntry(String messageId, String senderId, String payload) {
        this.messageId = messageId;
        this.senderId = senderId;
        this.payload = payload;
        this.state = MessageState.ACCEPTED;
    }

    String messageId() {
        return messageId;
    }

    String senderId() {
        return senderId;
    }

    String payload() {
        return payload;
    }

    MessageState state() {
        return state;
    }

    void markAttempted() {
        state = MessageState.DELIVERY_ATTEMPTED;
    }

    void revertToAccepted() {
        state = MessageState.ACCEPTED;
    }
}
