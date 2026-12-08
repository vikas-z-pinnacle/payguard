package com.payguard.common.kafka;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

/**
 * Readiness gate for services that write the outbox (ADR-0029). Outbox events are serialized inside the business
 * transaction, so a pod whose serializer has never reached the schema registry fails every write while the registry
 * is down, yet would otherwise report ready. During a rolling deploy that replaces working pods with broken ones.
 *
 * <p>This indicator stays DOWN until every schema id the service needs is cached, retrying in the background.
 * Include it in the readiness group ({@code management.endpoint.health.group.readiness.include}); a rollout then
 * stalls instead of breaking payments ({@code maxUnavailable: 0} keeps the old pods). Once loaded it stays UP:
 * the registry is no longer needed for writes.
 */
public class OutboxSchemaReadiness implements HealthIndicator, InitializingBean, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(OutboxSchemaReadiness.class);

    private final OutboxWriter writer;
    private final Duration retryInterval;
    private final AtomicReference<String> problem = new AtomicReference<>("schema ids not loaded yet");
    private volatile Thread loader;

    public OutboxSchemaReadiness(OutboxWriter writer, Duration retryInterval) {
        this.writer = writer;
        this.retryInterval = retryInterval;
    }

    @Override
    public void afterPropertiesSet() {
        loader = Thread.ofVirtual().name("outbox-schema-preload").start(this::loadUntilDone);
    }

    private void loadUntilDone() {
        int attempt = 0;
        while (!Thread.currentThread().isInterrupted()) {
            attempt++;
            try {
                writer.preloadSchemas();
                problem.set(null);
                if (attempt > 1) log.info("Outbox schema ids loaded after {} attempts; ready", attempt);
                return;
            } catch (RuntimeException e) {
                problem.set(describe(e));
                if (attempt == 1 || attempt % 12 == 0) {
                    log.warn("Outbox schema ids not loaded (attempt {}): {}; staying not ready", attempt, problem.get());
                }
            }
            try {
                Thread.sleep(retryInterval);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** The serializer wraps registry errors generically; operators need the root cause (unreachable vs not registered). */
    private static String describe(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root == e ? e.toString() : e.getMessage() + ": " + root;
    }

    /** True once every schema id is cached. */
    public boolean loaded() {
        return problem.get() == null;
    }

    @Override
    public Health health() {
        String p = problem.get();
        return p == null ? Health.up().build() : Health.down().withDetail("reason", p).build();
    }

    @Override
    public void destroy() {
        Thread t = loader;
        if (t != null) t.interrupt();
    }
}
