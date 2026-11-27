package com.bank.model;

import java.time.Instant;

/**
 * Database record for persisted refresh tokens in SQL.
 * Raw refresh tokens are never persisted; only the SHA-256 tokenHash is stored.
 */
public record RefreshTokenRecord(
        String id,
        String userId,
        String tokenHash,
        String familyId,
        String status,
        String replacedByHash,
        Instant createdAt,
        Instant expiresAt,
        Instant rotatedAt,
        Instant revokedAt
) {
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_ROTATED = "ROTATED";
    public static final String STATUS_REVOKED = "REVOKED";

    public boolean isActive() {
        return STATUS_ACTIVE.equalsIgnoreCase(status);
    }

    public boolean isRotated() {
        return STATUS_ROTATED.equalsIgnoreCase(status);
    }

    public boolean isRevoked() {
        return STATUS_REVOKED.equalsIgnoreCase(status);
    }

    public boolean isExpired(Instant now) {
        return expiresAt != null && expiresAt.isBefore(now);
    }
}

