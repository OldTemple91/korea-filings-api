package com.dartintel.api.ingestion;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Re-reads every page of the last few filing days and inserts filings the
 * 30-second poll missed.
 *
 * <p>{@link DartPollingScheduler} only reads the newest 100 filings, so one
 * that DART publishes late, below that page, is never seen again. This job
 * leaves the poll's Redis cursor alone. A day that fails part-way is picked
 * up by the next run, because already stored filings are skipped.
 */
@Component
@Slf4j
@ConditionalOnProperty(name = "dart.polling.enabled", havingValue = "true", matchIfMissing = true)
public class DartReconciliationScheduler {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final DartClient dartClient;
    private final DartPollingScheduler pollingScheduler;
    private final int lookbackDays;

    public DartReconciliationScheduler(DartClient dartClient,
                                       DartPollingScheduler pollingScheduler,
                                       @Value("${dart.reconciliation.lookback-days}") int lookbackDays) {
        this.dartClient = dartClient;
        this.pollingScheduler = pollingScheduler;
        this.lookbackDays = lookbackDays;
    }

    @Scheduled(cron = "${dart.reconciliation.cron}", zone = "Asia/Seoul")
    public void reconcile() {
        reconcile(LocalDate.now(KST));
    }

    void reconcile(LocalDate today) {
        int recovered = 0;
        int failedDays = 0;
        for (int daysBack = 0; daysBack < lookbackDays; daysBack++) {
            LocalDate date = today.minusDays(daysBack);
            try {
                recovered += reconcileDay(date);
            } catch (Exception e) {
                failedDays++;
                log.warn("DART reconciliation failed for {}: {}", date, e.getMessage());
            }
        }
        log.info("DART reconciliation finished: recovered={} days={} failedDays={}",
                recovered, lookbackDays, failedDays);
    }

    private int reconcileDay(LocalDate date) {
        int recovered = 0;
        int totalPages = 1;
        for (int page = 1; page <= totalPages; page++) {
            DartListResponse response = dartClient.fetchListPage(date, page);
            if (DartPollingScheduler.DART_STATUS_NO_DATA.equals(response.status())) {
                break;
            }
            if (!DartPollingScheduler.DART_STATUS_OK.equals(response.status())) {
                throw new IllegalStateException(
                        "DART API error status=" + response.status() + " message=" + response.message());
            }
            int newCount = pollingScheduler.persistBatch(response.list(), date).newCount();
            if (newCount > 0) {
                log.info("DART reconciliation recovered {} filings for {} (page {})", newCount, date, page);
            }
            recovered += newCount;
            // Re-read each time: today's list can grow while we walk it.
            totalPages = response.totalPage();
        }
        return recovered;
    }
}
