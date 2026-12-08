package com.payguard.analytics.ingest.adapter.in;

import com.payguard.analytics.ingest.application.IngestLoop;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.SmartLifecycle;

/**
 * Runs the ingest loops on dedicated platform threads (long-lived, blocking polls). Health goes
 * DOWN if a loop died or stopped polling, so Kubernetes restarts the pod.
 */
public class IngestRunner implements SmartLifecycle, HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(IngestRunner.class);
    private static final Duration STALL = Duration.ofSeconds(60);

    private final List<Supplier<IngestLoop>> factories;
    private final LongSupplier nanoTime;
    private final List<IngestLoop> loops = new CopyOnWriteArrayList<>();
    private final List<Thread> threads = new ArrayList<>();
    private final List<Throwable> crashes = new CopyOnWriteArrayList<>();
    private volatile boolean running;

    public IngestRunner(List<Supplier<IngestLoop>> factories, LongSupplier nanoTime) {
        this.factories = factories;
        this.nanoTime = nanoTime;
    }

    @Override
    public synchronized void start() {
        int n = 0;
        for (Supplier<IngestLoop> factory : factories) {
            IngestLoop loop = factory.get();
            loops.add(loop);
            Thread thread = Thread.ofPlatform().name("ingest-" + n++).unstarted(() -> {
                try {
                    loop.run();
                } catch (Throwable t) {
                    crashes.add(t);
                    log.error("Ingest loop crashed", t);
                }
            });
            threads.add(thread);
            thread.start();
        }
        running = true;
    }

    @Override
    public synchronized void stop() {
        loops.forEach(IngestLoop::stop);
        for (Thread t : threads) {
            try {
                t.join(Duration.ofSeconds(15));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public Health health() {
        if (!crashes.isEmpty()) return Health.down().withDetail("crashed_loops", crashes.size()).build();
        long now = nanoTime.getAsLong();
        long stalled = loops.stream().filter(l -> now - l.lastProgressNanos() > STALL.toNanos()).count();
        if (running && stalled > 0) return Health.down().withDetail("stalled_loops", stalled).build();
        return Health.up().withDetail("loops", loops.size()).build();
    }
}
