package com.sitemonitor.service.yearreview;

import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Biten yılın Yıl Özeti'ni dondurur (2026-12-31). Saatlik tik; dondurulacak yıl yoksa ucuz ön denetimle döner (kilit yok).
 * Varsa gövde yan iş koşucusunda {@code scheduler_lock} {@value #LOCK_NAME} altında koşar ve her yılı
 * {@link YearReviewService#freezeIfAbsent(int)} ile yazar — anlık görüntü satırının birincil anahtarı (yıl) iki pod'un aynı
 * yılı iki kez yazmasını engeller; kilit içinde var olan satır yeniden denetlenir. İlk deneme yıl+1'in 1 Ocak 06:00'ından
 * (İstanbul, gece toplaması bittikten) sonradır; yılın son gününün izleme özeti henüz yoksa ya da bir bölüm okunamadı / eksik
 * kaldıysa {@link YearReviewService#graceEnd(int)} (2 Ocak 06:00) dolana dek her saat yeniden denenir, sonra eksik bölüm
 * işaretlenerek dondurulur.
 */
@Slf4j
@Component
public class YearReviewFreezeJob {

    public static final String LOCK_NAME = "year-review-freeze";
    static final String CRON = "${site.monitor.year-review.freeze-cron:0 40 * * * *}";
    static final String ZONE = "Europe/Istanbul";

    private final YearReviewService service;
    private final SchedulerService schedulerService;
    private final boolean enabled;
    /** Dondurmadan önce yılın son ayının ekran özetini tazeler (yoksa atlanır). */
    private PageUsageMonthlyJob pageUsageMonthly;

    public YearReviewFreezeJob(YearReviewService service, SchedulerService schedulerService,
                               @Value("${site.monitor.year-review.freeze-enabled:true}") boolean enabled) {
        this.service = service;
        this.schedulerService = schedulerService;
        this.enabled = enabled;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPageUsageMonthly(PageUsageMonthlyJob pageUsageMonthly) {
        this.pageUsageMonthly = pageUsageMonthly;
    }

    @Scheduled(cron = CRON, zone = ZONE)
    public void tick() {
        if (!enabled) return;
        List<Integer> due;
        try {
            due = service.yearsToFreeze();
        } catch (Exception e) {
            log.debug("Yıl Özeti dondurma denetimi okunamadı: {}", e.toString());
            return;
        }
        if (due.isEmpty()) return;
        Runnable body = () -> schedulerService.runWithSchedulerLock(LOCK_NAME, this::freezeDue);
        SideJob job = SideJob.cron(LOCK_NAME, true, null, CRON, ZONE, this::nothingDue, body);
        if (!schedulerService.offloadSideJob(job)) body.run();
    }

    /** Kilit içinde: dondurulacak her yılı (yeniden okuyarak) dondurur; bir yılın hatası diğerlerini durdurmaz. */
    void freezeDue() {
        List<Integer> due;
        try {
            due = service.yearsToFreeze();
        } catch (Exception e) {
            log.warn("Yıl Özeti dondurma listesi okunamadı: {}", e.getClass().getSimpleName());
            return;
        }
        for (Integer year : due) {
            if (pageUsageMonthly != null) {
                try {
                    pageUsageMonthly.refreshYearEnd(year);
                } catch (Exception e) {
                    log.debug("Yıl sonu ekran özeti tazelenemedi ({}): {}", year, e.toString());
                }
            }
            try {
                if (service.freezeIfAbsent(year)) {
                    log.info("Yıl Özeti {} donduruldu (anlık görüntü yazıldı)", year);
                }
            } catch (Exception e) {
                log.warn("Yıl Özeti {} dondurulamadı — sonraki saatte yeniden denenecek: {}", year, e.getClass().getSimpleName());
            }
        }
    }

    private boolean nothingDue() {
        try {
            return service.yearsToFreeze().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }
}
