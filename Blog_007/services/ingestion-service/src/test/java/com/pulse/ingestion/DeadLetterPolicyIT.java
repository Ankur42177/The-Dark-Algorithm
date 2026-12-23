package com.pulse.ingestion;

import com.pulse.ingestion.queue.DeadLetterPolicy;
import com.pulse.ingestion.queue.RabbitTopology;
import com.rabbitmq.client.GetResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * feed.fetch.q is a quorum queue declared WITHOUT a dead-letter exchange (Phase 7). DeadLetterPolicy attaches one
 * from the outside (a RabbitMQ policy), so messages the queue drops — rejected poison, or jobs over the quorum
 * delivery limit — end up in feed.fetch.dlq instead of vanishing.
 */
class DeadLetterPolicyIT extends IngestionTestBase {

    @Autowired RabbitTemplate rabbit;
    @Autowired DeadLetterPolicy policy;
    @Autowired MeterRegistry metrics;
    @Autowired RabbitListenerEndpointRegistry listeners;

    @Test
    void thePolicyIsAttachedToTheWorkQueue() throws Exception {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->       // the management API refreshes queue stats lazily
                assertThat(management("/api/queues/%2F/" + RabbitTopology.FETCH_QUEUE))
                        .contains("\"policy\":\"pulse-feed-fetch-dead-letter\""));
        assertThat(management("/api/policies/%2F/pulse-feed-fetch-dead-letter"))
                .contains("\"dead-letter-exchange\":\"" + RabbitTopology.EXCHANGE + "\"")
                .contains("\"dead-letter-routing-key\":\"" + RabbitTopology.DLQ_KEY + "\"");
        // and the service VERIFIED it (GET of the queue's effective policy) → gauge 1
        await().atMost(Duration.ofSeconds(30)).until(() -> appliedGauge() == 1.0);
    }

    /**
     * Only ONE policy applies to a queue: the highest priority wins. If someone adds a stronger policy without
     * dead-lettering, ours is silently overridden: the service must notice (gauge 0) and recover once it's gone.
     */
    @Test
    void aHigherPriorityPolicyIsDetectedAndTheGaugeDropsToZero() throws Exception {
        String override = "zz-test-override";
        try {
            assertThat(management("PUT", "/api/policies/%2F/" + override,
                    "{\"pattern\":\"^feed\\\\.fetch\\\\.q$\",\"apply-to\":\"queues\",\"priority\":100,"
                            + "\"definition\":{\"max-length\":100000}}")).isBetween(200, 299);
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(management("/api/queues/%2F/" + RabbitTopology.FETCH_QUEUE)).contains("\"policy\":\"" + override + "\""));

            assertThat(policy.ensure()).isFalse();
            assertThat(appliedGauge()).isZero();
        } finally {
            management("DELETE", "/api/policies/%2F/" + override, null);
        }
        await().atMost(Duration.ofSeconds(40)).until(policy::ensure);
        assertThat(appliedGauge()).isEqualTo(1.0);
    }

    /**
     * THE bug this policy fixes: a job redelivered more often than the quorum queue's delivery limit (RabbitMQ 4
     * default: 20) is removed from feed.fetch.q. With the policy it is DEAD-LETTERED (x-death reason
     * "delivery_limit") into feed.fetch.dlq instead of vanishing. The real workers are paused; the test plays a
     * consumer that fails the job again and again (reject + requeue, like the worker; since RabbitMQ 4.3 a
     * basic.nack-requeue does NOT count towards the limit, a basic.reject does).
     */
    @Test
    void aJobOverTheQuorumDeliveryLimitLandsInTheDlq() {
        await().atMost(Duration.ofSeconds(30)).until(() -> appliedGauge() == 1.0);
        String marker = "over the limit " + UUID.randomUUID();
        listeners.stop();                                                    // pause the real workers…
        try {
            // …and wait until RabbitMQ agrees (a still-attached worker would reject our unreadable job as poison)
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                    assertThat(management("/api/queues/%2F/" + RabbitTopology.FETCH_QUEUE)).contains("\"consumers\":0"));
            rabbit.send(RabbitTopology.EXCHANGE, RabbitTopology.FETCH_KEY,
                    new Message(marker.getBytes(StandardCharsets.UTF_8), new MessageProperties()));
            boolean gone = false;
            for (int i = 0; i < 200 && !gone; i++) {
                gone = Boolean.TRUE.equals(rabbit.execute(ch -> {
                    GetResponse r = ch.basicGet(RabbitTopology.FETCH_QUEUE, false);
                    if (r == null) {
                        return true;                                         // queue empty: the job left it
                    }
                    ch.basicReject(r.getEnvelope().getDeliveryTag(), true);   // "failed, try again" (what the worker does)
                    return false;
                }));
            }
            assertThat(gone).as("job removed from feed.fetch.q after the delivery limit").isTrue();
        } finally {
            listeners.start();
        }

        AtomicReference<Message> found = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(15)).until(() -> {
            Message m;
            while ((m = rabbit.receive(RabbitTopology.DLQ, 200)) != null) {          // drain: other tests' dead jobs too
                if (new String(m.getBody(), StandardCharsets.UTF_8).equals(marker)) {
                    found.set(m);
                }
            }
            return found.get() != null;
        });
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> deaths = (List<Map<String, Object>>) found.get().getMessageProperties().getHeaders().get("x-death");
        assertThat(deaths).isNotEmpty();
        assertThat(String.valueOf(deaths.getFirst().get("reason"))).isEqualTo("delivery_limit");
    }

    @Test
    void aRejectedPoisonJobLandsInTheDlqInsteadOfBeingDropped() {
        String marker = "not a job " + UUID.randomUUID();
        rabbit.send(RabbitTopology.EXCHANGE, RabbitTopology.FETCH_KEY,
                new Message(marker.getBytes(StandardCharsets.UTF_8), new MessageProperties()));

        AtomicReference<String> found = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(15)).until(() -> {
            Message m;
            while ((m = rabbit.receive(RabbitTopology.DLQ, 200)) != null) {          // drain: other tests' dead jobs too
                String body = new String(m.getBody(), StandardCharsets.UTF_8);
                if (body.equals(marker)) {
                    found.set(body);
                }
            }
            return found.get() != null;
        });
        assertThat(found.get()).isEqualTo(marker);
    }

    private double appliedGauge() {
        return metrics.get("pulse.ingestion.dlq.policy.applied").gauge().value();
    }

    private static String management(String path) throws Exception {
        return request("GET", path, null).body();
    }

    private static int management(String method, String path, String json) throws Exception {
        return request(method, path, json).statusCode();
    }

    private static HttpResponse<String> request(String method, String path, String json) throws Exception {
        String auth = Base64.getEncoder().encodeToString((RABBIT.getAdminUsername() + ":" + RABBIT.getAdminPassword())
                .getBytes(StandardCharsets.UTF_8));
        // HTTP/1.1: the default h2c upgrade attempt makes RabbitMQ's web server drop a PUT with a body (EOF)
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().send(HttpRequest.newBuilder(URI.create(RABBIT.getHttpUrl() + path))
                .header("Authorization", "Basic " + auth).header("Content-Type", "application/json")
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }
}
