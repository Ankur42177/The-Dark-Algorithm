package com.pulse.assistant.embed;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.stereotype.Component;
import org.springframework.util.backoff.ExponentialBackOff;

import java.util.List;

/**
 * The EMBEDDER ROLE: only active with the "embedder" Spring profile, so the api pods never consume.
 * Consumer group "assistant-embedder" gets its OWN copy of every event (other groups, like content-cache-sync,
 * get theirs). Scaled by KEDA on consumer lag (Phase 10), at most one consumer per partition.
 *
 * <p><b>Snapshot + tail.</b> A partition with no committed offset for this group starts at the END
 * ({@code auto.offset.reset=latest}), not the beginning: the history is loaded by the reconciler
 * ({@link EmbedderScheduler}) from what the site shows NOW. Replaying every old "article ingested" event would
 * re-embed articles whose feed was removed since. Kafka carries changes from now on; the reconciler is the source
 * of truth for the past (and repairs anything an event missed).
 */
@Component
@Profile("embedder")
public class KafkaEmbedderListener {

    private final EventHandler handler;

    public KafkaEmbedderListener(EventHandler handler) {
        this.handler = handler;
    }

    @KafkaListener(topics = {"content.post.events", "ingestion.article.events"}, groupId = "assistant-embedder",
            autoStartup = "${pulse.embedder.kafka-enabled:true}", properties = "auto.offset.reset=latest")
    public void onEvent(String payload) {
        handler.handle(payload);       // an exception → retried with backoff, then sent to the topic's .DLT
    }

    @Configuration
    @Profile("embedder")
    static class ErrorHandling {
        static final String DLT_SUFFIX = ".DLT";              // same suffix as content-service (EventTypes.DLT_SUFFIX)
        static final List<String> TOPICS = List.of("content.post.events", "ingestion.article.events");

        /**
         * Where a poison record goes: the Dead Letter Topic {@code <topic>.DLT}, partition -1 = "let Kafka choose".
         * The topic NAME is why this resolver is needed: Spring Kafka's default is {@code <topic>-dlt} (since 3.3), but Pulse
         * creates {@code <topic>.DLT} and the broker doesn't create topics by itself. With the default, publishing the
         * dead letter fails, the record is retried again and again, and its partition is stuck. The partition number alone
         * would be harmless: if it doesn't exist, Spring Kafka lets Kafka choose (since 2.7). Same as content-service.
         */
        static DeadLetterPublishingRecoverer deadLetterRecoverer(KafkaOperations<Object, Object> template) {
            return new DeadLetterPublishingRecoverer(template,
                    (record, ex) -> new TopicPartition(record.topic() + DLT_SUFFIX, -1));
        }

        /**
         * Retries: 1 s, 2 s, 4 s (embedding model briefly down?), then the poison record goes to the DLT so it can't
         * block the partition forever.
         *
         * <p>Phase 9: every dead letter is counted, {@code pulse.kafka.dead.letters{topic}} → alert
         * "PulseKafkaDeadLetters". Both topics' counters exist from startup at 0 (the FIRST dead letter after a
         * restart must be an "increase"). Counted AFTER the DLT publish succeeded (accept(...) throws if it failed,
         * the record is then retried, not lost). Consumer-aware (3 arguments) so the DLT publisher can still write
         * the kafka_dlt-original-consumer-group header.
         */
        @Bean
        DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<Object, Object> template, MeterRegistry metrics) {
            ExponentialBackOff backOff = new ExponentialBackOff(1000, 2.0);
            backOff.setMaxAttempts(3);
            return new DefaultErrorHandler(countingRecoverer(deadLetterRecoverer(template), metrics), backOff);
        }

        static ConsumerAwareRecordRecoverer countingRecoverer(DeadLetterPublishingRecoverer dlt, MeterRegistry metrics) {
            for (String topic : TOPICS) {
                metrics.counter("pulse.kafka.dead.letters", "topic", topic);
            }
            return (record, consumer, ex) -> {
                dlt.accept(record, consumer, ex);
                metrics.counter("pulse.kafka.dead.letters", "topic", record.topic()).increment();
            };
        }
    }
}
