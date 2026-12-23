package com.pulse.assistant.config;

import io.micrometer.common.KeyValue;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.mock.http.client.MockClientHttpRequest;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 9 security review: what a visitor typed must not end up in Tempo through a client span's URL. */
class ClientSpanPrivacyTest {

    @Test
    void clientSpansRecordThePathButNotTheQueryString() {
        var request = new MockClientHttpRequest(HttpMethod.GET,
                URI.create("http://content:8081/api/v1/search?q=my+private+question&limit=5"));
        var context = new ClientRequestObservationContext(request);

        var convention = new AppConfig(null).clientSpansWithoutQuery();
        KeyValue url = convention.getHighCardinalityKeyValues(context).stream()
                .filter(kv -> kv.getKey().equals("http.url")).findFirst().orElseThrow();

        assertThat(url.getValue()).isEqualTo("http://content:8081/api/v1/search").doesNotContain("private");
    }

    @Test
    void urlsWithoutAQueryAreUnchanged() {
        assertThat(AppConfig.withoutQuery("http://ollama:11434/api/chat")).isEqualTo("http://ollama:11434/api/chat");
        assertThat(AppConfig.withoutQuery("http://x/p#frag?no")).isEqualTo("http://x/p");
    }
}
