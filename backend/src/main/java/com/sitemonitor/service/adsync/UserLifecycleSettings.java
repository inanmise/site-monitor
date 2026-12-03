package com.sitemonitor.service.adsync;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.util.Msg;
import org.springframework.scheduling.support.CronExpression;

import java.util.List;

/**
 * Kişi yaşam döngüsü ayarları (Y2, 2026-12-03) — grup {@code user-lifecycle} (Ayarlar → Genel → "Kullanıcı yaşam döngüsü"),
 * HEPSİ GLOBAL_ONLY, CANLI okunur. Anahtar adları KALICIDIR.
 *
 * <ul>
 *   <li>{@link #KEY_ENABLED} — gece AD hesap eşitlemesi (varsayılan AÇIK; yalnız LDAP yapılandırılmış ve etkinse koşar);</li>
 *   <li>{@link #KEY_CRON} — eşitleme saati (Europe/Istanbul, 6 alanlı Spring cron; boş = {@link #DEFAULT_CRON});</li>
 *   <li>{@link #KEY_MAX_PCT} / {@link #KEY_MAX_MIN} — güvenlik eşiği: etkilenen ≥ en az VE oran &gt; yüzde → tur durur;</li>
 *   <li>{@link #KEY_GRANT_NOTICE} — süresi yaklaşan erişim paylaşımı hatırlatması (varsayılan KAPALI; kapalı = bugünkü).</li>
 * </ul>
 */
public final class UserLifecycleSettings {

    private UserLifecycleSettings() {}

    public static final String KEY_ENABLED = "site.monitor.ad-sync.enabled";
    public static final String KEY_CRON = "site.monitor.ad-sync.cron";
    public static final String KEY_MAX_PCT = "site.monitor.ad-sync.max-deactivate-pct";
    public static final String KEY_MAX_MIN = "site.monitor.ad-sync.max-deactivate-min";
    public static final String KEY_GRANT_NOTICE = "site.monitor.team-access.expiry-notice";

    public static final List<String> KEYS = List.of(KEY_ENABLED, KEY_CRON, KEY_MAX_PCT, KEY_MAX_MIN, KEY_GRANT_NOTICE);

    public static final String DEFAULT_CRON = "0 30 2 * * *";
    public static final int DEFAULT_MAX_PCT = 10;
    public static final int DEFAULT_MAX_MIN = 5;
    public static final int PCT_MIN = 1;
    public static final int PCT_MAX = 100;
    public static final int MIN_MIN = 1;
    public static final int MIN_MAX = 10_000;

    public static boolean isKey(String key) {
        return key != null && KEYS.contains(key);
    }

    /** Kayıt kuralı (boş değer = varsayılana dön, denetlenmez). Alan adı = tam anahtar. */
    public static void validate(String key, String val) {
        if (val == null || val.isBlank()) return;
        String v = val.strip();
        switch (key) {
            case KEY_CRON -> {
                if (!validCron(v)) throw new FieldValidationException(key, Msg.t(
                        "Cron ifadesi geçersiz — saniye dâhil 6 alan yazın (ör. 0 30 2 * * * = her gece 02:30).",
                        "Invalid cron expression — write 6 fields including seconds (e.g. 0 30 2 * * * = every night at 02:30)."));
            }
            case KEY_MAX_PCT -> range(key, v, PCT_MIN, PCT_MAX);
            case KEY_MAX_MIN -> range(key, v, MIN_MIN, MIN_MAX);
            default -> { }
        }
    }

    public static boolean validCron(String v) {
        if (v == null || v.isBlank() || v.length() > 120) return false;
        try {
            CronExpression.parse(v.strip());
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void range(String key, String v, int lo, int hi) {
        int n;
        try {
            n = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new FieldValidationException(key, Msg.t("Tam sayı yazın (" + lo + "–" + hi + ").",
                    "Enter a whole number (" + lo + "–" + hi + ")."));
        }
        if (n < lo || n > hi) throw new FieldValidationException(key, Msg.t("Değer " + lo + "–" + hi + " arasında olmalı.",
                "The value must be between " + lo + " and " + hi + "."));
    }

    /** Okumada sıkıştırma: aralık dışı / okunamaz → varsayılan. */
    public static int clamp(int v, int lo, int hi, int def) {
        return v < lo || v > hi ? def : v;
    }
}
