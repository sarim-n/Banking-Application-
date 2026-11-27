package com.bank.stream;

import org.bson.Document;

/**
 * Event listener interface for SSE log streams.
 * Used for live push notifications and tracking listener lifecycles.
 */
@FunctionalInterface
public interface StreamEventListener {

    /**
     * Called when a new sanitized log document is persisted.
     *
     * @param logDoc the sanitized BSON log document
     */
    void onLogEvent(Document logDoc);
}
