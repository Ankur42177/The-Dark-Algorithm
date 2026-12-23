package com.pulse.assistant.config;

import io.micrometer.observation.ObservationPredicate;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.SdkTracerProviderBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * Phase 9 (ADR 0019): don't record observations — no span, no timer — for actuator calls. Prometheus scrapes
 * /actuator/prometheus every 15 s and Kubernetes probes /actuator/health every few seconds: thousands of identical
 * traces a day that would bury the real ones and skew the RED dashboard. Same filter in every service.
 *
 * <p>Plus: no ORPHAN root spans — parentless Spring Security observations (below) and parentless Redis/HTTP client
 * spans ({@link OrphanSpanSampler}).
 */
@Configuration(proxyBeanMethods = false)
public class ObservabilityConfig {

    @Bean
    ObservationPredicate skipActuatorObservations() {
        return (name, context) -> !(context instanceof ServerRequestObservationContext http
                && http.getCarrier().getRequestURI().startsWith("/actuator"))
                && !isOrphanSecurityObservation(name, context);
    }

    /**
     * Spring Security observes its filter chain ("security filterchain before/after", "authorize …"). Inside a real
     * request those are useful CHILD spans. Without a parent — an actuator request, whose own observation is switched
     * off above — each would be a one-span root trace (seen in Tempo on every scrape/probe). Servlet stack: the parent
     * is known when the observation is created (same thread), so a predicate can tell.
     */
    static boolean isOrphanSecurityObservation(String name, io.micrometer.observation.Observation.Context context) {
        return name.startsWith("spring.security.") && hasNoRealParent(context);
    }

    /** Drop orphan "client"/security root spans (see {@link OrphanSpanSampler}); keep sampling as configured. */
    @Bean
    SdkTracerProviderBuilderCustomizer dropOrphanNoiseSpans(ObjectProvider<Sampler> sampler) {
        return builder -> builder.setSampler(new OrphanSpanSampler(sampler.getObject()));
    }

    /**
     * No parent, or a switched-off one: a parent disabled by a predicate is a NO-OP observation (it still handles
     * scopes, so it IS the "current" observation) and produces no span to hang a child on.
     */
    static boolean hasNoRealParent(io.micrometer.observation.Observation.Context context) {
        return !(context.getParentObservation() instanceof io.micrometer.observation.Observation parent) || parent.isNoop();
    }
}
