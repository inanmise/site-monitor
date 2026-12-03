package com.sitemonitor.service.heartbeat;

import java.util.List;

/**
 * Nabız izleme ayar anahtarları — tek kaynak (2026-11-26). Grup {@code heartbeat}, HEPSİ GLOBAL_ONLY (kapsamlı yönetici
 * tüm takımların nabız alımını / alarmını durduramasın). Tür başına kural ({@code site.monitor.<tür>.*}) — eski SİSTEM
 * nabzı saklama anahtarı {@code site.monitor.heartbeat.retention-days} (grup {@code retention}, tablo
 * {@code system_heartbeat}) bununla İLGİSİZDİR ve yeniden kullanılmaz (arayüzde "Sistem nabzı kayıtları" diye anılır);
 * yeni saklama anahtarı {@link #KEY_RETENTION_DAYS}.
 */
public final class HeartbeatSettings {

    private HeartbeatSettings() {}

    public static final String GROUP = "heartbeat";

    public static final String KEY_ALERT_ENABLED = "site.monitor.heartbeat.alert-enabled";
    public static final String KEY_INGEST_ENABLED = HeartbeatIngestService.KEY_INGEST_ENABLED;
    public static final String KEY_IP_PER_MINUTE = HeartbeatIngestService.KEY_IP_PER_MINUTE;
    public static final String KEY_MONITOR_PER_MINUTE = HeartbeatIngestService.KEY_MONITOR_PER_MINUTE;
    public static final String KEY_AUTH_FAIL = HeartbeatIngestService.KEY_AUTH_FAIL;
    public static final String KEY_MAX_MESSAGE = HeartbeatIngestService.KEY_MAX_MESSAGE;
    public static final String KEY_SILENCE_MINUTES = "site.monitor.heartbeat.ingest-silence-minutes";
    public static final String KEY_MAX_KEY_OVERLAP_HOURS = "site.monitor.heartbeat.max-key-overlap-hours";
    /** Olay geçmişi saklama (grup {@code retention}). */
    public static final String KEY_RETENTION_DAYS = "site.monitor.metrics.heartbeat.retention-days";
    /** Yeniden uyarı aralığı (grup {@code realert}; 0 = genel aralık). */
    public static final String KEY_REALERT = "site.monitor.realert.heartbeat-minutes";
    /** Tarama tıkı (açılış özelliği — katalogda yok). */
    public static final String PROP_INTERVAL_MS = "site.monitor.heartbeat.interval-ms";

    /** Grup {@code heartbeat} anahtarları (katalog sırası). */
    public static final List<String> GROUP_KEYS = List.of(KEY_ALERT_ENABLED, KEY_INGEST_ENABLED, KEY_IP_PER_MINUTE,
            KEY_MONITOR_PER_MINUTE, KEY_AUTH_FAIL, KEY_MAX_MESSAGE, KEY_SILENCE_MINUTES, KEY_MAX_KEY_OVERLAP_HOURS);

    /** Tam sayı ayarlarının aralığı (aralık dışı kayıt reddedilir; okumada sıkıştırılır). */
    public static final int DEFAULT_IP_PER_MINUTE = 600, MIN_IP_PER_MINUTE = 10, MAX_IP_PER_MINUTE = 10_000;
    public static final int DEFAULT_MONITOR_PER_MINUTE = 30, MIN_MONITOR_PER_MINUTE = 1, MAX_MONITOR_PER_MINUTE = 600;
    public static final int DEFAULT_AUTH_FAIL = 30, MIN_AUTH_FAIL = 5, MAX_AUTH_FAIL = 1000;
    public static final int DEFAULT_MAX_MESSAGE = 500, MIN_MAX_MESSAGE = 0, MAX_MAX_MESSAGE = 500;
    public static final int DEFAULT_SILENCE_MINUTES = 15, MIN_SILENCE_MINUTES = 0, MAX_SILENCE_MINUTES = 240;
    public static final int DEFAULT_MAX_KEY_OVERLAP_HOURS = 24, MIN_MAX_KEY_OVERLAP_HOURS = 0, MAX_MAX_KEY_OVERLAP_HOURS = 168;
    public static final int DEFAULT_RETENTION_DAYS = 90, MIN_RETENTION_DAYS = 1, MAX_RETENTION_DAYS = 3650;
    /** Alım sessizliği koruması: sessiz aralıkta son anı dolan en az bu kadar izleme olmalı. */
    public static final int SILENCE_MIN_MONITORS = 3;
}
