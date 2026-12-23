package com.pulse.assistant.chat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 9: Harvey's metrics keep every tag inside a small fixed vocabulary (bounded cardinality). */
class HarveyMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final HarveyMetrics metrics = new HarveyMetrics(registry);

    @Test
    void recordsModeLatencyToolsAndTokens() {
        metrics.answered(new ChatEvents.Usage("llm", 1, List.of("getLatestPosts"), 120, 40, 800, 2500, "s-1", null));

        assertThat(registry.get("pulse.harvey.answers").tags("mode", "llm", "reason", "none").counter().count()).isEqualTo(1);
        assertThat(registry.get("pulse.harvey.ttft").tags("mode", "llm").timer().count()).isEqualTo(1);
        assertThat(registry.get("pulse.harvey.tool.calls").tags("tool", "getLatestPosts").counter().count()).isEqualTo(1);
        assertThat(registry.get("pulse.harvey.tokens").tags("type", "prompt").counter().count()).isEqualTo(120);
        assertThat(registry.get("pulse.harvey.tokens").tags("type", "completion").counter().count()).isEqualTo(40);
    }

    @Test
    void unknownValuesAreFoldedSoCardinalityStaysBounded() {
        metrics.answered(new ChatEvents.Usage("weird-mode", 1, List.of("someNewTool"), null, null, -1, 10, "s-2",
                "LLM breaker open after 3 failures for session s-2"));

        assertThat(registry.get("pulse.harvey.answers").tags("mode", "other", "reason", "circuit_open").counter().count()).isEqualTo(1);
        assertThat(registry.get("pulse.harvey.tool.calls").tags("tool", "other").counter().count()).isEqualTo(1);
        assertThat(registry.find("pulse.harvey.ttft").timers()).as("no first token → no TTFT sample").isEmpty();
        assertThat(registry.find("pulse.harvey.tokens").counters()).isEmpty();
    }

    @Test
    void fallbackReasonsMapToAFixedVocabulary() {
        assertThat(HarveyMetrics.reason(null)).isEqualTo("none");
        assertThat(HarveyMetrics.reason("model timeout after 20s")).isEqualTo("timeout");
        assertThat(HarveyMetrics.reason("Ollama unreachable")).isEqualTo("unreachable");
        assertThat(HarveyMetrics.reason("empty answer")).isEqualTo("empty_answer");
        assertThat(HarveyMetrics.reason("something new and free-text")).isEqualTo("other");
    }

    /** The fallback series exist at 0 from startup, so the FIRST fallback after a restart is an increase() for alerts. */
    @Test
    void fallbackAndModeSeriesArePreRegisteredAtZero() {
        for (String reason : HarveyMetrics.REASONS) {
            assertThat(registry.get("pulse.harvey.answers").tags("mode", "search", "reason", reason).counter().count()).isZero();
        }
        assertThat(registry.get("pulse.harvey.answers").tags("mode", "llm", "reason", "none").counter().count()).isZero();
        assertThat(registry.get("pulse.harvey.errors").counter().count()).isZero();
    }
}
