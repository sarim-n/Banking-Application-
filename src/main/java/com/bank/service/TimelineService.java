package com.bank.service;

import com.bank.model.OutboxEvent;
import com.bank.model.TimelineEvent;
import com.bank.model.Transfer;
import com.bank.repository.MongoAuditRepository;
import com.bank.repository.OutboxRepository;
import com.bank.repository.TransferRepository;
import com.bank.util.DateTimeUtils;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

/**
 * Service providing unified chronological timeline views by merging events
 * from SQL (Primary Ledger & Outbox) and MongoDB (Audit Store & Request Logs).
 * Enforces Assessment Requirement 6 (Timestamp Consistency):
 * - UTC timezone output across all events
 * - Identical ISO-8601 formatting: uuuu-MM-dd'T'HH:mm:ss.SSS'Z'
 * - Preserved millisecond precision
 * - Verified natural chronological ordering
 */
public class TimelineService {

    private static final Logger logger = LoggerFactory.getLogger(TimelineService.class);

    private final TransferRepository transferRepository;
    private final OutboxRepository outboxRepository;
    private final MongoAuditRepository mongoAuditRepository;

    public TimelineService(
            TransferRepository transferRepository,
            OutboxRepository outboxRepository,
            MongoAuditRepository mongoAuditRepository
    ) {
        this.transferRepository = transferRepository;
        this.outboxRepository = outboxRepository;
        this.mongoAuditRepository = mongoAuditRepository;
    }

    /**
     * Builds a unified, chronological timeline combining events from both SQL and MongoDB.
     */
    public List<TimelineEvent> buildCombinedTimeline() throws SQLException {
        List<TimelineEvent> timeline = new ArrayList<>();

        // 1. Read SQL Ledger transfers
        if (transferRepository != null) {
            List<Transfer> transfers = transferRepository.findAll();
            for (Transfer t : transfers) {
                Map<String, Object> details = new HashMap<>();
                details.put("transferId", t.id());
                details.put("sourceAccountId", t.sourceAccountId());
                details.put("destinationAccountId", t.destinationAccountId());
                details.put("amount", t.amount().toPlainString());
                details.put("currency", t.currency());
                details.put("status", t.status());

                timeline.add(TimelineEvent.of(
                        t.id(),
                        "SQL_LEDGER",
                        "TRANSFER_RECORD",
                        t.createdAt(),
                        details
                ));
            }
        }

        // 2. Read SQL Outbox events
        if (outboxRepository != null) {
            List<OutboxEvent> outboxEvents = outboxRepository.findAll();
            for (OutboxEvent o : outboxEvents) {
                Map<String, Object> details = new HashMap<>();
                details.put("aggregateType", o.aggregateType());
                details.put("aggregateId", o.aggregateId());
                details.put("status", o.status());
                details.put("retryCount", o.retryCount());

                timeline.add(TimelineEvent.of(
                        o.id(),
                        "SQL_OUTBOX",
                        o.eventType(),
                        o.createdAt(),
                        details
                ));
            }
        }

        // 3. Read MongoDB Audit Logs
        if (mongoAuditRepository != null) {
            List<Document> auditLogs = mongoAuditRepository.findAll();
            for (Document doc : auditLogs) {
                String eventId = doc.getString("eventId");
                if (eventId == null) eventId = "mongo-" + UUID.randomUUID();
                String timestampStr = doc.getString("timestamp");
                Instant instant = DateTimeUtils.parseIsoMillis(timestampStr);

                Map<String, Object> details = new HashMap<>(doc);
                timeline.add(TimelineEvent.of(
                        eventId,
                        "MONGO_AUDIT",
                        doc.getString("eventType") != null ? doc.getString("eventType") : "AUDIT_RECORD",
                        instant,
                        details
                ));
            }

            // 4. Read MongoDB Request Logs
            List<Document> requestLogs = mongoAuditRepository.findRequestLogs();
            for (Document doc : requestLogs) {
                String id = doc.getString("id");
                if (id == null) id = "req-" + UUID.randomUUID();
                String timestampStr = doc.getString("timestamp");
                Instant instant = DateTimeUtils.parseIsoMillis(timestampStr);

                Map<String, Object> details = new HashMap<>(doc);
                timeline.add(TimelineEvent.of(
                        id,
                        "MONGO_REQUEST",
                        "HTTP_REQUEST",
                        instant,
                        details
                ));
            }
        }

        // Sort chronologically (earliest to latest)
        Collections.sort(timeline);
        logger.debug("Built combined chronological timeline with {} total events from SQL and MongoDB.", timeline.size());
        return timeline;
    }

    /**
     * Builds a chronological timeline filtered for a specific account.
     */
    public List<TimelineEvent> buildAccountTimeline(String accountId) throws SQLException {
        if (accountId == null || accountId.isBlank()) {
            return buildCombinedTimeline();
        }

        List<TimelineEvent> all = buildCombinedTimeline();
        List<TimelineEvent> filtered = new ArrayList<>();

        for (TimelineEvent event : all) {
            Map<String, Object> d = event.details();
            boolean matches = false;
            if (accountId.equals(d.get("sourceAccountId")) || accountId.equals(d.get("destinationAccountId"))) {
                matches = true;
            } else if (accountId.equals(d.get("aggregateId")) || accountId.equals(d.get("transferId"))) {
                matches = true;
            } else {
                String json = d.toString();
                if (json.contains(accountId)) {
                    matches = true;
                }
            }
            if (matches) {
                filtered.add(event);
            }
        }

        Collections.sort(filtered);
        return filtered;
    }

    /**
     * Merges arbitrary lists of timeline events and returns a single chronologically sorted list.
     */
    @SafeVarargs
    public static List<TimelineEvent> mergeAndSort(List<TimelineEvent>... lists) {
        List<TimelineEvent> combined = new ArrayList<>();
        if (lists != null) {
            for (List<TimelineEvent> l : lists) {
                if (l != null) combined.addAll(l);
            }
        }
        Collections.sort(combined);
        return combined;
    }
}
