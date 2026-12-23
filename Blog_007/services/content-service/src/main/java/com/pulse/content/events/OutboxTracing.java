package com.pulse.content.events;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Phase 9: lets a trace survive the OUTBOX (a database table between "the request" and "the Kafka send").
 * <pre>
 *  HTTP POST /publish  ── trace T ──►  OutboxWriter: INSERT outbox(…, trace_parent = "00-T-spanA-01")
 *                                                          ⋮  (250 ms later, another thread, no trace)
 *  OutboxRelay ──► resume("00-T-spanA-01") ──► span "outbox relay" (trace T) ──► kafka.send(...)
 *                                                          └► Kafka header traceparent = "00-T-spanB-01"
 *  CacheSyncConsumer / Harvey's embedder ──► continue trace T
 * </pre>
 * The format is W3C Trace Context ({@code traceparent} = version-traceId-parentSpanId-flags), the same string the
 * HTTP and Kafka instrumentation put in headers — so we reuse the {@link Propagator} instead of formatting by hand.
 *
 * <p>ObjectProvider + NOOP fallbacks: if tracing is switched off, both methods quietly do nothing.
 */
@Component
public class OutboxTracing {

    private static final String TRACEPARENT = "traceparent";

    private final Tracer tracer;
    private final Propagator propagator;

    public OutboxTracing(ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator) {
        this.tracer = tracer.getIfAvailable(() -> Tracer.NOOP);
        this.propagator = propagator.getIfAvailable(() -> Propagator.NOOP);
    }

    /** The current trace as a W3C traceparent string, or null when no trace is active. */
    public String currentTraceparent() {
        TraceContext ctx = tracer.currentTraceContext().context();
        if (ctx == null) {
            return null;
        }
        Map<String, String> carrier = new HashMap<>();
        propagator.inject(ctx, carrier, Map::put);           // writes "traceparent" (+ "tracestate"/baggage if any)
        return carrier.get(TRACEPARENT);
    }

    /**
     * Run {@code work} inside a new span that CONTINUES the stored trace. Anything traced inside (the Kafka send)
     * becomes its child. Without a stored traceparent, {@code work} simply runs in the current trace.
     */
    public <T> T resume(String traceparent, String spanName, Supplier<T> work) {
        if (traceparent == null || traceparent.isBlank()) {
            return work.get();
        }
        Span span = propagator.extract(Map.of(TRACEPARENT, traceparent), Map::get).name(spanName).start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            return work.get();
        } finally {
            span.end();
        }
    }
}
