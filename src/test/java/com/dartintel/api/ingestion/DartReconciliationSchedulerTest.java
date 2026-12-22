package com.dartintel.api.ingestion;

import com.dartintel.api.company.CompanyService;
import com.dartintel.api.ingestion.DartPollingScheduler.BatchResult;
import com.dartintel.api.observability.OperatorAlerter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DartReconciliationSchedulerTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 17);
    private static final LocalDate YESTERDAY = TODAY.minusDays(1);

    @Mock
    DartClient dartClient;

    @Mock
    DartPollingScheduler pollingScheduler;

    @Mock
    CompanyService companyService;

    @Mock
    OperatorAlerter alerter;

    DartReconciliationScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new DartReconciliationScheduler(dartClient, pollingScheduler, companyService, alerter, 2);
    }

    @Test
    void persistsEveryPageOfEveryDay() {
        DartListResponse first = page(1, 2, "20261216000470");
        DartListResponse second = page(2, 2, "20261216000473");
        DartListResponse older = page(1, 1, "20261216000001");
        when(dartClient.fetchListPage(TODAY, 1)).thenReturn(first);
        when(dartClient.fetchListPage(TODAY, 2)).thenReturn(second);
        when(dartClient.fetchListPage(YESTERDAY, 1)).thenReturn(older);
        when(pollingScheduler.persistBatch(any(), any())).thenReturn(new BatchResult(1, TODAY));

        scheduler.reconcile(TODAY);

        verify(pollingScheduler).persistBatch(first.list(), TODAY);
        verify(pollingScheduler).persistBatch(second.list(), TODAY);
        verify(pollingScheduler).persistBatch(older.list(), YESTERDAY);
        verify(companyService, times(3)).updateMarkets(Map.of("00164742", "KOSPI"));
        verify(alerter, never()).alert(any(), any());
        verifyNoMoreInteractions(dartClient);
    }

    @Test
    void failedDayDoesNotStopTheNextDay() {
        DartListResponse older = page(1, 1, "20261216000001");
        when(dartClient.fetchListPage(TODAY, 1)).thenThrow(new IllegalStateException("timeout"));
        when(dartClient.fetchListPage(YESTERDAY, 1)).thenReturn(older);
        when(pollingScheduler.persistBatch(any(), any())).thenReturn(new BatchResult(0, YESTERDAY));

        scheduler.reconcile(TODAY);

        verify(pollingScheduler).persistBatch(older.list(), YESTERDAY);
        verify(alerter).alert(eq("reconciliation-failed"), any());
    }

    @Test
    void noDataAndErrorStatusesPersistNothing() {
        when(dartClient.fetchListPage(eq(TODAY), anyInt())).thenReturn(status("013"));
        when(dartClient.fetchListPage(eq(YESTERDAY), anyInt())).thenReturn(status("020"));

        scheduler.reconcile(TODAY);

        verify(pollingScheduler, never()).persistBatch(any(), any());
    }

    private static DartListResponse page(int pageNo, int totalPage, String rcptNo) {
        return new DartListResponse("000", "정상", pageNo, 100, totalPage, totalPage,
                List.of(new DartListResponse.DartFiling(rcptNo, "00164742", "롯데관광개발",
                        "032350", "Y", "주식등의대량보유상황보고서(일반)", "제출인", "20261217", null)));
    }

    private static DartListResponse status(String status) {
        return new DartListResponse(status, "", null, null, null, null, null);
    }
}
