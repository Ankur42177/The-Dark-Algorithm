package com.pulse.gateway;

import io.micrometer.common.KeyValues;
import io.micrometer.observation.ObservationPredicate;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.SdkTracerProviderBuilderCustomizer;
import org.springframework.cloud.gateway.filter.headers.observation.DefaultGatewayObservationConvention;
import org.springframework.cloud.gateway.filter.headers.observation.GatewayContext;
import org.springframework.cloud.gateway.filter.headers.observation.GatewayObservationConvention;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;

import java.net.URI;
import java.util.List;

/**
 * Phase 9 (ADR 0019): what the gateway records, and what it refuses to take from the internet.
 * <ul>
 *   <li><b>No observations for actuator calls</b> (Prometheus scrapes, Kubernetes probes). The gateway is reactive
 *       (WebFlux), so its request context is the REACTIVE {@link ServerRequestObservationContext}.</li>
 *   <li><b>Every external request starts a NEW trace</b> ({@link #startEveryExternalRequestANewTrace()}).</li>
 *   <li><b>No orphan root spans</b>: parentless Spring Security observations (predicate below) and parentless
 *       Redis/HTTP client spans ({@link OrphanSpanSampler}).</li>
 *   <li><b>No query strings in client spans</b> ({@link #gatewayClientSpansWithoutQuery()}).</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class ObservabilityConfig {

    /**
     * Trace-context headers a browser (or attacker) could send. W3C ({@code traceparent}, {@code tracestate}),
     * W3C {@code baggage}, and the B3 family (our propagator also READS B3).
     */
    static final List<String> UNTRUSTED_TRACE_HEADERS = List.of("traceparent", "tracestate", "baggage",
            "b3", "X-B3-TraceId", "X-B3-SpanId", "X-B3-ParentSpanId", "X-B3-Sampled", "X-B3-Flags");

    @Bean
    ObservationPredicate skipActuatorObservations() {
        return (name, context) -> !(context instanceof ServerRequestObservationContext http
                && http.getCarrier().getPath().value().startsWith("/actuator"))
                // Spring Security's filter-chain observations WITHOUT a parent (actuator requests, whose own
                // observation is off — its "parent" is then the NOOP observation) would each be a one-span root
                // trace. Inside a real request they have a real parent.
                && !(name.startsWith("spring.security.") && hasNoRealParent(context));
    }

    /**
     * SECURITY (Phase 9 review): the gateway is the EDGE, so incoming trace headers come from the internet. Kept,
     * they let anyone choose our trace ids (collide with / pollute real traces), force sampling ("-01" = keep me, even
     * when we sample 1 %: a cheap way to flood Tempo), and inject {@code baggage} that every service would forward to
     * every other service. So they are removed and every external request starts a fresh trace here.
     *
     * <p><b>Why not in {@link RequestIdFilter} (like X-Forwarded-*)?</b> Order. In WebFlux the server observation —
     * the thing that READS {@code traceparent} and decides the parent span — is created by the framework's
     * {@code HttpWebHandlerAdapter} BEFORE any {@code WebFilter} runs, even one with the highest precedence. By the time
     * a filter could delete the header, the caller's trace has already been adopted. An
     * {@link HttpHandlerDecoratorFactory} wraps the whole {@code HttpHandler} (adapter included), so it runs FIRST:
     * the observation never sees the headers, and neither does anything downstream (the routing filter copies the
     * request headers we hand it).
     */
    @Bean
    HttpHandlerDecoratorFactory startEveryExternalRequestANewTrace() {
        return handler -> (request, response) -> handler.handle(withoutTraceHeaders(request), response);
    }

    static ServerHttpRequest withoutTraceHeaders(ServerHttpRequest request) {
        HttpHeaders headers = request.getHeaders();
        if (UNTRUSTED_TRACE_HEADERS.stream().noneMatch(headers::containsHeader)) {
            return request;                                    // the common case: nothing to copy
        }
        return request.mutate().headers(h -> UNTRUSTED_TRACE_HEADERS.forEach(h::remove)).build();
    }

    /** Drop orphan "client"/security root spans (see {@link OrphanSpanSampler}); keep sampling as configured. */
    @Bean
    SdkTracerProviderBuilderCustomizer dropOrphanNoiseSpans(ObjectProvider<Sampler> sampler) {
        return builder -> builder.setSampler(new OrphanSpanSampler(sampler.getObject()));
    }

    /**
     * PRIVACY (Phase 9 review): the gateway → service span records {@code http.uri}, by default the FULL downstream
     * URI — including {@code ?q=<what a visitor searched for>} — kept 72 h in Tempo. Path only.
     */
    @Bean
    GatewayObservationConvention gatewayClientSpansWithoutQuery() {
        return new DefaultGatewayObservationConvention() {
            @Override
            public KeyValues getHighCardinalityKeyValues(GatewayContext context) {
                return KeyValues.of("http.uri", withoutQuery(context.getRequest().getURI()));
            }
        };
    }

    static String withoutQuery(URI uri) {
        String s = uri.toString();
        int cut = s.indexOf('?');
        int hash = s.indexOf('#');
        if (cut < 0 || (hash >= 0 && hash < cut)) {
            cut = hash;
        }
        return cut < 0 ? s : s.substring(0, cut);
    }

    /**
     * No parent, or a switched-off one: a parent disabled by a predicate is a NO-OP observation (it still handles
     * scopes, so it IS the "current" observation) and produces no span to hang a child on.
     */
    static boolean hasNoRealParent(io.micrometer.observation.Observation.Context context) {
        return !(context.getParentObservation() instanceof io.micrometer.observation.Observation parent) || parent.isNoop();
    }
}
