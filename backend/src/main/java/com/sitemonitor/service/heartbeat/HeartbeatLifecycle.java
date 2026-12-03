package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.repository.HeartbeatMonitorRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Nabız izleme yaşam döngüsü kancaları (2026-11-26) — denetleyici (oluştur / güncelle / geri yükle / toplu), tatil takvimi
 * kaydı ve tohum / 10 yıl doldurma işleri çağırır. Hepsi HEDEFLİ, koşullu UPDATE'tir; hiçbiri karar vermez (karar liderin
 * taramasında, {@link HeartbeatEvaluator}).
 *
 * <ul>
 *   <li>Zamanlama değişti / geri yüklendi: yalnız {@code due_ms} silinir — çapa SIFIRLANMAZ (gerçek gecikme gizlenmez; daha
 *       uzun aralık LATE'i doğal yoldan kapatır).</li>
 *   <li>Devam ettirildi: {@code armed_ms = şimdi} — duraklatılmış süre gecikme sayılmaz.</li>
 *   <li>Tatil takvimi değişti: tatillerde beklemeyen izlemelerin {@code due_ms}'i silinir (tarama zaten yeniden hesaplar —
 *       yalnız arayüz önbelleği taze kalsın).</li>
 * </ul>
 *
 * Hatalar yutulur (WARN) — kayıt / takvim işlemi bu kancalar yüzünden düşmez; tarama bir sonraki turda doğru değeri yazar.
 */
@Slf4j
@Service
public class HeartbeatLifecycle {

    private final HeartbeatMonitorRepository repo;
    private final HeartbeatClock clock;

    public HeartbeatLifecycle(HeartbeatMonitorRepository repo, HeartbeatClock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    /** Zamanlama değişti: yalnız önbellek (vade) silinir. */
    public void scheduleChanged(Long id) {
        if (id == null) return;
        try {
            repo.clearDue(id);
        } catch (RuntimeException e) {
            log.warn("Nabız izlemesi vade önbelleği silinemedi (izleme={}): {}", id, e.getClass().getSimpleName());
        }
    }

    /** Etkinlik değişti: devam ettirilince bekleme şimdiden başlar. Duraklatmada alarmları denetleyici kapatır. */
    public void activeChanged(Long id, boolean active) {
        if (id == null || !active) return;
        try {
            repo.rearm(id, clock.nowMs());
        } catch (RuntimeException e) {
            log.warn("Nabız izlemesi yeniden kurulamadı (izleme={}): {}", id, e.getClass().getSimpleName());
        }
    }

    /** Tatil takvimi değişti: tatillerde beklemeyen etkin izlemelerin vade önbelleği silinir. */
    public void calendarChanged() {
        try {
            int n = 0;
            for (HeartbeatMonitor m : repo.findByActiveTrue()) {
                if (!Boolean.TRUE.equals(m.getSkipHolidays())) continue;
                repo.clearDue(m.getId());
                n++;
            }
            if (n > 0) log.info("Tatil takvimi değişti: {} nabız izlemesinin beklenen anı yeniden hesaplanacak", n);
        } catch (RuntimeException e) {
            log.warn("Tatil takvimi değişikliği nabız izlemelerine uygulanamadı: {}", e.getClass().getSimpleName());
        }
    }

    /** Yeni izlemenin kurulma anı (veritabanı saatiyle). */
    public long armedNow() {
        return clock.nowMs();
    }
}
