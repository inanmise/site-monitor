package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Nabız İzleme (12. izleme türü, 2026-11-26): zamanlanmış bir İŞ (cron, ETL, yedekleme, toplu iş) SiteMonitor'e sinyal
 * (POST {@code /api/public/heartbeat/<publicId>}, başlık {@code X-Heartbeat-Key}) gönderir; beklenen anda (zamanlama + tolerans)
 * sinyal gelmezse, iş başarısız bildirirse ya da başlayıp azami süreyi aşarsa alarm açılır. Pasif türdür: SiteMonitor hiçbir
 * hedefe istek atmaz, "Şimdi kontrol et" yoktur — değerlendirme yalnız bu satırın kolonları + veritabanı saati + tatil
 * takviminin saf hesabıdır ({@code service/heartbeat/HeartbeatEvaluator}).
 *
 * <p><b>Ad</b> TÜM takımlarda tekildir (büyük-küçük harf duyarsız; PostgreSQL {@code ux_hbm_name_lower}) — alarm anahtarı
 * ({@code AlertEvent.domain}) addır (dbquery emsali).
 *
 * <p><b>Anahtar</b> alımda yalnız SHA-256 özetiyle karşılaştırılır ({@code key_hash}; genel yolda şifre çözme YOK). Anahtarı
 * yenileme yetkisi olan kişi sonradan yeniden görebilsin diye (2026-12-25, kullanıcı isteği) GÜNCEL anahtar ayrıca
 * SecretCipher ile şifreli saklanır ({@code key_enc}, {@code SecretRotationService} konumu {@code heartbeat_key}); yalnız
 * {@code POST …/key/reveal} çözer, hiçbir liste / ayrıntı / CSV / geçmiş / denetim kaydı taşımaz. Önceki anahtar yalnız özetle
 * kalır. Anahtar kolonları ve canlı durum kolonları varlık kaydıyla
 * YAZILMAZ ({@code updatable = false}): yalnız hedefli koşullu UPDATE'ler yazar ({@code HeartbeatMonitorRepository}) — bayat
 * okunan bir varlığın kaydı sinyal durumunu ya da döndürülmüş anahtarı geri yazamaz.
 *
 * <p>Zamanlama kolonları dbquery adlarıdır ({@link PlannedSchedule}); hesap {@code DbQuerySchedule} üzerine
 * {@code HeartbeatSchedule}'dadır. Zaman değerleri epoch ms (CAS koruması ve süreler için); API UTC ISO'ya çevirir.
 */
@Entity
@Table(name = "heartbeat_monitors",
       uniqueConstraints = @UniqueConstraint(name = "ux_hbm_public_id", columnNames = "public_id"))
@Data
@NoArgsConstructor
@ToString(exclude = {"keyHash", "keyEnc", "prevKeyHash"})
public class HeartbeatMonitor implements MonitorAlertPrefs, MonitorSchedule, NocTarget, PlannedSchedule {

    public static final String MODE_INTERVAL = "INTERVAL", MODE_CRON = "CRON";
    /** Varsayılan tolerans (sn) ve sınırlar. */
    public static final int DEFAULT_GRACE_SECONDS = 300, MIN_GRACE_SECONDS = 30, MAX_GRACE_SECONDS = 86_400;
    /** Azami çalışma süresi sınırları (sn); null = kapalı. */
    public static final int MIN_RUNTIME_SECONDS = 60, MAX_RUNTIME_SECONDS = 86_400;
    /** "Çok kısa bitti" eşiği sınırları (sn, 2026-12-25); null = kapalı (varsayılan). */
    public static final int MIN_SHORT_RUN_SECONDS = 1, MAX_SHORT_RUN_SECONDS = 86_400;
    /** Beklenen sinyal aralığının sınırları (sn) — INTERVAL kipi. */
    public static final int MIN_INTERVAL_SECONDS = 60, MAX_INTERVAL_SECONDS = 7 * 24 * 3600;
    public static final int DEFAULT_INTERVAL_SECONDS = 3600;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Alarm adı (TÜM takımlarda tekil) — alarm anahtarı da budur. */
    @Column(nullable = false, length = 200)
    private String name;

    @Column(nullable = false)
    private Boolean active = true;

    @Column(name = "team_id")
    private Long teamId;

    @Column(name = "group_name")
    private String groupName;

    @Column(columnDefinition = "TEXT")
    private String tags;

    /** "Bu iş ne yapar, hangi sunucuda koşar?" (isteğe bağlı, ≤ 2000) — maile ve ayrıntıya yazılır. */
    @Column(columnDefinition = "TEXT")
    private String purpose;

    // ── Zamanlama (dbquery kolon adları) ─────────────────────────────────────

    /** null / INTERVAL | CRON — düz aralıkta {@code ScriptedSchedule.apply} null yazar (= INTERVAL). */
    @Column(name = "schedule_mode", length = 10)
    private String scheduleMode;

    /** INTERVAL kipinde beklenen sinyal aralığı; CRON kipinde ETKİN aralık (sonraki tetiklerin medyanı). */
    @Column(name = "interval_seconds")
    private Integer intervalSeconds = DEFAULT_INTERVAL_SECONDS;

    @Column(name = "cron_expression", length = 120)
    private String cronExpression;

    @Column(name = "windows_json", columnDefinition = "TEXT")
    private String windowsJson;

    @Column(name = "blackout_json", columnDefinition = "TEXT")
    private String blackoutJson;

    @Column(name = "skip_holidays")
    private Boolean skipHolidays;

    @Column(name = "skip_dates_json", columnDefinition = "TEXT")
    private String skipDatesJson;

    // ── Nabız ayarları ───────────────────────────────────────────────────────

    /** Beklenen andan sonra tanınan süre (sn, 30 – 86 400). */
    @Column(name = "grace_seconds", nullable = false)
    private Integer graceSeconds = DEFAULT_GRACE_SECONDS;

    /** Başlangıç sinyalinden sonra en uzun çalışma süresi (sn, 60 – 86 400); null = kapalı. */
    @Column(name = "max_runtime_seconds")
    private Integer maxRuntimeSeconds;

    /**
     * En kısa çalışma süresi (sn, 1 – 86 400; 2026-12-25); null = kapalı (varsayılan). Yalnız süre BİLİNDİĞİNDE (eşleşen
     * START) uygulanır: bundan kısa süren başarı FAIL (gerekçe {@code SHORT_RUN}) olarak kaydedilir. START'sız başarı
     * normal başarıdır. Azami süreyle birlikte verildiğinde ondan küçük olmalıdır.
     */
    @Column(name = "min_runtime_seconds")
    private Integer minRuntimeSeconds;

    /** İzinli kaynak IP / CIDR listesi JSON (≤ 20); null / boş = her kaynak. */
    @Column(name = "allowed_sources_json", columnDefinition = "TEXT")
    private String allowedSourcesJson;

    /** Genel kimlik {@code hb_} + 22 base62 — gizli DEĞİLDİR, asla değişmez. */
    @Column(name = "public_id", nullable = false, length = 32, updatable = false)
    private String publicId;

    // ── Anahtar (yalnız ekleme + hedefli UPDATE yazar) ───────────────────────

    /** Anahtarın SHA-256 hex özeti; null = anahtar üretilmedi (durum NO_KEY). */
    @Column(name = "key_hash", length = 64, updatable = false)
    private String keyHash;

    /** "…" + anahtarın son 4 karakteri. */
    @Column(name = "key_hint", length = 8, updatable = false)
    private String keyHint;

    @Column(name = "key_created_at", length = 30, updatable = false)
    private String keyCreatedAt;

    @Column(name = "key_created_by_name", updatable = false)
    private String keyCreatedByName;

    /**
     * GÜNCEL anahtarın SecretCipher ({@code enc:v1:}) şifreli kopyası — yalnız {@code POST …/key/reveal} çözer. Ekleme (oluşturma)
     * ve {@code key_hash}'i yazan AYNI hedefli CAS UPDATE'leri yazar; null = bu özellikten önce üretilmiş anahtar (yeniden
     * görmek için bir kez yenilenmeli). Asla serileştirilmez.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "key_enc", columnDefinition = "TEXT", updatable = false)
    private String keyEnc;

    /** Döndürme örtüşmesi: önceki anahtarın özeti ve geçerlilik sonu (epoch ms). */
    @Column(name = "prev_key_hash", length = 64, insertable = false, updatable = false)
    private String prevKeyHash;

    @Column(name = "prev_key_expires_ms", insertable = false, updatable = false)
    private Long prevKeyExpiresMs;

    // ── Canlı durum (yalnız hedefli koşullu UPDATE yazar) ────────────────────

    /** Beklemenin başladığı an (oluşturma / devam) — epoch ms. */
    @Column(name = "armed_ms", nullable = false, updatable = false)
    private Long armedMs;

    @Column(name = "last_ping_ms", insertable = false, updatable = false)
    private Long lastPingMs;

    /** SUCCESS | FAIL | START. */
    @Column(name = "last_signal", length = 10, insertable = false, updatable = false)
    private String lastSignal;

    /** Son SUCCESS ya da FAIL anı — beklemenin çapası. */
    @Column(name = "last_terminal_ms", insertable = false, updatable = false)
    private Long lastTerminalMs;

    @Column(name = "last_success_ms", insertable = false, updatable = false)
    private Long lastSuccessMs;

    @Column(name = "last_success_late", insertable = false, updatable = false)
    private Boolean lastSuccessLate;

    @Column(name = "last_fail_ms", insertable = false, updatable = false)
    private Long lastFailMs;

    @Column(name = "last_start_ms", insertable = false, updatable = false)
    private Long lastStartMs;

    @Column(name = "last_run_id", length = 64, insertable = false, updatable = false)
    private String lastRunId;

    /** Son çalışmanın süresi (ms; eşleşen START'tan). */
    @Column(name = "last_run_ms", insertable = false, updatable = false)
    private Long lastRunMs;

    @Column(name = "last_exit_code", insertable = false, updatable = false)
    private Integer lastExitCode;

    /** Son sinyalin maskeli iletisi (≤ 500). */
    @Column(name = "last_message", length = 500, insertable = false, updatable = false)
    private String lastMessage;

    @Column(name = "last_source_ip", length = 50, insertable = false, updatable = false)
    private String lastSourceIp;

    /**
     * Bir sonraki beklenen an (epoch ms) — YALNIZ liste / genel bakış / arayüz için önbellek. Alarm kararları bunu OKUMAZ
     * (her tıkta kolonlardan yeniden hesaplanır).
     */
    @Column(name = "due_ms", insertable = false, updatable = false)
    private Long dueMs;

    // ── Standart alarm / bildirim alanları ───────────────────────────────────

    @Column(name = "notify_email")
    private Boolean notifyEmail = true;

    @Column(name = "notify_webhook")
    private Boolean notifyWebhook = true;

    /** Üç alarm türünün ortak seviyesi (WARNING null / HIGH / CRITICAL). */
    @Column(name = "alert_level", length = 16)
    private String alertLevel;

    @Column(name = "notification_group_id")
    private Long notificationGroupId;

    @Column(name = "noc_notify")
    private Boolean nocNotify;

    @Column(name = "noc_group_ids", length = 500)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String nocGroupIds;

    @Column(name = "created_at", length = 30)
    private String createdAt;

    @Column(name = "updated_at", length = 30)
    private String updatedAt;

    @Column(name = "created_by", length = 100)
    private String createdBy;

    @Column(name = "created_by_name")
    private String createdByName;

    @Column(name = "created_ip", length = 50)
    private String createdIp;

    @Column(name = "updated_by", length = 100)
    private String updatedBy;

    @Column(name = "updated_by_name")
    private String updatedByName;

    @Override public String scheduleType() { return "HEARTBEAT"; }
    @Override public String scheduleTarget() { return null; }

    /** {@link PlannedSchedule}: zamanlayıcının "sonraki beklenen" önbelleği ISO olarak ({@link #dueMs}). */
    @Override
    public String getNextRunAt() {
        return dueMs == null ? null : ISO.format(Instant.ofEpochMilli(dueMs));
    }
}
