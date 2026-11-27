package com.bank.db;

/**
 * Immutable record representing the health status of a database component.
 */
public record HealthCheckResult(
        String component,
        boolean healthy,
        long latencyMs,
        String message,
        String details
) {
    public static HealthCheckResult success(String component, long latencyMs, String message) {
        return new HealthCheckResult(component, true, latencyMs, message, null);
    }

    public static HealthCheckResult failure(String component, long latencyMs, String message, String details) {
        return new HealthCheckResult(component, false, latencyMs, message, details);
    }
}

