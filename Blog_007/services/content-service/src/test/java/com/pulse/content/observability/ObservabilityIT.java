package com.pulse.content.observability;

import com.pulse.content.IntegrationTestBase;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Phase 9: what Prometheus will see when it scrapes content-service, and where it can (and can't) scrape it.
 */
class ObservabilityIT extends IntegrationTestBase {

    @Value("${local.server.port}") int port;
    @Value("${local.management.port}") int managementPort;

    @Autowired CapturedSpans spans;
    @Autowired MeterRegistry meters;

    private final HttpClient http = HttpClient.newHttpClient();

    /**
     * Phase 9 review (e): no ORPHAN ROOT spans. Actuator requests aren't observed, so the Redis health check and the
     * security filters inside them have no parent; they must not become one-span "traces" of their own
     * (OrphanSpanSampler). Real request traces are still recorded — with their Redis client spans as CHILDREN.
     */
    @Test
    void parentlessClientAndSecuritySpansAreNotRecordedButRealRequestsAre() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(get("http://localhost:" + managementPort + "/actuator/health").statusCode()).isEqualTo(200);
        }
        assertThat(get("http://localhost:" + port + "/api/v1/posts?limit=2").statusCode()).isEqualTo(200);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(spans.all())
                .anyMatch(s -> s.getKind() == SpanKind.SERVER && s.getName().contains("/api/v1/posts")));
        List<SpanData> roots = spans.all().stream().filter(s -> !s.getParentSpanContext().isValid()).toList();
        assertThat(roots).noneMatch(s -> s.getKind() == SpanKind.CLIENT);
        assertThat(roots).noneMatch(s -> s.getName().startsWith("security ") || s.getName().startsWith("authorize "));
        assertThat(roots).noneMatch(s -> s.getName().contains("/actuator"));
    }

    /**
     * Prometheus scrapes the MANAGEMENT port every 15 s. That port is a separate server (a child application context
     * with its own copy of the security filter chain), so prove the filters apply there too: scrapes and probes record
     * NO observation at all — no http/security span in any trace, and no spring.security.* timer tick — while a real
     * request still gets its full trace, security spans included.
     */
    @Test
    void managementPortScrapesAndProbesAreNeitherTracedNorTimed() throws Exception {
        int warmUp = spans.all().size();
        assertThat(get("http://localhost:" + port + "/api/v1/posts?limit=1").statusCode()).isEqualTo(200);
        // the server span is the outermost: once it has ended, the warm-up's security timers have ticked too
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(spans.all().subList(warmUp, spans.all().size()))
                .anyMatch(s -> s.getKind() == SpanKind.SERVER && s.getName().contains("/api/v1/posts")));
        int mark = spans.all().size();
        long securityBefore = securityObservations();

        for (int i = 0; i < 3; i++) {
            assertThat(get("http://localhost:" + managementPort + "/actuator/prometheus").statusCode()).isEqualTo(200);
            assertThat(get("http://localhost:" + managementPort + "/actuator/health").statusCode()).isEqualTo(200);
        }
        assertThat(securityObservations()).as("spring.security.* observations for management requests").isEqualTo(securityBefore);

        // a real request as a barrier: once its server span has ended, everything the scrapes could have produced has too
        assertThat(get("http://localhost:" + port + "/api/v1/posts?limit=2").statusCode()).isEqualTo(200);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(spans.all().subList(mark, spans.all().size()))
                .anyMatch(s -> s.getKind() == SpanKind.SERVER && s.getName().contains("/api/v1/posts")));
        List<SpanData> fresh = spans.all().subList(mark, spans.all().size());
        String requestTrace = fresh.stream().filter(s -> s.getKind() == SpanKind.SERVER && s.getName().contains("/api/v1/posts"))
                .findFirst().orElseThrow().getTraceId();

        assertThat(fresh).as("the real request keeps its security child spans")
                .anyMatch(s -> s.getTraceId().equals(requestTrace) && s.getName().startsWith("security "));
        assertThat(fresh.stream().filter(s -> !s.getTraceId().equals(requestTrace)).toList())
                .as("nothing recorded for the management requests")
                .noneMatch(s -> s.getKind() == SpanKind.SERVER)
                .noneMatch(s -> s.getName().startsWith("security ") || s.getName().startsWith("authorize ")
                        || s.getName().startsWith("secured ") || s.getName().contains("actuator"));
    }

    /** Sum of all Spring Security observation timers (filter chain before/after, authorizations, secured requests). */
    private long securityObservations() {
        return meters.getMeters().stream()
                .filter(m -> m.getId().getName().startsWith("spring.security.") && m instanceof Timer)
                .mapToLong(m -> ((Timer) m).count()).sum();
    }

    @Test
    void prometheusScrapeHasLatencyHistogramsWithSloBucketsAndBusinessMetrics() throws Exception {
        // some traffic first: a public read and a newsletter sign-up
        assertThat(get("http://localhost:" + port + "/api/v1/posts?limit=3").statusCode()).isEqualTo(200);
        HttpResponse<String> sub = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/newsletter/subscribe"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"metrics-reader@pulse.test\"}")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(sub.statusCode()).isEqualTo(202);

        get("http://localhost:" + managementPort + "/actuator/health");                 // would be observed without the filter
        HttpResponse<String> scrape = get("http://localhost:" + managementPort + "/actuator/prometheus");
        assertThat(scrape.statusCode()).isEqualTo(200);
        assertThat(scrape.body())
                // RED: request rate/errors/duration per route, with the service name on every series
                .containsPattern("http_server_requests_seconds_count\\{application=\"content-service\".*uri=\"/api/v1/posts\"")
                // histogram buckets (→ p95/p99 with histogram_quantile) including our 150 ms SLO edge
                .containsPattern("http_server_requests_seconds_bucket\\{.*le=\"0.15\"")
                // business metrics
                .containsPattern("pulse_newsletter_subscriptions_total\\{application=\"content-service\",result=\"pending\"}")
                .contains("pulse_cache_requests_total")
                .contains("pulse_outbox_backlog{")                                  // gauge: rows waiting for Kafka
                .contains("pulse_outbox_oldest_age_seconds{")
                // the platform for free: JVM, connection pool, Kafka clients
                .contains("jvm_memory_used_bytes")
                .contains("hikaricp_connections_active")
                // and NO email addresses in labels (cardinality + privacy)
                .doesNotContain("metrics-reader@pulse.test")
                // scrapes/probes are filtered out (ObservabilityConfig): no actuator series pollute the RED view
                .doesNotContain("uri=\"/actuator");
    }

    @Test
    void actuatorIsOnlyOnTheManagementPortNeverOnThePublicOne() throws Exception {
        assertThat(get("http://localhost:" + port + "/actuator/prometheus").statusCode()).isIn(401, 403, 404);
        assertThat(get("http://localhost:" + managementPort + "/actuator/health").statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> get(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
