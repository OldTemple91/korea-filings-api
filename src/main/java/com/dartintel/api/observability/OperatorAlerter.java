package com.dartintel.api.observability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sends operator messages to a Slack or Discord incoming webhook
 * ({@code X402_NOTIFY_WEBHOOK_URL}). Best effort: never blocks the
 * caller and never throws. Without a URL, alerts are only logged.
 */
@Component
@Slf4j
public class OperatorAlerter {

    /** One alert per key in this window, so an outage does not flood the channel. */
    static final Duration REPEAT_INTERVAL = Duration.ofHours(6);

    private final String webhookUrl;
    private final ObjectMapper objectMapper;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    private final Map<String, Instant> lastAlertAt = new ConcurrentHashMap<>();

    public OperatorAlerter(@Value("${x402.notify.webhook-url:}") String webhookUrl, ObjectMapper objectMapper) {
        this.webhookUrl = webhookUrl == null ? "" : webhookUrl.strip();
        this.objectMapper = objectMapper;
        log.info("Operator webhook {}", this.webhookUrl.isEmpty()
                ? "disabled (X402_NOTIFY_WEBHOOK_URL not set)" : "enabled");
    }

    /**
     * Reports a problem that needs a human. {@code message} must not
     * carry exception text: some client errors include request URLs.
     */
    public void alert(String key, String message) {
        if (!shouldAlert(key, Instant.now())) {
            return;
        }
        log.error("OPERATOR ALERT [{}] {}", key, message);
        send(":rotating_light: [" + key + "] " + message);
    }

    boolean shouldAlert(String key, Instant now) {
        boolean[] due = {false};
        lastAlertAt.compute(key, (k, last) -> {
            if (last == null || !now.isBefore(last.plus(REPEAT_INTERVAL))) {
                due[0] = true;
                return now;
            }
            return last;
        });
        return due[0];
    }

    public void send(String text) {
        if (webhookUrl.isEmpty()) {
            return;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(webhookUrl))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload(text), StandardCharsets.UTF_8))
                    .build();
            http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .whenComplete((response, ex) -> {
                        // Never log the URL: it is a secret.
                        if (ex != null) {
                            log.warn("Operator webhook failed: {}", ex.getClass().getSimpleName());
                        } else if (response.statusCode() / 100 != 2) {
                            log.warn("Operator webhook returned HTTP {}", response.statusCode());
                        }
                    });
        } catch (Exception e) {
            log.warn("Operator webhook could not be sent: {}", e.getClass().getSimpleName());
        }
    }

    /** Discord reads {@code content}; Slack reads {@code text}. Text can hold caller input, so mentions are off. */
    String payload(String text) throws JsonProcessingException {
        if (webhookUrl.contains("discord") && !webhookUrl.endsWith("/slack")) {
            return objectMapper.writeValueAsString(
                    Map.of("content", text, "allowed_mentions", Map.of("parse", List.of())));
        }
        String escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return objectMapper.writeValueAsString(Map.of("text", escaped));
    }
}
