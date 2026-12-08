package com.payguard.analytics.api.adapter.in.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.analytics.api.application.AnalyticsPorts.AuditLog;
import com.payguard.analytics.api.application.AnalyticsPorts.StreamLimiter;
import com.payguard.analytics.api.application.LiveHub;
import com.payguard.analytics.api.domain.Scope;
import com.payguard.common.web.ApiException;
import com.payguard.common.web.Caller;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@code GET /dashboard/v1/analytics/live}: Server-Sent Events (ADR-0012). Owns the ticker that
 * closes a window every {@code tick} and sends keepalive comments (and limiter heartbeats).
 */
@RestController
public class LiveController implements SmartLifecycle {

    public record LiveSettings(Duration tick, Duration keepalive, Duration streamTimeout, int maxStreamsPerUser) {}

    private record Stream(String userSub, SseSubscriber subscriber) {}

    private final LiveHub hub;
    private final StreamLimiter limiter;
    private final AuditLog audit;
    private final ObjectMapper json;
    private final LiveSettings settings;
    private final Map<String, Stream> streams = new ConcurrentHashMap<>();
    private final ExecutorService senders = Executors.newVirtualThreadPerTaskExecutor();
    private ScheduledExecutorService ticker;

    public LiveController(LiveHub hub, StreamLimiter limiter, AuditLog audit, ObjectMapper json, LiveSettings settings) {
        this.hub = hub;
        this.limiter = limiter;
        this.audit = audit;
        this.json = json;
        this.settings = settings;
    }

    @GetMapping(path = "/dashboard/v1/analytics/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter live(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId) {
        Scope scope = AnalyticsController.scope(caller, merchantId);
        String streamId = UUID.randomUUID().toString();
        if (!limiter.tryAcquire(caller.subject(), streamId)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_streams", "Too many live streams",
                    "At most " + settings.maxStreamsPerUser() + " live streams per user; close another tab.", true, 30);
        }
        if (scope.audited()) audit.analyticsRead(caller.subject(), scope, "live");

        SseEmitter emitter = new SseEmitter(settings.streamTimeout().toMillis());
        AtomicReference<Runnable> unsubscribe = new AtomicReference<>(() -> { });
        SseSubscriber subscriber = new SseSubscriber(emitter, json, senders, () -> {
            unsubscribe.get().run();
            streams.remove(streamId);
            limiter.release(caller.subject(), streamId);
        });
        streams.put(streamId, new Stream(caller.subject(), subscriber));
        unsubscribe.set(hub.subscribe(scope, subscriber));
        emitter.onCompletion(subscriber::close);
        emitter.onTimeout(() -> {
            subscriber.close();
            emitter.complete();
        });
        emitter.onError(e -> subscriber.close());
        subscriber.keepalive(); // flush headers now so the browser sees the stream open
        return emitter;
    }

    public int openStreams() {
        return streams.size();
    }

    @Override
    public synchronized void start() {
        ticker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("live-ticker").factory());
        ticker.scheduleAtFixedRate(hub::tick, settings.tick().toMillis(), settings.tick().toMillis(), TimeUnit.MILLISECONDS);
        ticker.scheduleAtFixedRate(this::keepalive, settings.keepalive().toMillis(), settings.keepalive().toMillis(), TimeUnit.MILLISECONDS);
    }

    private void keepalive() {
        streams.forEach((id, s) -> {
            s.subscriber().keepalive();
            limiter.heartbeat(s.userSub(), id);
        });
    }

    @Override
    public synchronized void stop() {
        if (ticker != null) ticker.shutdownNow();
        streams.values().forEach(s -> s.subscriber().close());
        senders.shutdown();
        ticker = null;
    }

    @Override
    public boolean isRunning() {
        return ticker != null;
    }
}
