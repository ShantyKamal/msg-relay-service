# Message Relay Server

TCP message relay server. Clients `REGISTER` under a `clientId`, `SEND` messages to other registered clients, and the server queues/delivers them (`DELIVER` / `DELIVER_ACK`) with store-and-forward semantics while the recipient is offline. See `protocol.md` for the wire format and `APPROACH.md` for the state model, concurrency model, and design rationale.

## Quickstart

**1. Confirm prerequisites:**

- Java **21** 
- Maven **3.9+**

**2. Clone the repo:**

```bash
git clone https://github.com/ShantyKamal/msg-relay-service.git
cd msg-relay-service
```

**3a. Build and run tests:**

```bash
mvn package
```

**3b. Build only:**
```bash
mvn -DskipTests package
```
**3b. Run tests only:**
```bash
mvn test
```

**4. The build produces one artifact:**

```
target/msg-relay-service.jar
```


**5. Run it** (For example, from the repo root):

```bash
java -jar target/msg-relay-service.jar
```
(Optional: pass a port as the first argument if you do not want 8000, e.g. `java -jar target/msg-relay-service.jar 9000` See **Configuration** below.)

You should see:

```
Relay Server is up, listening for connections on port 8000...
```

Stop with `Ctrl+C` (or `SIGTERM`) — see **Server lifecycle** below.



## To run the server with clients through the command line and watch them interact live:

## Connect clients from the command line

Open a **new terminal tab per client** and connect with `nc` (netcat) no client code, raw TCP but will need netcat (macOS and Linux) installed or similar for WSL for Windows:

```bash
nc localhost 8000
```

Type a line (that follows the examples in protocol.md) and hit enter; it's sent to the server over that tab's connection. (Stop any client with `Ctrl+C` )


## Configuration

All server tuning lives in `RelayConfig` (`src/main/java/com/msgrelay/server/RelayConfig.java`) as compiled-in defaults. There is no on the fly change of defaults (except server port) yet. If you wish to change the defaults, do so in `RelayConfig` programmatically follower by a fresh build. 

| Setting | Default | Controlled via |
|---|---|---|
| **Port** | `8000` | First CLI arg to `Main` (`java -jar msg-relay-service.jar <port>` or `mvn compile exec:java -Dexec.args=<port>`); falls back to `RelayConfig`'s default if omitted |
| Mailbox capacity (per client) | `100` messages | `RelayConfig` default only |
| Max active connections | derived: `connectionMemoryBudgetBytes / (threadStackBytes * 2)` = `32` | `RelayConfig` default only (budget/stack-size constants) |
| Outbound queue capacity (per connection) | `100` | `RelayConfig` default only |
| Max frame line length | `4096` chars | `RelayConfig` default only |
| Max `SEND` payload length | `300` chars | `RelayConfig` default only |
| `DELIVER_ACK` timeout (redelivery if unacked while still connected) | `5000` ms | `RelayConfig.deliveryAckTimeoutMillis` |
| Shutdown grace period | `2000` ms | `RelayConfig.shutdownGracePeriodMillis` |

## Timeouts:
- **`DELIVER_ACK` timeout** (`deliveryAckTimeoutMillis`, default 5s): if a still-connected recipient hasn't acked a `DELIVER` in time, the server reverts it to `ACCEPTED` and retries delivery on the same connection — unbounded retries, no backoff, no dead-letter (see `if-time-allowed.md` #6). If the recipient disconnects instead, the entry reverts to `ACCEPTED` immediately and simply waits for reconnect — no retry is attempted against a dead connection.
- **Shutdown grace period** (`shutdownGracePeriodMillis`, default 2s): bounded wait during `shutdown()` for live connections to actually flush their `ERROR SERVER_SHUTDOWN` notice and close, before giving up on stragglers. See **Server lifecycle**.
- **No pre-registration idle timeout**: a connection that never sends `REGISTER` is held open indefinitely (conceptually scoped in `protocol.md`'s Open/TBD section; not built — see `if-time-allowed.md` #5).
- **No socket read/connect timeout** on the server side, and **no application-level heartbeat/ping-pong**: dead-peer detection relies on TCP-level failure only — either an outright I/O error, or (since `RelayServer` calls `socket.setKeepAlive(true)`) the OS's own TCP keepalive eventually erroring the socket. That's deliberately the OS default, not a tuned value — a custom heartbeat would detect failure faster but wasn't built (see `if-time-allowed.md` #1).

## Dependencies:
none at runtime — pure `java.net.ServerSocket`/`Socket`, no frameworks. JUnit 5 is the sole dependency, scoped to `test`.

## Server lifecycle

- `Main` builds a default `RelayConfig` (port overridable by the first CLI arg), constructs `RelayServer`, registers a JVM shutdown hook (`Runtime.getRuntime().addShutdownHook`), then calls `start()`.
- `start()` opens the listening `ServerSocket` and runs the **accept loop** on the calling thread: every accepted socket (with `SO_KEEPALIVE` enabled) spawns one `Connection`, which itself runs a reader thread and a writer thread (daemon threads, so they never block JVM exit on their own). A single shared daemon thread (`ackTimeoutScheduler`) handles every connection's `DELIVER_ACK` timeouts.
- Connections over `maxActiveConnections()` are rejected immediately with `ERROR SERVER_FULL` and never get reader/writer threads.
- **Shutdown** (`Ctrl+C`, `SIGTERM`, or any JVM exit that triggers shutdown hooks — *not* `SIGKILL`, which no process can catch): the hook calls `RelayServer.shutdown()`, which (1) closes the listening socket, unblocking the accept loop, (2) sends every live connection `ERROR SERVER_SHUTDOWN` then queues its close, and (3) **bounded-waits** (`shutdownGracePeriodMillis`) for those connections to actually finish closing before returning. This is bounded, not indefinite, so a stuck client can never hang process exit — anything still open past the deadline is simply abandoned to process teardown. Verified live against a real `SIGTERM`: notice delivered, clean socket EOF, process exit, in ~50ms against the 2s default budget. If you run this under an orchestrator with its own kill deadline (e.g. Kubernetes `terminationGracePeriodSeconds`), keep `shutdownGracePeriodMillis` comfortably under it, or `SIGKILL` lands before the drain finishes.
- No persistence layer: undelivered mailbox contents are held in memory only and are lost on process exit.
