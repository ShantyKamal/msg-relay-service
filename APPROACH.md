# APPROACH

## Acceptance Criteria
### Hard requirements (from assignment specs verbatim):
1. A client registers with a unique client ID.
2. More than one client may be registered at once.
3. Either client can send a uniquely identified message to the other.
4. The service confirms whether it accepted or rejected a send.
5. The recipient receives the message and explicitly acknowledges it.
6. A recipient may disconnect. Messages sent to it while offline are retained within defined
   resource limits.
7. The recipient can reconnect and register again using the same client ID, and then
   receive its offline messages.
8. A message delivered before a disconnect but not acknowledged remains available for
   redelivery after reconnecting.
9. Re-registering an identity after disconnect reattaches the same logical client without
   losing its queued messages.
10. A message is removed only after the correct recipient acknowledges it. At-least-once
    delivery is acceptable: an unacknowledged message may be delivered again.
11. Mailboxes, message sizes, active connections, and buffers are bounded. Define how the
    service reports invalid input and resource limits.
12. You decide and document the behaviour of your service for message ordering, duplicate
    sends, and repeated or stale acknowledgements.
13. FIFO ordering is an optional bonus.
14. A slow, malformed, or disconnected client does not block unrelated clients
15. Concurrent operations preserve correct state.
16. The server shuts down predictably.

## Architecture

     Client A        Client B        ...Client X
        │               │               │
        └───────TCP─────┼───────TCP─────┘
                         │
                         ▼
               ┌───────────────────┐
               │  Acceptor Thread  │   serverSocket.accept() loop
               │  (1 per process)  │   — never does per-connection work
               └─────────┬─────────┘
                         │ spawns, per accepted socket
                         ▼
       ┌───────────────────────────────────────────┐
       │        Connection(clientId)               │  × N, one per live socket
       │   ┌────────────┐      ┌────────────┐      │
       │   │   Reader   │      │   Writer   │      │
       │   │  Thread    │      │  Thread    │      │
       │   │ (blocking  │      │ (sole      │      │
       │   │  reads,    │      │  writer to │      │
       │   │  sequential│      │  this      │      │
       │   │  parse +   │      │  socket,   │      │
       │   │  process)  │      │  waits on  │      │
       │   │            │      │  doorbell) │      │
       │   └─────┬──────┘      └─────▲──────┘      │
       └─────────┼───────────────────┼─────────────┘
                 │                   │
                 ▼                   │ 
       ┌───────────────────────────────────────┐
       │              REGISTRY                 │   clientId -> (Connection, Mailbox)
       └──────────────────┬────────────────────┘
                          ▼
       ┌──────────────────────────────────────┐
       │        MAILBOX (one per clientId)    │
       │   LinkedHashMap<msgId, StoredMsg>    │
       │             (with lock)              │ 
       └──────────────────────────────────────┘

And the sequence that actually makes this a relay — client A sending to client B, crossing two separate connections. (No doorbell/signal exists anywhere in this — see transport-decision.md for why that was rejected in favor of reusing the outbound queue's own blocking `take()` as the wakeup.)

1. Client A → A's Reader: `SEND messageId recipientId payload`.
2. A's Reader looks up `recipientId` in the Registry. If unknown, no mailbox is touched at all — skip straight to 3's rejection. If known, calls `Mailbox.trySend(messageId, senderId, payload)` on B's mailbox: inserts a new entry, or recognizes an existing `messageId` as a duplicate.
3. A's Reader enqueues the reply onto **A's own** outbound queue — A's Writer later dequeues and writes it: `SEND_ACCEPTED messageId` or `SEND_REJECTED messageId reason` (`MAILBOX_FULL` or `UNKNOWN_RECIPIENT`).
4. For an accepted/duplicate send where B has a live connection: **A's Reader itself** calls `Mailbox.tryClaimNextForDelivery()` (atomic check-and-mark) and, if it claims an entry, enqueues `DELIVER messageId senderId payload` directly onto **B's** outbound queue. Enqueueing is the only notification B gets — there is no separate signal.
5. B's Writer, blocked on that queue's `take()`, wakes because an item landed in it, dequeues it, and writes `DELIVER messageId senderId payload` to Client B. B's Writer never claims the mailbox itself — that already happened in step 4, on A's reader thread.
6. Client B → B's Reader: `DELIVER_ACK messageId`. **Planned, not yet implemented** — `Connection.handleLine` doesn't dispatch `DeliverAckFrame` yet.
7. B's Reader acknowledges the entry in B's mailbox. **Partially implemented** — `Mailbox.acknowledge(messageId)` already exists and does exactly this (removes the entry only if it's currently `DELIVERY_ATTEMPTED`, silently ignores stale/unknown ids); it's just unreachable until step 6 is wired in.

The same claim-and-enqueue step (4) is also what runs when a recipient reconnects with mail already waiting — `Connection.handleRegister` calls it on itself right after attaching, with no `SEND` involved at all.

## Protocol

All frames are newline-terminated text. The first token is the operation name; field boundaries are whitespace, while the final payload field is greedy.

### Interaction Sequence Examples

1. A -> B happy path msg relay:

   `Client A -> Server:   REGISTER clientA`  
   `Server -> Client A:   REGISTERED clientA`  
   `Client A -> Server:   SEND msg123 clientB hello there friend`  
   `Server -> Client A:   SEND_ACCEPTED msg123`  
   `Server -> Client B:   DELIVER msg123 clientA hello there friend`  
   `Client B -> Server:   DELIVER_ACK msg123`

2. Client re-registration after disconnect:
3. Client re-registration with existing active connection:
4. Server shutdown with active connections:

   `Client A -> Server:   REGISTER clientA`  
   `Server -> Client A:   REGISTERED clientA`  
   *(SIGTERM received, or `RelayServer.shutdown()` called directly)*  
   `Server -> Client A:   ERROR SERVER_SHUTDOWN server is shutting down`  
   *(connection closed)*

   **Sequence (`RelayServer.shutdown()`), same steps/order every time — req #16:**
   1. Close the server socket — stops accepting new connections; the accept loop's blocking `accept()` throws and exits.
   2. For every currently-live connection: send `ERROR SERVER_SHUTDOWN`, then close it. Reuses the same race-free "enqueue reply + `ClosePill`, let the writer thread flush-then-close" mechanism as `PROTOCOL_VIOLATION`/`FRAME_TOO_LARGE` — the shutdown caller never closes a socket directly itself.
   3. Bounded wait (`RelayConfig.shutdownGracePeriodMillis`, default 2000ms): poll until `liveConnections` is empty (each `Connection` removes itself via its `onClose` callback once its writer thread actually flushes the notice and closes) or the grace period elapses, whichever comes first. Bounded, not indefinite — a slow or stuck client's TCP receive window must never hang process exit; anything still open past the deadline is abandoned to the subsequent process exit/OS teardown.

   **Two triggers, same method:** a JVM shutdown hook (`Runtime.getRuntime().addShutdownHook(...)`, registered in `Main`) for a real `SIGTERM` or `SIGINT`/Ctrl+C, or a direct in-process call (what tests use). `SIGKILL` bypasses shutdown hooks entirely — no process can catch it — so the grace period must stay comfortably under any orchestrator's kill deadline (e.g. Kubernetes `terminationGracePeriodSeconds`), or `SIGKILL` lands before the drain finishes. Verified live: `SIGTERM` → client receives `ERROR SERVER_SHUTDOWN` → clean EOF → process exit, in ~50ms against the default 2000ms budget.

   **Resolved tradeoff (previously accepted as fire-and-forget, now closed):** notices used to be enqueued and left for each connection's writer thread to flush asynchronously, with `shutdown()` returning immediately — for a real `SIGTERM`, there was a narrow window where the JVM could finish tearing down daemon threads before a given write landed, so a client could see the connection drop without ever receiving the courtesy `ERROR SERVER_SHUTDOWN`. Step 3 above closes that gap with a bounded poll-wait rather than an unbounded one, so a stuck client can't hang shutdown indefinitely.


### Frame summary

| Frame | Direction | Fields | Purpose | Example |
|---|---|---|---|---|
| `REGISTER` | C→S | `clientId` | First frame on a connection; attaches it to a logical client. | `REGISTER clientA` |
| `REGISTERED` | S→C | `clientId` | Confirms successful registration/attachment. | `REGISTERED clientA` |
| `SEND` | C→S | `messageId recipientId payload` | Requests delivery to a recipient; payload is the trailing greedy field. | `SEND msg123 clientB hello there friend` |
| `SEND_ACCEPTED` | S→C | `messageId` | Confirms that the mailbox entry was created or that an in-mailbox duplicate was recognized. | `SEND_ACCEPTED msg123` |
| `SEND_REJECTED` | S→C | `messageId reason` | Rejects the send without creating an entry. Defined reasons are `MAILBOX_FULL` and `UNKNOWN_RECIPIENT`. | `SEND_REJECTED msg123 MAILBOX_FULL` |
| `DELIVER` | S→C | `messageId senderId payload` | Pushes the recipient's next eligible mailbox entry. | `DELIVER msg123 clientA hello there friend` |
| `DELIVER_ACK` | C→S | `messageId` | Explicitly acknowledges a delivery; an unknown or repeated ack is ignored. | `DELIVER_ACK msg123` |
| `ERROR` | S→C | `code message` | Reports connection-level protocol or server issues. | `ERROR PROTOCOL_VIOLATION first frame must be REGISTER` |

Framing and malformed-input behavior:

- A non-`REGISTER` first frame is a protocol violation: send `ERROR PROTOCOL_VIOLATION`, then close the connection.
- Malformed content or an unrecognized opcode after the connection is correctly attached is reported with `ERROR MALFORMED_FRAME` and does not close the connection.
- Literal newlines are frame terminators and are not part of payload content. 
- TODO: Add a maximum frame size and a `FRAME_TOO_LARGE` error code.
- TODO: Add a maximum payload size and a `PAYLOAD_TOO_LARGE` error code.
- TODO: list all error codes here, so far we just have: 
  - `PROTOCOL_VIOLATION`
  - `MAILBOX_FULL`

## State Model
### Message States TODO: should i only document actual states my internal system persists? the state "send_requested" for example is not persisted, but just a useful concept for understanding the system.
| State | Meaning |
|---|---|
| `SEND REQUESTED` | Client sent the message to the server *(in-flight)*. |
| `SEND REJECTED` | Failed validation at submission; not persisted *(terminal)*. |
| `SEND ACCEPTED` | Server validated the send and created a mailbox entry *(or recognized an existing duplicate)*. |
| `DELIVERY ATTEMPTED` | Pushed to the recipient's live connection, awaiting `DELIVER_ACK` *(in-flight)*. |
| `ACKNOWLEDGED` | Recipient acknowledged delivery; eligible for removal from the mailbox *(terminal)*. |

### Connection states
| State | Meaning |
|---|---|
| `OPEN` | TCP accepted, no `REGISTER` received yet. |
| `ATTACHED` | Registered; linked to a `LogicalClient`. |
| `CLOSED` | Socket gone (clean close, protocol violation, eviction, or detected dead); terminal. |
| `DEAD` | No application heartbeat/ping-pong is implemented, so stale peers may remain undetected until an attempted read or write fails. |

## Shared States
* Client Registry (`Registration.clients`: `clientId -> LogicalClient`; each `LogicalClient` in turn holds its current `Connection` reference and its `Mailbox`)
  * Holds: every `clientId` ever seen, and which live `Connection` (if any) is currently attached to it.
  * Writes by: any reader thread handling `REGISTER` — `Registration.getOrCreate()` creates the entry on first registration; `LogicalClient.attach()`/`detach()` update which `Connection` is currently bound, called from whichever reader thread is handling that `REGISTER` (attach) or from whichever thread (reader or writer — whichever gets there first) runs that connection's `close()` (detach).
  * Reads by: any reader thread handling `SEND` (`Registration.get(recipientId)` to find the recipient's `LogicalClient`), and anywhere a connection needs to check `recipient.connection()` to decide whether to push a `DELIVER` now.
  * Lifetime: for the life of the process — entries are never evicted once created, even after a client disconnects for good (see if-time-allowed.md #4).
  * Guarded by: `ConcurrentHashMap` for the `clientId -> LogicalClient` map itself (atomic `computeIfAbsent`); the per-`LogicalClient` `connection` field is guarded separately, by `synchronized` methods on that one `LogicalClient` instance (`attach`/`detach`/`connection()`) — not by the map.
* Per Client Mailbox
    * Holds: the message backlog (`LinkedHashMap<messageId, MailboxEntry>`), each entry carrying its own state (`ACCEPTED`/`DELIVERY_ATTEMPTED`).
    * Writes by: the sender's reader thread (`trySend()` on `SEND`); the recipient's reader thread (`tryClaimNextForDelivery()` marking an entry attempted, on `REGISTER`/`SEND`/`DELIVER_ACK`; `acknowledge()` on `DELIVER_ACK`); whichever thread runs that connection's `close()` (`revertInFlightToPending()` on disconnect); the *new* connection's reader thread on a re-registration that evicts an older one (`revertInFlightToPending()` inside `attach()`, for the race where the old connection's own `close()` can't safely do it); and the shared ack-timeout scheduler thread (`revertIfStillAttempted()`, firing `deliveryAckTimeoutMillis` after an unacked `DELIVER`).
    * Reads by: the same set of callers above — every mailbox operation reads and writes inside one `synchronized` method, there's no separate read-only caller in production code (a `contains()` accessor exists but is test-only, for polling in tests).
    * Lifetime: created on a `clientId`'s first registration (`Registration.getOrCreate`), lives for the process lifetime tied to its `LogicalClient` — never evicted, independent of whether a connection is currently attached.
    * Guarded by: its own intrinsic lock (`synchronized` instance methods) — one lock per mailbox, so different recipients' mailboxes never contend with each other.
* Writer outbound queue (`Connection.outbound`: `LinkedBlockingQueue<OutboundItem>`, one per live `Connection`)
    * Holds: already-encoded lines (`Line`) queued to go out on this one socket, or a `ClosePill` sentinel meaning "close after flushing everything queued ahead of this."
    * Writes by: this connection's own reader thread (replying to its own client's commands); for a recipient's queue specifically — any *other* connection's reader thread pushing a `DELIVER` (cross-connection, the actual relay step), this connection's own reader thread pushing the next queued entry after its own `DELIVER_ACK`, the shared ack-timeout scheduler thread retrying a push after a timeout, and `RelayServer.shutdown()` enqueuing `ERROR SERVER_SHUTDOWN` + `ClosePill` on every live connection.
    * Reads by: this connection's own writer thread only — sole consumer, via blocking `take()`.
    * Lifetime: dies with the connection; a new connection gets a new queue.
    * Guarded by: `LinkedBlockingQueue`'s own internal locks; bounded (`outboundQueueCapacity`), and every enqueue site uses non-blocking `offer()` — a full queue silently drops the item rather than blocking the enqueuing thread (see `Mailbox.tryClaimNextForDelivery()`'s own documented caveat: the entry can be marked `DELIVERY_ATTEMPTED` before this `offer()` is known to have actually succeeded).

Also shared, but server bookkeeping rather than relay state (not in the original three above, included for completeness): `RelayServer.liveConnections` (`ConcurrentHashMap<Integer, Connection>`) and `activeConnections` (`AtomicInteger`) — written by the acceptor thread on accept and by each connection's `onClose` callback on close, read by `shutdown()`/`awaitDrain()` and the accept loop's capacity check; both guarded by their own concurrent-collection/atomic semantics, no external lock needed.

## Concurrency Model

See `state-machines.md` for the per-connection threading model, mailbox synchronization, and outbound queue policy.

## Delivery Semantics
* FIFO delivery is guaranteed per clientId, but not across clientIds. TODO: *return to this once you have retries enabled. It is likely retried msgs are exempt from this.
*

## Trade-offs

- One mailbox and one delivery-attempt position per recipient provide FIFO and avoid complex windowing.
- Sequential per-recipient delivery can head-of-line block that recipient while later messages wait.
- Text framing and greedy payload parsing keep the protocol simple, but payloads cannot contain literal newline characters.

## Known Limitations
- Memory <todo>
- throughput <todo>
- Mailboxes, registrations, and message state are in memory; retention is indefinitely bounded only by configured mailbox and connection limits.
- Throughput can be constrained by head-of-line blocking on an in-flight delivery.
- Stale connections are detected only by I/O failure because no application heartbeat is implemented.

## Next Steps


## AI-Tool Usage
