package com.dartintel.api.observability;

import com.dartintel.api.ingestion.DartPollingScheduler;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/** Alerts when the DART poll has not succeeded for a while. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "dart.polling.enabled", havingValue = "true", matchIfMissing = true)
public class IngestionHealthMonitor {

    /** DART outages of a few minutes are routine and recover on their own. */
    static final Duration STALL_THRESHOLD = Duration.ofMinutes(30);

    private final DartPollingScheduler pollingScheduler;
    private final OperatorAlerter alerter;

    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    public void check() {
        check(Instant.now());
    }

    void check(Instant now) {
        Duration sinceSuccess = Duration.between(pollingScheduler.getLastSuccessAt(), now);
        if (sinceSuccess.compareTo(STALL_THRESHOLD) >= 0) {
            alerter.alert("ingestion-stalled",
                    "DART polling has not succeeded for " + sinceSuccess.toMinutes() + " minutes.");
        }
    }
}
