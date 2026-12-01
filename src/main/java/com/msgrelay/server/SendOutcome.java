package com.msgrelay.server;

/**
 * Result of {@link Mailbox#trySend}. ACCEPTED and DUPLICATE both become a wire-level
 * SEND_ACCEPTED reply (assumptions.md's duplicate-SEND decision) — kept distinct here
 * only so callers/tests can tell which case happened. If time allowed, I wanted to communicate these states back to the client for more transparency.
 */
enum SendOutcome {
    ACCEPTED,
    DUPLICATE,
    REJECTED_FULL
}
