package com.payguard.notification;

import com.payguard.notification.application.NotificationPorts.Backlog;
import com.payguard.notification.application.NotificationPorts.DeliveryStore;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Webhook storm detection (runbook webhook-storm.md, alert WebhookBacklogGrowing):
 * <ul>
 *   <li>{@code payguard_webhook_deliveries_due}: deliveries due now and not yet sent (dispatch can't keep up);</li>
 *   <li>{@code payguard_webhook_deliveries_queued}: pending or retrying, due or not (failing endpoints pile up);</li>
 *   <li>{@code payguard_webhook_endpoints_circuit_open}: endpoints paused by the per-endpoint breaker.</li>
 * </ul>
 * Refreshed every 30 s by one cheap query (partial index, counts capped at 1M); every pod reports the same
 * database-wide numbers, so alert on {@code max}, not {@code sum}.
 */
class BacklogMetrics implements InitializingBean, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(BacklogMetrics.class);
    static final int CAP = 1_000_000;

    private final DeliveryStore store;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration interval;
    private final AtomicReference<Backlog> last = new AtomicReference<>(new Backlog(0, 0, 0));
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("webhook-backlog-metrics").factory());

    BacklogMetrics(DeliveryStore store, TransactionTemplate tx, Clock clock, MeterRegistry meters, Duration interval) {
        this.store = store;
        this.tx = tx;
        this.clock = clock;
        this.interval = interval;
        Gauge.builder("payguard.webhook.deliveries.due", last, b -> b.get().due()).register(meters);
        Gauge.builder("payguard.webhook.deliveries.queued", last, b -> b.get().queued()).register(meters);
        Gauge.builder("payguard.webhook.endpoints.circuit.open", last, b -> b.get().openCircuits()).register(meters);
    }

    void refresh() {
        try {
            Backlog b = tx.execute(s -> {
                store.bindSystem();
                return store.backlog(clock.instant(), CAP);
            });
            if (b != null) last.set(b);
        } catch (RuntimeException e) {
            log.warn("Webhook backlog metrics not refreshed: {}", e.toString());   // keep the last values
        }
    }

    Backlog current() {
        return last.get();
    }

    @Override
    public void afterPropertiesSet() {
        scheduler.scheduleWithFixedDelay(this::refresh, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }
}
