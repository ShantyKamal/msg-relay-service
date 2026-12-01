# Protocol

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
| **Codes so far** | `PROTOCOL_VIOLATION` (ordering violation → connection closes), `MALFORMED_FRAME` (unparseable content → connection stays open), `FRAME_TOO_LARGE` (a line exceeded the configured max length without a `\n` terminator → connection closes; resource-exhaustion guard, req #9), `SERVER_FULL` (connections-cap reached, from if-time-allowed.md), `SERVER_SHUTDOWN` (sent to every live connection before close during predictable shutdown, req #16) |
| **Example**      | `ERROR PROTOCOL_VIOLATION first frame must be REGISTER` |

## Malformed frame handling

- **Ordering violation** (a non-`REGISTER` opcode arrives before the connection is attached): `ERROR PROTOCOL_VIOLATION`, connection closed. Signals a client not following the protocol's state machine at all.
- **Malformed content** of an otherwise-correctly-positioned frame (wrong field count for its opcode, unrecognized opcode): `ERROR MALFORMED_FRAME`, connection stays open. Newline-delimited framing means a garbage line never desyncs the stream — the next `\n` always marks a clean frame boundary regardless of what came before it, so we keep the connection open since there's no need to punish the whole connection for one bad line.
  - **Example:** `SEND clientB hello` (missing `messageId`, only 3 tokens where `SEND` expects 4) → `ERROR MALFORMED_FRAME expected 4 fields for SEND`, connection stays open, client can retry.
- **Oversized line**: as in there is no `\n` terminator within the configured max line length (resource-exhaustion guard against an unbounded read buffer): `ERROR FRAME_TOO_LARGE`, connection closed. Unlike `MALFORMED_FRAME`, the connection can't safely stay open — there's no clean frame boundary to resume from, since the terminator never arrived.

## If time allowed

- Pre-registration connection timeout duration: ideally we don't want a bunch of connections that never even registered as a client. 
- Retry policy: implemented for the connected-but-non-acking case (`DELIVER_ACK` timeout, fixed interval, unbounded retries, no dead-letter yet — see if-time-allowed.md #6). Mailbox/registration retention still parked per if-time-allowed.md #4.

