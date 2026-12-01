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
TODO: redo this. 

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
                 ▼                   │ doorbell signal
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

   **Two triggers, same method:** a JVM shutdown hook (`Runtime.getRuntime().addShutdownHook(...)`, registered in `Main`) for a real `SIGTERM`, or a direct in-process call (what tests use).

   **Known tradeoff, accepted as-is:** notices are fire-and-forget — enqueued and left for each connection's writer thread to flush asynchronously, not waited on. For a direct in-process call (tests), this is fine: the JVM keeps running, so the writer thread gets to flush on its own time. For a *real* `SIGTERM`-triggered shutdown, there's a narrow window where the JVM could finish tearing down daemon threads before a given write lands, so a client could see the connection drop without ever receiving the courtesy `ERROR SERVER_SHUTDOWN`. The alternative — join each writer thread with a bounded timeout before returning from `shutdown()` — would close that gap but adds real complexity (per-connection completion tracking) for a guarantee this exercise doesn't require; not built.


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
* Client Registry 
  * Writes by ...  
  * Reads by: all client readers and .... 
  * Lifetime: 
* Per Client Mailbox 
   * Holds: The actual message backlog + state (ACCEPTED/DELIVERY_ATTEMPTED/...)
    * Writes by .... 
    * Reads by...
    * Lifetime: 
    * Guarded by: Its own intrinsic lock (synchronized methods)
* Writer outbound queue: 
    * Holds: Already-encoded lines about to be written to this wire.
    * Writes by:
    * Reads by: 
    * Lifetime: Dies with the connection; a new connection gets a new queue.
    * Guarded by: LinkedBlockingQueue's internal locks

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
