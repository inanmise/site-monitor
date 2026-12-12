package com.sitemonitor.service.crypto;

import com.sitemonitor.service.SchedulerService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Kuantum geçişi hazırlığının GÜNLÜK görüntüsü (2026-12-11, paket D2) — {@code CertHealthSnapshotJob}'un birebir deseni:
 * saatlik tık ({@code site.monitor.pqc.snapshot-cron}, varsayılan her saatin 40. dakikası, İstanbul); bugünün kurum satırı
 * varsa TEK küçük sorguyla, kilit almadan çıkar. Değilse iş yan iş koşucusunda, {@code scheduler_lock}
 * ({@value #LOCK_NAME}) altında koşar (çok pod'da tek pod hesaplar); yazım {@code ON CONFLICT DO NOTHING} ile gün × kova
 * tek satırdır. Bildirim / alarm üretmez.
 */
@Slf4j
@Component
public class PqcSnapshotJob {

    public static final String LOCK_NAME = "pqc-snapshot";
    static final String CRON = "${site.monitor.pqc.snapshot-cron:0 40 * * * *}";

    private final PqcDailyService service;
    private final SchedulerService schedulerService;
    private final boolean enabled;

    public PqcSnapshotJob(PqcDailyService service, SchedulerService schedulerService,
                          @Value("${site.monitor.pqc.snapshot-enabled:true}") boolean enabled) {
        this.service = service;
        this.schedulerService = schedulerService;
        this.enabled = enabled;
    }

    @Scheduled(cron = CRON, zone = "Europe/Istanbul")
    public void tick() {
        if (!enabled) return;
        Instant now = Instant.now();
        try {
            if (service.snapshotWritten(now)) return;
        } catch (Exception e) {
            log.debug("Kuantum geçişi görüntü ön kapısı okunamadı (tablo henüz yok?): {}", e.getMessage());
            return;
        }
        Runnable body = () -> schedulerService.runWithSchedulerLock(LOCK_NAME, () -> {
            if (!service.snapshotWritten(now)) service.writeDailySnapshot(now);
        });
        com.sitemonitor.service.schedule.SideJob job = com.sitemonitor.service.schedule.SideJob.cron(LOCK_NAME, true, null,
                CRON, "Europe/Istanbul", () -> service.snapshotWritten(now), body);
        if (!schedulerService.offloadSideJob(job)) body.run();
    }
}
