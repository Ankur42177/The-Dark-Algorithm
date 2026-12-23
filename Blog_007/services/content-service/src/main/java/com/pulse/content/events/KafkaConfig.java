package com.pulse.content.events;

import com.pulse.events.EventTypes;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

/**
 * Topics + error handling for every @KafkaListener in content-service.
 */
@Configuration
public class KafkaConfig {

    /**
     * Topics are created explicitly (auto-creation is off in our broker). Partition count = the maximum
     * number of consumers in ONE group that can work in parallel. Hard to change later (it reshuffles keys).
     */
    @Bean
    NewTopic postEventsTopic(@Value("${pulse.kafka.partitions:3}") int partitions, @Value("${pulse.kafka.replicas:1}") short replicas) {
        return TopicBuilder.name(EventTypes.TOPIC_POST_EVENTS).partitions(partitions).replicas(replicas).build();
    }

    @Bean
    NewTopic postEventsDlt(@Value("${pulse.kafka.replicas:1}") short replicas) {
        return TopicBuilder.name(EventTypes.TOPIC_POST_EVENTS + EventTypes.DLT_SUFFIX).partitions(1).replicas(replicas).build();
    }

    @Bean
    NewTopic articleEventsTopic(@Value("${pulse.kafka.partitions:3}") int partitions, @Value("${pulse.kafka.replicas:1}") short replicas) {
        return TopicBuilder.name(EventTypes.TOPIC_ARTICLE_EVENTS).partitions(partitions).replicas(replicas).build();
    }

    @Bean
    NewTopic articleEventsDlt(@Value("${pulse.kafka.replicas:1}") short replicas) {
        return TopicBuilder.name(EventTypes.TOPIC_ARTICLE_EVENTS + EventTypes.DLT_SUFFIX).partitions(1).replicas(replicas).build();
    }

    /**
     * RETRY then DEAD-LETTER. A failing message is retried after 0.5 s, 1 s, 2 s (exponential backoff).
     * Still failing → published to "&lt;topic&gt;.DLT" and the consumer moves on, so one poison message can't
     * block its partition forever. Bad JSON is never going to succeed → no retries, straight to the DLT.
     *
     * <p>Phase 9: every dead-lettered record is counted, {@code pulse.kafka.dead.letters{topic}} — a DLT that grows
     * means data the site or Harvey silently skipped; the alert "PulseKafkaDeadLetters" fires on any increase.
     * Both topics' counters exist from startup at 0 (so the FIRST dead letter after a restart is an "increase").
     */
    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> template, MeterRegistry metrics) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, ex) -> new TopicPartition(record.topic() + EventTypes.DLT_SUFFIX, -1)); // -1 = let Kafka pick
        ExponentialBackOff backOff = new ExponentialBackOff(500, 2.0);
        backOff.setMaxAttempts(3);
        for (String topic : new String[] {EventTypes.TOPIC_POST_EVENTS, EventTypes.TOPIC_ARTICLE_EVENTS}) {
            metrics.counter("pulse.kafka.dead.letters", "topic", topic);
        }
        // A recoverer is "what to do when retries are exhausted". We wrap the DLT publisher in a lambda (same idea as
        // the MeteredMailer decorator):
        //  - CONSUMER-AWARE (3 arguments): the DLT publisher needs the consumer to write the
        //    kafka_dlt-original-consumer-group header. A plain (record, exception) lambda would hand it null.
        //  - count AFTER the publish: accept(...) waits for Kafka's ack and THROWS if the DLT send failed; then the
        //    record is retried (not lost) and must not be counted as dead-lettered yet.
        ConsumerAwareRecordRecoverer countedRecoverer = (record, consumer, ex) -> {
            recoverer.accept(record, consumer, ex);
            metrics.counter("pulse.kafka.dead.letters", "topic", record.topic()).increment();
        };
        DefaultErrorHandler handler = new DefaultErrorHandler(countedRecoverer, backOff);
        handler.addNotRetryableExceptions(JacksonException.class, IllegalArgumentException.class);
        return handler;
    }
}
