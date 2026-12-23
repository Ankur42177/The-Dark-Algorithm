package com.pulse.content.mail;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Phase 9: the DECORATOR pattern — wraps another {@link Mailer}, does the real work through it, and records
 * {@code pulse.mail.sent{transport=smtp|log, result=ok|failed}} (a timer: count AND duration of every send).
 * The newsletter and contact code don't change at all: they still just see "a Mailer".
 */
final class MeteredMailer implements Mailer {

    private final Mailer delegate;
    private final MeterRegistry metrics;
    private final String transport;

    MeteredMailer(Mailer delegate, MeterRegistry metrics, String transport) {
        this.delegate = delegate;
        this.metrics = metrics;
        this.transport = transport;
        // Phase 9: register both outcomes NOW (count 0). A series that first appears at 1 has no "before" sample,
        // so increase()/rate() alerts would miss the first failure after a restart. (Only THIS transport: the other
        // one can't be used until the next restart.)
        for (String result : new String[] {"ok", "failed"}) {
            metrics.timer("pulse.mail.sent", "transport", transport, "result", result);
        }
    }

    @Override
    public void send(OutgoingEmail email) {
        Timer.Sample sample = Timer.start(metrics);
        String result = "failed";
        try {
            delegate.send(email);
            result = "ok";
        } finally {
            sample.stop(metrics.timer("pulse.mail.sent", "transport", transport, "result", result));
        }
    }
}
