package com.pulse.assistant.config;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.common.KeyValue;
import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.observation.ObservationRegistry;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.http.client.observation.ClientRequestObservationConvention;
import org.springframework.http.client.observation.DefaultClientRequestObservationConvention;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration
public class AppConfig implements WebMvcConfigurer {

    private final AssistantProperties props;

    public AppConfig(AssistantProperties props) {
        this.props = props;
    }

    /**
     * HTTP client for content-service, with timeouts on EVERY call (a slow dependency must not hang a chat).
     *
     * <p>Phase 9: {@code observationRegistry(...)} makes every call an "http.client.requests" observation → a client
     * SPAN in the trace, a latency metric, and a {@code traceparent} header so content-service continues the trace.
     * (A RestClient built from the bare static builder is invisible to tracing.) ObjectProvider: tests without
     * observability still get a client (NOOP registry).
     */
    @Bean
    RestClient contentRestClient(ObjectProvider<ObservationRegistry> observations, ClientRequestObservationConvention convention) {
        HttpClient jdk = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(Duration.ofSeconds(3));
        return RestClient.builder().baseUrl(props.contentServiceUrl()).requestFactory(factory)
                .observationRegistry(observations.getIfAvailable(() -> ObservationRegistry.NOOP))
                .observationConvention(convention)
                .build();
    }

    /**
     * PRIVACY (Phase 9 security review): a client span records {@code http.url} — by default the FULL URL, query
     * string included. Harvey's search calls are {@code /api/v1/search?q=<the visitor's question>}, and spans are
     * kept 72 h in Tempo: personal text in a debugging tool. This convention keeps scheme, host and PATH only.
     * As a bean, Spring Boot also applies it to every RestClient it builds (Spring AI's Ollama client).
     */
    @Bean
    ClientRequestObservationConvention clientSpansWithoutQuery() {
        return new DefaultClientRequestObservationConvention() {
            @Override
            protected KeyValue requestUri(ClientRequestObservationContext context) {
                KeyValue full = super.requestUri(context);
                return KeyValue.of(full.getKey(), withoutQuery(full.getValue()));
            }
        };
    }

    static String withoutQuery(String url) {
        int cut = url.indexOf('?');
        int hash = url.indexOf('#');
        if (cut < 0 || (hash >= 0 && hash < cut)) {
            cut = hash;
        }
        return cut < 0 ? url : url.substring(0, cut);
    }

    /**
     * CIRCUIT BREAKER around the LLM. If ≥ 50 % of the last 10 calls failed (or took > 15 s), the breaker
     * OPENS: for 30 s we don't even try the model and answer in "search mode" instead. Then it lets a few
     * trial calls through (HALF_OPEN) and closes again if they succeed.
     */
    @Bean
    CircuitBreaker llmCircuitBreaker() {
        return CircuitBreaker.of("llm", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(3)
                .failureRateThreshold(50)
                .slowCallDurationThreshold(Duration.ofSeconds(15))
                .slowCallRateThreshold(80)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(2)
                .build());
    }

    /**
     * Each chat runs on its own virtual thread: thousands of long-lived streams cost almost nothing.
     *
     * <p>Phase 9: the trace context (current span, MDC trace id) lives in ThreadLocals of the HTTP thread. A task
     * handed to another thread would start with EMPTY ThreadLocals → the agent's content-service calls and Ollama
     * spans would land in a brand-new, disconnected trace. {@link ContextExecutorService#wrap} captures a snapshot
     * of the context when a task is SUBMITTED and restores it on the worker thread while the task runs.
     */
    @Bean(destroyMethod = "close")
    ExecutorService chatExecutor() {
        return ContextExecutorService.wrap(Executors.newVirtualThreadPerTaskExecutor(),
                ContextSnapshotFactory.builder().build());
    }

    /**
     * CORS only for DIRECT browser calls (no gateway). Behind the api-gateway this stays OFF: the gateway already
     * answered the CORS question, and a second, different allow-list here only rejected legitimate origins
     * (403 "Invalid CORS request" for the :3100 dev server).
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String[] origins = props.corsOrigins() == null ? new String[0]
                : props.corsOrigins().stream().filter(o -> o != null && !o.isBlank()).toArray(String[]::new);
        if (origins.length == 0) {
            return;
        }
        registry.addMapping("/api/v1/assistant/**")
                .allowedOrigins(origins)
                .allowedMethods("POST")
                .allowedHeaders("Content-Type")
                .maxAge(3600);
    }

    @Bean
    OpenAPI assistantOpenApi() {
        return new OpenAPI().info(new Info()
                .title("Pulse assistant-service API")
                .version("v1")
                .description("Harvey, Pulse's AI guide: streaming chat with tools, RAG search and graceful fallback. "
                        + "Designed and developed by Ankur Kumar. © 2026 Ravenclaw_007 LLC.")
                .contact(new Contact().name("Ankur Kumar · Ravenclaw_007 LLC").url("https://github.com/Ankur42177/The-Dark-Algorithm")));
    }
}
