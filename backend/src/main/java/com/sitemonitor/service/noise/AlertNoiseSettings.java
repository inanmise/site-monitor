package com.sitemonitor.service.noise;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.util.Msg;

import java.util.List;
import java.util.Set;

/**
 * Alarm gürültüsü ve ulaşma ayarları (İ2, 2026-12-03) — Ayarlar → Genel → "Alarm gürültüsü ve ulaşma" (grup
 * {@value #GROUP}). Hepsi kurum geneli (GLOBAL_ONLY), canlı okunur ve bildirim davranışını değiştirdikleri için
 * VARSAYILAN KAPALIDIR: kapalıyken ilgili iş tek bellek okumasıyla döner, akış bayt bayt aynı kalır.
 *
 * <ul>
 *   <li><b>Titreşim freni</b> (§14): aynı alarm anahtarı (alan adı + tür) son {@link #KEY_FLAP_WINDOW_HOURS} saatte
 *       {@link #KEY_FLAP_MIN} kez açıldıysa yeni açılış tek tek bildirilmez; kapanış için {@link #KEY_FLAP_STABLE_MIN} dakika
 *       kesintisiz sağlıklı sonuç beklenir.</li>
 *   <li><b>Otomatik seviye yükseltme</b> (§8): {@link #KEY_RAISE_MINUTES} dakika onaysız açık kalan kesinti alarmı
 *       {@link #KEY_RAISE_LEVEL} seviyesine yükselir (0 = kapalı).</li>
 *   <li><b>Ulaşmayan alarm ağı</b> (§11): hiçbir kanaldan teslim edilmemiş YÜKSEK / KRİTİK alarm sahip takımın liderine +
 *       nöbetçisine (ikisi de yoksa global yöneticilere) alarm başına bir kez bildirilir.</li>
 * </ul>
 *
 * Kayıt doğrulaması {@link #validate} ({@code AppSettingsService.validate} çağırır; alan hatası TAM anahtar); okuma
 * {@link #read} aralık dışı değeri varsayılana sıkıştırır (bozuk kayıt hiçbir işi kırmaz).
 */
public final class AlertNoiseSettings {

    private AlertNoiseSettings() {}

    public static final String GROUP = "alert-noise";

    public static final String KEY_FLAP_ENABLED = "site.monitor.alerts.flap.enabled";
    public static final String KEY_FLAP_MIN = "site.monitor.alerts.flap.min-openings";
    public static final String KEY_FLAP_WINDOW_HOURS = "site.monitor.alerts.flap.window-hours";
    public static final String KEY_FLAP_STABLE_MIN = "site.monitor.alerts.flap.stable-minutes";
    public static final String KEY_RAISE_MINUTES = "site.monitor.alerts.auto-raise.minutes";
    public static final String KEY_RAISE_LEVEL = "site.monitor.alerts.auto-raise.level";
    public static final String KEY_NET_ENABLED = "site.monitor.alerts.unreached-net.enabled";
    public static final String KEY_NET_MIN_LEVEL = "site.monitor.alerts.unreached-net.min-level";
    public static final String KEY_NET_GRACE = "site.monitor.alerts.unreached-net.grace-minutes";

    /** Katalog sırası (ekran sırası). */
    public static final List<String> KEYS = List.of(
            KEY_FLAP_ENABLED, KEY_FLAP_MIN, KEY_FLAP_WINDOW_HOURS, KEY_FLAP_STABLE_MIN,
            KEY_RAISE_MINUTES, KEY_RAISE_LEVEL,
            KEY_NET_ENABLED, KEY_NET_MIN_LEVEL, KEY_NET_GRACE);

    public static final List<String> LEVELS = List.of("HIGH", "CRITICAL");

    public static final int DEFAULT_FLAP_MIN = 4, FLAP_MIN_LO = 3, FLAP_MIN_HI = 50;
    public static final int DEFAULT_FLAP_WINDOW = 2, FLAP_WINDOW_LO = 1, FLAP_WINDOW_HI = 24;
    public static final int DEFAULT_FLAP_STABLE = 15, FLAP_STABLE_LO = 0, FLAP_STABLE_HI = 240;
    public static final int RAISE_LO = 15, RAISE_HI = 10_080;
    public static final int DEFAULT_NET_GRACE = 10, NET_GRACE_LO = 5, NET_GRACE_HI = 120;

    private static final Set<String> KEY_SET = Set.copyOf(KEYS);

    public static boolean isKey(String key) {
        return key != null && KEY_SET.contains(key);
    }

    /** Canlı ayarların sıkıştırılmış görüntüsü. */
    public record Config(boolean flapEnabled, int flapMinOpenings, int flapWindowHours, int flapStableMinutes,
                         int raiseMinutes, String raiseLevel,
                         boolean netEnabled, String netMinLevel, int netGraceMinutes) {
        public boolean raiseEnabled() { return raiseMinutes > 0; }

        public static Config off() {
            return new Config(false, DEFAULT_FLAP_MIN, DEFAULT_FLAP_WINDOW, DEFAULT_FLAP_STABLE, 0, "HIGH",
                    false, "HIGH", DEFAULT_NET_GRACE);
        }
    }

    /** Canlı okuma — okuma hatası = kapalı (hiçbir iş bozuk değerle koşmaz). */
    public static Config read(AppSettingsService s) {
        if (s == null) return Config.off();
        try {
            return new Config(
                    s.getBoolean(KEY_FLAP_ENABLED, false),
                    clamp(s.getInt(KEY_FLAP_MIN, DEFAULT_FLAP_MIN), FLAP_MIN_LO, FLAP_MIN_HI, DEFAULT_FLAP_MIN),
                    clamp(s.getInt(KEY_FLAP_WINDOW_HOURS, DEFAULT_FLAP_WINDOW), FLAP_WINDOW_LO, FLAP_WINDOW_HI, DEFAULT_FLAP_WINDOW),
                    clamp(s.getInt(KEY_FLAP_STABLE_MIN, DEFAULT_FLAP_STABLE), FLAP_STABLE_LO, FLAP_STABLE_HI, DEFAULT_FLAP_STABLE),
                    raiseMinutes(s.getInt(KEY_RAISE_MINUTES, 0)),
                    level(s.getString(KEY_RAISE_LEVEL, "HIGH")),
                    s.getBoolean(KEY_NET_ENABLED, false),
                    level(s.getString(KEY_NET_MIN_LEVEL, "HIGH")),
                    clamp(s.getInt(KEY_NET_GRACE, DEFAULT_NET_GRACE), NET_GRACE_LO, NET_GRACE_HI, DEFAULT_NET_GRACE));
        } catch (RuntimeException e) {
            return Config.off();
        }
    }

    /** 0 = kapalı; aralık dışı (1–14 ya da çok büyük) değer okunurken KAPALI sayılır (yanlışlıkla her alarmı yükseltmesin). */
    static int raiseMinutes(int v) {
        return v >= RAISE_LO && v <= RAISE_HI ? v : 0;
    }

    static String level(String v) {
        String u = v == null ? "" : v.trim().toUpperCase(java.util.Locale.ROOT);
        return LEVELS.contains(u) ? u : "HIGH";
    }

    static int clamp(int v, int lo, int hi, int def) {
        return v < lo || v > hi ? def : v;
    }

    /** Kayıt doğrulaması — aralık dışı INT değer alan hatasıdır (alan = TAM anahtar). Boş = varsayılana dönüş, buraya gelmez. */
    public static void validate(String key, String val) {
        if (!isKey(key) || val == null || val.isBlank()) return;
        Integer v = null;
        try { v = Integer.parseInt(val.trim()); } catch (NumberFormatException ignore) { /* INT kuralı ayrıca söyler */ }
        switch (key) {
            case KEY_FLAP_MIN -> range(key, v, FLAP_MIN_LO, FLAP_MIN_HI,
                    "Titreşim eşiği 3–50 açılış olmalı.", "The flapping threshold must be 3–50 openings.");
            case KEY_FLAP_WINDOW_HOURS -> range(key, v, FLAP_WINDOW_LO, FLAP_WINDOW_HI,
                    "Titreşim penceresi 1–24 saat olmalı.", "The flapping window must be 1–24 hours.");
            case KEY_FLAP_STABLE_MIN -> range(key, v, FLAP_STABLE_LO, FLAP_STABLE_HI,
                    "Kapanış için kararlılık süresi 0–240 dakika olmalı (0 = beklemeden kapanır).",
                    "The stability time before closing must be 0–240 minutes (0 = closes without waiting).");
            case KEY_RAISE_MINUTES -> {
                if (v != null && v != 0 && (v < RAISE_LO || v > RAISE_HI)) {
                    throw new GlobalExceptionHandler.FieldValidationException(key, Msg.t(
                            "Otomatik yükseltme süresi 0 (kapalı) ya da 15–10080 dakika olmalı.",
                            "The automatic raise time must be 0 (off) or 15–10080 minutes."));
                }
            }
            case KEY_NET_GRACE -> range(key, v, NET_GRACE_LO, NET_GRACE_HI,
                    "Ulaşmayan alarm bekleme süresi 5–120 dakika olmalı.",
                    "The wait before an unreached alert is reported must be 5–120 minutes.");
            default -> { /* BOOL / ENUM — tip kuralı yeterli */ }
        }
    }

    private static void range(String key, Integer v, int lo, int hi, String tr, String en) {
        if (v != null && (v < lo || v > hi)) {
            throw new GlobalExceptionHandler.FieldValidationException(key, Msg.t(tr, en));
        }
    }
}
