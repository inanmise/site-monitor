package com.sitemonitor.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Erişilebilirlik hesabının TEK kural kaynağı (R1, 2026-12-03): planlı bakım düşülür mü, SLA hedefi ve durum sayfasının
 * Durum İzleme satırları. Değerler canlı okunur ({@link AppSettingsService}, 10 sn ayar yenilemesi) — her okuyucu (kart SLA,
 * İstatistikler, Panom, durum sayfası, yönetici özeti) aynı anda aynı kuralı görür.
 *
 * <p><b>Çağıranlar bean'i {@code @Autowired(required = false)} alır; bean YOKSA (elle kurulan birim testleri) bakım
 * düşülmez</b> = bugünkü sayım — "ayar kapalı = bayt bayt aynı" böylece hiç ayar okumadan da korunur. Okuma hatası
 * varsayılana düşer (bakım düşülür; hedef 99,9).
 */
@Slf4j
@Component
public class AvailabilityPolicy {

    /** Planlı bakım erişilebilirlikten düşülür mü (BOOL, varsayılan AÇIK, GLOBAL_ONLY). */
    public static final String EXCLUDE_MAINTENANCE_KEY = "site.monitor.availability.exclude-maintenance";
    /** Kurum erişilebilirlik hedefi (%) — kart SLA, İstatistikler, Panom, Grafana eşikleri, yönetici özetinin varsayılanı. */
    public static final String SLA_TARGET_KEY = "site.monitor.sla.target-pct";
    /** Durum sayfası Durum İzleme (erişilebilirlik) satırlarını içerir mi (BOOL, varsayılan KAPALI, GLOBAL_ONLY). */
    public static final String STATUS_PAGE_UPTIME_KEY = "site.monitor.status-page.include-uptime";
    public static final double DEFAULT_SLA_TARGET = 99.9;

    private final AppSettingsService settings;

    public AvailabilityPolicy(AppSettingsService settings) {
        this.settings = settings;
    }

    /** Planlı bakım düşülsün mü; okunamazsa varsayılan (true). */
    public boolean excludeMaintenance() {
        try {
            return settings == null || settings.getBoolean(EXCLUDE_MAINTENANCE_KEY, true);
        } catch (RuntimeException e) {
            log.debug("Erişilebilirlik bakım ayarı okunamadı: {}", e.getClass().getSimpleName());
            return true;
        }
    }

    /** Kurum SLA hedefi (%), 0–100 aralığına kırpılır; okunamazsa / bozuksa {@value #DEFAULT_SLA_TARGET}. */
    public double slaTarget() {
        return slaTargetOf(settings);
    }

    /** Durum sayfası Durum İzleme satırlarını içerir mi; okunamazsa false. */
    public boolean statusPageIncludesUptime() {
        try {
            return settings != null && settings.getBoolean(STATUS_PAGE_UPTIME_KEY, false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Statik kural: ayar servisi yoksa / okunamazsa varsayılan hedef; NaN / aralık dışı kırpılır. */
    public static double slaTargetOf(AppSettingsService settings) {
        double v;
        try {
            v = settings == null ? DEFAULT_SLA_TARGET : settings.getDouble(SLA_TARGET_KEY, DEFAULT_SLA_TARGET);
        } catch (RuntimeException e) {
            v = DEFAULT_SLA_TARGET;
        }
        if (Double.isNaN(v) || Double.isInfinite(v)) return DEFAULT_SLA_TARGET;
        return Math.max(0d, Math.min(100d, v));
    }

    /** Elle kurulan servisler için: politika yoksa bakım düşülmez (bugünkü sayım). */
    public static boolean excludes(AvailabilityPolicy p) {
        return p != null && p.excludeMaintenance();
    }
}
