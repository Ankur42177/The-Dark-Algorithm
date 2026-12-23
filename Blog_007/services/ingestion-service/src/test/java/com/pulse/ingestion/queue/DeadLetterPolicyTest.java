package com.pulse.ingestion.queue;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** The parts of {@link DeadLetterPolicy} that need no RabbitMQ: credentials handling and the retry schedule. */
class DeadLetterPolicyTest {

    @Test
    void credentialsInTheUrlAreUsedButNeverPartOfTheLoggedUrl() {
        DeadLetterPolicy.Target t = DeadLetterPolicy.Target.parse("https://ops:s%3Acret@rabbit.example:15671/", "pulse", "amqp-pass");

        assertThat(t.baseUrl()).isEqualTo("https://rabbit.example:15671").doesNotContain("ops").doesNotContain("cret");
        assertThat(t.user()).isEqualTo("ops");
        assertThat(t.password()).isEqualTo("s:cret");
    }

    @Test
    void withoutCredentialsInTheUrlTheAmqpUserIsUsed() {
        DeadLetterPolicy.Target t = DeadLetterPolicy.Target.parse("http://localhost:15672", "pulse", null);

        assertThat(t.baseUrl()).isEqualTo("http://localhost:15672");
        assertThat(t.user()).isEqualTo("pulse");
        assertThat(t.password()).isEmpty();
    }

    @Test
    void retriesBackOffFrom30SecondsToEvery5Minutes() {
        assertThat(DeadLetterPolicy.backoff(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(DeadLetterPolicy.backoff(2)).isEqualTo(Duration.ofMinutes(1));
        assertThat(DeadLetterPolicy.backoff(3)).isEqualTo(Duration.ofMinutes(2));
        assertThat(DeadLetterPolicy.backoff(4)).isEqualTo(Duration.ofMinutes(4));
        assertThat(DeadLetterPolicy.backoff(5)).isEqualTo(Duration.ofMinutes(5));
        assertThat(DeadLetterPolicy.backoff(500)).isEqualTo(Duration.ofMinutes(5));
    }
}
