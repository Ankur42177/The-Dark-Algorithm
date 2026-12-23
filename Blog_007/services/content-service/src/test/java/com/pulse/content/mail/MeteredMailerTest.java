package com.pulse.content.mail;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Phase 9: the metrics decorator counts successes and failures, and never swallows the failure. */
class MeteredMailerTest {

    private static final OutgoingEmail MAIL = new OutgoingEmail("a@b.co", null, "s", "t", "<p>t</p>", Map.of());
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void countsSentAndFailedMailsSeparately() {
        new MeteredMailer(email -> { }, registry, "smtp").send(MAIL);
        Mailer broken = new MeteredMailer(email -> { throw new IllegalStateException("SMTP down"); }, registry, "smtp");

        assertThatThrownBy(() -> broken.send(MAIL)).isInstanceOf(IllegalStateException.class);   // still thrown
        assertThat(registry.get("pulse.mail.sent").tags("transport", "smtp", "result", "ok").timer().count()).isEqualTo(1);
        assertThat(registry.get("pulse.mail.sent").tags("transport", "smtp", "result", "failed").timer().count()).isEqualTo(1);
    }

    /** Both outcomes exist at 0 from the start, so the FIRST failure after a restart is an increase() for alerts. */
    @Test
    void bothOutcomesArePreRegisteredAtZero() {
        new MeteredMailer(email -> { }, registry, "log");

        assertThat(registry.get("pulse.mail.sent").tags("transport", "log", "result", "ok").timer().count()).isZero();
        assertThat(registry.get("pulse.mail.sent").tags("transport", "log", "result", "failed").timer().count()).isZero();
    }
}
