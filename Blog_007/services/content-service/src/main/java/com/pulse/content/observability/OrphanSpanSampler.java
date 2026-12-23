package com.pulse.content.observability;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;

import java.util.List;

/**
 * Phase 9: keeps Tempo free of ORPHAN ROOT CLIENT SPANS — client calls that start a brand-new trace although they
 * are only a detail of some other work. Seen on the live stack: Lettuce "hello" / "exists" / "client" spans (Redis
 * connection setup, health checks, commands of filtered pollers) and ~70 "http get" spans of a background job, each
 * one a separate one-span "trace" that buries the real ones.
 *
 * <p><b>Rule:</b> a CLIENT span (Redis command, outgoing HTTP call) WITHOUT a parent is dropped. A call is always
 * made ON BEHALF of something; with no parent there is nothing worth looking at. Everything else goes to the normal
 * sampler (parent-based ratio, {@code management.tracing.sampling.probability}): server requests, Kafka/RabbitMQ
 * consumers and producers, scheduled-task spans ("task …"), our own spans, and client spans INSIDE a request.
 * (Orphan Spring Security spans are handled by an ObservationPredicate in ObservabilityConfig: Micrometer starts
 * INTERNAL spans before naming them, so a sampler can't recognise them.)
 *
 * <p><b>Why a sampler, not an {@code ObservationPredicate}?</b> A predicate switches the whole observation off —
 * span AND metric (we'd lose {@code lettuce_seconds} / {@code http_client_requests_seconds} for those calls). And
 * Lettuce attaches the parent AFTER the predicate has run (it creates the observation on the Netty I/O thread), so a
 * "has a parent?" predicate would drop every Redis span. The sampler decides at span start with the real parent and
 * the span kind, and only for tracing. A dropped span is "not sampled": anything downstream of it (e.g. the
 * traceparent "-00" it sends to another service) is not sampled either: no half-traces.
 */
final class OrphanSpanSampler implements Sampler {

    private final Sampler delegate;

    OrphanSpanSampler(Sampler delegate) {
        this.delegate = delegate;
    }

    @Override
    public SamplingResult shouldSample(Context parentContext, String traceId, String name, SpanKind spanKind,
                                       Attributes attributes, List<LinkData> parentLinks) {
        if (isOrphanNoise(parentContext, spanKind)) {
            return SamplingResult.drop();
        }
        return delegate.shouldSample(parentContext, traceId, name, spanKind, attributes, parentLinks);
    }

    static boolean isOrphanNoise(Context parentContext, SpanKind kind) {
        return kind == SpanKind.CLIENT && !Span.fromContext(parentContext).getSpanContext().isValid();
    }

    @Override
    public String getDescription() {
        return "OrphanSpanSampler{" + delegate.getDescription() + "}";
    }
}
