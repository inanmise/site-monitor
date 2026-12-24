package com.sitemonitor.service.crypto;

import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.schedule.SideJob;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tedarikçi sunucuları günlük ölçüm işi (paket B): kapalıysa hiçbir okuma; ölçülecek yoksa tek ön sorgu, kilit yok; ön sorgu
 * düşerse sessizce çıkar; varsa {@code scheduler_lock} "pqc-watch-scan" + aynı adlı cron turu altında koşar (tur başka pod'da
 * alındıysa ölçüm yok); durma sinyali zamanlayıcının {@code sideJobsStopping}'idir.
 */
class PqcWatchScanJobTest {

    static final String CRON = "0 20 * * * *";

    PqcWatchService svc = mock(PqcWatchService.class);
    SchedulerService sched = mock(SchedulerService.class);

    PqcWatchScanJob job(boolean enabled) {
        return new PqcWatchScanJob(svc, sched, enabled, CRON);
    }

    void lockRunsInline() {
        doAnswer(inv -> { ((Runnable) inv.getArgument(1)).run(); return null; })
                .when(sched).runWithSchedulerLock(eq(PqcWatchScanJob.LOCK_NAME), any());
    }

    @Test
    void disabled_readsNothing() {
        job(false).tick();
        verifyNoInteractions(svc, sched);
    }

    @Test
    void nothingDue_noLock() {
        when(svc.now()).thenReturn(1_000L);
        when(svc.anyDue(1_000L)).thenReturn(false);
        job(true).tick();
        verify(sched, never()).runWithSchedulerLock(any(), any());
        verify(sched, never()).offloadSideJob(any());
        verify(svc, never()).runDue(anyLong(), any());
    }

    @Test
    void precheckFails_quietExit() {
        when(svc.anyDue(anyLong())).thenThrow(new RuntimeException("relation \"pqc_watch_hosts\" does not exist"));
        job(true).tick();
        verify(sched, never()).runWithSchedulerLock(any(), any());
        verify(svc, never()).runDue(anyLong(), any());
    }

    @Test
    void roundTakenElsewhere_noScan() {
        when(svc.anyDue(anyLong())).thenReturn(true);
        lockRunsInline();
        when(sched.claimCronRound(PqcWatchScanJob.LOCK_NAME, CRON, "Europe/Istanbul")).thenReturn(false);

        job(true).tick();

        verify(sched).claimCronRound("pqc-watch-scan", CRON, "Europe/Istanbul");
        verify(svc, never()).runDue(anyLong(), any());
    }

    @Test
    void roundClaimed_scansWithTheSchedulersStopSignal() {
        when(svc.now()).thenReturn(1_000L, 2_000L);
        when(svc.anyDue(1_000L)).thenReturn(true);
        lockRunsInline();
        when(sched.claimCronRound(PqcWatchScanJob.LOCK_NAME, CRON, "Europe/Istanbul")).thenReturn(true);

        job(true).tick();

        ArgumentCaptor<BooleanSupplier> stop = ArgumentCaptor.forClass(BooleanSupplier.class);
        // Ölçüm anı kilit içinde yeniden okunur (kilit beklemesi sonrası "şimdi").
        verify(svc).runDue(eq(2_000L), stop.capture());
        when(sched.sideJobsStopping()).thenReturn(true);
        assertThat(stop.getValue().getAsBoolean()).isTrue();
        when(sched.sideJobsStopping()).thenReturn(false);
        assertThat(stop.getValue().getAsBoolean()).isFalse();
    }

    @Test
    void offloaded_bodyNotRunInline_jobCarriesTheCronRound() {
        when(svc.anyDue(anyLong())).thenReturn(true);
        when(sched.offloadSideJob(any())).thenReturn(true);

        job(true).tick();

        ArgumentCaptor<SideJob> cap = ArgumentCaptor.forClass(SideJob.class);
        verify(sched).offloadSideJob(cap.capture());
        verify(sched, never()).runWithSchedulerLock(any(), any());
        verify(svc, never()).runDue(anyLong(), any());
        SideJob j = cap.getValue();
        assertThat(j.name()).isEqualTo("pqc-watch-scan");
        assertThat(j.cronRound()).isEqualTo("pqc-watch-scan");
        assertThat(j.cron()).isEqualTo(CRON);
        assertThat(j.zone()).isEqualTo("Europe/Istanbul");
        assertThat(j.heavy()).isTrue();
        assertThat(j.alreadyDone().getAsBoolean()).isFalse();
    }
}
