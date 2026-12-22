package com.dartintel.api.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class OperatorAlerterTest {

    private static final Instant NOW = Instant.parse("2026-12-22T00:00:00Z");

    @Test
    void repeatsTheSameAlertOnlyAfterTheInterval() {
        OperatorAlerter alerter = new OperatorAlerter("", new ObjectMapper());

        assertThat(alerter.shouldAlert("a", NOW)).isTrue();
        assertThat(alerter.shouldAlert("a", NOW.plusSeconds(60))).isFalse();
        assertThat(alerter.shouldAlert("b", NOW.plusSeconds(60))).isTrue();
        assertThat(alerter.shouldAlert("a", NOW.plus(OperatorAlerter.REPEAT_INTERVAL))).isTrue();
    }

    @Test
    void usesTheFieldEachServiceReads() throws Exception {
        assertThat(new OperatorAlerter("https://discord.com/api/webhooks/1/x", new ObjectMapper()).payload("@everyone"))
                .contains("\"content\":\"@everyone\"").contains("\"allowed_mentions\":{\"parse\":[]}");
        assertThat(new OperatorAlerter("https://hooks.slack.com/services/x", new ObjectMapper()).payload("<!channel>"))
                .isEqualTo("{\"text\":\"&lt;!channel&gt;\"}");
    }
}
