package com.bank.logging;

import com.bank.repository.MongoAuditRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.bwaldvogel.mongo.MongoServer;
import de.bwaldvogel.mongo.backend.memory.MemoryBackend;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.*;

import java.net.InetSocketAddress;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Automated test suite for Assessment Requirement 3: Secure Logging and Log Sanitization.
 * Tests nested sensitive field redaction, special characters, newlines, malformed/unexpected JSON,
 * Authorization header dropping, credit-card masking, and persistent log verification.
 */
class LogSanitizationTest {

    private LogSanitizer sanitizer;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        sanitizer = LogSanitizer.getDefault();
        objectMapper = new ObjectMapper();
    }

    @Test
    @DisplayName("Redacts top-level sensitive fields: password, token, authorization, credit_card")
    void testTopLevelSensitiveFields() throws Exception {
        String inputJson = """
                {
                    "username": "john_doe",
                    "password": "superSecretPassword123",
                    "token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U",
                    "authorization": "Bearer secretAuthHeaderValue",
                    "credit_card": "4111222233334444"
                }
                """;

        String sanitized = sanitizer.sanitizeJson(inputJson);

        // Verify valid structured JSON
        JsonNode node = objectMapper.readTree(sanitized);
        assertEquals("john_doe", node.get("username").asText());
        assertEquals("[REDACTED]", node.get("password").asText());
        assertEquals("[REDACTED]", node.get("token").asText());
        assertEquals("[REDACTED]", node.get("authorization").asText());
        assertEquals("[REDACTED]", node.get("credit_card").asText());

        // Verify secrets are nowhere in the output string
        assertFalse(sanitized.contains("superSecretPassword123"));
        assertFalse(sanitized.contains("secretAuthHeaderValue"));
        assertFalse(sanitized.contains("4111222233334444"));
    }

    @Test
    @DisplayName("Recursively redacts deeply nested sensitive fields while preserving schema and safe fields")
    void testNestedSensitiveFields() throws Exception {
        String nestedJson = """
                {
                    "user": {
                        "name": "John",
                        "credentials": {
                            "password": "secret123",
                            "token": "abc123token",
                            "metadata": {
                                "client_secret": "my-client-secret-999",
                                "loginAttempts": 3
                            }
                        }
                    },
                    "status": "ACTIVE"
                }
                """;

        String sanitized = sanitizer.sanitizeJson(nestedJson);

        // Verify it remains valid JSON
        JsonNode node = objectMapper.readTree(sanitized);
        assertEquals("John", node.get("user").get("name").asText());
        assertEquals("ACTIVE", node.get("status").asText());
        assertEquals(3, node.get("user").get("credentials").get("metadata").get("loginAttempts").asInt());

        // Verify sensitive fields at nested depths are redacted
        assertEquals("[REDACTED]", node.get("user").get("credentials").get("password").asText());
        assertEquals("[REDACTED]", node.get("user").get("credentials").get("token").asText());
        assertEquals("[REDACTED]", node.get("user").get("credentials").get("metadata").get("client_secret").asText());

        // Verify raw secrets do not appear
        assertFalse(sanitized.contains("secret123"));
        assertFalse(sanitized.contains("abc123token"));
        assertFalse(sanitized.contains("my-client-secret-999"));
    }

    @Test
    @DisplayName("Redacts sensitive fields in arrays of objects")
    void testArraySensitiveFields() throws Exception {
        String arrayJson = """
                {
                    "accounts": [
                        {"id": "acc-1", "userPassword": "pwd1", "balance": 100.50},
                        {"id": "acc-2", "refreshToken": "ref2", "balance": 200.00}
                    ]
                }
                """;

        String sanitized = sanitizer.sanitizeJson(arrayJson);
        JsonNode node = objectMapper.readTree(sanitized);

        JsonNode accounts = node.get("accounts");
        assertEquals(2, accounts.size());
        assertEquals("acc-1", accounts.get(0).get("id").asText());
        assertEquals("[REDACTED]", accounts.get(0).get("userPassword").asText());
        assertEquals(100.50, accounts.get(0).get("balance").asDouble());

        assertEquals("acc-2", accounts.get(1).get("id").asText());
        assertEquals("[REDACTED]", accounts.get(1).get("refreshToken").asText());
        assertEquals(200.00, accounts.get(1).get("balance").asDouble());

        assertFalse(sanitized.contains("pwd1"));
        assertFalse(sanitized.contains("ref2"));
    }

    @Test
    @DisplayName("Detects and masks credit-card-like numbers inside unstructured text")
    void testCreditCardMasking() {
        String message = "Processing card 4111-2222-3333-4444 and fallback 5555444433332222 for order";
        String sanitized = sanitizer.sanitizeText(message);

        assertFalse(sanitized.contains("4111-2222-3333-4444"));
        assertFalse(sanitized.contains("5555444433332222"));
        assertTrue(sanitized.contains("[REDACTED_CARD]"));
    }

    @Test
    @DisplayName("Detects and masks JWT and Bearer tokens inside unstructured text")
    void testJwtAndBearerMasking() {
        String text = "User logged in with header: Bearer mySecretToken1234567 and jwt eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U";
        String sanitized = sanitizer.sanitizeText(text);

        assertFalse(sanitized.contains("mySecretToken1234567"));
        assertFalse(sanitized.contains("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"));
        assertTrue(sanitized.contains("Bearer [REDACTED]"));
        assertTrue(sanitized.contains("[REDACTED_TOKEN]"));
    }

    @Test
    @DisplayName("Strictly drops Authorization and Proxy-Authorization headers from header maps")
    void testAuthorizationHeadersNotPersisted() {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Authorization", List.of("Bearer eyJhbGciOi..."));
        headers.put("authorization", List.of("Basic dXNlcjpwYXNz"));
        headers.put("Proxy-Authorization", List.of("Bearer proxyToken"));
        headers.put("Content-Type", List.of("application/json"));
        headers.put("X-Request-Id", List.of("req-12345"));

        Map<String, List<String>> sanitizedHeaders = sanitizer.sanitizeHeaders(headers);

        // Authorization headers must be strictly removed
        assertFalse(sanitizedHeaders.containsKey("Authorization"));
        assertFalse(sanitizedHeaders.containsKey("authorization"));
        assertFalse(sanitizedHeaders.containsKey("Proxy-Authorization"));

        // Non-sensitive headers must be preserved
        assertTrue(sanitizedHeaders.containsKey("Content-Type"));
        assertEquals(List.of("application/json"), sanitizedHeaders.get("Content-Type"));
        assertTrue(sanitizedHeaders.containsKey("X-Request-Id"));
        assertEquals(List.of("req-12345"), sanitizedHeaders.get("X-Request-Id"));
    }

    @Test
    @DisplayName("Handles special characters and newlines safely without breaking JSON structure")
    void testSpecialCharactersAndNewlines() throws Exception {
        String jsonWithNewlinesAndSpecial = """
                {
                    "message": "Line 1\\r\\nLine 2\\tTabbed \\"quoted\\" and unicode: \uD83D\uDD12",
                    "password": "secret\\nwith\\nnewlines"
                }
                """;

        String sanitized = sanitizer.sanitizeJson(jsonWithNewlinesAndSpecial);

        // Must remain valid JSON
        JsonNode node = objectMapper.readTree(sanitized);
        assertNotNull(node);
        assertEquals("[REDACTED]", node.get("password").asText());
        assertTrue(node.get("message").asText().contains("Line 1"));
        assertFalse(sanitized.contains("secret"));
    }

    @Test
    @DisplayName("Safely handles malformed and unexpected JSON without crashing the process")
    void testMalformedAndUnexpectedInput() {
        // Truncated / malformed JSON
        String malformed = "{ \"password\": \"mySecret\", \"data\": [ broken json ...";
        assertDoesNotThrow(() -> {
            String sanitized = sanitizer.sanitizeJson(malformed);
            assertNotNull(sanitized);
            assertFalse(sanitized.contains("mySecret"));
        });

        // Non-JSON plain text with credentials
        String rawText = "password=topSecret123&user=admin";
        assertDoesNotThrow(() -> {
            String sanitized = sanitizer.sanitizeJson(rawText);
            assertNotNull(sanitized);
            assertFalse(sanitized.contains("topSecret123"));
        });

        // Null and empty handling
        assertDoesNotThrow(() -> {
            assertNull(sanitizer.sanitizeJson(null));
            assertEquals("", sanitizer.sanitizeJson(""));
            assertEquals("   ", sanitizer.sanitizeJson("   "));
        });
    }

    @Test
    @DisplayName("Persisted logs in MongoDB: verifies secrets and Authorization headers never appear in MongoDB")
    void testPersistedMongoAuditLogSanitization() {
        MongoServer memoryServer = new MongoServer(new MemoryBackend());
        InetSocketAddress address = memoryServer.bind();
        String uri = "mongodb://" + address.getHostString() + ":" + address.getPort();

        try (MongoClient client = MongoClients.create(uri)) {
            MongoDatabase db = client.getDatabase("audit_test_db");
            MongoAuditRepository repo = new MongoAuditRepository(db);

            Map<String, List<String>> headers = new HashMap<>();
            headers.put("Authorization", List.of("Bearer sensitive_jwt_token_123456789"));
            headers.put("User-Agent", List.of("FinancialEngineClient/1.0"));

            String sensitiveBody = """
                    {
                        "username": "sarim",
                        "password": "superSecretPassword987",
                        "token": "mySessionTokenABC",
                        "card": "4111222233334444",
                        "nested": {
                            "apiKey": "key_xyz_123456"
                        }
                    }
                    """;

            // Save incoming request audit
            Document savedDoc = repo.saveRequestAudit("POST", "/api/transfer", headers, sensitiveBody, 200);
            assertNotNull(savedDoc);

            // Query back from MongoDB
            List<Document> allLogs = repo.findRequestLogs();
            assertEquals(1, allLogs.size());
            Document retrieved = allLogs.get(0);

            // 1. Verify Authorization header is NOT stored
            Document retrievedHeaders = (Document) retrieved.get("headers");
            assertNotNull(retrievedHeaders);
            assertFalse(retrievedHeaders.containsKey("Authorization"));
            assertFalse(retrievedHeaders.containsKey("authorization"));
            assertTrue(retrievedHeaders.containsKey("User-Agent"));

            // 2. Verify all secrets are completely absent from MongoDB document JSON
            String fullDocJson = retrieved.toJson();
            assertFalse(fullDocJson.contains("sensitive_jwt_token_123456789"), "JWT token must not appear in MongoDB");
            assertFalse(fullDocJson.contains("superSecretPassword987"), "Password must not appear in MongoDB");
            assertFalse(fullDocJson.contains("mySessionTokenABC"), "Session token must not appear in MongoDB");
            assertFalse(fullDocJson.contains("4111222233334444"), "Credit card must not appear in MongoDB");
            assertFalse(fullDocJson.contains("key_xyz_123456"), "API key must not appear in MongoDB");

            // 3. Verify valid structured data is preserved
            Document structuredBody = (Document) retrieved.get("structuredBody");
            assertNotNull(structuredBody);
            assertEquals("sarim", structuredBody.getString("username"));
            assertEquals("[REDACTED]", structuredBody.getString("password"));
            assertEquals("[REDACTED]", structuredBody.getString("token"));

        } finally {
            memoryServer.shutdownNow();
        }
    }
}

