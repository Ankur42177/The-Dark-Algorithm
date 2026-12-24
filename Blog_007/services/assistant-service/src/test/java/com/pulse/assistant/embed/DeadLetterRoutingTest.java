package com.pulse.assistant.embed;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.Consumer;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.SendResult;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pins our own resolver: a poison record from partition 2 of content.post.events goes to content.post.events.DLT
 * WITHOUT a fixed partition (the DLTs have ONE partition). It calls the recoverer without a consumer, which skips Spring
 * Kafka's own check for missing partitions; in production that check would also have let Kafka choose.
 */
class DeadLetterRoutingTest {

    @Test
    @SuppressWarnings("unchecked")
    void poisonFromAnyPartitionGoesToTheDltAndKafkaPicksThePartition() {
        KafkaOperations<Object, Object> template = mock(KafkaOperations.class);
        ProducerFactory<Object, Object> factory = mock(ProducerFactory.class);
        when(factory.getConfigurationProperties()).thenReturn(Map.of());
        when(template.getProducerFactory()).thenReturn(factory);
        when(template.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        KafkaEmbedderListener.ErrorHandling.deadLetterRecoverer(template)
                .accept(new ConsumerRecord<>("content.post.events", 2, 42L, "key", "this is not JSON {"),
                        new IllegalStateException("boom"));

        ArgumentCaptor<ProducerRecord<Object, Object>> sent = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(sent.capture());
        assertThat(sent.getValue().topic()).isEqualTo("content.post.events.DLT");
        assertThat(sent.getValue().partition()).as("no fixed partition: the 1-partition DLT accepts it").isNull();
    }

    /**
     * Phase 9 review: the dead-letter counter (1) exists at 0 for both topics from startup, (2) counts only AFTER the
     * DLT publish succeeded — a failed publish throws, the record is retried and is not "dead" yet — and (3) the
     * CONSUMER is passed on, so the DLT record can carry the kafka_dlt-original-consumer-group header.
     */
    @Test
    @SuppressWarnings("unchecked")
    void deadLettersAreCountedOnlyAfterASuccessfulPublishAndTheConsumerIsPassedOn() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        DeadLetterPublishingRecoverer dlt = mock(DeadLetterPublishingRecoverer.class);
        Consumer<Object, Object> consumer = mock(Consumer.class);
        ConsumerRecord<Object, Object> poison = new ConsumerRecord<>("content.post.events", 0, 1L, "k", "bad");
        ConsumerAwareRecordRecoverer recoverer = KafkaEmbedderListener.ErrorHandling.countingRecoverer(dlt, registry);

        assertThat(registry.get("pulse.kafka.dead.letters").tag("topic", "ingestion.article.events").counter().count()).isZero();

        doThrow(new IllegalStateException("DLT unavailable")).when(dlt).accept(eq(poison), eq(consumer), any());
        assertThatThrownBy(() -> recoverer.accept(poison, consumer, new IllegalStateException("boom")))
                .hasMessageContaining("DLT unavailable");
        assertThat(registry.get("pulse.kafka.dead.letters").tag("topic", "content.post.events").counter().count()).isZero();

        org.mockito.Mockito.reset(dlt);
        recoverer.accept(poison, consumer, new IllegalStateException("boom"));
        verify(dlt).accept(eq(poison), eq(consumer), any());
        assertThat(registry.get("pulse.kafka.dead.letters").tag("topic", "content.post.events").counter().count()).isEqualTo(1);
    }
}
