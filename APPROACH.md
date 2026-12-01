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
               │  (1 per process)  │   — never touches app state, just spawns a Connection
               └─────────┬─────────┘     per accepted socket and goes straight back to listening
                         │ spawns, per accepted socket
                         ▼
       ┌───────────────────────────────────────────────────┐
       │                    Connection                     │  × N, one per live socket
       │     (no clientId until REGISTER attaches one)     │
       │                                                   │
       │   ┌────────────┐        ┌────────────────────┐    │
       │   │   Reader   │───────▶│  outbound queue    │    │
       │   │  Thread    │ reply  │  (LinkedBlockingQ,  │   │
       │   │ (blocking  │ to own │  bounded, belongs   │   │
       │   │  reads,    │ client │  to THIS connection │   │
       │   │  sequential│        │  only)              │   │
       │   │  parse +   │        └──────────┬──────────┘   │
       │   │  dispatch) │                   │ blocking take() 
       │   └─────┬──────┘                   ▼              │
       │         │                 ┌────────────────────┐  │
       │         │                 │   Writer Thread    │  │
       │         │                 │  (sole writer to   │  │
       │         │                 │  this socket — no  │  │
       │         │                 │  "doorbell"; the   │  │
       │         │                 │  queue's own take()│  │
       │         │                 │  is the wakeup)    │  │
       │         │                 └────────────────────┘  │
       └─────────┼─────────────────────────────────────────┘
                 │ REGISTER / SEND / DELIVER_ACK dispatch
                 │ (app-state lookups + mutations only —
                 │  the Writer above never touches these)
                 ▼
       ┌───────────────────────────────────────┐
       │              REGISTRY                 │   clientId -> LogicalClient
       └──────────────────┬────────────────────┘
                          ▼
       ┌──────────────────────────────────────────────────┐
       │                 LogicalClient                    │  one per clientId, outlives
       │   current Connection ref (or none, if offline)   │  any single TCP connection
       │   + its own Mailbox:                             │
       │     LinkedHashMap<msgId, MailboxEntry>           │
       │     (own synchronized lock — one per recipient,  │
       │      so different recipients never contend)      │
       └──────────────────────────────────────────────────┘


### Some Interaction Sequence Examples

1. A -> B happy path msg relay:

   `Client A -> Server:   REGISTER clientA`  
   `Server -> Client A:   REGISTERED clientA`  
   `Client A -> Server:   SEND msg123 clientB hello there friend`  
   `Server -> Client A:   SEND_ACCEPTED msg123`  
   `Server -> Client B:   DELIVER msg123 clientA hello there friend`  
   `Client B -> Server:   DELIVER_ACK msg123`

2. Client re-registration after disconnect (reqs 7, 8, 9):

   `Client B -> Server:   REGISTER clientB`  
   `Server -> Client B:   REGISTERED clientB`  
   *(Client B disconnects; entry reverts to ACCEPTED immediately — `LogicalClient.detach()`)*  
   `Client A -> Server:   SEND msg1 clientB hello`  
   `Server -> Client A:   SEND_ACCEPTED msg1`  
   *(Client B is offline; message just sits ACCEPTED in B's mailbox — no delivery attempted)*  
   `Client B -> Server:   REGISTER clientB` *(same clientId, new connection)*  
   `Server -> Client B:   REGISTERED clientB`  
   `Server -> Client B:   DELIVER msg1 clientA hello` *(claimed and pushed on attach, same `LogicalClient`/mailbox — nothing lost)*

3. Client re-registration with existing active connection (req 9's eviction race):

   `Client A -> Server:   REGISTER clientA` *(connection 1)*  
   `Server -> Client A:   REGISTERED clientA`  
   `Client B -> Server:   SEND msg1 clientA hello`  
   `Server -> Client A:   DELIVER msg1 clientB hello` *(connection 1, never acked)*  
   `Client A -> Server:   REGISTER clientA` *(connection 2, without ever closing connection 1)*  
   `Server -> Client A:   REGISTERED clientA` *(on connection 2)*  
   *(connection 1 is evicted/closed; `LogicalClient.attach()` reverts the in-flight entry to ACCEPTED before connection 2 ever sees it)*  
   `Server -> Client A:   DELIVER msg1 clientB hello` *(redelivered on connection 2 — the eviction path covers what `detach()` can't: by the time connection 1's own `close()` runs, it's no longer "the" attached connection, so it can't safely be the one to revert mailbox state)*

4. Server shutdown with active connections:

   `Client A -> Server:   REGISTER clientA`  
   `Server -> Client A:   REGISTERED clientA`  
   *(SIGTERM received, or `RelayServer.shutdown()` called directly)*  
   `Server -> Client A:   ERROR SERVER_SHUTDOWN Server is shutting down`  
   *(connection closed)*

## Protocol

All frames are newline-terminated text. The first token is the operation name; field boundaries are whitespace, while the final payload field is greedy. See below for available operations and examples. 
   
## Line grammar

- One frame per line, terminated by `\n`.
- First token is the opcode; remaining fields are space-separated.
- Parsed via `line.split(" ", N)` where N = total field count for that frame type (including the opcode) — makes the last field "greedy," preserving any embedded spaces.
- A trailing/payload field must not contain a literal `\n`.

## Opcode categories

| Category | Direction | Opcodes | Notes |
|---|---|---|---|
| Commands | C→S | `REGISTER`, `SEND`, `DELIVER_ACK` | client-initiated actions |
| Replies | S→C (correlated) | `REGISTERED`, `SEND_ACCEPTED`, `SEND_REJECTED`, `ERROR` | answers one specific prior command |
| Pushes | S→C (uncorrelated) | `DELIVER` | server-initiated; nothing the recipient did triggered it |


## Frames



| REGISTER    | |
|-------------|---|
| **Fields**  | `clientId` |
| **Split N** | 2 |
| **Rule**    | Must be the first frame on a connection; any other opcode arriving first is an **ordering violation** and the connection is closed. A malformed `REGISTER` itself (right position, unparseable fields) is a different case — see Malformed Frame Handling below; connection stays open. |
| **Example** | `REGISTER clientA` |



| REGISTERED  | |
|-------------|---|
| **Fields**  | `clientId` |
| **Split N** | 2 |
| **Rule**    | Confirms successful registration/attach. |
| **Note**    | No `REGISTRATION_FAIL` opcode — an ordering violation closes the connection via `ERROR`(`PROTOCOL_VIOLATION`); a malformed `REGISTER` gets `ERROR`(`MALFORMED_FRAME`) and stays open for a retry. Neither case needs its own soft-fail reply opcode. |
| **Example** | `REGISTERED clientA` |


| SEND        | |
|-------------|---|
| **Fields**  | `messageId, recipientId, payload` (payload trailing) |
| **Split N** | 4 |
| **Rule**    | `messageId` is client-generated (idempotency-key pattern — lets the client retry the same `SEND` if no reply arrives). `payload` takes the rest of the line (greedy last field); must not contain a literal `\n`. |
| **Example** | `SEND msg123 clientB hello there friend` → `split(" ", 4)` → `["SEND", "msg123", "clientB", "hello there friend"]` |


| SEND_ACCEPTED            | |
|-------------|---|
| **Fields**  | `messageId` |
| **Split N** | 2 |
| **Rule**    | Confirms the mailbox entry for the recipient was successfully created (`SEND_ACCEPTED` state). |
| **Example** | `SEND_ACCEPTED msg123` |


| SEND_REJECTED      | |
|--------------------|---|
| **Fields**         | `messageId, reason` |
| **Split N**        | 3 |
| **Rule**           | Counterpart to `SEND_ACCEPTED` — the send failed validation and no mailbox entry was created (`SEND_REJECTED` state, terminal). `reason` is a short uppercase code, same style as `ERROR` codes, but these two vocabularies stay separate: `ERROR` is connection-level, `SEND_REJECTED` is specific to one `SEND`. |
| **Reasons so far** | `MAILBOX_FULL` (recipient's mailbox at capacity — per state-machines.md's mailbox-full eviction policy, the *new* send is rejected, never an already-accepted message). `UNKNOWN_RECIPIENT` (recipient `clientId` has never registered — a message can't be accepted into a mailbox that doesn't exist yet). `PAYLOAD_TOO_LARGE` (payload exceeds the configured max length — checked before the recipient is even looked up). |
| **Example**        | `SEND_REJECTED msg123 MAILBOX_FULL` |


| DELIVER| |
|---|---|
| **Fields** | `messageId, senderId, payload` (payload trailing) |
| **Split N** | 4 |
| **Rule** | Server-initiated push from the recipient's mailbox once attached; state becomes `DELIVERY_ATTEMPTED`, awaiting `DELIVER_ACK`. Enqueued onto the connection's outbound queue via non-blocking `offer()` — if that fails, message stays `SEND_ACCEPTED` rather than being marked attempted. |
| **Example** | `DELIVER msg123 clientA hello there friend` |


| DELIVER_ACK| |
|---|---|
| **Fields** | `messageId` |
| **Split N** | 2 |
| **Rule** | Client acknowledges a `DELIVER`; mailbox entry transitions to `ACKNOWLEDGED` and is removed. |
| **Example** | `DELIVER_ACK msg123` |


| ERROR                 | |
|------------------|---|
| **Fields**       | `code, message` (message trailing, free text for a human reading logs) |
| **Split N**      | 3 |
| **Rule**         | Connection-level issues only — message-specific failures use `SEND_REJECTED` instead, so these two vocabularies never overlap. |
| **Codes so far** | `PROTOCOL_VIOLATION` (ordering violation → connection closes), `MALFORMED_FRAME` (unparseable content → connection stays open), `FRAME_TOO_LARGE` (a line exceeded the configured max length without a `\n` terminator → connection closes; resource-exhaustion guard, req #11), `SERVER_FULL` (connections-cap reached, from if-time-allowed.md), `SERVER_SHUTDOWN` (sent to every live connection before close during predictable shutdown, req #16) |
| **Example**      | `ERROR PROTOCOL_VIOLATION first frame must be REGISTER` |

## Malformed frame handling

- **Ordering violation** (a non-`REGISTER` opcode arrives before the connection is attached): `ERROR PROTOCOL_VIOLATION`, connection closed. Signals a client not following the protocol's state machine at all.
- **Malformed content** of an otherwise-correctly-positioned frame (wrong field count for its opcode, unrecognized opcode): `ERROR MALFORMED_FRAME`, connection stays open. Newline-delimited framing means a garbage line never desyncs the stream — the next `\n` always marks a clean frame boundary regardless of what came before it, so we keep the connection open since there's no need to punish the whole connection for one bad line.
    - **Example:** `SEND clientB hello` (missing `messageId`, only 3 tokens where `SEND` expects 4) → `ERROR MALFORMED_FRAME expected 4 fields for SEND`, connection stays open, client can retry.
- **Oversized line**: as in there is no `\n` terminator within the configured max line length (resource-exhaustion guard against an unbounded read buffer): `ERROR FRAME_TOO_LARGE`, connection closed. Unlike `MALFORMED_FRAME`, the connection can't safely stay open — there's no clean frame boundary to resume from, since the terminator never arrived.

### Error codes:

| Code | Trigger | Connection |
|---|---|---|
| `PROTOCOL_VIOLATION` | non-`REGISTER` first frame | closes |
| `MALFORMED_FRAME` | wrong field count / unrecognized opcode | stays open |
| `FRAME_TOO_LARGE` | line exceeds max length, no terminator | closes |
| `SERVER_FULL` | active-connections cap reached at accept time | closes (never gets reader/writer threads) |
| `SERVER_SHUTDOWN` | sent to every live connection during `shutdown()` | closes |

(`MAILBOX_FULL`, `UNKNOWN_RECIPIENT`, `PAYLOAD_TOO_LARGE` are `SEND_REJECTED` reasons, a separate vocabulary from `ERROR` — see Frame summary above.)

## State Model

Documenting actually-persisted states and useful-but-not-persisted concepts — but marked explicitly, so the distinction isn't lost. Only `MessageState.ACCEPTED` and `MessageState.DELIVERY_ATTEMPTED` are real enum values a `MailboxEntry` can hold. (The rest are conceptual waypoints to help with understanding the state of a message or client at any point in time within the system)

### Message States
| State | Persisted? | Meaning |
|---|---|---|
| `SEND REQUESTED` | No — conceptual only | Client sent the message to the server *(in-flight)*. |
| `SEND REJECTED` | No — conceptual only | Failed validation at submission, no entry ever created *(terminal)*. |
| `ACCEPTED` | **Yes** — `MessageState.ACCEPTED` | Server validated the send and created (or recognized an existing duplicate of) a mailbox entry. Also the state a `DELIVERY_ATTEMPTED` entry reverts to on disconnect or on an unacked `DELIVER_ACK` timeout. |
| `DELIVERY_ATTEMPTED` | **Yes** — `MessageState.DELIVERY_ATTEMPTED` | Pushed to the recipient's live connection, awaiting `DELIVER_ACK` *(in-flight)*. |
| `ACKNOWLEDGED` | No — conceptual only | There is no persisted "acknowledged" resting state: `Mailbox.acknowledge()` removes the entry outright. "Acknowledged" is just the name for "no longer in the map." |

### Connection states
| State | Meaning |
|---|---|
| `OPEN` | TCP accepted, no `REGISTER` received yet. |
| `ATTACHED` | Registered; linked to a `LogicalClient`. |
| `CLOSED` | Socket gone (clean close, protocol violation, eviction, or detected dead); terminal. |
| `DEAD` (not a distinct tracked state — a sub-case of how `CLOSED` is reached) | No application heartbeat/ping-pong is implemented. `RelayServer` does enable OS-level TCP keepalive (`socket.setKeepAlive(true)`) so a peer that vanishes without a clean FIN is eventually noticed — but only via the OS's own (slow, hours-scale-by-default) keepalive probing, which only detects a dead *transport*, not a connected-but-stuck *application* (a frozen client process still ACKs keepalive probes at the kernel level). See `if-time-allowed.md` #1. |

## Shared Memory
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

- **Threading:** one acceptor thread runs `serverSocket.accept()` in a loop and never does per-connection work. Each accepted connection gets its own reader thread (blocking reads, sequential parse-and-process) and writer thread (sole owner of that socket's `OutputStream`, blocked on its outbound queue's `take()`) — all platform threads, not virtual (see `if-time-allowed.md` #3 for the tradeoff). One additional shared daemon thread (`ackTimeoutScheduler`, a single-thread `ScheduledExecutorService`) runs every connection's `DELIVER_ACK` timeout callbacks.
- **Synchronization:** every piece of state touched by more than one thread is one of: a `synchronized` instance (`Mailbox` — one lock per recipient, so different recipients never contend; `LogicalClient` — guards its `connection` field), a `ConcurrentHashMap` (`Registration.clients`, `RelayServer.liveConnections`), an `AtomicInteger` (`RelayServer.activeConnections`), or a `LinkedBlockingQueue` (each connection's outbound queue). No global lock anywhere — contention is scoped to exactly the resource being touched. Full enumeration, with exact reader/writer call sites, is in the **Shared States** section above.
- **Outbound queue policy:** bounded (`outboundQueueCapacity`, default 100), non-blocking `offer()` at every enqueue site — a full queue drops the item rather than blocking whichever thread is trying to enqueue (sender, recipient, scheduler, or the shutdown path). This is the mechanism that satisfies req 14 (a slow/stuck client can't block an unrelated one): the thread relaying a message to a slow recipient never blocks on that recipient's queue, it just `offer()`s and moves on.
- **No doorbell/signal type exists** — enqueueing onto a queue *is* the wakeup, via the writer thread's blocking `take()`. See `transport-decision.md` for why an explicit signal was considered and rejected in favor of reusing the queue's own blocking behavior.

## Delivery Semantics
- FIFO delivery is guaranteed per clientId (per-recipient mailbox, `LinkedHashMap` insertion order, one delivery attempt in flight at a time — head-of-line blocking is what enforces this), but not across clientIds (no interleaving guarantee between two different senders to the same recipient, or across different recipients).
- **Resolved:** retried messages (via the `DELIVER_ACK` timeout) are *not* exempt from this guarantee and don't need to be — a retry redelivers the exact same head entry in place, it never creates a new entry or changes its position, so FIFO-per-recipient holds through retries for free.

## Trade-offs

- **Stop-and-wait delivery.** One in-flight message per recipient at a time. Tradeoff: caps per-recipient throughput to ~1 msg/RTT instead of pipelining. Decision: simplicity and free FIFO over throughput.
- **Drop-on-full outbound queue.** Enqueues use non-blocking `offer()`, not a blocking/unbounded queue. Tradeoff: a full queue silently drops instead of guaranteeing delivery. Decision: req 14 (no client blocks another) outranks that risk.
- **Per-mailbox locking.** Each recipient's mailbox has its own lock, not one global lock. Tradeoff: more contention isolation, more races to get right. Decision: isolation wins for req 15.
- **TCP keepalive, not app heartbeat.** Dead-peer detection relies on `SO_KEEPALIVE` only. Tradeoff: industry standard is a custom `PING`/`PONG`, far faster detection. Decision: avoid a second protocol surface, accept slower detection.
- **Platform threads, not virtual.** One OS thread each for reader/writer. Tradeoff: caps max connections well below what virtual threads could do. Decision: simplicity now, `synchronized` locks would need rework first anyway.
- **Fixed-interval retry, no backoff/DLQ.** Unacked messages retry forever at the same interval. Tradeoff: no max-attempts or dead-letter state. Decision: meets the stated requirement; backoff/DLQ wasn't asked for.
- **Left a resend/ack race un-fixed.** A resend racing a concurrent ack can be silently absorbed. Tradeoff: looks like a bug at a glance. Decision: it's correct idempotent behavior — "fixing" it would cause duplicate delivery.
- **Text framing, not binary.** Newline-delimited, greedy trailing payload. Tradeoff: payload can't contain a literal newline. Decision: human-readable/debuggable over `nc` outweighs that limit.

## Known Limitations
- **Memory:** fixed in-memory bounds only (100 msgs/mailbox, 32 max connections, etc.), never adaptive; mailboxes/registrations are never evicted (`if-time-allowed.md` #4).
- **Throughput:** capped by design — head-of-line blocking, per-mailbox locks, platform threads — not tuned for scale (`if-time-allowed.md` #3).
- **No persistence:** in-memory only; a restart loses everything undelivered.
- **No app heartbeat:** dead-peer detection is TCP-keepalive-only (takes hours), so a hung-but-connected client isn't caught in a timely manner (see Trade-offs).
- **No retry backoff/DLQ:** unbounded fixed-interval redelivery (see Trade-offs, `if-time-allowed.md` #6).
- **One idempotency race left as-is:** resend racing a concurrent ack (see Trade-offs, `if-time-allowed.md` #8).
- **Two reqs untested:** req 14 slow-client isolation, req 15 concurrent-multi-sender correctness — both planned, cut for time.
- **Input validation is minimal — focused on core requirements, not edge cases.** E.g.: `clientId` allows embedded spaces (`REGISTER client A` registers `"client A"`, unreachable by any `SEND` since recipient parsing assumes no spaces); an empty `clientId` (`REGISTER ` with a trailing space) is accepted outright; and `messageId` uniqueness/well-formedness is trusted to the client, not enforced by the server.

## Next Steps

In rough priority order, if continuing past this exercise (full detail and rationale for each is in `if-time-allowed.md`):
1. Close the two acknowledged test gaps: slow-client isolation and concurrent-multi-sender correctness (`if-time-allowed.md` #7 covers the test-helper duplication that'd make this easier too).
2. Application-level heartbeat (`PING`/`PONG`) to replace reliance on OS-default TCP keepalive — the single biggest lever on dead-peer detection latency (#1).
3. Backoff + max-attempts + dead-letter terminal state for the `DELIVER_ACK` timeout retry, mirroring SQS's `maxReceiveCount` + DLQ pattern (#6).
4. A real retention policy (TTL-since-last-activity + eviction) for mailboxes/registrations, once an actual retention requirement exists to design against rather than guess at (#4).
5. Virtual threads for the per-connection reader/writer pair, once the `synchronized` locks guarding shared state are revisited for virtual-thread pinning (#3).

## AI-Tool Usage

Used Claude Code throughout, in an explicitly collaborative mode rather than "write it for me": a standing project instruction (checked into this repo's CLAUDE.md) directed it to act as a peer to bounce ideas off of and challenge my decisions when appropriate. 

**Design/prompting approach:**
- Base layers first (framing, registration, mailbox) before revisiting with added complexity (retries, shutdown, timeouts), matching the project's own stated working style.
- For each nontrivial decision, asked for alternatives and their tradeoffs before picking — just an example: dead-peer detection: discussed application heartbeat vs. OS-level TCP keepalive, explicitly chose keepalive and accepted its slow-detection tradeoff rather than building a custom ping/pong.

- Asked it to run concurrent load testing given time constraint and limitations with manual testing.

**General verification guidelines:** Test driven changes. Every change was coded, then tested (`mvn package`, `mvn test`) then finally reviewed with real human eyes before moving onto the next step. 
