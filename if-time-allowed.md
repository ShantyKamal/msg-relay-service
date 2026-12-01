# If Time Allowed

Running list of "shipped the simple version now, here's the better version and why it was deferred." Each entry: what ships initially, what the limitation is, and what the improvement would be.

## 1. Application-level heartbeat (ping/pong)

**Initial:** `SO_KEEPALIVE` only (standard TCP socket option).

**Limitation:** default OS keepalive timers are far too slow for timely dead-connection detection (e.g. ~2hr idle before the first probe on Linux), and tuning the interval portably from plain Java is impractical.

**Improvement:** a small application-level `PING`/`PONG` frame type with a configurable interval and timeout — the actual industry-standard approach (WebSocket ping/pong, HTTP/2 PING, XMPP, MQTT PINGREQ all do this rather than relying on TCP's own keepalive).

## 2. Bounded-connections waiting room

**Initial:** reject immediately at the connections cap ("slam the door").

**Limitation:** a client that attempts to connect while the server is momentarily at capacity gets hard-rejected instead of a chance to wait for a slot to free up.

**Improvement:** hold new arrivals in a capped "pending admission" state for a configurable timeout; if a slot frees within that window, admit normally; otherwise reject with `SERVER_FULL`. Needs its own bound on the waiting set (otherwise it just moves the resource-exhaustion point rather than solving it) — exact mechanics depend on the I/O model decision (still open).

## 3. Virtual threads for per-connection reader/writer

**Initial:** one platform (OS) thread per connection for the reader, one for the writer.

**Limitation:** platform threads carry real OS costs (~1MB stack each, kernel scheduling overhead) — caps concurrent connections well below what the protocol logic itself could otherwise support.

**Improvement:** switch to virtual threads (JDK 21+/Project Loom) — blocking `read()`/`write()` calls become nearly free, letting connection count scale much higher. Caveat if adopted: revisit any `synchronized` locks guarding shared state (e.g. the mailbox lock) — a virtual thread blocked inside a `synchronized` block pins its carrier thread, eroding the benefit; prefer `java.util.concurrent.locks.ReentrantLock` instead.

## 4. Mailbox/registration retention

**Initial:** retained forever — an inactive (never-reconnected) client's `LogicalClient`/mailbox is never evicted.

**Limitation:** unbounded memory growth as clients register and abandon the connection without ever coming back.

**Improvement:** a retention window (TTL since last activity) with eviction, once the actual retention requirement is confirmed with whoever owns the product/customer relationship — not a number to guess at for this exercise.

## 5. Pre-registration connection timeout

**Initial:** no timeout — a connection that never sends `REGISTER` stays open indefinitely.

**Limitation:** a client that connects and never registers occupies a slot against the bounded-connections cap indefinitely — not required by name, but loosely works against req #14 (one client's bad behavior shouldn't affect others) if the cap gets exhausted by zombie connections.

**Improvement:** enforce a timeout on `OPEN` (not-yet-`ATTACHED`) connections — cheap to close since no `LogicalClient` was ever attached, nothing to clean up. Concrete duration TBD.

## 6. Retry interval / backoff / max attempts for in-connection delivery

**Implemented:** a fixed `DELIVER_ACK` timeout (`RelayConfig.deliveryAckTimeoutMillis`, default 5000ms, via a shared daemon `ScheduledExecutorService` in `RelayServer`). If a connected recipient hasn't acked within that window, `Mailbox.revertIfStillAttempted()` reverts the entry from `DELIVERY_ATTEMPTED` back to `ACCEPTED` (identity-checked against the exact entry the timeout was armed for, so an on-time ack, a disconnect, or a resend-after-ack under the same `messageId` are all safe no-ops) and `Connection` immediately retries delivery on that same still-live connection. An offline recipient's in-flight entry now reverts to `ACCEPTED` immediately on disconnect (`LogicalClient.detach()`, not lazily deferred to the next reconnect) and is *not* retried while offline — it only gets re-pushed once a connection reattaches for that `clientId`.

**Limitation:** no backoff — same fixed interval every retry, so a persistently stuck (connected, non-acking) client gets re-pushed at a constant rate forever — and no max-attempts/dead-letter terminal state, so a message can be retried indefinitely with no way to give up on it.

**Improvement:** exponential (or capped) backoff between attempts, a max-attempts counter per entry, and a terminal/dead-letter state (plus an opcode to surface it) for a message that's exhausted its retries — mirrors SQS's `maxReceiveCount` + DLQ pattern.

## 7. Shared test socket-plumbing helper

**Initial:** each Connection-level integration test class (`ConnectionTest`, `ConnectionDeliveryAckTest`, `ConnectionSendRejectionTest`) duplicates its own private `connectAndRegister`/`write`/`readLine`/`awaitTrue` helpers.

**Limitation:** same ~30 lines of socket boilerplate copy-pasted across test classes; a change to the handshake helper has to be made in every copy.

**Improvement:** extract a shared test-support class once there are enough test classes repeating it to justify the indirection — deferred for now to keep each test class simple and self-contained to read on its own.

## 8. Resend racing a concurrent ack of the original (considered, not a bug)

**Race:** a resend's `trySend()` can see the original entry still present (not yet acked) and return `DUPLICATE` — creating no new entry, relying on the existing one to cover it. If that existing entry gets acked and removed a moment later (concurrent `DELIVER_ACK` on the recipient's connection, racing the resend on the sender's connection), nothing remains representing the resend.

**Why this is accepted as correct, not fixed:** `messageId` is documented (protocol.md) as an idempotency key — a resend under the same ID is, by contract, a retry of identical content. In this race, that content was already delivered and acked exactly once, which fully satisfies at-least-once delivery for that `messageId`. "Fixing" this to always force a fresh delivery on a racing resend would reintroduce duplicate delivery of the same content to the recipient — worse than today's behavior, and contrary to what `DUPLICATE` exists to prevent. Deliberately left as-is.
