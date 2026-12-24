package com.sitemonitor.service.crypto;

import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.schedule.SideJob;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Kuantum geçişi günlük görüntü işi (paket D2, {@code CertHealthSnapshotJob} deseni): kapalıysa hiçbir okuma; bugün
 * yazılmışsa tek ön sorgu, kilit yok; ön sorgu düşerse sessizce çıkar; değilse {@code scheduler_lock} "pqc-snapshot" altında
 * kilit içinde yeniden sorup yazar; yan iş koşucusu işi alırsa gövde satır içi koşmaz.
 */
class PqcSnapshotJobTest {

    PqcDailyService svc = mock(PqcDailyService.class);
    SchedulerService sched = mock(SchedulerService.class);

    @Test
    void disabled_readsNothing() {
        new PqcSnapshotJob(svc, sched, false).tick();
        verifyNoInteractions(svc, sched);
    }

    @Test
    void alreadyWritten_noLock() {
        when(svc.snapshotWritten(any())).thenReturn(true);
        new PqcSnapshotJob(svc, sched, true).tick();
        verify(svc).snapshotWritten(any());
        verify(sched, never()).runWithSchedulerLock(any(), any());
        verify(sched, never()).offloadSideJob(any());
        verify(svc, never()).writeDailySnapshot(any());
    }

    @Test
    void precheckFails_quietExit() {
        when(svc.snapshotWritten(any())).thenThrow(new RuntimeException("relation \"pqc_daily\" does not exist"));
        new PqcSnapshotJob(svc, sched, true).tick();
        verify(sched, never()).runWithSchedulerLock(any(), any());
        verify(sched, never()).offloadSideJob(any());
        verify(svc, never()).writeDailySnapshot(any());
    }

    @Test
    void notWritten_writesUnderLock_inlineWhenNotOffloaded() {
        when(svc.snapshotWritten(any())).thenReturn(false);
        doAnswer(inv -> { ((Runnable) inv.getArgument(1)).run(); return null; })
                .when(sched).runWithSchedulerLock(eq(PqcSnapshotJob.LOCK_NAME), any());

        new PqcSnapshotJob(svc, sched, true).tick();

        verify(sched).runWithSchedulerLock(eq("pqc-snapshot"), any());
        verify(svc).writeDailySnapshot(any());
    }

    @Test
    void writtenByAnotherPodWhileWaitingForTheLock_noSecondWrite() {
        // Ön kapı "yazılmamış" der, kilit içindeki yeniden soru "yazılmış" → yazım yok.
        when(svc.snapshotWritten(any())).thenReturn(false, true);
        doAnswer(inv -> { ((Runnable) inv.getArgument(1)).run(); return null; })
                .when(sched).runWithSchedulerLock(eq(PqcSnapshotJob.LOCK_NAME), any());

        new PqcSnapshotJob(svc, sched, true).tick();

        verify(svc, times(2)).snapshotWritten(any());
        verify(svc, never()).writeDailySnapshot(any());
    }

    @Test
    void offloaded_bodyNotRunInline_jobIsTheGuardedCronSideJob() {
        when(svc.snapshotWritten(any())).thenReturn(false);
        when(sched.offloadSideJob(any())).thenReturn(true);

        new PqcSnapshotJob(svc, sched, true).tick();

        ArgumentCaptor<SideJob> job = ArgumentCaptor.forClass(SideJob.class);
        verify(sched).offloadSideJob(job.capture());
        verify(sched, never()).runWithSchedulerLock(any(), any());
        verify(svc, never()).writeDailySnapshot(any());
        SideJob j = job.getValue();
        assertThat(j.name()).isEqualTo("pqc-snapshot");
        assertThat(j.heavy()).isTrue();
        assertThat(j.zone()).isEqualTo("Europe/Istanbul");
        assertThat(j.cronRound()).isNull();
        // Ertelenmiş deneme ön kontrolü = bugünün satırı var mı (aynı servis sorusu).
        when(svc.snapshotWritten(any())).thenReturn(true);
        assertThat(j.alreadyDone().getAsBoolean()).isTrue();
        // Koşucu gövdeyi çalıştırdığında kilit altında koşar.
        j.body().run();
        verify(sched).runWithSchedulerLock(eq("pqc-snapshot"), any());
    }
}
