package com.pulse.assistant.chat;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Phase 9: Harvey's BUSINESS metrics — what the generic HTTP metrics can't see.
 *
 * <p>For an SSE chat, "http.server.requests" only says "the stream lasted 4 s". What a reader feels is the
 * TIME TO FIRST TOKEN (PLAN §4.3 target: &lt; 1.5 s), and what the owner needs to know is HOW Harvey answered:
 * <pre>
 *  pulse.harvey.answers{mode, reason}      counter  mode = llm | search | cache | nav;  reason = why search mode
 *  pulse.harvey.ttft{mode}                 timer    time to first token (histogram → p50/p95 in Grafana)
 *  pulse.harvey.answer.duration{mode}      timer    whole answer, first byte to "done"
 *  pulse.harvey.tool.calls{tool}           counter  which tools the agent used
 *  pulse.harvey.tokens{type}               counter  prompt / completion tokens (cost and context-window pressure)
 *  pulse.harvey.errors                     counter  chats that ended with an error event
 * </pre>
 *
 * <p><b>Cardinality rule:</b> every tag value comes from a SMALL FIXED set. Never tag with the question, session id
 * or a free-text error message: each distinct value creates a new time series in Prometheus, and unbounded values
 * (one per user!) would blow up its memory. Unknown values are folded into "other".
 */
@Component
public class HarveyMetrics {

    static final Set<String> MODES = Set.of("llm", "search", "cache", "nav");
    static final Set<String> TOOLS = Set.of("getLatestPosts", "searchContent", "getPost", "listSections", "navigate",
            "retrieve:latest", "retrieve:search", "router:navigate");

    private final MeterRegistry registry;
    private final Counter errors;

    public HarveyMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.errors = Counter.builder("pulse.harvey.errors").description("Chats that ended with an error event").register(registry);
        // Pre-register the answer series at 0 — above all the FALLBACK ones (search mode × every reason). A counter
        // that first appears with value 1 has no earlier sample, so increase()/rate() can't see the jump: the first
        // "circuit open" after a restart would never trigger the fallback alert.
        for (String mode : List.of("llm", "cache", "nav")) {
            registry.counter("pulse.harvey.answers", "mode", mode, "reason", "none");
        }
        for (String reason : REASONS) {
            registry.counter("pulse.harvey.answers", "mode", "search", "reason", reason);
        }
    }

    /** Every value {@link #reason(String)} can return. */
    static final List<String> REASONS = List.of("none", "circuit_open", "timeout", "unreachable", "empty_answer", "other");

    /** Called once per finished answer (the SSE "done" event). */
    public void answered(ChatEvents.Usage u) {
        String mode = MODES.contains(u.mode()) ? u.mode() : "other";
        registry.counter("pulse.harvey.answers", "mode", mode, "reason", reason(u.reason())).increment();
        if (u.ttftMs() >= 0) {
            latency("pulse.harvey.ttft", "Time from question to Harvey's first visible word", mode).record(u.ttftMs(), TimeUnit.MILLISECONDS);
        }
        latency("pulse.harvey.answer.duration", "Time from question to the end of Harvey's answer", mode)
                .record(u.totalMs(), TimeUnit.MILLISECONDS);
        if (u.tools() != null) {
            for (String tool : u.tools()) {
                registry.counter("pulse.harvey.tool.calls", "tool", TOOLS.contains(tool) ? tool : "other").increment();
            }
        }
        if (u.promptTokens() != null) {
            registry.counter("pulse.harvey.tokens", "type", "prompt").increment(u.promptTokens());
        }
        if (u.completionTokens() != null) {
            registry.counter("pulse.harvey.tokens", "type", "completion").increment(u.completionTokens());
        }
    }

    public void failed() {
        errors.increment();
    }

    /**
     * A timer with histogram buckets (so Prometheus can compute percentiles) plus bucket edges exactly at our targets.
     * Micrometer caches meters by name + tags, so calling this per answer returns the SAME timer, not a new one.
     */
    private Timer latency(String name, String description, String mode) {
        return Timer.builder(name)
                .description(description)
                .tag("mode", mode)
                .publishPercentileHistogram()
                .serviceLevelObjectives(Duration.ofMillis(500), Duration.ofMillis(1500), Duration.ofSeconds(5))
                .minimumExpectedValue(Duration.ofMillis(5))
                .maximumExpectedValue(Duration.ofSeconds(30))
                .register(registry);
    }

    /** The agent's free-text fallback reasons → a fixed vocabulary (see the cardinality rule above). */
    static String reason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "none";
        }
        String r = reason.toLowerCase(Locale.ROOT);
        if (r.contains("breaker")) {
            return "circuit_open";
        }
        if (r.contains("timeout") || r.contains("deadline")) {
            return "timeout";
        }
        if (r.contains("unreachable")) {
            return "unreachable";
        }
        if (r.contains("empty")) {
            return "empty_answer";
        }
        return "other";
    }
}
