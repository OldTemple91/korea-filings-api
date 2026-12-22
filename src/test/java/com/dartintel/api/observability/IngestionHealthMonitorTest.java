package com.dartintel.api.observability;

import com.dartintel.api.ingestion.DartPollingScheduler;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IngestionHealthMonitorTest {

    private static final Instant LAST_SUCCESS = Instant.parse("2026-12-22T00:00:00Z");

    private final DartPollingScheduler pollingScheduler = mock(DartPollingScheduler.class);
    private final OperatorAlerter alerter = mock(OperatorAlerter.class);
    private final IngestionHealthMonitor monitor = new IngestionHealthMonitor(pollingScheduler, alerter);

    @Test
    void alertsOnlyWhenThePollHasStalled() {
        when(pollingScheduler.getLastSuccessAt()).thenReturn(LAST_SUCCESS);

        monitor.check(LAST_SUCCESS.plus(IngestionHealthMonitor.STALL_THRESHOLD).minusSeconds(1));
        verify(alerter, never()).alert(any(), any());

        monitor.check(LAST_SUCCESS.plus(IngestionHealthMonitor.STALL_THRESHOLD));
        verify(alerter).alert(eq("ingestion-stalled"), any());
    }
}
