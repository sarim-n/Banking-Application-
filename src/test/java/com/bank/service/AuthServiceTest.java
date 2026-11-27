package com.bank.service;

import com.bank.db.DatabaseSchemaInitializer;
import com.bank.exception.InvalidCredentialsException;
import com.bank.exception.InvalidTokenException;
import com.bank.exception.TokenReplayException;
import com.bank.model.AuthResponse;
import com.bank.model.LoginRequest;
import com.bank.model.RefreshRequest;
import com.bank.model.RefreshTokenRecord;
import com.bank.repository.RefreshTokenRepository;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AuthServiceTest {

    private HikariDataSource dataSource;
    private RefreshTokenRepository tokenRepository;
    private AuthService authService;

    @BeforeEach
    void setUp() throws SQLException {
        String dbName = "mem:auth_test_" + UUID.randomUUID().toString().replace("-", "");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DEFAULT_LOCK_TIMEOUT=15000");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(30);
        config.setMinimumIdle(5);
        config.setConnectionTimeout(15000);

        dataSource = new HikariDataSource(config);
        DatabaseSchemaInitializer.initialize(dataSource);

        tokenRepository = new RefreshTokenRepository(dataSource);
        authService = new AuthService(dataSource, tokenRepository);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }

    @Test
    @DisplayName("Login with valid credentials issues tokens and stores only SHA-256 hash in SQL")
    void testLoginSuccessIssuesTokensAndPersistsOnlyHash() throws SQLException {
        LoginRequest request = new LoginRequest("alice", "SecurePassword123!");
        AuthResponse response = authService.login(request);

        assertNotNull(response);
        assertTrue(response.success());
        assertNotNull(response.accessToken());
        assertNotNull(response.refreshToken());
        assertNotNull(response.userId());

        String rawToken = response.refreshToken();
        String tokenHash = AuthService.hashToken(rawToken);

        // Verify raw token is NOT in database
        Optional<RefreshTokenRecord> rawSearch = tokenRepository.findByHash(rawToken);
        assertTrue(rawSearch.isEmpty(), "Raw refresh token must never be stored in the database");

        // Verify SHA-256 hash IS in database with status ACTIVE
        Optional<RefreshTokenRecord> hashSearch = tokenRepository.findByHash(tokenHash);
        assertTrue(hashSearch.isPresent(), "Hashed token record must exist in the database");
        RefreshTokenRecord record = hashSearch.get();
        assertEquals(RefreshTokenRecord.STATUS_ACTIVE, record.status());
        assertEquals(response.userId(), record.userId());
        assertNotNull(record.familyId());
        assertNull(record.replacedByHash());
        assertNull(record.rotatedAt());
        assertNull(record.revokedAt());
    }

    @Test
    @DisplayName("Login with wrong password throws InvalidCredentialsException")
    void testLoginWithWrongPasswordThrowsInvalidCredentials() throws SQLException {
        // First login registers user
        authService.login(new LoginRequest("bob", "CorrectPassword123!"));

        // Second login with wrong password
        assertThrows(InvalidCredentialsException.class, () ->
                authService.login(new LoginRequest("bob", "WrongPassword!"))
        );
    }

    @Test
    @DisplayName("Login validation rejects null or blank username and password")
    void testLoginValidation() {
        assertThrows(IllegalArgumentException.class, () ->
                authService.login(new LoginRequest("", "password"))
        );
        assertThrows(IllegalArgumentException.class, () ->
                authService.login(new LoginRequest("user", "  "))
        );
        assertThrows(IllegalArgumentException.class, () ->
                authService.login(null)
        );
    }

    @Test
    @DisplayName("Successful token rotation: old token is marked ROTATED, new token is ACTIVE")
    void testSuccessfulTokenRotation() throws SQLException {
        AuthResponse loginRes = authService.login(new LoginRequest("carol", "Pass123!"));
        String tokenA = loginRes.refreshToken();
        String tokenAHash = AuthService.hashToken(tokenA);

        // Execute rotation
        AuthResponse refreshRes = authService.refresh(new RefreshRequest(tokenA));
        assertNotNull(refreshRes);
        assertTrue(refreshRes.success());
        assertNotNull(refreshRes.accessToken());
        assertNotNull(refreshRes.refreshToken());
        assertNotEquals(tokenA, refreshRes.refreshToken());

        String tokenB = refreshRes.refreshToken();
        String tokenBHash = AuthService.hashToken(tokenB);

        // Inspect tokenA record
        Optional<RefreshTokenRecord> recordAOpt = tokenRepository.findByHash(tokenAHash);
        assertTrue(recordAOpt.isPresent());
        RefreshTokenRecord recordA = recordAOpt.get();
        assertEquals(RefreshTokenRecord.STATUS_ROTATED, recordA.status());
        assertEquals(tokenBHash, recordA.replacedByHash());
        assertNotNull(recordA.rotatedAt());

        // Inspect tokenB record
        Optional<RefreshTokenRecord> recordBOpt = tokenRepository.findByHash(tokenBHash);
        assertTrue(recordBOpt.isPresent());
        RefreshTokenRecord recordB = recordBOpt.get();
        assertEquals(RefreshTokenRecord.STATUS_ACTIVE, recordB.status());
        assertEquals(recordA.familyId(), recordB.familyId(), "Family ID must be preserved across rotations");

        // Subsequent rotation with tokenB works as well
        AuthResponse refreshRes2 = authService.refresh(new RefreshRequest(tokenB));
        assertNotNull(refreshRes2);
        assertTrue(refreshRes2.success());
        String tokenC = refreshRes2.refreshToken();
        String tokenCHash = AuthService.hashToken(tokenC);

        RefreshTokenRecord recordBAfter = tokenRepository.findByHash(tokenBHash).orElseThrow();
        assertEquals(RefreshTokenRecord.STATUS_ROTATED, recordBAfter.status());
        assertEquals(tokenCHash, recordBAfter.replacedByHash());

        RefreshTokenRecord recordCAfter = tokenRepository.findByHash(tokenCHash).orElseThrow();
        assertEquals(RefreshTokenRecord.STATUS_ACTIVE, recordCAfter.status());
    }

    @Test
    @DisplayName("Replay Detection: Reusing a ROTATED token revokes all user sessions and invalidates successor tokens")
    void testReplayDetectionRevokesAllUserSessions() throws SQLException {
        // Step 1: Login -> Token A
        AuthResponse loginRes = authService.login(new LoginRequest("dave", "Pass123!"));
        String tokenA = loginRes.refreshToken();
        String userId = loginRes.userId();

        // Step 2: Refresh with Token A -> Token B
        AuthResponse refreshRes = authService.refresh(new RefreshRequest(tokenA));
        String tokenB = refreshRes.refreshToken();

        // Step 3: Replay attack! Present Token A again
        TokenReplayException replayException = assertThrows(TokenReplayException.class, () ->
                authService.refresh(new RefreshRequest(tokenA))
        );
        assertEquals(userId, replayException.getUserId());

        // Step 4: Verify ALL tokens for user 'dave' are REVOKED
        long activeCount = tokenRepository.countActiveTokensForUser(userId);
        assertEquals(0, activeCount, "Replay attack must revoke all active tokens for the victim user");

        List<RefreshTokenRecord> allTokens = tokenRepository.findByUserId(userId);
        assertFalse(allTokens.isEmpty());
        for (RefreshTokenRecord r : allTokens) {
            assertEquals(RefreshTokenRecord.STATUS_REVOKED, r.status(),
                    "All tokens in the database for this user must be set to REVOKED");
            assertNotNull(r.revokedAt());
        }

        // Step 5: Attempting to refresh with Token B (which was active before the attack) is now rejected!
        InvalidTokenException invalidException = assertThrows(InvalidTokenException.class, () ->
                authService.refresh(new RefreshRequest(tokenB))
        );
        assertTrue(invalidException.getMessage().contains("revoked"));
    }

    @Test
    @DisplayName("Refresh with expired token throws InvalidTokenException")
    void testRefreshWithExpiredTokenFails() throws SQLException {
        String rawToken = AuthService.generateRefreshToken();
        String tokenHash = AuthService.hashToken(rawToken);
        Instant past = Instant.now().minus(2, ChronoUnit.DAYS);

        // Manually insert an expired token record
        RefreshTokenRecord expiredRecord = new RefreshTokenRecord(
                "rtk-expired",
                "usr-expired",
                tokenHash,
                "fam-expired",
                RefreshTokenRecord.STATUS_ACTIVE,
                null,
                past.minus(7, ChronoUnit.DAYS),
                past, // expired 2 days ago
                null,
                null
        );

        try (Connection conn = dataSource.getConnection()) {
            tokenRepository.save(conn, expiredRecord);
        }

        InvalidTokenException ex = assertThrows(InvalidTokenException.class, () ->
                authService.refresh(new RefreshRequest(rawToken))
        );
        assertTrue(ex.getMessage().contains("expired"));
    }

    @Test
    @DisplayName("Refresh with non-existent token throws InvalidTokenException")
    void testRefreshWithNonExistentTokenFails() {
        InvalidTokenException ex = assertThrows(InvalidTokenException.class, () ->
                authService.refresh(new RefreshRequest("rt-completely-fabricated-token-12345"))
        );
        assertTrue(ex.getMessage().contains("Invalid refresh token"));
    }

    @Test
    @DisplayName("Concurrency Protection: Simultaneous refresh requests on the same token allow only 1 rotation")
    void testConcurrentRefreshRaceConditionSafety() throws Exception {
        AuthResponse loginRes = authService.login(new LoginRequest("concurrency-user", "Pass123!"));
        String tokenA = loginRes.refreshToken();
        String userId = loginRes.userId();

        int threadCount = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger replayDetectedCount = new AtomicInteger(0);
        AtomicInteger otherFailures = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    authService.refresh(new RefreshRequest(tokenA));
                    successCount.incrementAndGet();
                } catch (TokenReplayException e) {
                    replayDetectedCount.incrementAndGet();
                } catch (InvalidTokenException e) {
                    // Can happen if already marked REVOKED by the thread that caught replay
                    replayDetectedCount.incrementAndGet();
                } catch (Exception e) {
                    otherFailures.incrementAndGet();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await(5, TimeUnit.SECONDS);
        startLatch.countDown(); // Release all threads at the exact same instant
        assertTrue(doneLatch.await(15, TimeUnit.SECONDS), "All concurrent refresh tasks must finish");
        executor.shutdown();

        // Exactly 1 thread must succeed, or if replay detection triggered, all are handled safely
        assertEquals(1, successCount.get(), "Exactly one concurrent thread can succeed in rotating the token");
        assertEquals(threadCount - 1, replayDetectedCount.get(), "All other concurrent attempts must be caught as replay / invalid");
        assertEquals(0, otherFailures.get(), "No unexpected database or concurrency errors should occur");
    }
}
