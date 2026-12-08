package com.payguard.analytics.api.adapter.in.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.analytics.api.application.LiveHub;
import com.payguard.analytics.api.application.Views.FraudAlert;
import com.payguard.analytics.api.application.Views.LiveFrame;
import java.io.IOException;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * One SSE connection with a mailbox, so a slow browser never blocks the hub: alerts queue (up to
 * {@link #MAX_ALERTS}; oldest dropped beyond that), frames keep only the newest. A single drain
 * task per connection writes to the socket on a virtual thread.
 */
final class SseSubscriber implements LiveHub.Subscriber {

    static final int MAX_ALERTS = 100;

    private final SseEmitter emitter;
    private final ObjectMapper json;
    private final Executor executor;
    private final Queue<FraudAlert> alerts = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queuedAlerts = new AtomicInteger();
    private final AtomicReference<LiveFrame> latestFrame = new AtomicReference<>();
    private final AtomicBoolean keepalivePending = new AtomicBoolean();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Runnable onClose;

    SseSubscriber(SseEmitter emitter, ObjectMapper json, Executor executor, Runnable onClose) {
        this.emitter = emitter;
        this.json = json;
        this.executor = executor;
        this.onClose = onClose;
    }

    @Override
    public void frame(LiveFrame frame) {
        latestFrame.set(frame);
        schedule();
    }

    @Override
    public void alert(FraudAlert alert) {
        alerts.add(alert);
        if (queuedAlerts.incrementAndGet() > MAX_ALERTS && alerts.poll() != null) queuedAlerts.decrementAndGet();
        schedule();
    }

    void keepalive() {
        keepalivePending.set(true);
        schedule();
    }

    boolean isClosed() {
        return closed.get();
    }

    void close() {
        if (closed.compareAndSet(false, true)) onClose.run();
    }

    private void schedule() {
        if (closed.get() || !draining.compareAndSet(false, true)) return;
        executor.execute(this::drain);
    }

    private void drain() {
        try {
            while (!closed.get()) {
                FraudAlert alert = alerts.poll();
                if (alert != null) {
                    queuedAlerts.decrementAndGet();
                    emitter.send(SseEmitter.event().name("fraud_alert").data(json.writeValueAsString(alert), MediaType.APPLICATION_JSON));
                    continue;
                }
                LiveFrame frame = latestFrame.getAndSet(null);
                if (frame != null) {
                    emitter.send(SseEmitter.event().name("frame").id(Long.toString(frame.windowEnd().toEpochMilli()))
                            .data(json.writeValueAsString(frame), MediaType.APPLICATION_JSON));
                    continue;
                }
                if (keepalivePending.getAndSet(false)) {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                    continue;
                }
                break;
            }
        } catch (IOException | IllegalStateException e) {
            // Client went away (or the emitter already completed).
            close();
            emitter.completeWithError(e);
        } finally {
            draining.set(false);
        }
        // Something may have arrived between the last poll and releasing the flag.
        if (!closed.get() && (!alerts.isEmpty() || latestFrame.get() != null || keepalivePending.get())) schedule();
    }
}
