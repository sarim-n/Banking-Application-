package com.bank.stream;

import com.sun.net.httpserver.HttpExchange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Encapsulates an active SSE log streaming session.
 * Manages event formatting, socket flushing, heartbeat timers, attached cursors,
 * and comprehensive cleanup when client disconnects or an error occurs.
 */
public class LogStreamSession implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(LogStreamSession.class);

    private final String sessionId;
    private final HttpExchange exchange;
    private final OutputStream responseStream;
    private final LogStreamManager manager;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CopyOnWriteArrayList<AutoCloseable> resources = new CopyOnWriteArrayList<>();

    private volatile ScheduledFuture<?> heartbeatTask;
    private volatile StreamEventListener listener;
    private volatile Thread workerThread;

    public LogStreamSession(String sessionId, HttpExchange exchange, OutputStream responseStream, LogStreamManager manager) {
        this.sessionId = sessionId;
        this.exchange = exchange;
        this.responseStream = responseStream;
        this.manager = manager;
        this.workerThread = Thread.currentThread();
    }

    public String getSessionId() {
        return sessionId;
    }

    public boolean isClosed() {
        return closed.get();
    }

    public void setHeartbeatTask(ScheduledFuture<?> heartbeatTask) {
        this.heartbeatTask = heartbeatTask;
    }

    public void setListener(StreamEventListener listener) {
        this.listener = listener;
    }

    public void setWorkerThread(Thread workerThread) {
        this.workerThread = workerThread;
    }

    /**
     * Attaches an AutoCloseable resource (e.g. TrackedCursor) to this session.
     * The resource will be closed automatically when the session closes.
     */
    public void registerResource(AutoCloseable resource) {
        if (resource == null) return;
        if (closed.get()) {
            try {
                resource.close();
            } catch (Exception ignore) {}
            return;
        }
        resources.add(resource);
    }

    /**
     * Unregisters an AutoCloseable resource that has already closed normally.
     */
    public void unregisterResource(AutoCloseable resource) {
        if (resource != null) {
            resources.remove(resource);
        }
    }

    /**
     * Sends an SSE event to the client:
     * event: <eventType>\n
     * data: <dataJson>\n\n
     *
     * @throws IOException if client disconnected or stream is closed.
     */
    public synchronized void sendEvent(String eventType, String dataJson) throws IOException {
        if (closed.get()) {
            throw new IOException("Stream session " + sessionId + " is closed.");
        }

        StringBuilder sb = new StringBuilder();
        if (eventType != null && !eventType.isBlank()) {
            sb.append("event: ").append(eventType).append("\n");
        }
        sb.append("data: ").append(dataJson != null ? dataJson : "{}").append("\n\n");

        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        responseStream.write(bytes);
        responseStream.flush();
    }

    /**
     * Sends an SSE comment (keep-alive heartbeat):
     * : <comment>\n\n
     *
     * @throws IOException if client disconnected or stream is closed.
     */
    public synchronized void sendComment(String comment) throws IOException {
        if (closed.get()) {
            throw new IOException("Stream session " + sessionId + " is closed.");
        }

        String payload = ": " + (comment != null ? comment : "ping") + "\n\n";
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        responseStream.write(bytes);
        responseStream.flush();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            logger.debug("Cleaning up and closing stream session [{}]", sessionId);

            // 1. Cancel heartbeat timer / background task
            if (heartbeatTask != null) {
                try {
                    heartbeatTask.cancel(true);
                } catch (Exception e) {
                    logger.debug("Error cancelling heartbeat task for [{}]: {}", sessionId, e.getMessage());
                }
                heartbeatTask = null;
            }

            // 2. Unregister event listener
            if (listener != null && manager != null) {
                try {
                    manager.removeListener(listener);
                } catch (Exception e) {
                    logger.debug("Error removing stream listener for [{}]: {}", sessionId, e.getMessage());
                }
                listener = null;
            }

            // 3. Close all attached resources (cursors, streams)
            for (AutoCloseable res : resources) {
                try {
                    res.close();
                } catch (Exception e) {
                    logger.debug("Error closing attached resource for [{}]: {}", sessionId, e.getMessage());
                }
            }
            resources.clear();

            // 4. Close network streams and HTTP exchange
            try {
                responseStream.close();
            } catch (Exception ignore) {}

            try {
                exchange.close();
            } catch (Exception ignore) {}

            // 5. Unregister from manager
            if (manager != null) {
                manager.unregisterSession(this);
            }

            // 6. Interrupt worker thread if it's not the calling thread
            if (workerThread != null && workerThread != Thread.currentThread() && workerThread.isAlive()) {
                try {
                    workerThread.interrupt();
                } catch (Exception ignore) {}
            }
        }
    }
}
