# Message Relay Server

TCP message relay server. Clients `REGISTER` under a `clientId`, `SEND` messages to other registered clients, and the server queues/delivers them (`DELIVER` / `DELIVER_ACK`) with store-and-forward semantics while the recipient is offline. See `protocol.md` for the wire format and `state-machines.md` for message/connection state transitions.

## Prerequisites

- **Java 21** (`maven.compiler.release` in `pom.xml`)
- **Maven 3.9+**
- No other runtime dependencies — the only declared dependency is JUnit 5 (`junit-jupiter`, test scope only). Maven resolves it from Maven Central on first build; nothing is needed at runtime beyond the JDK.

## Build

```bash
mvn package
```

- **Artifact produced:** `target/msg-relay-service.jar` (`finalName` in `pom.xml`).
- This is a **plain library jar**, not an executable one — no `maven-jar-plugin` manifest config sets a `Main-Class`. Running it directly needs the classpath form:
  ```bash
  java -cp target/msg-relay-service.jar com.msgrelay.Main [port]
  ```
- `mvn package` runs the test suite first; use `mvn -DskipTests package` to build without it.

## Run

```bash
mvn compile exec:java
```

(`exec-maven-plugin` is configured with `mainClass = com.msgrelay.Main`.) Or run the built artifact as shown above.

On startup:
```
Relay Server is up, listening for connections on port 8000...
```

Stop with `Ctrl+C` (or `SIGTERM`) — see **Server lifecycle** below.

## Test

```bash
mvn test
```

- `FrameCodecTest` — frame parsing/encoding, in isolation, no sockets.
- `ConnectionTest`, `ConnectionSendRejectionTest`, `ConnectionDeliveryAckTest` — real sockets via `ServerSocket`/`Socket` pairs, covering registration, eviction-on-re-registration, `SEND` rejection paths, and `DELIVER`/`DELIVER_ACK`.

> **Known flake:** `ConnectionDeliveryAckTest.register_recipientOfflineWithQueuedMessage_deliversOnReconnect` has been observed to fail with `SocketTimeoutException` on some runs. Not yet root-caused — rerun on failure.

## Configuration

All server tuning lives in `RelayConfig` (`src/main/java/com/msgrelay/server/RelayConfig.java`) as compiled-in defaults. There is no config file or environment variable support yet — changing anything other than the port means either editing the defaults or constructing a `RelayConfig` programmatically.

| Setting | Default | Controlled via |
|---|---|---|
| **Port** | `8000` | First CLI arg to `Main` (`java ... com.msgrelay.Main <port>` or `mvn compile exec:java -Dexec.args=<port>`); falls back to `RelayConfig`'s default if omitted |
| Mailbox capacity (per client) | `100` messages | `RelayConfig` default only |
| Max active connections | derived: `connectionMemoryBudgetBytes / (threadStackBytes * 2)` = `32` | `RelayConfig` default only (budget/stack-size constants) |
| Outbound queue capacity (per connection) | `100` | `RelayConfig` default only |
| Max frame line length | `4096` chars | `RelayConfig` default only |
| Max `SEND` payload length | `300` chars | `RelayConfig` default only |

**Timeouts:** none are implemented. Sockets have no read/connect timeout, and there is no pre-registration idle timeout — a connection that never sends `REGISTER` is held open indefinitely. A pre-registration timeout was discussed as a concept (see `protocol.md`'s Open/TBD section) but no value or code exists for it yet.

**Dependencies:** none at runtime — pure `java.net.ServerSocket`/`Socket`, no frameworks. JUnit 5 is the sole dependency, scoped to `test`.

## Server lifecycle

- `Main` builds a default `RelayConfig`, constructs `RelayServer`, registers a JVM shutdown hook (`Runtime.getRuntime().addShutdownHook`), then calls `start()`.
- `start()` opens the listening `ServerSocket` and runs the **accept loop** on the main thread: every accepted socket spawns one `Connection`, which itself runs a reader thread and a writer thread (daemon threads, so they never block JVM exit on their own).
- Connections over `maxActiveConnections()` are rejected immediately with `ERROR SERVER_FULL` and never get reader/writer threads.
- **Shutdown** (`Ctrl+C`, `SIGTERM`, or any JVM exit that triggers shutdown hooks): the hook calls `RelayServer.shutdown()`, which closes the listening socket (unblocking the accept loop) and sends every live connection `ERROR SERVER_SHUTDOWN` before closing it. There's no separate "drain in-flight mailboxes" step — undelivered mailbox contents are simply held in memory and lost on process exit, since there's no persistence layer.
