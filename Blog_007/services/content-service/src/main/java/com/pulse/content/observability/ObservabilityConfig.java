package com.pulse.content.observability;

import com.pulse.content.events.OutboxRelay;
import com.pulse.content.feed.FeedReadModelConsumer;
import io.micrometer.observation.ObservationPredicate;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.SdkTracerProviderBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.scheduling.support.ScheduledTaskObservationContext;

import java.util.Set;

/**
 * Phase 9: decides which OBSERVATIONS are worth recording at all (ADR 0019).
 *
 * <p>Every HTTP request, Kafka record, @Scheduled run… becomes an "observation": one timer metric AND one span.
 * Two kinds are pure noise, so an {@link ObservationPredicate} (a yes/no filter Spring asks before starting each
 * observation) switches them off:
 * <ul>
 *   <li><b>Actuator calls</b> — Prometheus scrapes /actuator/prometheus every 15 s and Kubernetes probes
 *       /actuator/health every 5 s. Thousands of identical "GET /actuator/…" traces a day would bury real ones
 *       and skew the RED dashboard.</li>
 *   <li><b>High-frequency pollers</b> — the outbox relay runs every 250 ms (≈ 345 000 runs a day). Each run would
 *       be a trace with one empty span. The relay still traces what matters: every Kafka send is a span in the
 *       ORIGINAL "Publish" trace (see {@code OutboxTracing}).</li>
 * </ul>
 * Returning {@code false} makes that observation a no-op: no span, no timer — near zero cost.
 *
 * <p>Switching those off has a side effect: the Redis commands / security filters INSIDE them now have no parent
 * and would each start a one-span "trace" of their own (seen on the live stack: Lettuce "hello"/"exists" and
 * "security filterchain before/after" roots). {@link OrphanSpanSampler} drops such orphan roots (tracing only — the
 * metrics stay); orphan Spring Security observations are skipped here ({@link #isOrphanSecurityObservation}).
 */
@Configuration(proxyBeanMethods = false)
public class ObservabilityConfig {

    /** @Scheduled methods that run so often that tracing each run is noise. */
    private static final Set<Class<?>> POLLERS = Set.of(OutboxRelay.class, FeedReadModelConsumer.class);

    @Bean
    ObservationPredicate skipActuatorAndPollers() {
        return (name, context) -> {
            if (isOrphanSecurityObservation(name, context)) {
                return false;
            }
            if (context instanceof ServerRequestObservationContext http) {
                return !http.getCarrier().getRequestURI().startsWith("/actuator");
            }
            if (context instanceof ScheduledTaskObservationContext task) {
                // getTargetClass() can be a CGLIB proxy subclass (@Transactional): compare the user class.
                Class<?> target = task.getTargetClass();
                return POLLERS.stream().noneMatch(p -> p.isAssignableFrom(target))
                        || !isPollingMethod(task.getMethod().getName());
            }
            return true;
        };
    }

    /**
     * Spring Security observes its filter chain ("security filterchain before/after", "authorize …"). Inside a real
     * request those are useful CHILD spans. Without a parent — an actuator request, whose own observation is switched
     * off above — each would be a one-span root trace (seen in Tempo on every scrape/probe). Servlet stack: the parent
     * is known when the observation is created (same thread), so a predicate can tell. Metrics for those are dropped
     * too (they're noise: spring_security_* for actuator calls).
     */
    static boolean isOrphanSecurityObservation(String name, io.micrometer.observation.Observation.Context context) {
        return name.startsWith("spring.security.") && hasNoRealParent(context);
    }

    /** Only the tight loops are skipped; e.g. the nightly outbox cleanup is still traced. */
    private static boolean isPollingMethod(String method) {
        return method.equals("relay") || method.equals("flushRevalidations");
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
