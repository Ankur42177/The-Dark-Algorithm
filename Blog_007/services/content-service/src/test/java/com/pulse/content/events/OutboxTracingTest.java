package com.pulse.content.events;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelBaggageManager;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 9: the outbox trace hand-over, without Docker. A REAL OpenTelemetry tracer (the same bridge Spring Boot
 * wires up) proves: the writer stores a W3C traceparent, and the relay — later, on another thread, with no trace of
 * its own — continues THAT trace. EventsIT checks the same end to end through Postgres and Kafka.
 */
class OutboxTracingTest {

    private final SdkTracerProvider provider = SdkTracerProvider.builder().build();
    private final OpenTelemetrySdk otel = OpenTelemetrySdk.builder().setTracerProvider(provider)
            .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance())).build();
    private final io.opentelemetry.api.trace.Tracer otelTracer = otel.getTracer("test");
    private final OtelCurrentTraceContext current = new OtelCurrentTraceContext();
    private final Tracer tracer = new OtelTracer(otelTracer, current, event -> { },
            new OtelBaggageManager(current, List.of(), List.of()));
    private final OutboxTracing tracing = tracing(tracer, new OtelPropagator(otel.getPropagators(), otelTracer));

    @AfterEach
    void close() {
        provider.close();
    }

    @Test
    void noActiveTraceMeansNoTraceparent() {
        assertThat(tracing.currentTraceparent()).isNull();
    }

    @Test
    void theRelayContinuesTheTraceThatWroteTheRow() throws Exception {
        // 1. "HTTP request" thread: a span is active while the outbox row is written.
        Span request = tracer.nextSpan().name("POST /admin/posts/{id}/publish").start();
        String stored;
        try (Tracer.SpanInScope ignored = tracer.withSpan(request)) {
            stored = tracing.currentTraceparent();
        } finally {
            request.end();
        }
        // version 00 - trace id (32 hex) - span id (16 hex) - flags: 01 = sampled, 03 = sampled + "random trace id"
        // (W3C Trace Context level 2; newer OpenTelemetry SDKs set that bit on traces they start).
        assertThat(stored).matches("00-" + request.context().traceId() + "-" + request.context().spanId() + "-0[13]");

        // 2. "Relay" thread, later: no trace at all, until resume() restores the stored one.
        AtomicReference<Span> seenInside = new AtomicReference<>();
        Thread relay = Thread.ofVirtual().start(() -> {
            assertThat(tracer.currentSpan()).isNull();
            tracing.resume(stored, "outbox relay", () -> {
                seenInside.set(tracer.currentSpan());
                return null;
            });
            assertThat(tracer.currentSpan()).as("scope closed after the send").isNull();
        });
        relay.join();

        Span inside = seenInside.get();
        assertThat(inside).isNotNull();
        assertThat(inside.context().traceId()).isEqualTo(request.context().traceId());      // SAME trace
        assertThat(inside.context().spanId()).isNotEqualTo(request.context().spanId());     // its own span
        assertThat(inside.context().parentId()).isEqualTo(request.context().spanId());      // child of the request
    }

    @Test
    void rowsWithoutTraceparentRunInTheCurrentContext() {
        assertThat(tracing.resume(null, "outbox relay", () -> "sent")).isEqualTo("sent");
        assertThat(tracing.resume(" ", "outbox relay", () -> "sent")).isEqualTo("sent");
    }

    @Test
    void tracingSwitchedOffIsHarmless() {
        OutboxTracing off = new OutboxTracing(new StaticListableBeanFactory().getBeanProvider(Tracer.class),
                new StaticListableBeanFactory().getBeanProvider(Propagator.class));
        assertThat(off.currentTraceparent()).isNull();
        assertThat(off.resume("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", "x", () -> 1)).isEqualTo(1);
    }

    private static OutboxTracing tracing(Tracer tracer, Propagator propagator) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("tracer", tracer);
        beans.addBean("propagator", propagator);
        return new OutboxTracing(beans.getBeanProvider(Tracer.class), beans.getBeanProvider(Propagator.class));
    }
}
