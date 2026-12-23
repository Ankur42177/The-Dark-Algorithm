package com.pulse.ingestion.queue;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.amqp.autoconfigure.RabbitConnectionDetails;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Safety net for {@code feed.fetch.q}: a RabbitMQ POLICY that dead-letters into {@code feed.fetch.dlq}.
 *
 * <p><b>The gap.</b> {@code feed.fetch.q} is a QUORUM queue, and quorum queues have a DELIVERY LIMIT (RabbitMQ 4
 * default: 20). A message that FAILED more often than that (the worker keeps reject-requeueing it because the
 * database AND RabbitMQ publish both fail, or a worker crashes mid-job again and again) is removed from the queue.
 * (Since RabbitMQ 4.3 only real failures count — basic.reject, a dropped channel — not basic.nack; that's why the
 * worker uses basicReject to requeue.)
 * Without a dead-letter exchange it is simply DROPPED — silently. The queue was declared (Phase 7) without one.
 *
 * <p><b>Why a policy and not {@code x-dead-letter-exchange} on the queue?</b> Queue arguments are fixed at
 * creation: declaring the SAME queue again with different arguments fails with PRECONDITION_FAILED on every broker
 * that already has it (the running local stack, a k8s cluster), and the service would not start. A POLICY is
 * attached from the outside, can be added/changed at any time, and RabbitMQ applies it to the existing queue
 * immediately. Messages dead-lettered this way carry an {@code x-death} header (reason "delivery_limit").
 *
 * <p><b>How.</b> Through the management HTTP API, in the background, on a schedule:
 * <ol>
 *   <li>PUT the policy (idempotent: running it again changes nothing);</li>
 *   <li>GET {@code /api/queues/{vhost}/feed.fetch.q} and check that the queue's EFFECTIVE policy really
 *       dead-letters to us. Only one policy applies to a queue — the one with the highest priority — so another
 *       policy (an operator's "ha-all", say) can silently win over ours;</li>
 *   <li>report the result as the gauge {@code pulse.ingestion.dlq.policy.applied} (1 = protected, 0 = jobs over
 *       the delivery limit would be dropped → alert), and log it;</li>
 *   <li>failed → try again after 30 s, 1 min, 2 min, 4 min, then every 5 min until it works (RabbitMQ may start
 *       after us, the queue may not exist yet). Worked → check again every 10 min (someone may delete it).</li>
 * </ol>
 * Never blocks startup: if the API is down the service runs normally and the gauge says 0.
 *
 * <p><b>Permissions.</b> The user (by default the same user as the AMQP connection, or the {@code user:password@}
 * part of {@code pulse.ingestion.dlq-policy.management-url}) needs the management tag {@code policymaker} (or
 * {@code administrator}) and "configure" permission on the vhost: {@code rabbitmqctl set_user_tags pulse policymaker}.
 * Without it the PUT answers 401/403 and the WARN log says so.
 *
 * <p><b>Transport.</b> {@code https://<host>:15671} when {@code spring.rabbitmq.ssl.enabled=true}, otherwise
 * {@code http://<host>:15672}; an explicit {@code pulse.ingestion.dlq-policy.management-url} wins. Credentials are
 * sent as a Basic header and NEVER logged (any {@code user:password@} in the URL is stripped from log lines).
 * Disable with {@code pulse.ingestion.dlq-policy.enabled=false} (then set the policy by hand, see the WARN text;
 * no gauge is published).
 */
@Component
public class DeadLetterPolicy {

    private static final Logger log = LoggerFactory.getLogger(DeadLetterPolicy.class);
    static final String NAME = "pulse-feed-fetch-dead-letter";
    static final String GAUGE = "pulse.ingestion.dlq.policy.applied";
    private static final Duration FIRST_RETRY = Duration.ofSeconds(30);
    private static final Duration MAX_RETRY = Duration.ofMinutes(5);
    private static final Duration RECHECK = Duration.ofMinutes(10);

    private final boolean enabled;
    private final String baseUrl;          // scheme://host:port[/prefix], NO credentials: safe to log
    private final String vhost;
    private final String authorization;    // "Basic …" — never logged
    private final Duration verifyTimeout;
    private final JsonMapper json;
    private final AtomicInteger applied = new AtomicInteger();          // the gauge's value: 1 / 0
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)          // plain HTTP/1.1: no h2c upgrade dance with RabbitMQ's web server
            .connectTimeout(Duration.ofSeconds(2)).build();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("dlq-policy").daemon(true).factory());
    private int failuresInARow;            // only touched by the timer thread

    /**
     * {@link RabbitConnectionDetails}: the SAME host/user/password/vhost the AMQP connection uses (from
     * spring.rabbitmq.* — or from Testcontainers in tests).
     */
    public DeadLetterPolicy(@Value("${pulse.ingestion.dlq-policy.enabled:true}") boolean enabled,
                            @Value("${pulse.ingestion.dlq-policy.management-url:}") String managementUrl,
                            @Value("${spring.rabbitmq.ssl.enabled:false}") boolean ssl,
                            @Value("${pulse.ingestion.dlq-policy.verify-timeout:15s}") Duration verifyTimeout,
                            RabbitConnectionDetails rabbit, MeterRegistry metrics, JsonMapper json) {
        this.enabled = enabled;
        this.json = json;
        this.verifyTimeout = verifyTimeout;
        String vh = rabbit.getVirtualHost();
        this.vhost = vh == null || vh.isBlank() ? "/" : vh;

        String url = managementUrl == null || managementUrl.isBlank()
                ? (ssl ? "https://" : "http://") + rabbit.getFirstAddress().host() + (ssl ? ":15671" : ":15672")
                : managementUrl.trim();
        Target target = Target.parse(url, rabbit.getUsername(), rabbit.getPassword());
        this.baseUrl = target.baseUrl();
        this.authorization = "Basic " + Base64.getEncoder()
                .encodeToString((target.user() + ":" + target.password()).getBytes(StandardCharsets.UTF_8));
        if (enabled) {
            Gauge.builder(GAUGE, applied, AtomicInteger::get)
                    .description("1 = RabbitMQ dead-letter policy for feed.fetch.q is in effect; 0 = over-limit jobs would be dropped")
                    .register(metrics);
        }
    }

    /**
     * The management URL split into "where" (safe to log) and "who" (never logged). Credentials in the URL
     * ({@code https://user:pass@host:15671}) win over the AMQP ones.
     */
    record Target(String baseUrl, String user, String password) {
        static Target parse(String url, String defaultUser, String defaultPassword) {
            String user = defaultUser == null ? "" : defaultUser;
            String password = defaultPassword == null ? "" : defaultPassword;
            String clean = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
            try {
                URI u = new URI(clean);
                if (u.getRawUserInfo() != null) {
                    String[] parts = u.getRawUserInfo().split(":", 2);
                    user = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
                    password = parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
                    clean = new URI(u.getScheme(), null, u.getHost(), u.getPort(), u.getPath(), null, null).toString();
                }
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException("pulse.ingestion.dlq-policy.management-url is not a valid URL", e);
            }
            return new Target(clean, user, password);
        }
    }

    /** The policy body: applies to feed.fetch.q only, dead-letters to ingestion.x with the DLQ routing key. */
    static String body() {
        return """
                {"pattern":"^feed\\\\.fetch\\\\.q$","apply-to":"queues","priority":10,
                 "definition":{"dead-letter-exchange":"%s","dead-letter-routing-key":"%s"}}"""
                .formatted(RabbitTopology.EXCHANGE, RabbitTopology.DLQ_KEY);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!enabled) {
            log.info("RabbitMQ policy {} management disabled (pulse.ingestion.dlq-policy.enabled=false): make sure it is set by hand", NAME);
            return;
        }
        submit(Duration.ZERO);
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    private void submit(Duration delay) {
        try {
            timer.schedule(this::runAndReschedule, delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException shuttingDown) {
            // the application is stopping: nothing to do
        }
    }

    private void runAndReschedule() {
        boolean ok = ensure();
        failuresInARow = ok ? 0 : failuresInARow + 1;
        submit(ok ? RECHECK : backoff(failuresInARow));
    }

    /** 30 s, 1 min, 2 min, 4 min, then 5 min for ever. */
    static Duration backoff(int failuresInARow) {
        long seconds = FIRST_RETRY.toSeconds() << Math.min(Math.max(failuresInARow - 1, 0), 10);
        return Duration.ofSeconds(Math.min(seconds, MAX_RETRY.toSeconds()));
    }

    /**
     * PUT the policy, then VERIFY that it is the queue's effective policy. Updates the gauge.
     *
     * @return true when feed.fetch.q dead-letters to feed.fetch.dlq right now.
     */
    public synchronized boolean ensure() {
        boolean wasApplied = applied.get() == 1;
        String why;
        try {
            HttpResponse<String> put = send(HttpRequest.newBuilder(policyUri())
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(body())));
            if (put.statusCode() / 100 != 2) {
                why = "PUT policy answered HTTP " + put.statusCode()
                        + (put.statusCode() == 401 || put.statusCode() == 403 ? " (the user needs the 'policymaker' tag)" : "");
            } else {
                why = awaitEffective();
                if (why == null) {
                    applied.set(1);
                    if (!wasApplied) {
                        log.info("RabbitMQ policy {} is in effect: {} dead-letters to {}", NAME, RabbitTopology.FETCH_QUEUE, RabbitTopology.DLQ);
                    }
                    return true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            why = "interrupted";
        } catch (Exception e) {
            why = e.getClass().getSimpleName();             // NOT e.getMessage(): keep URLs/hosts' details out of logs
        }
        applied.set(0);
        warn(why);
        return false;
    }

    /** @return null when our dead-lettering is the queue's effective policy, otherwise why not. */
    private String awaitEffective() throws Exception {
        long deadline = System.nanoTime() + verifyTimeout.toNanos();
        String why;
        do {
            why = effectiveProblem();
            if (why == null) {
                return null;
            }
            Thread.sleep(500);              // RabbitMQ applies policies asynchronously: give it a moment
        } while (System.nanoTime() < deadline);
        return why;
    }

    private String effectiveProblem() throws Exception {
        HttpResponse<String> res = send(HttpRequest.newBuilder(queueUri()).GET());
        if (res.statusCode() == 404) {
            return "queue " + RabbitTopology.FETCH_QUEUE + " does not exist (yet)";
        }
        if (res.statusCode() / 100 != 2) {
            return "GET queue answered HTTP " + res.statusCode();
        }
        JsonNode queue = json.readTree(res.body());
        JsonNode effective = queue.path("effective_policy_definition");
        boolean ours = RabbitTopology.EXCHANGE.equals(effective.path("dead-letter-exchange").asString(""))
                && RabbitTopology.DLQ_KEY.equals(effective.path("dead-letter-routing-key").asString(""));
        if (ours) {
            return null;                    // (even if another policy wins, as long as it dead-letters the same way)
        }
        String policy = queue.path("policy").asString("");
        return policy.isEmpty() || NAME.equals(policy)
                ? "the queue does not show the policy yet"
                : "policy '" + policy + "' has a higher priority and wins on " + RabbitTopology.FETCH_QUEUE
                  + " without dead-lettering: add our definition to it, or lower its priority";
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.timeout(Duration.ofSeconds(3)).header("Authorization", authorization).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI policyUri() {
        return URI.create(baseUrl + "/api/policies/" + enc(vhost) + "/" + NAME);
    }

    private URI queueUri() {
        return URI.create(baseUrl + "/api/queues/" + enc(vhost) + "/" + enc(RabbitTopology.FETCH_QUEUE));
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private void warn(String why) {
        log.warn("RabbitMQ policy {} NOT in effect via {} ({}): jobs over the quorum-queue delivery limit would be "
                        + "DROPPED instead of reaching {}. Retrying in the background. To set it by hand: rabbitmqctl set_policy {} "
                        + "'^feed\\.fetch\\.q$' '{\"dead-letter-exchange\":\"{}\",\"dead-letter-routing-key\":\"{}\"}' --apply-to queues --priority 10",
                NAME, baseUrl, why, RabbitTopology.DLQ, NAME, RabbitTopology.EXCHANGE, RabbitTopology.DLQ_KEY);
    }
}
