package com.pulse.content.observability;

import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Test only: an in-memory "Tempo". Spring Boot adds every {@link SpanProcessor} bean to the OpenTelemetry SDK, so this
 * one sees each span the moment it ENDS (only sampled/recorded spans — exactly what would be exported).
 */
public final class CapturedSpans implements SpanProcessor {

    private final List<SpanData> ended = new CopyOnWriteArrayList<>();

    public List<SpanData> all() {
        return List.copyOf(ended);
    }

    @Override
    public void onStart(Context parentContext, ReadWriteSpan span) {
    }

    @Override
    public boolean isStartRequired() {
        return false;
    }

    @Override
    public void onEnd(ReadableSpan span) {
        ended.add(span.toSpanData());
    }

    @Override
    public boolean isEndRequired() {
        return true;
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {
        @Bean
        CapturedSpans capturedSpans() {
            return new CapturedSpans();
        }
    }
}
