package com.pulse.ingestion;

import com.pulse.events.EventTypes;
import com.pulse.ingestion.queue.FetchFeedMessage;
import com.pulse.ingestion.queue.JobPublisher;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 9: ONE trace across two brokers. The job is enqueued inside a span; the trace context rides in the AMQP
 * message headers to the worker, and from there in the Kafka record headers of every article event:
 * <pre>  enqueue (trace T) ──RabbitMQ──► worker (trace T) ──Kafka──► content-service / Harvey's embedder (trace T)</pre>
 * And one privacy promise: we never send our trace ids to the third-party blogs we crawl.
 */
class TracePropagationIT extends IngestionTestBase {

    @Autowired JdbcClient jdbc;
    @Autowired JobPublisher jobs;
    @Autowired Tracer tracer;
    @Value("${local.management.port}") int managementPort;

    static final String RSS = """
            <?xml version="1.0"?><rss version="2.0"><channel><title>Traced blog</title><link>https://fake.example</link><description>d</description>
            <item><title>Traced post</title><link>https://fake.example/traced</link><description>One</description><pubDate>Sat, 21 Nov 2026 06:00:00 GMT</pubDate></item>
            </channel></rss>""";

    @BeforeEach
    void isolate() {
        jdbc.sql("UPDATE feed_sources SET active = false").update();
        WEB.resetAll();
        stubJwks();
        WEB.stubFor(get(urlEqualTo("/robots.txt")).willReturn(aResponse().withStatus(404)));
    }

    @Test
    void theEnqueuersTraceFlowsThroughRabbitMqAndKafkaButNeverToTheCrawledSite() throws Exception {
        WEB.stubFor(get(urlPathEqualTo("/traced.xml"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/rss+xml").withBody(RSS)));
        UUID id = jdbc.sql("""
                        INSERT INTO feed_sources (name, site_url, feed_url, section, next_fetch_at)
                        VALUES (:n, 'https://fake.example', :u, 'TECH', now() + interval '1 day') RETURNING id""")
                .param("n", "Traced " + UUID.randomUUID()).param("u", "http://localhost:" + WEB.port() + "/traced.xml?" + UUID.randomUUID())
                .query(UUID.class).single();

        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers(),
                "group.id", "trace-" + UUID.randomUUID(), "auto.offset.reset", "earliest",
                "key.deserializer", StringDeserializer.class, "value.deserializer", StringDeserializer.class))) {
            c.subscribe(List.of(EventTypes.TOPIC_ARTICLE_EVENTS));

            Span scheduler = tracer.nextSpan().name("test scheduler tick").start();
            String traceId = scheduler.context().traceId();
            try (Tracer.SpanInScope ignored = tracer.withSpan(scheduler)) {
                jobs.enqueue(FetchFeedMessage.first(id));
            } finally {
                scheduler.end();
            }

            ConsumerRecord<String, String> rec = null;
            long end = System.currentTimeMillis() + 20_000;
            while (rec == null && System.currentTimeMillis() < end) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(300))) {
                    if (id.toString().equals(r.key())) {
                        rec = r;
                    }
                }
            }
            assertThat(rec).as("article event for the traced feed").isNotNull();
            Header traceparent = rec.headers().lastHeader("traceparent");
            assertThat(traceparent).as("traceparent Kafka header").isNotNull();
            assertThat(new String(traceparent.value(), StandardCharsets.UTF_8)).matches("00-" + traceId + "-[0-9a-f]{16}-0[13]");
        }

        // The crawler talks to the outside world: no trace headers leak to it.
        assertThat(WEB.getAllServeEvents()).isNotEmpty()
                .allSatisfy(e -> assertThat(e.getRequest().containsHeader("traceparent")).isFalse());

        // …and the job outcome is visible to Prometheus.
        String scrape = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + managementPort + "/actuator/prometheus")).build(), HttpResponse.BodyHandlers.ofString()).body();
        assertThat(scrape).containsPattern("pulse_ingestion_jobs_total\\{application=\"ingestion-service\",result=\"ok\"}");
    }

    @Autowired MeterRegistry meters;

    /**
     * Prometheus scrapes the MANAGEMENT port (its own server and security filter chain) every 15 s: those requests must
     * record NO Spring Security observation (each one would otherwise be a "security filterchain before/after" ROOT
     * trace in Tempo). A request on the app port is observed as usual — the control that proves the timers work.
     */
    @Test
    void managementPortRequestsRecordNoSecurityObservations() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        long before = securityObservations();
        for (int i = 0; i < 3; i++) {
            for (String path : List.of("/actuator/prometheus", "/actuator/health")) {
                assertThat(http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path)).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
            }
        }
        assertThat(securityObservations()).as("spring.security.* observations for management requests").isEqualTo(before);

        assertThat(http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/admin/sources")).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(securityObservations()).isGreaterThan(before));
    }

    @Value("${local.server.port}") int port;

    /** Sum of all Spring Security observation timers (filter chain before/after, authorizations, secured requests). */
    private long securityObservations() {
        return meters.getMeters().stream()
                .filter(m -> m.getId().getName().startsWith("spring.security.") && m instanceof Timer)
                .mapToLong(m -> ((Timer) m).count()).sum();
    }
}
