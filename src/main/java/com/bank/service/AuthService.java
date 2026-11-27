package com.bank.service;

import com.bank.exception.InvalidCredentialsException;
import com.bank.exception.InvalidTokenException;
import com.bank.exception.TokenReplayException;
import com.bank.model.AuthResponse;
import com.bank.model.LoginRequest;
import com.bank.model.RefreshRequest;
import com.bank.model.RefreshTokenRecord;
import com.bank.repository.RefreshTokenRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Service managing user authentication, refresh token rotation, and replay detection.
 *
 * Guarantees:
 * 1. Safe storage: Raw refresh tokens are never persisted in SQL; only SHA-256 hashes are stored.
 * 2. Strict rotation: On every valid refresh, the old token is invalidated (ROTATED) and a new one is issued.
 * 3. Replay detection: Presenting an already rotated token immediately triggers replay defense,
 *    revoking all active sessions and tokens belonging to that user.
 * 4. Concurrency safety: Token rotation uses pessimistic row locks (SELECT ... FOR UPDATE) to eliminate
 *    race conditions under simultaneous refresh attempts.
 */
public class AuthService {

    private static final Logger logger = LoggerFactory.getLogger(AuthService.class);

    private static final Duration REFRESH_TOKEN_VALIDITY = Duration.ofDays(7);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final DataSource dataSource;
    private final RefreshTokenRepository refreshTokenRepository;

    public AuthService(DataSource dataSource) {
        this(dataSource, new RefreshTokenRepository(dataSource));
    }

    public AuthService(DataSource dataSource, RefreshTokenRepository refreshTokenRepository) {
        this.dataSource = dataSource;
        this.refreshTokenRepository = refreshTokenRepository;
    }

    /**
     * Authenticates user credentials and issues an initial Access Token and Refresh Token (Token A).
     */
    public AuthResponse login(LoginRequest request) throws SQLException {
        if (request == null) {
            throw new IllegalArgumentException("LoginRequest cannot be null.");
        }
        request.validate();

        String username = request.username().trim();
        String password = request.password();
        String passwordHash = hashString(password);

        // Find or auto-provision user
        Optional<String> userIdOpt = refreshTokenRepository.findUserIdByUsername(username);
        String userId;
        if (userIdOpt.isPresent()) {
            Optional<String> verifiedId = refreshTokenRepository.verifyCredentials(username, passwordHash);
            if (verifiedId.isEmpty()) {
                throw new InvalidCredentialsException("Invalid username or password.");
            }
            userId = verifiedId.get();
        } else {
            // First time login for this user: register credentials
            userId = "usr-" + UUID.randomUUID();
            refreshTokenRepository.saveUser(userId, username, passwordHash);
            logger.info("Created user account for '{}' [id={}]", username, userId);
        }

        // Generate tokens
        Instant now = Instant.now();
        String rawRefreshToken = generateRefreshToken();
        String tokenHash = hashToken(rawRefreshToken);
        String accessToken = generateAccessToken(userId);
        String familyId = "fam-" + UUID.randomUUID();

        RefreshTokenRecord record = new RefreshTokenRecord(
                "rtk-" + UUID.randomUUID(),
                userId,
                tokenHash,
                familyId,
                RefreshTokenRecord.STATUS_ACTIVE,
                null,
                now,
                now.plus(REFRESH_TOKEN_VALIDITY),
                null,
                null
        );

        try (Connection conn = dataSource.getConnection()) {
            refreshTokenRepository.save(conn, record);
        }

        logger.info("User '{}' logged in successfully. Issued initial refresh token family: {}", username, familyId);
        return AuthResponse.of(accessToken, rawRefreshToken, userId);
    }

    /**
     * Rotates a refresh token under strict concurrency protection and detects replay attacks.
     *
     * @param request the refresh request containing the client's current refresh token
     * @return the newly rotated access and refresh tokens
     * @throws TokenReplayException if an already rotated token is re-submitted (triggers all-session revocation)
     * @throws InvalidTokenException if the token is invalid, expired, or revoked
     */
    public AuthResponse refresh(RefreshRequest request) throws SQLException {
        if (request == null) {
            throw new IllegalArgumentException("RefreshRequest cannot be null.");
        }
        request.validate();

        String rawToken = request.refreshToken().trim();
        String tokenHash = hashToken(rawToken);

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            boolean committed = false;

            try {
                // 1. Acquire pessimistic row-level lock on the token record
                Optional<RefreshTokenRecord> tokenOpt = refreshTokenRepository.findByHashForUpdate(conn, tokenHash);
                if (tokenOpt.isEmpty()) {
                    conn.rollback();
                    logger.warn("Refresh failed: Token hash not found.");
                    throw new InvalidTokenException("Invalid refresh token.");
                }

                RefreshTokenRecord token = tokenOpt.get();
                Instant now = Instant.now();

                // 2. REPLAY DETECTION: Token was already rotated!
                if (token.isRotated()) {
                    logger.warn("SECURITY ALERT: Token replay detected for user '{}'! Revoking all active user sessions.", token.userId());
                    refreshTokenRepository.revokeAllForUser(conn, token.userId(), now);
                    conn.commit();
                    committed = true;
                    throw new TokenReplayException(token.userId(), "Refresh token reuse detected. All sessions revoked.");
                }

                // 3. Check if token is revoked
                if (token.isRevoked()) {
                    conn.rollback();
                    logger.warn("Refresh failed: Token is revoked for user '{}'.", token.userId());
                    throw new InvalidTokenException("Refresh token is revoked.");
                }

                // 4. Check if token is expired
                if (token.isExpired(now)) {
                    conn.rollback();
                    logger.warn("Refresh failed: Token expired for user '{}'.", token.userId());
                    throw new InvalidTokenException("Refresh token is expired.");
                }

                // 5. Token is ACTIVE: Execute atomic rotation
                String newRawRefreshToken = generateRefreshToken();
                String newTokenHash = hashToken(newRawRefreshToken);
                String newAccessToken = generateAccessToken(token.userId());

                // Invalidate old token (mark as ROTATED)
                int updated = refreshTokenRepository.markRotated(conn, token.id(), newTokenHash, now);
                if (updated == 0) {
                    // Concurrent race detected: another thread changed the status
                    conn.rollback();
                    throw new TokenReplayException(token.userId(), "Concurrent token rotation detected. Session invalidated.");
                }

                // Save new ACTIVE token preserving family_id lineage
                RefreshTokenRecord newRecord = new RefreshTokenRecord(
                        "rtk-" + UUID.randomUUID(),
                        token.userId(),
                        newTokenHash,
                        token.familyId(),
                        RefreshTokenRecord.STATUS_ACTIVE,
                        null,
                        now,
                        now.plus(REFRESH_TOKEN_VALIDITY),
                        null,
                        null
                );
                refreshTokenRepository.save(conn, newRecord);

                conn.commit();
                committed = true;
                logger.info("Refresh token rotated successfully for user '{}' in family '{}'", token.userId(), token.familyId());

                return AuthResponse.of(newAccessToken, newRawRefreshToken, token.userId());

            } catch (Exception e) {
                if (!committed) {
                    try {
                        conn.rollback();
                    } catch (SQLException ignore) {}
                }
                throw e;
            } finally {
                try {
                    conn.setAutoCommit(true);
                } catch (SQLException ignore) {}
            }
        }
    }

    /**
     * Cryptographically hashes a raw token using SHA-256.
     */
    public static String hashToken(String rawToken) {
        return hashString(rawToken);
    }

    /**
     * Generates a cryptographically strong raw refresh token.
     */
    public static String generateRefreshToken() {
        byte[] randomBytes = new byte[32];
        SECURE_RANDOM.nextBytes(randomBytes);
        return "rt-" + UUID.randomUUID() + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }

    /**
     * Generates a lightweight bearer access token.
     */
    public static String generateAccessToken(String userId) {
        byte[] randomBytes = new byte[24];
        SECURE_RANDOM.nextBytes(randomBytes);
        return "at-" + UUID.randomUUID() + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }

    private static String hashString(String input) {
        if (input == null) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 algorithm not available", e);
        }
    }

    public RefreshTokenRepository getRefreshTokenRepository() {
        return refreshTokenRepository;
    }
}