package com.sitemonitor.service.noise;

import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.schedule.SideJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Otomatik seviye yükseltme turu (İ2 §8, VARSAYILAN KAPALI): ayar 0 / aralık dışı iken zamanlayıcıya hiç dokunmaz; zamanlayıcı
 * yoksa ya da kapanıyorsa çıkar; açıkken gövde {@code scheduler_lock} "alert-auto-raise" altında {@code autoRaiseDue}'yu
 * çağırır; gövdenin hatası tıkı düşürmez (sonraki turda yeniden).
 */
class AutoRaiseJobTest {

    AppSettingsService settings = mock(AppSettingsService.class);
    EscalationService escalation = mock(EscalationService.class);
    SchedulerService sched = mock(SchedulerService.class);
    @SuppressWarnings("unchecked")
    ObjectProvider<SchedulerService> provider = mock(ObjectProvider.class);
    AutoRaiseJob job;

    @BeforeEach
    void setUp() {
        when(provider.getIfAvailable()).thenReturn(sched);
        job = new AutoRaiseJob(settings, escalation, provider);
    }

    void raiseMinutes(int m) {
        when(settings.getInt(eq(AlertNoiseSettings.KEY_RAISE_MINUTES), anyInt())).thenReturn(m);
    }

    void lockRunsInline() {
        doAnswer(inv -> Optional.ofNullable(((Supplier<?>) inv.getArgument(1)).get()))
                .when(sched).callWithSchedulerLock(eq(AutoRaiseJob.LOCK), any(Supplier.class));
    }

    @Test
    void off_neverTouchesTheScheduler() {
        raiseMinutes(0);
        job.scheduledRun();
        raiseMinutes(5);          // aralık dışı (< 15) okunurken KAPALI sayılır
        job.scheduledRun();
        raiseMinutes(20_000);     // aralık dışı (> 10080)
        job.scheduledRun();
        verifyNoInteractions(provider, sched, escalation);
    }

    @Test
    void noSchedulerOrStopping_nothingRuns() {
        raiseMinutes(30);
        when(provider.getIfAvailable()).thenReturn(null);
        job.scheduledRun();
        verifyNoInteractions(escalation);

        when(provider.getIfAvailable()).thenReturn(sched);
        when(sched.sideJobsStopping()).thenReturn(true);
        job.scheduledRun();
        verify(sched, never()).offloadSideJob(any());
        verify(sched, never()).callWithSchedulerLock(any(), any(Supplier.class));
        verifyNoInteractions(escalation);
    }

    @Test
    void on_inlineWhenNotOffloaded_runsUnderTheLock() {
        raiseMinutes(30);
        lockRunsInline();

        job.scheduledRun();

        verify(sched).callWithSchedulerLock(eq("alert-auto-raise"), any(Supplier.class));
        verify(escalation).autoRaiseDue(any());
    }

    @Test
    void offloaded_fixedDelaySideJob_bodyRunsUnderTheLock() {
        raiseMinutes(30);
        ReflectionTestUtils.setField(job, "tickMs", 10_000L);
        when(sched.offloadSideJob(any())).thenReturn(true);

        job.scheduledRun();

        ArgumentCaptor<SideJob> cap = ArgumentCaptor.forClass(SideJob.class);
        verify(sched).offloadSideJob(cap.capture());
        verify(escalation, never()).autoRaiseDue(any());
        SideJob j = cap.getValue();
        assertThat(j.name()).isEqualTo("alert-auto-raise");
        assertThat(j.fixedDelayMs()).isEqualTo(30_000L);     // alt sınır 30 sn (10 sn tık yükseltilir)
        assertThat(j.cronRound()).isNull();

        lockRunsInline();
        j.body().run();
        verify(escalation).autoRaiseDue(any());
    }

    @Test
    void lockFailureIsSwallowed_nextTickRetries() {
        raiseMinutes(30);
        when(sched.callWithSchedulerLock(eq(AutoRaiseJob.LOCK), any(Supplier.class)))
                .thenThrow(new IllegalStateException("db down"));

        assertThatCode(job::scheduledRun).doesNotThrowAnyException();
        assertThatCode(() -> job.runLocked(sched)).doesNotThrowAnyException();
        verify(escalation, never()).autoRaiseDue(any());
    }
}
