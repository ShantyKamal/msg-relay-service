package com.msgrelay.server;

/**
 * Resting states for a {@link MailboxEntry}. SEND_REQUESTED/SEND_REJECTED from
 * state-machines.md aren't here — neither is ever actually persisted in a mailbox.
 * (those states are just to help with the mental model of messages within the system at any point in time)
 */
enum MessageState {
    ACCEPTED,
    DELIVERY_ATTEMPTED
}
