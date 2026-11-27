# Financial Audit & Multi-Channel Notification Engine

A high-reliability financial ledger and immutable audit trail engine built with **Core Java 21 (LTS)**, featuring dual persistence across **SQL (Primary Ledger)** and **MongoDB (Audit & Event Store)**.

---

## 1. Architecture Overview & Phase 2 Foundation

In Phase 2, the foundational architecture of the project is established from a blank slate without heavyweight frameworks:

* **Core Java 21 LTS**: Built on standard Java SE leveraging modern language features including **Virtual Threads (Project Loom)** for scalable, lightweight concurrency, pattern matching, and record types.
* **Apache Maven**: Industry-standard build tool with embedded **Maven Wrapper (`mvnw` / `mvnw.cmd`)** ensuring reproducible builds without requiring a pre-installed Maven binary.
* **Dual Database Architecture**:
  * **SQL Ledger (`SqlConnectionManager`)**: Managed through **HikariCP** connection pooling for high-performance ACID transactional operations.
  * **MongoDB Audit Store (`MongoConnectionManager`)**: Managed via the official MongoDB Synchronous Java Driver with strict timeout and lifecycle management.
  * **Unified Coordinator (`DatabaseManager`)**: Coordinates health checks, fail-fast validations, and clean coordinated teardowns across both databases.
* **Embedded HTTP Server (`HttpServerManager`)**: Pure Core Java SE HTTP server (`com.sun.net.httpserver.HttpServer`) powered by virtual thread executors (`Executors.newVirtualThreadPerTaskExecutor()`), exposing `/health`.
* **Hierarchical Configuration (`AppConfig`)**: Resolves configurations across Environment Variables $\rightarrow$ `.env` local file (git-ignored) $\rightarrow$ `application.properties` (classpath defaults), with automated credential masking in logs.

```
com.bank/
├── BankApplication.java           # Main application entry point & startup lifecycle
├── config/
│   └── AppConfig.java             # 3-tier hierarchical configuration loader
├── db/
│   ├── HealthCheckResult.java     # Immutable record for component health status
│   ├── SqlConnectionManager.java  # HikariCP pool manager for SQL Ledger
│   ├── MongoConnectionManager.java# MongoDB sync client manager for Audit Store
│   └── DatabaseManager.java       # Unified dual-database coordinator
└── server/
    └── HttpServerManager.java     # Core Java virtual-threaded HTTP server (/health)
```

---

## 2. Technology Choices & Justification

| Decision | Selection | Justification |
| :--- | :--- | :--- |
| **Language** | **Java 21 LTS** | Java 21 is the current long-term-support release. Native **Virtual Threads** allow the application to handle massive concurrent transfer requests and SSE log streams without thread-pool exhaustion. |
| **Framework Style** | **Core Java (No Spring Boot)** | Minimal dependency footprint, low memory usage, zero annotation magic, near-instant startup time, and direct control over SQL transactions, locks, and MongoDB connections. |
| **Build Tool** | **Apache Maven + Wrapper** | Maven provides deterministic dependency resolution and standard directory structure. The included Maven Wrapper guarantees identical builds across environments. |
| **SQL Pool** | **HikariCP** | Industry-standard high-performance JDBC connection pool, providing sub-millisecond connection acquisition and robust connection leak detection. |
| **HTTP Engine** | **`com.sun.net.httpserver`** | Built into Java SE standard library. Paired with Java 21 Virtual Threads, it easily scales to thousands of concurrent requests while adhering to the "Core Java" principle. |

---

## 3. Prerequisites

* **Java Development Kit (JDK)**: Java 21 or higher (e.g. Eclipse Adoptium Temurin 21 LTS).
  * Ensure `JAVA_HOME` points to your JDK 21 installation.
* **Docker & Docker Compose** (for running local PostgreSQL and MongoDB databases).
* *(Optional)*: Native PostgreSQL 16+ and MongoDB 7.0+ if running without Docker.

---

## 4. Starting the Databases (Docker Compose)

The repository provides a `docker-compose.yml` defining the dual-database environment:

```bash
# Start both PostgreSQL and MongoDB in the background
docker compose up -d

# Check running database containers and health status
docker compose ps
```

* **PostgreSQL (Ledger)**:
  * Port: `5432`
  * Database: `banking_ledger`
  * Username: `banking_user`
  * Password: `banking_password`
* **MongoDB (Audit Store)**:
  * Port: `27017`
  * Database: `banking_audit`
  * Username: `banking_user`
  * Password: `banking_password`

To stop the databases:
```bash
docker compose down
```

---

## 5. Configuration

Configuration is loaded hierarchically:
1. **System Environment Variables** (highest priority)
2. **Local `.env` File** (in working directory, excluded from git)
3. **`application.properties`** (fallback defaults in classpath)

To customize local settings, copy `.env.example` to `.env`:

```bash
# Windows PowerShell
Copy-Item .env.example .env

# Linux / macOS
cp .env.example .env
```

### Key Configuration Variables

| Variable | Default Value | Description |
| :--- | :--- | :--- |
| `SERVER_PORT` | `8080` | HTTP server port |
| `SERVER_HOST` | `0.0.0.0` | HTTP bind host |
| `APP_ENV` | `development` | Application environment name |
| `SQL_JDBC_URL` | `jdbc:postgresql://localhost:5432/banking_ledger` | SQL Ledger JDBC connection URL |
| `SQL_USER` | `banking_user` | SQL user |
| `SQL_PASSWORD` | `banking_password` | SQL password (masked in logs) |
| `SQL_MAX_POOL_SIZE`| `10` | Maximum HikariCP pool connections |
| `MONGO_URI` | `mongodb://banking_user:banking_password@localhost:27017/banking_audit?authSource=admin` | MongoDB connection URI |
| `MONGO_DATABASE` | `banking_audit` | Target MongoDB database |

---

## 6. Building and Running the Application

### Using the Maven Wrapper (Recommended)

* **Windows PowerShell**:
  ```powershell
  # Compile and run unit tests
  .\mvnw.cmd clean test

  # Run the application directly
  .\mvnw.cmd compile exec:java

  # Package standalone executable fat JAR
  .\mvnw.cmd package
  java -jar target/financial-audit-engine-1.0.0-SNAPSHOT.jar
  ```

* **Linux / macOS**:
  ```bash
  # Compile and run unit tests
  ./mvnw clean test

  # Run the application directly
  ./mvnw compile exec:java

  # Package standalone executable fat JAR
  ./mvnw package
  java -jar target/financial-audit-engine-1.0.0-SNAPSHOT.jar
  ```

---

## 7. Health Check Verification

When the application starts, it performs an automatic startup connectivity check for both databases. Once running, you can inspect the health status at:

```bash
curl -i http://localhost:8080/health
```

### Sample Health Check Response (`HTTP 200 OK`)
```json
{
  "status": "UP",
  "components": {
    "sql": {
      "healthy": true,
      "latencyMs": 4,
      "message": "Connected successfully to jdbc:postgresql://localhost:5432/banking_ledger"
    },
    "mongo": {
      "healthy": true,
      "latencyMs": 3,
      "message": "Connected successfully to database: banking_audit"
    }
  }
}
```

If any database connection fails or times out, the endpoint returns `HTTP 503 Service Unavailable` with `status: "DEGRADED"` and error details.

---

## 8. Financial Transfer API (Phase 3)

### Execute Money Transfer: `POST /api/transfer`
Executes an atomic transfer between two accounts within a single SQL transaction.

**Request Payload:**
```json
{
  "sourceAccountId": "acc-1",
  "destinationAccountId": "acc-2",
  "amount": 50.00
}
```

**Success Response (`HTTP 200 OK`):**
```json
{
  "success": true,
  "transferId": "tx-af064785-d51c-4ca1-a13d-a5fd1fb455bd",
  "sourceAccountId": "acc-1",
  "destinationAccountId": "acc-2",
  "amount": 50.00,
  "currency": "USD",
  "status": "COMPLETED",
  "timestamp": "2026-11-19T10:54:25.002925Z",
  "sourceBalance": 50.00,
  "destinationBalance": 100.00,
  "message": "Transfer completed successfully."
}
```

**Error Responses:**
* `HTTP 400 Bad Request`: Validation failure (negative amount, invalid decimals, missing fields, or source == destination).
* `HTTP 400 Bad Request`: Insufficient funds (`{"success":false,"error":"INSUFFICIENT_FUNDS","message":"..."}`).
* `HTTP 404 Not Found`: Account does not exist (`{"success":false,"error":"ACCOUNT_NOT_FOUND","message":"..."}`).

### Account Management API (Helper Endpoints)
* `POST /api/accounts`: Creates an account with an initial balance (e.g. `{"id":"acc-1","initialBalance":100.00}`).
* `GET /api/accounts/{id}`: Retrieves account balance and details.

---

## 9. Concurrency Protection & Deadlock Prevention (Phase 4)

To satisfy the assessment's **Concurrent Balance Updates** requirement, the application employs a multi-layered database-level concurrency strategy:

1. **Pessimistic Row-Level Locking (`SELECT ... FOR UPDATE`)**:
   * Prior to balance checks and mutations, the account rows involved in a transfer are locked using `SELECT ... FOR UPDATE` inside the active SQL transaction.
   * Concurrent transactions targeting the same account are blocked by the database engine until the in-flight transaction commits or rolls back, ensuring balance reads never observe stale data.

2. **Global Canonical Lock Ordering (Deadlock Prevention)**:
   * To prevent deadlocks when concurrent transfers between the same two accounts arrive in opposite directions ($A \rightarrow B$ and $B \rightarrow A$), account IDs are sorted lexicographically (`min(A, B)` then `max(A, B)`).
   * All transactions acquire row locks in this exact deterministic order, mathematically eliminating circular wait conditions and lock contention deadlocks.

3. **Atomic Conditional Updates (Defense-in-Depth)**:
   * Debits are executed with conditional SQL: `UPDATE accounts SET balance = balance - ?, updated_at = ? WHERE id = ? AND balance >= ?;`.
   * Combined with the table-level constraint `CHECK (balance >= 0)`, the database guarantees that accounts can never be overdrawn under any concurrency scenario.

---

## 10. Transaction & Audit Log Consistency (Phase 5 — Requirement 1)

To address **Problem Area 1: Transaction & Audit Log Consistency**, the application implements the **Transactional Outbox Pattern** to guarantee consistency between the SQL Primary Ledger and the MongoDB Audit Store without requiring distributed transactions (2PC).

### 1. Problem & Root Cause
* **Problem**: In a dual-database architecture, a money transfer updates balances in SQL, followed by an audit write to MongoDB. If MongoDB is temporarily unavailable or times out, a naive implementation returns `200 OK` while silently losing the audit event forever.
* **Root Cause**: SQL and MongoDB are distinct, independent distributed systems. Network partitions or temporary downtime between the application and MongoDB during the second write create an unrecoverable failure window.

### 2. Solution & Architectural Design
* **Transactional Outbox (`outbox_events` table in SQL)**:
  * When a transfer is executed, balance debits/credits, the `transfers` ledger row, and an `outbox_events` record are saved and committed **atomically within the same SQL ACID transaction**.
  * If the SQL transaction fails or rolls back, neither the balance changes nor the outbox event exist.
* **Defined Success Guarantee**:
  * The transfer API (`POST /api/transfer`) reports success (`HTTP 200 OK`) **if and only if** the financial transaction and its durable outbox event have successfully committed together in SQL.
  * MongoDB delivery occurs asynchronously; a temporary MongoDB outage will never fail a valid transfer or lose an audit log.
* **Resilient Outbox Worker (`OutboxWorker`)**:
  * A background daemon continuously polls `outbox_events WHERE status = 'PENDING'`.
  * It attempts delivery to MongoDB. Upon success, the SQL event is marked `PUBLISHED` with a completion timestamp.
  * If MongoDB is unreachable, the worker records the failure and increments `retry_count` in SQL, leaving the event `PENDING` for the next retry cycle without crashing or losing data.
* **Idempotency & Replay Protection (`MongoAuditRepository`)**:
  * MongoDB's `audit_logs` collection enforces a **unique index on `eventId`**.
  * Writes use an idempotent upsert (`replaceOne(eq("eventId", id), doc, upsert=true)`). At-least-once delivery retries never produce duplicate audit documents.
  * The worker strictly transfers data from `outbox_events` to MongoDB; duplicate event delivery never alters account balances or duplicates financial transfers.

```
Client  ──[POST /api/transfer]──>  HttpServerManager
                                          │
                                          ▼
                                   TransferService
                                          │  (Single SQL ACID Transaction)
                                          ├──> Lock accounts (canonical order)
                                          ├──> Update balances (WHERE balance >= ?)
                                          ├──> INSERT INTO transfers
                                          └──> INSERT INTO outbox_events (status: 'PENDING')
                                          │
                                     COMMIT SQL
                                          │
Client  <──────[HTTP 200 OK]──────────────┘
                                    (Durable Success Guarantee)

                                   OutboxWorker (Background Daemon)
                                          │
                                          ├──> Poll outbox_events ('PENDING')
                                          ├──> Upsert into MongoDB audit_logs (unique eventId)
                                          └──> UPDATE outbox_events SET status = 'PUBLISHED'
                                               (Retries with error logging on MongoDB outage)
```

---

## 11. Secure Logging & Log Sanitization (Phase 6 — Requirement 3)

To satisfy **Assessment Requirement 3: Secure Logging and Log Sanitization**, the application introduces an enterprise-grade sanitization and redaction layer preventing sensitive credentials from leaking into application logs, console streams, or persistent databases.

### 1. Problem & Root Cause
* **Problem**: Incoming HTTP requests often contain sensitive data (e.g. `Authorization: Bearer <token>`, `password`, `credit_card`). Naive loggers and database audit writers persist entire raw payloads to disk or MongoDB, exposing customer credentials, payment information, and authentication tokens to unauthorized log inspection.
* **Root Cause**: Lack of an automated, centralized sanitization filter between raw transport inputs and logging/persistence sinks.

### 2. Solution Architecture
* **Enterprise Log Sanitizer (`LogSanitizer`)**:
  * **Nested Object & Array Traversal**: Recursively inspects Jackson `JsonNode` trees, `Document` objects, and Java `Map`/`List` structures to any depth. Sensitive keys (e.g., `password`, `token`, `authorization`, `credit_card`, `secret`, `apiKey`) are replaced with `"[REDACTED]"` while preserving valid schema structure and non-sensitive attributes.
  * **Strict Header Stripping**: The sanitizer strictly drops `Authorization` and `Proxy-Authorization` headers from persisted header documents and log output.
  * **Pattern-Based Regex Redaction**: Unstructured text and malformed payloads are scanned with regex patterns to mask 13-19 digit credit cards (`[REDACTED_CARD]`), JWT tokens (`[REDACTED_TOKEN]`), Bearer tokens (`Bearer [REDACTED]`), and inline key-value pairs.
  * **Fault-Tolerant & Non-Crashing**: Safely handles malformed/unexpected JSON, special characters, and newlines. All sanitization methods guarantee `never-crash` execution via internal fail-safes.
* **Logback Automatic Message Masking (`MaskingConverter`)**:
  * Implemented a custom Logback `MessageConverter` wired into `logback.xml` for `%msg`.
  * Every log event across all threads and components automatically runs through `LogSanitizer` before reaching console or file output.
* **Persistent MongoDB Sanitization (`MongoAuditRepository`)**:
  * All transaction audit events (`saveAuditEvent`) and incoming HTTP request traces (`saveRequestAudit`) are sanitized prior to BSON document creation and insertion.

```
Incoming HTTP Request  ───>  TransferHandler
                                    │
                                    ├──> LogSanitizer.sanitizeJson(body) ──> Logger.info (%msg auto-masked)
                                    ├──> LogSanitizer.sanitizeHeaders()   ──> [Authorization DROPPED]
                                    │
                                    ▼
                         MongoAuditRepository.saveRequestAudit()
                                    │  (Deep BSON Document Sanitization)
                                    ▼
                         MongoDB [request_logs / audit_logs]
                         - No Authorization headers
                         - All passwords / tokens / cards: [REDACTED]
                         - Valid structured JSON preserved
```

---

## 12. Refresh Token Rotation & Replay Detection (Phase 7 — Requirement 4)

To satisfy **Assessment Requirement 4: Refresh Token Rotation and Replay Detection**, the application implements a secure authentication subsystem featuring automatic token rotation, replay attack detection, session revocation, and concurrency protection.

### 1. Problem & Root Cause
* **Problem**: In traditional refresh-token systems, static refresh tokens remain valid for days or weeks. If an attacker intercepts or steals a refresh token, they can indefinitely mint new access tokens. Additionally, if the token store persists raw refresh tokens, database leaks or unauthorized database reads compromise all active user sessions.
* **Root Cause**: Long-lived static tokens and unhashed credential persistence create an ongoing attack surface. Without replay detection and automatic invalidation of descendant tokens, token theft goes undetected.

### 2. Solution Architecture & Security Guarantees
* **Safe Token Storage (SHA-256 Hashing)**:
  * Raw refresh tokens (`rt-<uuid>.<entropy>`) are **never persisted** in SQL or MongoDB.
  * Only cryptographically secure SHA-256 digests (`token_hash`) are stored in the `refresh_tokens` table.
  * An attacker who gains read access to the SQL database cannot authenticate or forge valid refresh tokens.
* **Strict Token Rotation**:
  * Every successful call to `POST /auth/refresh` invalidates the submitted token by updating its status to `ROTATED`, linking it to its successor via `replaced_by_hash`, and recording `rotated_at`.
  * A new cryptographically random refresh token is generated and persisted with status `ACTIVE`.
  * The token family lineage (`family_id`) is preserved across rotations.
* **Replay Attack Detection & Complete User Revocation**:
  * If an already rotated token is re-submitted (e.g. an attacker replaying an intercepted token or a compromised client reusing an old token):
    1. The system flags a critical security breach (`TokenReplayException`).
    2. **All active tokens and sessions belonging to that user are immediately revoked** (`UPDATE refresh_tokens SET status = 'REVOKED', revoked_at = ? WHERE user_id = ? AND status != 'REVOKED'`).
    3. The request is rejected immediately with **`HTTP 401 Unauthorized`** (`{"success":false,"error":"UNAUTHORIZED","message":"Refresh token reuse detected. All sessions revoked."}`).
    4. Any subsequent attempt to use previously valid tokens from that user family is rejected with `HTTP 401 Unauthorized`.
* **Database-Level Concurrency Protection**:
  * To eliminate race conditions where an attacker and legitimate client (or concurrent mobile requests) present the same token simultaneously, `RefreshTokenRepository.findByHashForUpdate()` acquires a pessimistic row lock (`SELECT ... FOR UPDATE`) inside the active transaction.
  * Concurrent refresh requests for the same token are serialized. The first request rotates the token to `ROTATED` and commits; the second request reads the updated `ROTATED` state, detects the replay attack, revokes all sessions, and fails with `401 Unauthorized`.

```
Client                             HttpServerManager / AuthService                       SQL Ledger (refresh_tokens)
  │                                               │                                                  │
  ├─── POST /auth/login ─────────────────────────>│                                                  │
  │    {"username":"alice","password":"..."}      ├── Hash password & verify ───────────────────────>│
  │                                               ├── Generate Token A & TokenHashA                  │
  │                                               └── INSERT refresh_tokens (TokenHashA, ACTIVE) ───>│
  │<── HTTP 200 OK (accessToken, Token A) ────────┘                                                  │
  │                                                                                                  │
  │                                                                                                  │
  ├─── POST /auth/refresh ───────────────────────>│                                                  │
  │    {"refreshToken":"<Token A>"}               ├── SELECT ... WHERE token_hash = ? FOR UPDATE ────>│ (Row Lock)
  │                                               ├── Status is ACTIVE -> Valid rotation             │
  │                                               ├── UPDATE Token A (status: ROTATED) ─────────────>│
  │                                               ├── INSERT Token B (status: ACTIVE) ──────────────>│
  │                                               └── COMMIT SQL transaction ────────────────────────>│ (Lock Released)
  │<── HTTP 200 OK (accessToken, Token B) ────────┘                                                  │
  │                                                                                                  │
  │                                                                                                  │
  ├─── [REPLAY ATTACK] POST /auth/refresh ───────>│                                                  │
  │    {"refreshToken":"<Token A>"}               ├── SELECT ... WHERE token_hash = ? FOR UPDATE ────>│ (Row Lock)
  │                                               ├── Status is ROTATED! -> REPLAY DETECTED!         │
  │                                               ├── UPDATE refresh_tokens SET status='REVOKED' ────>│ (All Alice's Sessions)
  │                                               └── COMMIT revocation transaction ─────────────────>│
  │<── HTTP 401 Unauthorized ─────────────────────┘                                                  │
  │    {"success":false,"error":"UNAUTHORIZED",                                                      │
  │     "message":"Refresh token reuse detected. All sessions revoked."}                             │
  │                                                                                                  │
  │                                                                                                  │
  ├─── POST /auth/refresh with Token B ──────────>│                                                  │
  │    {"refreshToken":"<Token B>"}               ├── Token B is now REVOKED!                        │
  │<── HTTP 401 Unauthorized ─────────────────────┘                                                  │
```

### 3. Authentication API Endpoints
* **`POST /auth/login`**: Authenticates user credentials and issues an access token (15-min lifetime) and initial refresh token.
  * Request: `{"username": "alice", "password": "SecurePassword123!"}`
  * Response (`HTTP 200 OK`): `{"success": true, "accessToken": "at-...", "refreshToken": "rt-...", "tokenType": "Bearer", "expiresInSeconds": 900, "userId": "usr-...", "message": "Authentication successful."}`
  * Invalid credentials return `HTTP 401 Unauthorized`.
* **`POST /auth/refresh`**: Rotates the submitted refresh token, issuing a fresh access token and new refresh token.
  * Request: `{"refreshToken": "rt-..."}`
  * Success Response (`HTTP 200 OK`): `{"success": true, "accessToken": "at-new...", "refreshToken": "rt-new...", ...}`
  * Replayed, expired, revoked, or invalid tokens return `HTTP 401 Unauthorized`.

---

## 13. Live Log Streaming & Resource Cleanup (Phase 8 — Requirement 5)

To satisfy **Assessment Requirement 5: Live Log Streaming and Resource Cleanup**, the application introduces an enterprise-grade Server-Sent Events (SSE) streaming engine with zero-leak resource lifecycle management.

### 1. Problem & Root Cause
* **Problem**: In long-lived streaming endpoints (such as `GET /api/logs/stream`), clients frequently disconnect abruptly (browser tab closure, network drop, client process termination). Naive streaming implementations fail to detect severed TCP connections promptly. Consequently:
  * MongoDB database cursors remain open on the database server.
  * Internal event listeners and push subscribers continue to accumulate in memory.
  * Background threads and heartbeat timers remain scheduled indefinitely.
  * Over time under high concurrency, this leads to connection exhaustion, memory bloat, and `OutOfMemoryError`.
* **Root Cause**: Lack of automated, centralized resource lifecycle tracking that binds cursors, listeners, network sockets, and timers to the client connection lifecycle.

### 2. Solution Architecture & Lifecycle Guarantees
* **Central Resource Coordinator (`LogStreamManager`)**:
  * Tracks every active streaming session (`LogStreamSession`), open MongoDB cursor (`TrackedCursor`), registered listener (`StreamEventListener`), and scheduled heartbeat timer (`ScheduledFuture`).
  * Provides real-time metrics (`activeStreamCount`, `openCursorCount`, `activeListenerCount`, `activeTimerCount`) and a verified leak check (`isResourceClean()`).
* **Tracked Mongo Cursor Wrapper (`TrackedCursor`)**:
  * Implements `MongoCursor<Document>` and `AutoCloseable`.
  * Automatically registers with `LogStreamManager` upon instantiation and unregisters on close.
  * Guarantees idempotent closing (`AtomicBoolean`) ensuring cursors are closed immediately on batch completion, stream errors, or client aborts.
* **Keep-Alive Heartbeat & Disconnect Detection**:
  * Periodically sends SSE comments (`: ping\n\n`) and flushes the socket.
  * In standard TCP/IP networking, a closed client socket throws an immediate `IOException` (e.g. `Connection reset by peer` or `Broken pipe`) on flush.
  * Disconnected clients are detected within milliseconds, terminating the virtual thread and triggering immediate cleanup.
* **Guaranteed Cleanup Triggers**:
  All resources (cursors, sockets, streams, timers, listeners, background virtual threads) are guaranteed to be cleaned up when:
  1. **Client disconnects** (TCP RST / FIN detected during write or flush).
  2. **HTTP response closes** (stream ends normally or via server limit).
  3. **Request is aborted** (thread interruption or timeout).
  4. **MongoDB fails** (`MongoException` caught; cursor released and session closed).
  5. **Streaming encounters an error** (unhandled exception caught in `finally`).
  6. **Server shuts down** (`LogStreamManager.closeAll()` cleans up all sessions and cursors).

```
Client                                     LogStreamHandler / Session                          MongoDB
  │                                                    │                                          │
  ├─── GET /api/logs/stream ──────────────────────────>│                                          │
  │<── 200 OK (text/event-stream) ─────────────────────┤                                          │
  │<── event: connected ({"streamId":"..."}) ──────────┤                                          │
  │                                                    ├── Register LogStreamSession              │
  │                                                    ├── Register StreamEventListener           │
  │                                                    ├── Open TrackedCursor ───────────────────>│
  │<── event: log ({"eventId":"evt-1",...}) ───────────┤                                          │
  │                                                    ├── Close TrackedCursor ──────────────────>│ (Released)
  │<── : ping (Heartbeat) ─────────────────────────────┤                                          │
  │                                                    │                                          │
  │  [CLIENT TERMINATES / SOCKET CLOSED]               │                                          │
  │                                                    │                                          │
  │                                                    ├── Next write/flush throws IOException    │
  │                                                    ├── LogStreamSession.close() triggered     │
  │                                                    │   ├── Cancel heartbeat timer             │
  │                                                    │   ├── Remove StreamEventListener         │
  │                                                    │   ├── Close any active TrackedCursor ───>│
  │                                                    │   ├── Close HttpExchange & socket        │
  │                                                    │   └── Unregister from LogStreamManager   │
  │                                                    └── ZERO RESOURCES ACCUMULATE              │
```

### 3. Log Streaming API: `GET /api/logs/stream`
* **Query Parameters (Optional)**:
  * `limit`: Maximum number of log events to stream before closing normally (e.g. `?limit=10`). Defaults to `-1` (infinite).
  * `fromBeginning`: If `true` (default), replays existing audit logs before tailing new ones.
  * `heartbeatMs`: Heartbeat ping interval in milliseconds (default: `250ms`, `50ms` in stress tests).
  * `pollIntervalMs`: Cursor polling interval in milliseconds (default: `100ms`).

---

## 14. Timestamp Consistency & Unified Chronological Timeline (Phase 9 — Requirement 6)

To satisfy **Assessment Requirement 6: Timestamp Consistency**, the application standardizes all timestamp creation, persistence, serialization, and cross-datastore reconciliation to UTC with strict ISO-8601 millisecond precision.

### 1. Problem & Root Cause
* **Problem**: In distributed systems persisting financial and audit records across polyglot datastores (SQL Primary Ledger and MongoDB Audit Store), inconsistent timestamp handling causes serious data divergence:
  * Default JDBC conversions use the local JVM's default timezone (e.g. `America/New_York` or `Asia/Kolkata`), shifting UTC instants by arbitrary hourly offsets on database writes and reads.
  * Standard Java ISO-8601 formatting (`DateTimeFormatter.ISO_INSTANT`) can output varying precision (e.g. 9 nanosecond digits or omit `.000` on exact second boundaries), breaking lexically sortable representations and external consumer parsers.
  * Without uniform UTC millisecond standardization, events interleaved across SQL (`transfers`, `outbox_events`) and MongoDB (`audit_logs`, `request_logs`) cannot be sorted into a reliable chronological audit trail.
* **Root Cause**: Reliance on implicit JVM timezone conversions and lack of centralized, standardized formatting and parsing policies across datastores and APIs.

### 2. Solution Architecture & Technical Implementation
* **Standardized UTC ISO-8601 Convention (`DateTimeUtils`)**:
  * **Strict UTC Time Zone**: All timestamps are anchored to `ZoneOffset.UTC` (explicit `Z` suffix).
  * **Strict 3-Digit Millisecond Precision**: Uses the pattern `uuuu-MM-dd'T'HH:mm:ss.SSS'Z'` (e.g. `2026-08-31T12:00:00.123Z`). Round seconds retain explicit `.000Z`; sub-millisecond nanoseconds are truncated cleanly without round-off jumps.
  * **Strict Lexical Sortability**: Because all strings adhere to identical UTC representation, fixed length (24 characters), and chronological formatting, lexicographical string comparison is guaranteed to match chronological `Instant` comparison.
* **Timezone-Invariant SQL / JDBC Conversions**:
  * All JDBC `PreparedStatement.setTimestamp()` and `ResultSet.getTimestamp()` calls pass an explicit `Calendar.getInstance(TimeZone.getTimeZone("UTC"))`.
  * Guarantees zero hourly drift or shifting of instants regardless of the JVM's default time zone or host OS locale.
* **Standardized Datastore Persistence**:
  * **SQL Primary Ledger**: `transfers`, `accounts`, `outbox_events`, `refresh_tokens`, and `users` store timestamps using UTC millisecond precision.
  * **MongoDB Audit Store**: `audit_logs` and `request_logs` persist ISO-8601 UTC strings in `timestamp` and `persistedAt`.
  * **API Responses**: All JSON payloads (e.g., `TransferResponse`, `TimelineResponse`, SSE log events) format timestamps with `DateTimeUtils.formatIsoMillis`.
* **Cross-Store Unified Timeline (`TimelineService` & `GET /api/timeline`)**:
  * Reads events from the SQL Ledger (`transfers`), SQL Outbox (`outbox_events`), MongoDB Audit Store (`audit_logs`), and MongoDB Request Logs (`request_logs`).
  * Normalizes them into unified `TimelineEvent` records implementing `Comparable<TimelineEvent>` based on instant and millisecond timestamp.
  * Produces an ascending, chronologically ordered cross-store timeline.
  * Supports filtering by account (`GET /api/timeline?account=<id>`).

```
SQL Ledger                  SQL Outbox                  MongoDB Audit Store          MongoDB Request Logs
 (transfers)             (outbox_events)                   (audit_logs)                 (request_logs)
      │                         │                               │                             │
      └─────────────────────────┼───────────────────────────────┼─────────────────────────────┘
                                │
                                ▼
                       TimelineService (UTC ISO-8601 Millisecond Normalizer)
                                │
                                ├── Convert to Instant & format to uuuu-MM-dd'T'HH:mm:ss.SSS'Z'
                                ├── Combine and sort: Collections.sort(timeline)
                                │
                                ▼
                       GET /api/timeline (HTTP 200 OK)
                       - Strict ascending chronological order
                       - 100% UTC with explicit 'Z'
                       - Exact 3-digit millisecond precision (.SSSZ)
```

### 3. Unified Timeline API: `GET /api/timeline`
* **Query Parameters**:
  * `account` (Optional): Filter timeline to events associated with a specific account ID (e.g. `GET /api/timeline?account=acc-1`). If omitted, returns the complete combined timeline across SQL and MongoDB.
* **Response Payload (`HTTP 200 OK`)**:
```json
{
  "success": true,
  "count": 4,
  "timestamp": "2026-08-31T12:00:01.000Z",
  "events": [
    {
      "eventId": "tx-1",
      "source": "SQL_LEDGER",
      "eventType": "TRANSFER_RECORD",
      "timestamp": "2026-08-31T12:00:00.100Z",
      "details": {
        "transferId": "tx-1",
        "sourceAccountId": "acc-A",
        "destinationAccountId": "acc-B",
        "amount": "10.00",
        "currency": "USD",
        "status": "COMPLETED"
      }
    },
    {
      "eventId": "outbox-1",
      "source": "SQL_OUTBOX",
      "eventType": "TRANSFER_COMPLETED",
      "timestamp": "2026-08-31T12:00:00.200Z",
      "details": {
        "aggregateType": "TRANSFER",
        "aggregateId": "tx-1",
        "status": "PENDING",
        "retryCount": 0
      }
    },
    {
      "eventId": "audit-1",
      "source": "MONGO_AUDIT",
      "eventType": "TRANSFER_AUDIT",
      "timestamp": "2026-08-31T12:00:00.300Z",
      "details": {
        "sourceAccountId": "acc-A",
        "amount": "10.00"
      }
    },
    {
      "eventId": "req-1",
      "source": "MONGO_REQUEST",
      "eventType": "HTTP_REQUEST",
      "timestamp": "2026-08-31T12:00:00.400Z",
      "details": {
        "method": "POST",
        "path": "/api/transfer",
        "statusCode": 200
      }
    }
  ],
  "message": "Timeline retrieved successfully."
}
```

---

## 15. Automated Tests

Run the full test suite using the Maven wrapper:

```bash
.\mvnw.cmd test
```

The test suite contains **67 automated tests** across configuration, database connectivity, transfer service, HTTP APIs, concurrency, outbox consistency, log sanitization, token rotation, live log streaming, and timestamp consistency:
1. `AppConfigTest` (3 tests):
   * Default property loading from classpath.
   * Override resolution via `.env` file.
   * Automatic redaction of sensitive credentials in logs.
2. `DatabaseHealthCheckTest` (6 tests):
   * SQL connection pool initialization and query verification (`SELECT 1`).
   * MongoDB client initialization and cluster `ping` command verification.
   * Combined health check coordination via `DatabaseManager`.
   * Graceful degradation and error handling when databases are unreachable.
   * Embedded `/health` HTTP endpoint validation over live HTTP socket.
3. `TransferServiceTest` (7 tests):
   * Atomic balance deduction and credit across accounts.
   * Atomic persistence of durable SQL outbox event on success.
   * Automatic rollback when source account has insufficient funds (no outbox event created).
   * Missing source or destination account validation.
   * Input validation: identical accounts, negative/zero amounts, excessive decimal places.
4. `TransferApiTest` (9 tests):
   * HTTP 200 OK on valid transfer request with response payload assertions.
   * HTTP 400 Bad Request on insufficient funds.
   * HTTP 404 Not Found on missing accounts.
   * HTTP 400 Bad Request on negative amount.
   * HTTP 400 Bad Request on malformed JSON payload.
   * HTTP 405 Method Not Allowed on non-POST requests.
   * **Concurrent HTTP Transfers**: 15 concurrent HTTP requests to `POST /api/transfer` against a $50 balance, proving 5 succeed, 10 fail with 400 `INSUFFICIENT_FUNDS`, and final balance is strictly $0.00.
   * **Sanitized Request Audit**: Proves incoming requests with `Authorization: Bearer <token>` and sensitive fields persist to MongoDB with `Authorization` omitted and secrets redacted.
   * **HTTP Transfer During MongoDB Outage**: HTTP `POST /api/transfer` returns 200 OK and durably persists SQL outbox event even when MongoDB is offline.
5. `ConcurrentTransferTest` (2 tests — Assessment Test 1):
   * **50 Concurrent Transfers**: Starts with source balance $100.00. Releases 50 concurrent worker threads simultaneously using `CountDownLatch`. Exactly 10 succeed, exactly 40 fail with `InsufficientFundsException`. Final source balance is strictly $0.00, destination balance is $100.00, and exactly 10 transfer records are persisted.
   * **Bidirectional Deadlock Prevention**: 25 concurrent $A \rightarrow B$ and 25 concurrent $B \rightarrow A$ transfers running simultaneously. All 50 succeed with zero deadlocks due to canonical lock ordering.
6. `AuditConsistencyTest` (5 tests — Assessment Test 2):
   * **Atomic Outbox Commit**: Verifies transfer balance updates, ledger record, and SQL outbox event commit atomically in a single transaction.
   * **Rollback Isolation**: Verifies that failed transfers roll back completely and never create orphaned outbox events.
   * **Asynchronous MongoDB Delivery**: Verifies background worker delivers pending outbox events to MongoDB and updates SQL outbox status to `PUBLISHED`.
   * **Simulated MongoDB Outage, Recovery & Idempotency**:
     1. Simulates complete MongoDB outage by forcefully shutting down the MongoDB server.
     2. Transfers executed during the outage succeed with 200 OK and durable SQL outbox persistence.
     3. Worker poll runs during outage, logs failure, increments retry count, and safely keeps event `PENDING` without crashing or touching balances.
     4. MongoDB is restored; worker resumes and delivers the pending event to MongoDB, marking the SQL event `PUBLISHED`.
     5. Forced re-delivery verifies idempotency: unique `eventId` index ensures no duplicate documents in MongoDB, and financial balances are never duplicated.
   * **Concurrent Outbox Consistency**: 20 concurrent transfers executed simultaneously; all 20 create atomic outbox events in SQL, and the worker delivers all 20 to MongoDB with zero loss.
7. `LogSanitizationTest` (9 tests — Assessment Test 5):
   * **Top-Level Sensitive Fields**: Redacts `password`, `token`, `authorization`, and `credit_card` in JSON while preserving safe fields.
   * **Nested Sensitive Fields**: Recursively traverses nested JSON structures (`user.credentials.password`, `metadata.client_secret`) and redacts them.
   * **Array Sensitive Fields**: Recursively sanitizes objects within JSON arrays.
   * **Credit Card Masking**: Redacts 13-19 digit credit card numbers in unstructured text to `[REDACTED_CARD]`.
   * **JWT & Bearer Token Masking**: Masks `Bearer <token>` and standalone JWT tokens in unstructured strings to `Bearer [REDACTED]` and `[REDACTED_TOKEN]`.
   * **Authorization Header Stripping**: Proves `Authorization` and `Proxy-Authorization` headers are completely removed from header maps.
   * **Special Characters & Newlines**: Safely handles CRLF injection, Unicode, quotes, and newlines without breaking JSON validity.
   * **Malformed & Unexpected Input**: Safely handles truncated JSON, broken syntax, and query strings without crashing.
   * **Persisted Log Verification**: Inspects MongoDB audit collection to prove credentials, tokens, credit cards, and `Authorization` headers are never stored.
8. `AuthServiceTest` (8 tests — Assessment Test 3 Unit/Service):
   * **Hashed Token Storage**: Verifies login generates cryptographically strong tokens and persists only SHA-256 digests in SQL; raw tokens never exist in the database.
   * **Invalid Credentials**: Verifies login with an invalid password throws `InvalidCredentialsException`.
   * **Login Validation**: Rejects null, empty, or blank usernames and passwords.
   * **Token Rotation**: Verifies successful refresh marks old token `ROTATED`, sets `replaced_by_hash`, and persists new token as `ACTIVE` with family lineage preserved.
   * **Replay Detection & User Session Revocation**: Reusing a rotated token triggers `TokenReplayException`, revokes all active tokens for that user (`countActiveTokensForUser == 0`), and invalidates all successor tokens.
   * **Expired Token Handling**: Verifies refresh with an expired token is rejected.
   * **Non-Existent Token Handling**: Verifies unknown refresh tokens are rejected.
   * **Concurrent Refresh Protection**: 10 simultaneous threads attempting to refresh the exact same token. Exactly 1 succeeds in rotating; all others are caught by row-locking and replay defense with zero data corruption.
9. `AuthApiTest` (7 tests — Assessment Test 3 HTTP API):
   * **HTTP Login Success**: `POST /auth/login` returns 200 OK with `accessToken`, `refreshToken`, and user metadata.
   * **HTTP Login Invalid Credentials**: `POST /auth/login` with bad password returns 401 Unauthorized.
   * **HTTP Login Validation**: `POST /auth/login` with blank fields returns 400 Bad Request.
   * **HTTP Refresh Success**: `POST /auth/refresh` returns 200 OK with rotated tokens.
   * **HTTP Replay Detection**: `POST /auth/refresh` with replayed token returns 401 Unauthorized, revokes all user sessions, and causes subsequent refreshes with descendant tokens to return 401 Unauthorized.
   * **Concurrent HTTP Refresh Race**: Simultaneous HTTP calls with the same token result in exactly 1 `HTTP 200 OK` and 1 `HTTP 401 Unauthorized`.
   * **Security & Audit Sanitization**: Verifies passwords, tokens, and Authorization headers sent to `/auth/login` are masked in MongoDB request logs.
10. `LogStreamingTest` (6 tests — Assessment Test 4 & Requirement 5):
    * **100 Simultaneous Streams Stress Test Across Multiple Cycles**: Opens 100 simultaneous streams concurrently using Java 21 Virtual Threads. Forcefully closes all 100 client connections simultaneously (TCP RST). Repeats for 3 cycles (300 streams total). Verifies all cursors, streams, listeners, and timers are released (`isResourceClean() == true`, `activeStreams == 0`, `openCursors == 0`). Verifies memory remains stable.
    * **Live Log Streaming**: Verifies client receives initial `connected` event followed by real-time `event: log` events as transactions occur, with sensitive credentials properly masked.
    * **MongoDB Outage Resiliency**: Verifies that when MongoDB fails mid-stream, active streams terminate gracefully and release all cursor and network resources without hanging or leaking.
    * **Normal Stream Completion with Limit**: Verifies `?limit=2` delivers exactly 2 events and terminates normally with full cleanup.
    * **Server Shutdown Teardown**: Verifies server shutdown triggers immediate cleanup of all active streams and cursors.
    * **HTTP Method Validation**: Verifies `POST /api/logs/stream` returns 405 Method Not Allowed.
11. `TimestampConsistencyTest` (5 tests — Assessment Requirement 6 & Test 6):
    * **UTC Formatting & Millisecond Precision**: Verifies `DateTimeUtils.formatIsoMillis` produces standardized strings adhering to `uuuu-MM-dd'T'HH:mm:ss.SSS'Z'` with explicit `Z` suffix and 3-digit millisecond precision, including explicit `.000Z` on round second boundaries and clean truncation of sub-millisecond nanoseconds.
    * **JDBC Timezone Invariance**: Writes timestamps to SQL under one JVM default timezone (`Asia/Tokyo` +09:00) and reads back under a different JVM default timezone (`America/New_York` -04:00) using explicit `Calendar.getInstance(TimeZone.getTimeZone("UTC"))`, proving zero drift across JVM timezones.
    * **Cross-Store Chronological Ordering**: Interleaves events across the SQL ledger (`transfers`), SQL outbox (`outbox_events`), MongoDB audit logs (`audit_logs`), and MongoDB request logs (`request_logs`) with staggered millisecond timestamps. Combines them into a single timeline and verifies:
      1. All events have UTC timestamps ending in `Z`.
      2. All timestamps match the exact ISO-8601 millisecond pattern (`^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$`).
      3. Strict ascending chronological ordering is preserved across both datastores.
      4. Lexicographical string sorting matches chronological instant ordering.
    * **Account-Filtered Timeline**: Verifies `GET /api/timeline?account=<id>` filters events relevant to the account while maintaining strict chronological sorting.
    * **GET /api/timeline HTTP Endpoint**: Verifies live HTTP responses return `200 OK`, valid JSON timeline structure, top-level UTC timestamp, and sorted chronological event arrays.

---

## 16. Assessment Requirements Compliance Matrix

| Requirement | Description | Primary Classes & Components | Test Suite | Status |
|:---|:---|:---|:---|:---|
| **Req 1** | **Transaction & Audit Log Consistency** | `TransferService`, `OutboxRepository`, `OutboxWorker`, `MongoAuditRepository` | `AuditConsistencyTest` | **COMPLETED & VERIFIED** |
| **Req 2** | **Concurrency Protection** | `AccountRepository`, `TransferService` (Pessimistic Row Locking `FOR UPDATE`, Canonical ID Ordering) | `ConcurrentTransferTest` | **COMPLETED & VERIFIED** |
| **Req 3** | **Secure Logging & Log Sanitization** | `LogSanitizer`, `MaskingConverter`, `MongoAuditRepository` | `LogSanitizationTest` | **COMPLETED & VERIFIED** |
| **Req 4** | **Refresh Token Rotation & Replay Detection** | `AuthService`, `RefreshTokenRepository`, `AuthHandler` (SHA-256 Hashing, Family Revocation, Concurrency Lock) | `AuthServiceTest`, `AuthApiTest` | **COMPLETED & VERIFIED** |
| **Req 5** | **Live Log Streaming & Resource Cleanup** | `LogStreamManager`, `TrackedCursor`, `LogStreamSession`, `LogStreamHandler` (SSE, TCP RST detection, zero leaks) | `LogStreamingTest` | **COMPLETED & VERIFIED** |
| **Req 6** | **Timestamp Consistency** | `DateTimeUtils`, `TimelineService`, `TimelineHandler`, `TransferRepository`, `OutboxRepository`, `MongoAuditRepository` | `TimestampConsistencyTest` | **COMPLETED & VERIFIED** |



