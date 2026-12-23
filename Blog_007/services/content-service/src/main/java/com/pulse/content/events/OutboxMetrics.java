package com.pulse.content.events;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Phase 9: how far BEHIND is the outbox? Two GAUGES (a gauge = "the value right now", it can go up and down):
 * <pre>
 *  pulse.outbox.backlog            rows written but not yet on Kafka           healthy: 0–a few
 *  pulse.outbox.oldest.age         seconds the oldest waiting row has waited   healthy: &lt; 1 s (relay runs every 250 ms)
 * </pre>
 * A growing backlog with a growing age = Kafka is down or the relay is stuck → readers keep seeing the old cache
 * and Harvey doesn't learn the new post. The alert "PulseOutboxBacklog" fires on it (infra/observability/prometheus/alerts.yml).
 *
 * <p><b>When is the SQL run?</b> Prometheus calls the gauges' functions while it scrapes (every 15 s). One query
 * answers both gauges and is cached for 5 s, so one scrape = one cheap query on the partial index
 * {@code outbox_unpublished_idx} (it only contains unpublished rows). If the database is down, the gauges report
 * NaN ("no value") instead of failing the whole scrape.
 *
 * <p>With 3 replicas, all 3 report the SAME table → dashboards use {@code max(...)}, never {@code sum(...)}.
 */
@Component
public class OutboxMetrics {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);
    private static final long CACHE_MILLIS = 5_000;

    record Snapshot(double backlog, double oldestAgeSeconds, long takenAt) {
    }

    private final JdbcClient jdbc;
    private volatile Snapshot last = new Snapshot(Double.NaN, Double.NaN, 0);

    public OutboxMetrics(JdbcClient jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        // Gauge.builder(name, object, function): Micrometer keeps a (weak) reference to "this" and calls the function
        // on every scrape. Nothing is pushed; the value is pulled when somebody asks.
        Gauge.builder("pulse.outbox.backlog", this, m -> m.snapshot().backlog())
                .description("Outbox rows not yet relayed to Kafka")   // Prometheus: pulse_outbox_backlog
                .register(registry);
        Gauge.builder("pulse.outbox.oldest.age", this, m -> m.snapshot().oldestAgeSeconds())
                .description("Age of the oldest unrelayed outbox row (0 when the outbox is empty)")
                .baseUnit("seconds")                                   // Prometheus: pulse_outbox_oldest_age_seconds
                .register(registry);
    }

    Snapshot snapshot() {
        Snapshot s = last;
        long now = System.currentTimeMillis();
        if (now - s.takenAt() < CACHE_MILLIS) {
            return s;
        }
        synchronized (this) {                     // two gauges read at the same moment → still ONE query
            if (now - last.takenAt() < CACHE_MILLIS) {
                return last;
            }
            last = query(now);
            return last;
        }
    }

    private Snapshot query(long now) {
        try {
            return jdbc.sql("""
                            SELECT count(*) AS backlog,
                                   COALESCE(EXTRACT(EPOCH FROM (now() - min(created_at))), 0) AS age
                              FROM outbox
                             WHERE published_at IS NULL""")
                    .query((rs, n) -> new Snapshot(rs.getLong("backlog"), rs.getDouble("age"), now))
                    .single();
        } catch (RuntimeException e) {
            log.debug("Outbox metrics unavailable: {}", e.getMessage());
            return new Snapshot(Double.NaN, Double.NaN, now);
        }
    }
}
