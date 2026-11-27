package com.bank.stream;

import com.mongodb.ServerAddress;
import com.mongodb.ServerCursor;
import com.mongodb.client.MongoCursor;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe tracked wrapper around MongoCursor<Document>.
 * Guarantees that open cursors are tracked in LogStreamManager, and ensures
 * idempotent, leak-free closing when a stream disconnects, errors, or completes.
 */
public class TrackedCursor implements MongoCursor<Document>, AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(TrackedCursor.class);

    private final String cursorId;
    private final String ownerSessionId;
    private final MongoCursor<Document> delegate;
    private final LogStreamManager manager;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public TrackedCursor(String cursorId, String ownerSessionId, MongoCursor<Document> delegate, LogStreamManager manager) {
        this.cursorId = cursorId;
        this.ownerSessionId = ownerSessionId;
        this.delegate = delegate;
        this.manager = manager;
        if (manager != null) {
            manager.registerCursor(this);
        }
    }

    public String getCursorId() {
        return cursorId;
    }

    public String getOwnerSessionId() {
        return ownerSessionId;
    }

    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                if (delegate != null) {
                    delegate.close();
                }
                logger.debug("Closed tracked MongoDB cursor [{}] for stream [{}]", cursorId, ownerSessionId);
            } catch (Exception e) {
                logger.warn("Error closing underlying MongoDB cursor [{}]: {}", cursorId, e.getMessage());
            } finally {
                if (manager != null) {
                    manager.unregisterCursor(this);
                }
            }
        }
    }

    @Override
    public boolean hasNext() {
        if (closed.get() || delegate == null) return false;
        try {
            return delegate.hasNext();
        } catch (Exception e) {
            close();
            throw e;
        }
    }

    @Override
    public Document next() {
        if (closed.get() || delegate == null) {
            throw new IllegalStateException("Cursor is closed.");
        }
        try {
            return delegate.next();
        } catch (Exception e) {
            close();
            throw e;
        }
    }

    @Override
    public Document tryNext() {
        if (closed.get() || delegate == null) return null;
        try {
            return delegate.tryNext();
        } catch (Exception e) {
            close();
            throw e;
        }
    }

    @Override
    public ServerCursor getServerCursor() {
        return delegate != null ? delegate.getServerCursor() : null;
    }

    @Override
    public ServerAddress getServerAddress() {
        return delegate != null ? delegate.getServerAddress() : null;
    }

    @Override
    public int available() {
        return delegate != null ? delegate.available() : 0;
    }
}
