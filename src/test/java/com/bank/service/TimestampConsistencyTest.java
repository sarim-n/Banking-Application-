package com.bank.service;

import com.bank.config.AppConfig;
import com.bank.db.DatabaseManager;
import com.bank.db.DatabaseSchemaInitializer;
import com.bank.model.OutboxEvent;
import com.bank.model.TimelineEvent;
import com.bank.model.Transfer;
import com.bank.repository.AccountRepository;
import com.bank.repository.MongoAuditRepository;
import com.bank.repository.OutboxRepository;
import com.bank.repository.TransferRepository;
import com.bank.server.HttpServerManager;
import com.bank.util.DateTimeUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.bwaldvogel.mongo.MongoServer;
import de.bwaldvogel.mongo.backend.memory.MemoryBackend;
import org.bson.Document;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Automated tests for Assessment Requirement 6: Timestamp Consistency.
 * Verifies:
 * 1. UTC formatting and ISO-8601 string structure with exact millisecond precision (.SSSZ).
 * 2. Timezone invariance in SQL/JDBC conversions preventing instant drift across JVM timezones.
 * 3. Cross-store chronological ordering when combining events from SQL ledger/outbox and MongoDB audit/request logs.
 * 4. Account-filtered timeline chronological consistency.
 * 5. GET /api/timeline HTTP endpoint response validation.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TimestampConsistencyTest {

    private static final Pattern ISO_MILLIS_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$");

    private JdbcDataSource dataSource;
    private MongoServer mongoServer;
    private AppConfig appConfig;
    private DatabaseManager databaseManager;
    private AccountRepository accountRepository;
    private TransferRepository transferRepository;
    private OutboxRepository outboxRepository;
    private MongoAuditRepository mongoAuditRepository;
    private TimelineService timelineService;

    @BeforeAll
    void setUpAll() throws Exception {
        String dbName = "mem:time_test_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        DatabaseSchemaInitializer.initialize(dataSource);

        mongoServer = new MongoServer(new MemoryBackend());
        InetSocketAddress mongoAddress = mongoServer.bind();
        String mongoUri = "mongodb://" + mongoAddress.getHostString() + ":" + mongoAddress.getPort();

        appConfig = new AppConfig.Builder()
                .serverPort(0)
                .serverHost("127.0.0.1")
                .sqlJdbcUrl(dataSource.getUrl())
                .sqlUser("sa")
                .sqlPassword("")
                .sqlMaxPoolSize(10)
                .sqlMinIdle(2)
                .mongoUri(mongoUri)
                .mongoDatabase("test_timeline_db")
                .mongoConnectTimeoutMs(5000)
                .mongoServerSelectionTimeoutMs(5000)
                .build();

        databaseManager = new DatabaseManager(appConfig);

        accountRepository = new AccountRepository(dataSource);
        transferRepository = new TransferRepository(dataSource);
        outboxRepository = new OutboxRepository(dataSource);
        mongoAuditRepository = databaseManager.getMongoAuditRepository();

        timelineService = new TimelineService(transferRepository, outboxRepository, mongoAuditRepository);
    }

    @BeforeEach
    void cleanData() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM transfers;");
            stmt.execute("DELETE FROM outbox_events;");
            stmt.execute("DELETE FROM accounts;");
        }
        if (mongoAuditRepository != null) {
            mongoAuditRepository.getCollection().deleteMany(new Document());
            mongoAuditRepository.getRequestLogCollection().deleteMany(new Document());
        }
    }

    @AfterAll
    void tearDownAll() {
        if (databaseManager != null) {
            databaseManager.close();
        }
        if (mongoServer != null) {
            mongoServer.shutdownNow();
        }
    }

    @Test
    @DisplayName("1. UTC Formatting & Millisecond Precision: Standardized ISO-8601 with .SSSZ")
    void testUtcFormattingAndMillisecondPrecision() {
        // Test arbitrary instant
        Instant instant = Instant.parse("2026-08-31T14:45:30.123456789Z");
        String formatted = DateTimeUtils.formatIsoMillis(instant);

        assertNotNull(formatted);
        assertTrue(ISO_MILLIS_PATTERN.matcher(formatted).matches(),
                "Formatted timestamp must match ISO-8601 with 3 millisecond digits: " + formatted);
        assertEquals("2026-08-31T14:45:30.123Z", formatted);
        assertTrue(formatted.endsWith("Z"), "Must be explicitly UTC ending with Z");

        // Test boundary at exact round second (ensure .000 is NOT omitted)
        Instant roundSecond = Instant.parse("2026-08-31T14:45:30.000000000Z");
        String formattedRound = DateTimeUtils.formatIsoMillis(roundSecond);
        assertEquals("2026-08-31T14:45:30.000Z", formattedRound);
        assertTrue(ISO_MILLIS_PATTERN.matcher(formattedRound).matches());

        // Test parsing round-trip
        Instant parsed = DateTimeUtils.parseIsoMillis(formatted);
        assertEquals(instant.truncatedTo(ChronoUnit.MILLIS), parsed);

        // Test parsing offset timezones into normalized UTC Instant
        Instant fromOffset = DateTimeUtils.parseIsoMillis("2026-08-31T20:15:30.123+05:30");
        String normalizedUtc = DateTimeUtils.formatIsoMillis(fromOffset);
        assertEquals("2026-08-31T14:45:30.123Z", normalizedUtc);
    }

    @Test
    @DisplayName("2. JDBC Timezone Invariance: Instant preserved without shift across different JVM timezones")
    void testJdbcTimezoneInvarianceAcrossJvmTimezones() throws SQLException {
        TimeZone originalTz = TimeZone.getDefault();
        try {
            Instant originalInstant = Instant.parse("2026-08-31T10:15:30.456Z");

            // Save using one JVM timezone (e.g., Tokyo +09:00)
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"));
            String transferId = UUID.randomUUID().toString();

            try (Connection conn = dataSource.getConnection();
                 PreparedStatement stmt = conn.prepareStatement(
                         "INSERT INTO transfers (id, source_account_id, destination_account_id, amount, currency, status, created_at) " +
                                 "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                stmt.setString(1, transferId);
                stmt.setString(2, "acc-1");
                stmt.setString(3, "acc-2");
                stmt.setBigDecimal(4, new BigDecimal("50.00"));
                stmt.setString(5, "USD");
                stmt.setString(6, "COMPLETED");
                DateTimeUtils.setUtcTimestamp(stmt, 7, originalInstant);
                stmt.executeUpdate();
            }

            // Read back using a completely different JVM timezone (e.g., New York -04:00)
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));

            try (Connection conn = dataSource.getConnection();
                 PreparedStatement stmt = conn.prepareStatement("SELECT created_at FROM transfers WHERE id = ?")) {
                stmt.setString(1, transferId);
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next());
                    Instant retrievedInstant = DateTimeUtils.getUtcInstant(rs, "created_at");
                    assertNotNull(retrievedInstant);

                    assertEquals(originalInstant, retrievedInstant,
                            "JDBC UTC conversion must preserve exact instant across different JVM default timezones");
                    assertEquals("2026-08-31T10:15:30.456Z", DateTimeUtils.formatIsoMillis(retrievedInstant));
                }
            }

        } finally {
            TimeZone.setDefault(originalTz);
        }
    }

    @Test
    @DisplayName("3. Cross-Store Chronological Ordering: Interleaved events from SQL and MongoDB form sorted timeline")
    void testCrossStoreTimelineChronologicalOrdering() throws SQLException {
        Instant base = Instant.parse("2026-08-31T12:00:00.000Z");

        // Staggered timestamps:
        // T1: SQL Transfer (+100ms)
        // T2: SQL Outbox (+200ms)
        // T3: MongoDB Audit (+300ms)
        // T4: MongoDB Request Log (+400ms)
        // T5: SQL Transfer (+500ms)
        // T6: MongoDB Audit (+600ms)

        Instant t1 = base.plusMillis(100);
        Instant t2 = base.plusMillis(200);
        Instant t3 = base.plusMillis(300);
        Instant t4 = base.plusMillis(400);
        Instant t5 = base.plusMillis(500);
        Instant t6 = base.plusMillis(600);

        // 1. Insert SQL Transfer 1 (T1)
        transferRepository.saveTransfer(new Transfer("tx-1", "acc-A", "acc-B", new BigDecimal("10.00"), "USD", "COMPLETED", t1));

        // 2. Insert SQL Outbox Event (T2)
        outboxRepository.save(OutboxEvent.pending("outbox-1", "TRANSFER", "tx-1", "TRANSFER_COMPLETED", "{\"amount\":10}", t2));

        // 3. Insert MongoDB Audit Log (T3)
        Document audit1 = new Document()
                .append("eventId", "audit-1")
                .append("eventType", "TRANSFER_AUDIT")
                .append("timestamp", DateTimeUtils.formatIsoMillis(t3))
                .append("sourceAccountId", "acc-A")
                .append("amount", "10.00");
        mongoAuditRepository.saveAuditDocument(audit1);

        // 4. Insert MongoDB Request Log (T4)
        Document req1 = new Document()
                .append("id", "req-1")
                .append("method", "POST")
                .append("path", "/api/transfer")
                .append("timestamp", DateTimeUtils.formatIsoMillis(t4))
                .append("statusCode", 200);
        mongoAuditRepository.saveRequestDocument(req1);

        // 5. Insert SQL Transfer 2 (T5)
        transferRepository.saveTransfer(new Transfer("tx-2", "acc-B", "acc-A", new BigDecimal("5.00"), "USD", "COMPLETED", t5));

        // 6. Insert MongoDB Audit Log 2 (T6)
        Document audit2 = new Document()
                .append("eventId", "audit-2")
                .append("eventType", "TRANSFER_AUDIT")
                .append("timestamp", DateTimeUtils.formatIsoMillis(t6))
                .append("sourceAccountId", "acc-B")
                .append("amount", "5.00");
        mongoAuditRepository.saveAuditDocument(audit2);

        // Fetch unified timeline
        List<TimelineEvent> timeline = timelineService.buildCombinedTimeline();
        assertEquals(6, timeline.size(), "All 6 events across SQL and MongoDB must be present in the unified timeline");

        // Verify UTC format and millisecond precision on every event
        for (TimelineEvent event : timeline) {
            assertNotNull(event.timestamp(), "Timestamp string must not be null");
            assertTrue(event.timestamp().endsWith("Z"), "Timestamp must end in 'Z': " + event.timestamp());
            assertTrue(ISO_MILLIS_PATTERN.matcher(event.timestamp()).matches(),
                    "Timestamp must match exact ISO-8601 millisecond pattern: " + event.timestamp());
        }

        // Verify strictly chronological ordering across both stores
        for (int i = 0; i < timeline.size() - 1; i++) {
            TimelineEvent current = timeline.get(i);
            TimelineEvent next = timeline.get(i + 1);

            assertFalse(current.instant().isAfter(next.instant()),
                    "Timeline ordering violation: " + current.timestamp() + " is after " + next.timestamp());
            assertTrue(current.timestamp().compareTo(next.timestamp()) <= 0,
                    "String comparison must match chronological ordering: " + current.timestamp() + " vs " + next.timestamp());
        }

        // Verify the exact source interleaving matches the programmed sequence:
        assertEquals("tx-1", timeline.get(0).id());
        assertEquals("SQL_LEDGER", timeline.get(0).source());
        assertEquals("2026-08-31T12:00:00.100Z", timeline.get(0).timestamp());

        assertEquals("outbox-1", timeline.get(1).id());
        assertEquals("SQL_OUTBOX", timeline.get(1).source());
        assertEquals("2026-08-31T12:00:00.200Z", timeline.get(1).timestamp());

        assertEquals("audit-1", timeline.get(2).id());
        assertEquals("MONGO_AUDIT", timeline.get(2).source());
        assertEquals("2026-08-31T12:00:00.300Z", timeline.get(2).timestamp());

        assertEquals("req-1", timeline.get(3).id());
        assertEquals("MONGO_REQUEST", timeline.get(3).source());
        assertEquals("2026-08-31T12:00:00.400Z", timeline.get(3).timestamp());

        assertEquals("tx-2", timeline.get(4).id());
        assertEquals("SQL_LEDGER", timeline.get(4).source());
        assertEquals("2026-08-31T12:00:00.500Z", timeline.get(4).timestamp());

        assertEquals("audit-2", timeline.get(5).id());
        assertEquals("MONGO_AUDIT", timeline.get(5).source());
        assertEquals("2026-08-31T12:00:00.600Z", timeline.get(5).timestamp());
    }

    @Test
    @DisplayName("4. Account-Filtered Timeline: Accurately filters by account while preserving chronological ordering")
    void testAccountFilteredTimeline() throws SQLException {
        Instant base = Instant.parse("2026-08-31T15:00:00.000Z");

        transferRepository.saveTransfer(new Transfer("tx-A", "acc-target", "acc-other", new BigDecimal("20.00"), "USD", "COMPLETED", base.plusMillis(50)));
        transferRepository.saveTransfer(new Transfer("tx-B", "acc-unrelated-1", "acc-unrelated-2", new BigDecimal("100.00"), "USD", "COMPLETED", base.plusMillis(100)));
        transferRepository.saveTransfer(new Transfer("tx-C", "acc-other", "acc-target", new BigDecimal("15.00"), "USD", "COMPLETED", base.plusMillis(150)));

        List<TimelineEvent> filtered = timelineService.buildAccountTimeline("acc-target");

        assertEquals(2, filtered.size(), "Only events relating to acc-target should be returned");
        assertEquals("tx-A", filtered.get(0).id());
        assertEquals("tx-C", filtered.get(1).id());
        assertTrue(filtered.get(0).instant().isBefore(filtered.get(1).instant()), "Filtered timeline must maintain chronological sort");
    }

    @Test
    @DisplayName("5. GET /api/timeline HTTP Endpoint: Returns 200 OK with formatted UTC millisecond timeline JSON")
    void testHttpTimelineEndpoint() throws Exception {
        // Seed an event in SQL and MongoDB
        Instant now = DateTimeUtils.now();
        transferRepository.saveTransfer(new Transfer("http-tx-1", "src-acc", "dst-acc", new BigDecimal("42.50"), "USD", "COMPLETED", now));

        Document auditDoc = new Document()
                .append("eventId", "http-audit-1")
                .append("eventType", "AUDIT_RECORD")
                .append("timestamp", DateTimeUtils.formatIsoMillis(now.plusMillis(50)));
        mongoAuditRepository.saveAuditDocument(auditDoc);

        // Start HTTP Server
        HttpServerManager serverManager = new HttpServerManager(appConfig, databaseManager);
        serverManager.start();

        try {
            int port = serverManager.getPort();
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/api/timeline"))
                    .GET()
                    .build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("application/json"));

            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(response.body());

            assertTrue(root.get("success").asBoolean());
            assertTrue(root.get("count").asInt() >= 2);

            String serverTs = root.get("timestamp").asText();
            assertTrue(ISO_MILLIS_PATTERN.matcher(serverTs).matches(), "Root timestamp must match ISO-8601 millis: " + serverTs);

            JsonNode eventsNode = root.get("events");
            assertTrue(eventsNode.isArray());

            // Validate timestamps and ordering in JSON
            String prevTs = "1970-01-01T00:00:00.000Z";
            for (JsonNode evt : eventsNode) {
                String ts = evt.get("timestamp").asText();
                assertTrue(ISO_MILLIS_PATTERN.matcher(ts).matches(), "Event timestamp must match ISO-8601 millis: " + ts);
                assertTrue(ts.compareTo(prevTs) >= 0, "Events in HTTP response must be sorted chronologically");
                prevTs = ts;
            }

        } finally {
            serverManager.stop();
        }
    }
}
