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

**Initial:** no timer-based retry while a connection stays open — redelivery only happens on reconnect, which already satisfies req #8/#10's at-least-once requirement as written.

**Limitation:** if a client stays connected but never sends `DELIVER_ACK` (e.g. a client-side bug, not a disconnect), the message sits `DELIVERY_ATTEMPTED` forever with no forced re-push or escalation.

**Improvement:** a configurable retry interval + max attempts + terminal/dead-letter behavior for messages stuck `DELIVERY_ATTEMPTED` past a timeout while still connected.

## 7. Shared test socket-plumbing helper

**Initial:** each Connection-level integration test class (`ConnectionTest`, `ConnectionDeliveryAckTest`, `ConnectionSendRejectionTest`) duplicates its own private `connectAndRegister`/`write`/`readLine`/`awaitTrue` helpers.

**Limitation:** same ~30 lines of socket boilerplate copy-pasted across test classes; a change to the handshake helper has to be made in every copy.

**Improvement:** extract a shared test-support class once there are enough test classes repeating it to justify the indirection — deferred for now to keep each test class simple and self-contained to read on its own.
