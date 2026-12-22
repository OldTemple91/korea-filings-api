package com.dartintel.api.ingestion;

import com.dartintel.api.company.CompanyService;
import com.dartintel.api.observability.OperatorAlerter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
    /** DART's own market class. E (everything else) carries no market. */
    private static final Map<String, String> CORP_CLS_TO_MARKET = Map.of("Y", "KOSPI", "K", "KOSDAQ", "N", "KONEX");

    private final DartClient dartClient;
    private final DartPollingScheduler pollingScheduler;
    private final CompanyService companyService;
    private final OperatorAlerter alerter;
    private final int lookbackDays;

    public DartReconciliationScheduler(DartClient dartClient,
                                       DartPollingScheduler pollingScheduler,
                                       CompanyService companyService,
                                       OperatorAlerter alerter,
                                       @Value("${dart.reconciliation.lookback-days}") int lookbackDays) {
        this.dartClient = dartClient;
        this.pollingScheduler = pollingScheduler;
        this.companyService = companyService;
        this.alerter = alerter;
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
        if (failedDays > 0) {
            alerter.alert("reconciliation-failed",
                    failedDays + " of " + lookbackDays + " days could not be re-read from DART.");
        }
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
            companyService.updateMarkets(createCorpCodeToMarket(response.list()));
            // Re-read each time: today's list can grow while we walk it.
            totalPages = response.totalPage();
        }
        return recovered;
    }

    private static Map<String, String> createCorpCodeToMarket(List<DartListResponse.DartFiling> filings) {
        Map<String, String> corpCodeToMarket = new HashMap<>();
        for (DartListResponse.DartFiling filing : filings) {
            String market = CORP_CLS_TO_MARKET.get(String.valueOf(filing.corpCls()));
            if (market != null) {
                corpCodeToMarket.put(filing.corpCode(), market);
            }
        }
        return corpCodeToMarket;
    }
}
