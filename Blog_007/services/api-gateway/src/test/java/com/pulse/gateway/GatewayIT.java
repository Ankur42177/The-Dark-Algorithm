package com.pulse.gateway;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 5 end-to-end tests: the REAL gateway (Netty on a random port) + REAL Redis (Testcontainers)
 * in front of a tiny stub "content-service" built on the JDK's own HTTP server. The stub records what it
 * received, so we can prove which headers the gateway forwards.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.context.annotation.Import(GatewayIT.CaptureSpans.class)
class GatewayIT {

    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8.8.4-alpine").withExposedPorts(6379);

    static final RSAKey KEY;            // the "content-service" signing key (test only)
    static final HttpServer STUB;       // the fake downstream service
    static final Map<String, Map<String, List<String>>> RECEIVED = new ConcurrentHashMap<>();
    static final AtomicInteger FLAKY_HITS = new AtomicInteger();
    static final int DEAD_PORT;         // nothing listens here: "ingestion/assistant are down"

    static {
        try {
            REDIS.start();
            KEY = new RSAKeyGenerator(2048).keyID("test-key").generate();
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB.createContext("/", GatewayIT::stubHandler);
            STUB.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());   // handle requests concurrently
            STUB.start();
            try (ServerSocket s = new ServerSocket(0)) {
                DEAD_PORT = s.getLocalPort();
            }
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        String stub = "http://127.0.0.1:" + STUB.getAddress().getPort();
        r.add("pulse.gateway.content-uri", () -> stub);
        r.add("pulse.gateway.ingestion-uri", () -> "http://127.0.0.1:" + DEAD_PORT);
        r.add("pulse.gateway.assistant-uri", () -> "http://127.0.0.1:" + DEAD_PORT);
        r.add("spring.cloud.gateway.server.webflux.httpclient.response-timeout", () -> "1s");
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
    }

    @Value("${local.server.port}")
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void reset() throws Exception {
        REDIS.execInContainer("redis-cli", "FLUSHALL");
        RECEIVED.clear();
        FLAKY_HITS.set(0);
    }

    // ------------------------------------------------------------------ routing + headers

    @Test
    void routesPublicReadsAndKeepsDownstreamCacheHeaders() throws Exception {
        HttpResponse<String> res = send("GET", "/api/v1/posts?limit=3", Map.of(), null);

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("\"items\"");
        assertThat(res.headers().firstValue("Cache-Control")).contains("max-age=30, public");   // not overwritten
        String id = res.headers().firstValue("X-Request-Id").orElseThrow();
        assertThat(RECEIVED.get("/api/v1/posts").get("X-request-id")).containsExactly(id);        // propagated
        assertThat(res.headers().firstValue("X-RateLimit-Remaining")).contains("59");
    }

    @Test
    void keepsTheClientsRequestIdButDropsSpoofedForwardedFor() throws Exception {
        send("GET", "/api/v1/posts", Map.of("X-Request-Id", "client-req-12345", "X-Forwarded-For", "6.6.6.6"), null);

        Map<String, List<String>> got = RECEIVED.get("/api/v1/posts");
        assertThat(got.get("X-request-id")).containsExactly("client-req-12345");
        assertThat(String.join(",", got.getOrDefault("X-forwarded-for", List.of()))).doesNotContain("6.6.6.6").isNotBlank();
    }

    // ------------------------------------------------------------------ Phase 9: tracing + metrics

    @Value("${local.management.port}")
    int managementPort;

    /**
     * SECURITY (Phase 9 review): the gateway is the edge, so a caller's trace headers are NOT trusted. Every external
     * request starts a NEW trace: the service receives the gateway's own traceparent (a fresh trace id, sampled by
     * OUR policy), and the caller's tracestate / baggage / B3 headers are not forwarded at all.
     */
    @Test
    void everyExternalRequestStartsANewTraceAndCallerBaggageIsNotForwarded() throws Exception {
        String callerTrace = "0af7651916cd43dd8448eb211c80319c";
        send("GET", "/api/v1/posts", Map.of(
                "traceparent", "00-" + callerTrace + "-b7ad6b7169203331-01",
                "tracestate", "evil=1",
                "baggage", "user.role=admin,tenant=evil",
                "b3", callerTrace + "-b7ad6b7169203331-1",
                "X-B3-TraceId", callerTrace), null);

        Map<String, List<String>> got = RECEIVED.get("/api/v1/posts");
        List<String> forwarded = got.get("Traceparent");                               // JDK server: "Traceparent"
        assertThat(forwarded).hasSize(1);
        assertThat(forwarded.getFirst()).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-0[13]")
                .doesNotContain(callerTrace).doesNotContain("b7ad6b7169203331");
        assertThat(got.keySet().stream().map(k -> k.toLowerCase(java.util.Locale.ROOT)).toList())
                .doesNotContain("tracestate", "baggage", "b3", "x-b3-traceid");
        assertThat(String.join(",", got.values().stream().flatMap(List::stream).toList()))
                .doesNotContain("tenant=evil").doesNotContain("evil=1");
    }

    /** Two requests without any trace header: two different traces (the gateway is where traces begin). */
    @Test
    void eachRequestGetsItsOwnTraceId() throws Exception {
        send("GET", "/api/v1/posts", Map.of(), null);
        String first = RECEIVED.get("/api/v1/posts").get("Traceparent").getFirst().split("-")[1];
        send("GET", "/api/v1/posts", Map.of(), null);
        String second = RECEIVED.get("/api/v1/posts").get("Traceparent").getFirst().split("-")[1];
        assertThat(first).isNotEqualTo(second);
    }

    /**
     * Phase 9 review (e): no ORPHAN ROOT spans (parentless Redis commands, security filters of actuator calls), while a
     * real request's trace keeps its security and client spans as CHILDREN.
     */
    @Test
    void realRequestsKeepTheirChildSpansButOrphanRootsAreNotRecorded() throws Exception {
        for (int i = 0; i < 3; i++) {
            http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/health")).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
        send("GET", "/api/v1/posts", Map.of(), null);
        String traceId = RECEIVED.get("/api/v1/posts").get("Traceparent").getFirst().split("-")[1];

        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(SPANS).anyMatch(s -> s.getTraceId().equals(traceId) && s.getKind() == io.opentelemetry.api.trace.SpanKind.SERVER));
        List<io.opentelemetry.sdk.trace.data.SpanData> request = SPANS.stream().filter(s -> s.getTraceId().equals(traceId)).toList();
        assertThat(request).as("the gateway -> service hop").anyMatch(s -> s.getKind() == io.opentelemetry.api.trace.SpanKind.CLIENT);
        assertThat(request).as("security filter spans inside the request").anyMatch(s -> s.getName().startsWith("security "));

        List<io.opentelemetry.sdk.trace.data.SpanData> roots = SPANS.stream().filter(s -> !s.getParentSpanContext().isValid()).toList();
        assertThat(roots).noneMatch(s -> s.getKind() == io.opentelemetry.api.trace.SpanKind.CLIENT);
        assertThat(roots).noneMatch(s -> s.getName().startsWith("security ") || s.getName().startsWith("authorize "));

        io.opentelemetry.context.Context noParent = io.opentelemetry.context.Context.root();
        assertThat(OrphanSpanSampler.isOrphanNoise(noParent, io.opentelemetry.api.trace.SpanKind.CLIENT)).isTrue();
        assertThat(OrphanSpanSampler.isOrphanNoise(noParent, io.opentelemetry.api.trace.SpanKind.SERVER)).isFalse();
    }

    @org.springframework.beans.factory.annotation.Autowired
    io.micrometer.core.instrument.MeterRegistry meters;

    /**
     * Prometheus scrapes the MANAGEMENT port (a separate Netty server with its own security filter chain) every 15 s:
     * those scrapes and probes must record NO observation — no http/security span, no spring.security.* timer tick —
     * while a real request keeps its full trace, security spans included.
     */
    @Test
    void managementPortScrapesAndProbesAreNeitherTracedNorTimed() throws Exception {
        String warmUp = serverTraceOf(send("GET", "/api/v1/posts", Map.of(), null).statusCode());
        assertThat(warmUp).isNotBlank();               // its server span (the outermost) has ended: its timers have ticked
        int mark = SPANS.size();
        long securityBefore = securityObservations();

        for (int i = 0; i < 3; i++) {
            for (String path : List.of("/actuator/prometheus", "/actuator/health")) {
                assertThat(http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path)).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            }
        }

        assertThat(securityObservations()).as("spring.security.* observations for management requests").isEqualTo(securityBefore);

        // a real request as a barrier: once its server span has ended, whatever the scrapes produced has ended too
        String requestTrace = serverTraceOf(send("GET", "/api/v1/posts", Map.of(), null).statusCode());
        List<io.opentelemetry.sdk.trace.data.SpanData> all = List.copyOf(SPANS);       // a snapshot: SPANS keeps growing
        List<io.opentelemetry.sdk.trace.data.SpanData> fresh = all.subList(mark, all.size());
        assertThat(fresh).as("the real request keeps its security child spans")
                .anyMatch(s -> s.getTraceId().equals(requestTrace) && s.getName().startsWith("security "));
        assertThat(fresh.stream().filter(s -> !s.getTraceId().equals(requestTrace)).toList())
                .as("nothing recorded for the management requests")
                .noneMatch(s -> s.getKind() == io.opentelemetry.api.trace.SpanKind.SERVER)
                .noneMatch(s -> s.getName().startsWith("security ") || s.getName().startsWith("authorize ")
                        || s.getName().startsWith("secured ") || s.getName().contains("actuator"));
    }

    /** Waits for the SERVER span of the request the stub just received and returns its trace id. */
    private String serverTraceOf(int status) {
        assertThat(status).isEqualTo(200);
        String traceId = RECEIVED.get("/api/v1/posts").get("Traceparent").getFirst().split("-")[1];
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(SPANS).anyMatch(s -> s.getTraceId().equals(traceId) && s.getKind() == io.opentelemetry.api.trace.SpanKind.SERVER));
        return traceId;
    }

    /** Sum of all Spring Security observation timers (filter chain before/after, authorizations, secured requests). */
    private long securityObservations() {
        return meters.getMeters().stream()
                .filter(m -> m.getId().getName().startsWith("spring.security.") && m instanceof io.micrometer.core.instrument.Timer)
                .mapToLong(m -> ((io.micrometer.core.instrument.Timer) m).count()).sum();
    }

    /** Test only: an in-memory "Tempo" — Boot adds every SpanProcessor bean to the OpenTelemetry SDK. */
    static final List<io.opentelemetry.sdk.trace.data.SpanData> SPANS = new java.util.concurrent.CopyOnWriteArrayList<>();

    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    static class CaptureSpans {
        @org.springframework.context.annotation.Bean
        io.opentelemetry.sdk.trace.SpanProcessor capturingSpanProcessor() {
            return new io.opentelemetry.sdk.trace.SpanProcessor() {
                @Override public void onStart(io.opentelemetry.context.Context c, io.opentelemetry.sdk.trace.ReadWriteSpan s) { }
                @Override public boolean isStartRequired() { return false; }
                @Override public void onEnd(io.opentelemetry.sdk.trace.ReadableSpan s) { SPANS.add(s.toSpanData()); }
                @Override public boolean isEndRequired() { return true; }
            };
        }
    }

    @Test
    void clientSpanUriDropsTheQueryString() {
        assertThat(ObservabilityConfig.withoutQuery(URI.create("http://content:8081/api/v1/search?q=my+secret+search&limit=5")))
                .isEqualTo("http://content:8081/api/v1/search");
        assertThat(ObservabilityConfig.withoutQuery(URI.create("http://content:8081/api/v1/posts"))).isEqualTo("http://content:8081/api/v1/posts");
    }

    @Test
    void prometheusScrapeOnTheManagementPortHasRequestHistograms() throws Exception {
        send("GET", "/api/v1/posts", Map.of(), null);

        HttpResponse<String> scrape = http.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + managementPort + "/actuator/prometheus")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(scrape.statusCode()).isEqualTo(200);
        assertThat(scrape.body())
                .containsPattern("http_server_requests_seconds_bucket\\{application=\"api-gateway\".*le=\"0.15\"")
                .contains("http_client_requests_seconds");                                   // gateway → service hops
        // and the public port does not serve it
        assertThat(send("GET", "/actuator/prometheus", Map.of(), null).statusCode()).isIn(401, 403, 404);
    }

    @Test
    void flakyGetsAreRetriedOnce() throws Exception {
        HttpResponse<String> res = send("GET", "/api/v1/posts/flaky", Map.of(), null);

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(FLAKY_HITS.get()).isEqualTo(2);        // 503 first, retried, then 200
    }

    // ------------------------------------------------------------------ rate limiting

    @Test
    void loginIsLimitedToFivePerFifteenMinutes() throws Exception {
        for (int i = 0; i < 5; i++) {
            assertThat(send("POST", "/api/v1/auth/login", Map.of("Content-Type", "application/json"), "{}").statusCode()).isEqualTo(200);
        }
        HttpResponse<String> sixth = send("POST", "/api/v1/auth/login", Map.of("Content-Type", "application/json"), "{}");

        assertThat(sixth.statusCode()).isEqualTo(429);
        assertThat(sixth.headers().firstValue("Retry-After")).contains("180");
        assertThat(sixth.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
        assertThat(sixth.body()).contains("\"status\":429").contains("login");
        // a different bucket: public reads still work for the same IP
        assertThat(send("GET", "/api/v1/posts", Map.of(), null).statusCode()).isEqualTo(200);
    }

    @Test
    void publicFormsShareAStrictFivePerTenMinutesBucket() throws Exception {
        Map<String, String> json = Map.of("Content-Type", "application/json");
        // newsletter subscribe AND contact count against the same "forms" bucket for this IP
        for (String path : java.util.List.of("/api/v1/newsletter/subscribe", "/api/v1/contact",
                "/api/v1/newsletter/subscribe", "/api/v1/contact", "/api/v1/contact")) {
            assertThat(send("POST", path, json, "{}").statusCode()).as(path).isEqualTo(200);
        }
        assertThat(RECEIVED).containsKeys("/api/v1/newsletter/subscribe", "/api/v1/contact");   // routed to content-service

        HttpResponse<String> sixth = send("POST", "/api/v1/newsletter/subscribe", json, "{}");
        assertThat(sixth.statusCode()).isEqualTo(429);
        assertThat(sixth.headers().firstValue("Retry-After")).contains("120");
        assertThat(sixth.body()).contains("forms");
        // public reads are a different bucket
        assertThat(send("GET", "/api/v1/posts", Map.of(), null).statusCode()).isEqualTo(200);
        // ... and so are the links clicked from an email: an exhausted forms bucket never blocks an unsubscribe
        assertThat(send("POST", "/api/v1/newsletter/unsubscribe", json, "{}").statusCode()).isEqualTo(200);
        assertThat(send("POST", "/api/v1/newsletter/confirm", json, "{}").statusCode()).isEqualTo(200);
        assertThat(RECEIVED).containsKeys("/api/v1/newsletter/unsubscribe", "/api/v1/newsletter/confirm");
    }

    @Test
    void adminNewsletterAndContactNeedAnAdminTokenAndRouteToContentService() throws Exception {
        assertThat(send("GET", "/api/v1/admin/newsletter", Map.of(), null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/api/v1/admin/contact", Map.of(), null).statusCode()).isEqualTo(401);

        Map<String, String> admin = Map.of("Authorization", "Bearer " + token(List.of("ADMIN"), KEY));
        assertThat(send("GET", "/api/v1/admin/newsletter", admin, null).statusCode()).isEqualTo(200);
        assertThat(send("POST", "/api/v1/admin/newsletter/send-monthly", admin, "").statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/v1/admin/contact", admin, null).statusCode()).isEqualTo(200);
        assertThat(send("POST", "/api/v1/admin/contact/abc/handled", admin, "").statusCode()).isEqualTo(200);
        assertThat(RECEIVED).containsKeys("/api/v1/admin/newsletter", "/api/v1/admin/newsletter/send-monthly",
                "/api/v1/admin/contact", "/api/v1/admin/contact/abc/handled");
    }

    // ------------------------------------------------------------------ JWT at the edge

    @Test
    void adminWithoutTokenIs401ProblemDetails() throws Exception {
        HttpResponse<String> res = send("GET", "/api/v1/admin/posts", Map.of(), null);

        assertThat(res.statusCode()).isEqualTo(401);
        assertThat(res.body()).contains("\"status\":401").contains("requestId");
        assertThat(RECEIVED).doesNotContainKey("/api/v1/admin/posts");          // never reached the service
    }

    @Test
    void adminCookieTokenIsVerifiedAndCookiesAndCsrfPassThroughUntouched() throws Exception {
        String jwt = token(List.of("ADMIN"), KEY);
        HttpResponse<String> res = send("PUT", "/api/v1/admin/posts/123",
                Map.of("Cookie", "pulse_at=" + jwt + "; XSRF-TOKEN=abc", "X-XSRF-TOKEN", "abc", "Content-Type", "application/json"), "{}");

        assertThat(res.statusCode()).isEqualTo(200);
        Map<String, List<String>> got = RECEIVED.get("/api/v1/admin/posts/123");
        assertThat(String.join(";", got.get("Cookie"))).contains("pulse_at=").contains("XSRF-TOKEN=abc");
        assertThat(got.get("X-xsrf-token")).containsExactly("abc");
        assertThat(got).doesNotContainKey("Authorization");   // never convert the cookie: content-service must still check CSRF
    }

    @Test
    void wrongRoleIs403AndForgedTokenIs401() throws Exception {
        String reader = token(List.of("READER"), KEY);
        assertThat(send("GET", "/api/v1/admin/posts", Map.of("Authorization", "Bearer " + reader), null).statusCode()).isEqualTo(403);

        RSAKey attackerKey = new RSAKeyGenerator(2048).keyID("test-key").generate();   // same kid, different key
        String forged = token(List.of("ADMIN"), attackerKey);
        assertThat(send("GET", "/api/v1/admin/posts", Map.of("Authorization", "Bearer " + forged), null).statusCode()).isEqualTo(401);
    }

    @Test
    void anExpiredOrBogusCookieDoesNotBreakPublicPages() throws Exception {
        HttpResponse<String> res = send("GET", "/api/v1/posts", Map.of("Cookie", "pulse_at=not.a.jwt"), null);

        assertThat(res.statusCode()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ failures

    @Test
    void downstreamDownGivesA503QuicklyNotAHang() throws Exception {
        long start = System.nanoTime();
        HttpResponse<String> res = send("POST", "/api/v1/assistant/chat", Map.of("Content-Type", "application/json"), "{}");
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertThat(res.statusCode()).isEqualTo(503);
        assertThat(res.body()).contains("\"status\":503").contains("requestId");
        assertThat(ms).isLessThan(1500);
    }

    @Test
    void slowDownstreamGivesA504() throws Exception {
        HttpResponse<String> res = send("GET", "/api/v1/sections", Map.of(), null);   // stub sleeps 2 s, timeout 1 s

        assertThat(res.statusCode()).isEqualTo(504);
        assertThat(res.body()).contains("\"status\":504");
    }

    @Test
    void oversizedBodiesAreRejectedBeforeReachingServices() throws Exception {
        String big = "x".repeat(3 * 1024 * 1024);
        HttpResponse<String> res = send("POST", "/api/v1/admin/preview",
                Map.of("Authorization", "Bearer " + token(List.of("ADMIN"), KEY), "Content-Type", "application/json",
                        "Content-Length", String.valueOf(big.length())), big);

        assertThat(res.statusCode()).isEqualTo(413);
        assertThat(RECEIVED).doesNotContainKey("/api/v1/admin/preview");
    }

    // ------------------------------------------------------------------ CORS

    @Test
    void corsPreflightAllowsTheWebsiteWithCredentialsOnly() throws Exception {
        HttpResponse<String> ok = send("OPTIONS", "/api/v1/admin/posts/1", Map.of("Origin", "http://localhost:3000",
                "Access-Control-Request-Method", "PUT", "Access-Control-Request-Headers", "content-type,x-xsrf-token"), null);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.headers().firstValue("Access-Control-Allow-Origin")).contains("http://localhost:3000");
        assertThat(ok.headers().firstValue("Access-Control-Allow-Credentials")).contains("true");

        HttpResponse<String> evil = send("OPTIONS", "/api/v1/admin/posts/1", Map.of("Origin", "https://evil.example",
                "Access-Control-Request-Method", "PUT"), null);
        assertThat(evil.statusCode()).isEqualTo(403);
    }

    // ------------------------------------------------------------------ helpers

    private HttpResponse<String> send(String method, String path, Map<String, String> headers, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        headers.forEach((k, v) -> {
            if (!k.equalsIgnoreCase("Content-Length")) {
                b.header(k, v);
            }
        });
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String token(List<String> roles, RSAKey key) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer("https://pulse.local").subject("ankur").claim("roles", roles)
                .issueTime(new Date()).expirationTime(new Date(System.currentTimeMillis() + 600_000)).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    /** The fake downstream: records request headers per path and answers like content-service would. */
    private static void stubHandler(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        RECEIVED.put(path, Map.copyOf(ex.getRequestHeaders()));
        ex.getRequestBody().readAllBytes();
        int status = 200;
        String body = "{\"items\":[],\"nextCursor\":null}";
        switch (path) {
            case "/.well-known/jwks.json" -> body = new JWKSet(KEY.toPublicJWK()).toString();
            case "/api/v1/posts/flaky" -> status = FLAKY_HITS.incrementAndGet() == 1 ? 503 : 200;
            case "/api/v1/sections" -> sleep(2000);
            default -> { }
        }
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("Cache-Control", "max-age=30, public");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
