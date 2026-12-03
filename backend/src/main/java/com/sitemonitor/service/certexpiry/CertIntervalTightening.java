package com.sitemonitor.service.certexpiry;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/**
 * Seyrek kontrol edilen sertifikada bitiş / hata yaklaşınca sıklaştırma (2026-12-03, S1 madde 2) — TEK kural kaynağı
 * (süpürme süzgeci {@code SchedulerService.dueForScheduledSweep}, Pano satırı {@code interval_tightened} ve sağlık
 * panelinin "sıradaki kontrol" alanı aynı kararı kullanır).
 *
 * <p>Alan başına kontrol sıklığı ({@code check_interval_hours} 6 / 12 / 24 / 168) dolu kayıt, son kontrolünden o kadar
 * saat geçmeden saatlik süpürmeye GİRMEZ — durumu ne olursa olsun: haftalık kontrol edilen sertifika yenilendiğinde alarm
 * bir hafta açık kalıp her gün yeniden bildirim gönderebiliyordu. Ayar {@link #KEY} AÇIKKEN (varsayılan KAPALI) şu kayıtlar
 * aralığı beklemeden her saatlik turda kontrol edilir (yalnız EK kontrol olur; hiçbir kontrol atlanmaz):
 * <ol>
 *   <li>{@link #ERROR} — son kontrol hatalı (sertifika okunamadı);</li>
 *   <li>{@link #ALERT} — kaydın açık bir sertifika alarmı var;</li>
 *   <li>{@link #EXPIRY} — kalan gün kaydın tier uyarı eşiğinin içinde (dolmuş dahil);</li>
 *   <li>{@link #PLAN} — yenileme planı günü bugünden en çok 1 gün uzakta (İstanbul günü).</li>
 * </ol>
 * Taban: sıklaştırılan kayıt son kontrolünden {@link #FLOOR} geçmeden yeniden alınmaz (elle "Şimdi kontrol et" hemen
 * ardından gelen saatlik tur ikinci el sıkışma yapmaz) — sıklaştırma hiçbir kaydı saatlikten sık kontrol ettirmez.
 */
public final class CertIntervalTightening {

    /** Ayar anahtarı (GLOBAL_ONLY, canlı, varsayılan false). */
    public static final String KEY = "site.monitor.cert.interval-tighten";

    public static final String ERROR = "error";
    public static final String ALERT = "alert";
    public static final String EXPIRY = "expiry";
    public static final String PLAN = "plan";

    /** Sıklaştırılan kaydın iki kontrolü arasındaki en kısa süre. */
    public static final Duration FLOOR = Duration.ofMinutes(55);

    /** Plan gününe yakınlık (gün). */
    static final int PLAN_WINDOW_DAYS = 1;

    static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");

    private CertIntervalTightening() {}

    /**
     * Sıklaştırma nedeni ya da null. Öncelik: hata → açık alarm → süre → plan.
     *
     * @param status          son kontrolün durumu ({@code error} = okunamadı)
     * @param daysRemaining   son kontrolün kalan günü (hatalı kontrolde null)
     * @param tierWarnDays    kaydın tier uyarı eşiği (gün)
     * @param openCertAlarm   kaydın açık sertifika alarmı var mı
     * @param plannedDay      yenileme planı günü ({@code yyyy-MM-dd}) ya da null
     * @param today           bugün (İstanbul)
     */
    public static String reason(String status, Integer daysRemaining, int tierWarnDays, boolean openCertAlarm,
                                String plannedDay, LocalDate today) {
        if ("error".equals(status)) return ERROR;
        if (openCertAlarm) return ALERT;
        if (daysRemaining != null && daysRemaining <= tierWarnDays) return EXPIRY;
        if (nearPlan(plannedDay, today)) return PLAN;
        return null;
    }

    /**
     * Kalan gün OKUMA anında bitişten (S1 inceleme L1): saklı {@code days_remaining} son kontrol anındadır ve haftalık
     * kayıtta 7 güne kadar eski olabilir — kayıt süre penceresine geç girerdi. Bitiş çözülemezse saklı değer.
     */
    public static Integer daysLeft(String notAfter, Integer storedDays, Instant now) {
        Integer d = now == null ? null : CertLastKnown.daysUntil(notAfter, now);
        return d != null ? d : storedDays;
    }

    /** Plan günü bugünden en çok {@link #PLAN_WINDOW_DAYS} gün uzakta mı; günü çözülemezse hayır. */
    static boolean nearPlan(String plannedDay, LocalDate today) {
        if (plannedDay == null || plannedDay.length() < 10 || today == null) return false;
        try {
            LocalDate p = LocalDate.parse(plannedDay.substring(0, 10));
            return Math.abs(ChronoUnit.DAYS.between(today, p)) <= PLAN_WINDOW_DAYS;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Bugün (İstanbul). */
    public static LocalDate today(Instant now) {
        return now.atZone(ZONE).toLocalDate();
    }

    /** Taban: son kontrol {@link #FLOOR}'dan eski mi (bilinmiyorsa evet). */
    public static boolean pastFloor(Instant lastCheck, Instant now) {
        return lastCheck == null || !lastCheck.plus(FLOOR).isAfter(now);
    }
}
