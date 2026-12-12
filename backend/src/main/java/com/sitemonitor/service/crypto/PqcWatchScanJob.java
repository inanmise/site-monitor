package com.sitemonitor.service.crypto;

import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Tedarikçi listesinin GÜNLÜK ölçümü (2026-12-11, kuantum geçişi paket B). Saatlik tık
 * ({@code site.monitor.pqc.watch-cron}, varsayılan her saatin 20. dakikası, İstanbul); bugün ölçülecek (ya da yarıda
 * kalmış) ana bilgisayar yoksa TEK küçük sorguyla, kilit almadan çıkar. Varsa gövde yan iş koşucusunda, cron turu
 * {@value #LOCK_NAME} (küme genelinde tetik başına bir kez) + {@code scheduler_lock} {@value #LOCK_NAME} altında koşar; asıl
 * tekillik ana bilgisayar × gün satırının talebidir ({@link PqcWatchService#runDue}). Bildirim / alarm ÜRETMEZ.
 */
@Slf4j
@Component
public class PqcWatchScanJob {

    public static final String LOCK_NAME = "pqc-watch-scan";
    static final String ZONE = "Europe/Istanbul";
    static final String CRON = "${site.monitor.pqc.watch-cron:0 20 * * * *}";

    private final PqcWatchService service;
    private final SchedulerService schedulerService;
    private final boolean enabled;
    private final String cron;

    public PqcWatchScanJob(PqcWatchService service, SchedulerService schedulerService,
                           @Value("${site.monitor.pqc.watch-enabled:true}") boolean enabled,
                           @Value(CRON) String cron) {
        this.service = service;
        this.schedulerService = schedulerService;
        this.enabled = enabled;
        this.cron = cron;
    }

    @Scheduled(cron = CRON, zone = ZONE)
    public void tick() {
        if (!enabled) return;
        long now = service.now();
        try {
            if (!service.anyDue(now)) return;
        } catch (Exception e) {
            log.debug("Tedarikçi listesi ön kapısı okunamadı (tablo henüz yok?): {}", e.getMessage());
            return;
        }
        Runnable body = () -> schedulerService.runWithSchedulerLock(LOCK_NAME, () -> {
            if (!schedulerService.claimCronRound(LOCK_NAME, cron, ZONE)) return;
            service.runDue(service.now(), schedulerService::sideJobsStopping);
        });
        SideJob job = SideJob.cron(LOCK_NAME, true, LOCK_NAME, cron, ZONE, () -> false, body);
        if (!schedulerService.offloadSideJob(job)) body.run();
    }
}
