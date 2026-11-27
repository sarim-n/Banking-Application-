package com.bank.util;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Calendar;
import java.util.TimeZone;

/**
 * Enterprise timestamp utility enforcing Assessment Requirement 6 (Timestamp Consistency):
 * - UTC timezone exclusively (ZoneOffset.UTC)
 * - ISO-8601 string formatting with guaranteed 3-digit millisecond precision: uuuu-MM-dd'T'HH:mm:ss.SSS'Z'
 * - Instant truncation to ChronoUnit.MILLIS across all models and payloads
 * - Timezone-safe JDBC conversions using an explicit UTC Calendar to eliminate JVM timezone shifting
 */
public final class DateTimeUtils {

    public static final ZoneId UTC_ZONE = ZoneOffset.UTC;
    public static final TimeZone UTC_TIME_ZONE = TimeZone.getTimeZone(UTC_ZONE);

    /**
     * Standard ISO-8601 UTC formatter with exact 3-digit millisecond precision.
     * Example: 2026-08-31T10:30:15.123Z
     */
    public static final DateTimeFormatter ISO_MILLIS_FORMATTER =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(UTC_ZONE);

    private DateTimeUtils() {}

    /**
     * Obtains the current Instant truncated to millisecond precision in UTC.
     */
    public static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * Truncates an instant to millisecond precision.
     */
    public static Instant toMillisPrecision(Instant instant) {
        return instant != null ? instant.truncatedTo(ChronoUnit.MILLIS) : null;
    }

    /**
     * Formats an Instant into an ISO-8601 UTC string with exact 3-digit millisecond precision.
     * e.g. "2026-08-31T10:30:15.123Z"
     */
    public static String formatIsoMillis(Instant instant) {
        if (instant == null) return null;
        return ISO_MILLIS_FORMATTER.format(instant.truncatedTo(ChronoUnit.MILLIS));
    }

    /**
     * Parses an ISO-8601 timestamp string into an Instant truncated to millisecond precision.
     * Accepts ISO-8601 strings (e.g. "2026-08-31T10:30:15.123Z" or with timezone offsets).
     */
    public static Instant parseIsoMillis(String text) {
        if (text == null || text.isBlank()) return null;
        return Instant.parse(text).truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * Returns a fresh UTC Calendar instance for timezone-safe JDBC conversions.
     */
    public static Calendar getUtcCalendar() {
        return Calendar.getInstance(UTC_TIME_ZONE);
    }

    /**
     * Sets an Instant parameter in UTC on a PreparedStatement.
     * Preserves exact millisecond precision and eliminates JVM local timezone shifting.
     */
    public static void setUtcTimestamp(PreparedStatement stmt, int parameterIndex, Instant instant) throws SQLException {
        if (instant == null) {
            stmt.setNull(parameterIndex, java.sql.Types.TIMESTAMP);
        } else {
            Timestamp ts = Timestamp.from(instant.truncatedTo(ChronoUnit.MILLIS));
            stmt.setTimestamp(parameterIndex, ts, getUtcCalendar());
        }
    }

    /**
     * Reads a TIMESTAMP column from a ResultSet in UTC without timezone shifting.
     */
    public static Instant getUtcInstant(ResultSet rs, String columnLabel) throws SQLException {
        Timestamp ts = rs.getTimestamp(columnLabel, getUtcCalendar());
        return ts != null ? ts.toInstant().truncatedTo(ChronoUnit.MILLIS) : null;
    }
}
