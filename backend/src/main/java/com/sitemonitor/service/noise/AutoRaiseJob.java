package com.sitemonitor.service.noise;

import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * Otomatik seviye yükseltme turu (İ2 §8, 2026-12-03; VARSAYILAN KAPALI). Dakikada bir, kümede tek pod
 * ({@code scheduler_lock} {@value #LOCK}); gövde {@link EscalationService#autoRaiseDue}. Ayar 0 iken tek bellek okumasıyla döner.
 */
@Slf4j
@Service
public class AutoRaiseJob {

    /** Kilit ve yan iş adı — yayından sonra DEĞİŞTİRİLMEZ. */
    static final String LOCK = "alert-auto-raise";

    private final AppSettingsService appSettings;
    private final EscalationService escalation;
    private final ObjectProvider<SchedulerService> scheduler;

    @Value("${site.monitor.alerts.auto-raise.tick-ms:60000}")
    private long tickMs = 60_000L;

    public AutoRaiseJob(AppSettingsService appSettings, EscalationService escalation, ObjectProvider<SchedulerService> scheduler) {
        this.appSettings = appSettings;
        this.escalation = escalation;
        this.scheduler = scheduler;
    }

    @Scheduled(initialDelayString = "${site.monitor.alerts.auto-raise.initial-delay-ms:150000}",
            fixedDelayString = "${site.monitor.alerts.auto-raise.tick-ms:60000}")
    public void scheduledRun() {
        if (!AlertNoiseSettings.read(appSettings).raiseEnabled()) return;
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping()) return;
        Runnable body = () -> runLocked(s);
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, Math.max(30_000L, tickMs), body))) body.run();
    }

    void runLocked(SchedulerService s) {
        try {
            s.callWithSchedulerLock(LOCK, () -> escalation.autoRaiseDue(Instant.now()));
        } catch (RuntimeException e) {
            log.warn("Otomatik seviye yükseltme turu başarısız (sonraki turda yeniden): {}", e.toString());
        }
    }
}
