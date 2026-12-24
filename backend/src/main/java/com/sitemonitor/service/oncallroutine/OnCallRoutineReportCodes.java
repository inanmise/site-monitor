package com.sitemonitor.service.oncallroutine;

import java.time.Duration;
import java.util.List;

/**
 * Nöbet rutinleri PAKET D "Yönetim, rapor ve denetim" (2026-12-11) — kalıcı kodlar ve sabitler, TEK kaynak. Ön yüz
 * ({@code routineReportContract.test.js}) bu dosyadaki listeleri okur. Adlar KALICIDIR (veritabanında, denetim kaydında,
 * Grafana'da ve ön yüzde yazılı); yeni değer listenin SONUNA eklenir.
 */
public final class OnCallRoutineReportCodes {

    private OnCallRoutineReportCodes() {}

    // ── Takımlar arası yönetici panosu ───────────────────────────────────────────────────────────
    /** Kurum verisinin bellekteki ömrü (kapsam süzgeci her çağrıda). */
    public static final long MANAGER_CACHE_MS = 60_000L;
    /** {@code fresh=1} en çok bu aralıkla yeniden hesaplatır. */
    public static final long MANAGER_FRESH_MIN_MS = 5_000L;
    /** Panoya alınan en çok takım (ada göre ilkleri; fazlası {@code truncated}). */
    public static final int MANAGER_MAX_TEAMS = 500;
    /** Uyum penceresi (gün) ve haftalık eğilim uzunluğu (hafta). */
    public static final int COMPLIANCE_DAYS = 30;
    public static final int TREND_WEEKS = 12;
    /** Bugünkü durum kodları (pano satırı; sıra = kötüden iyiye, sıralama da bu) — kalıcı. */
    public static final List<String> TODAY_STATES = List.of(
            "OVERDUE", "MISSED", "INCOMPLETE", "OPEN", "COMPLETED_PARTIAL", "COMPLETED", "NOTHING_DUE", "NOT_WORKDAY",
            "PAUSED", "UNKNOWN");

    // ── Görev etkinlik analizi ───────────────────────────────────────────────────────────────────
    public static final int EFFECTIVENESS_DAYS = 90;
    /** "Hiç sorun bulmadı" önerisi için gereken en az gerçekleşme. */
    public static final int NO_PROBLEM_MIN_OCCURRENCES = 20;
    /** "Çoğunlukla atlanıyor" önerisi için gereken en az sonuçlanmış gerçekleşme ve atlama payı (%). */
    public static final int MOSTLY_SKIPPED_MIN_OCCURRENCES = 5;
    public static final int MOSTLY_SKIPPED_PCT = 80;
    public static final int TOP_CATCHERS = 5;
    /** Öneri neden kodları — kalıcı, ön yüz {@code or.eff.reason.<KOD>}. */
    public static final String REASON_NO_PROBLEMS = "NO_PROBLEMS_FOUND";
    public static final String REASON_MOSTLY_SKIPPED = "MOSTLY_SKIPPED";
    public static final List<String> REVIEW_REASONS = List.of(REASON_NO_PROBLEMS, REASON_MOSTLY_SKIPPED);

    // ── Aylık uyum raporu ────────────────────────────────────────────────────────────────────────
    public static final String TRIGGER_MONTHLY = "ONCALL_ROUTINE_MONTHLY";
    /** Küme kilidi + cron turu + yan iş adı — kalıcı. */
    public static final String MONTHLY_LOCK = "oncall-routine-monthly";
    public static final String MONTHLY_ROUND = "oncall-routine-monthly";
    public static final String MONTHLY_CATCHUP_ROUND = "oncall-routine-monthly-catchup";
    public static final String MONTHLY_CRON = "0 0 9 1 * *";
    /** Kaçırılan gönderimin telafisi: ayın 1'i 09:00'dan itibaren bu kadar gün (saat başı). */
    public static final int MONTHLY_CATCHUP_DAYS = 3;
    /** Yarıda kalmış SENDING satırı bu süreden sonra UNKNOWN (yeniden gönderilmez). */
    public static final Duration MONTHLY_STALE_SENDING = Duration.ofMinutes(30);
    /** Bir turda en çok takım. */
    public static final int MONTHLY_MAX_TEAMS = 500;
    /** Rapordaki en çok satır (en çok atlanan / en çok sorun bulduran görevler). */
    public static final int MONTHLY_TOP_TASKS = 5;
    /** Aylık rapor satırı durumları — kalıcı. */
    public static final List<String> MONTHLY_STATUSES = List.of("SENDING", "SENT", "SKIPPED", "FAILED", "UNKNOWN");
    /** Atlama / hata nedenleri — kalıcı, ön yüz {@code or.rep.monthly.reason.<KOD>}. */
    public static final List<String> MONTHLY_REASONS = List.of(
            "NO_RECIPIENT", "MAIL_OFF", "MAINTENANCE", "TEAM_INACTIVE", "MODULE_HIDDEN", "ROUTINE_DELETED", "NOT_CONFIGURED",
            "INTERRUPTED", "ERROR", "RECIPIENT_INACTIVE", "RECIPIENTS_UNREADABLE");
    /**
     * Geçici hatayla (posta sunucusu reddi, hazırlama hatası) FAILED kalan ay en çok bu kadar DENEMEYE dek yeniden gönderilir
     * (telafi penceresi içinde; 2026-12-11 inceleme #3). Yarıda kalan (UNKNOWN) asla yeniden gönderilmez.
     */
    public static final int MONTHLY_MAX_ATTEMPTS = 3;
    /** İki deneme arası en az. */
    public static final Duration MONTHLY_RETRY_SPACING = Duration.ofMinutes(10);
    /** Alıcı kaynağı — kalıcı. */
    public static final List<String> RECIPIENT_SOURCES = List.of("MANAGER", "SCOPED_ADMINS", "NONE");

    // ── Denetim izi raporu ───────────────────────────────────────────────────────────────────────
    public static final int AUDIT_MAX_RANGE_DAYS = 366;
    /** Rapordaki en çok satır: görev işareti + gün olayı (tamamlama, yeniden açma, kapanış, devralma, devir okundu) + gün notu + sorun. */
    public static final int AUDIT_MAX_ROWS = 20_000;
    public static final int AUDIT_PER_MINUTE = 6;
    /** Pod genelinde aynı anda hazırlanan en çok denetim izi raporu (dolu → 429 {@code AUDIT_REPORT_BUSY}). */
    public static final int AUDIT_POD_SLOTS = 2;
    /** Doğrulama: yüklenen PDF en çok bu boyutta (= {@code spring.servlet.multipart.max-file-size} varsayılanı). */
    public static final long VERIFY_MAX_BYTES = 10L * 1024 * 1024;
    public static final int VERIFY_PER_MINUTE = 30;
    /** Rapor numarası öneki ({@code ORA-yyyyMMdd-XXXXXXXX}). */
    public static final String AUDIT_UID_PREFIX = "ORA-";
    /** Doğrulama sonucu kodları — kalıcı, ön yüz {@code or.verify.result.<KOD>}. */
    public static final String VERIFY_MATCH = "MATCH";
    public static final String VERIFY_DATA_MATCH = "DATA_MATCH";
    public static final String VERIFY_CHANGED = "CHANGED";
    public static final String VERIFY_NOT_FOUND = "NOT_FOUND";
    public static final List<String> VERIFY_RESULTS = List.of(VERIFY_MATCH, VERIFY_DATA_MATCH, VERIFY_CHANGED, VERIFY_NOT_FOUND);

    // ── Hata kodları — kalıcı ────────────────────────────────────────────────────────────────────
    public static final List<String> ERROR_CODES = List.of(
            "ROUTINE_MANAGER_FORBIDDEN", "AUDIT_REPORT_TOO_LARGE", "AUDIT_REPORT_BUSY", "VERIFY_INPUT_INVALID",
            "VERIFY_FILE_TOO_LARGE", "ROUTINE_MANAGER_UNAVAILABLE");

    // ── Denetim kaydı türleri (REPORT kategorisi) ────────────────────────────────────────────────
    public static final String AUDIT_AUDIT_REPORT = "ONCALL_ROUTINE_AUDIT_REPORT";
    public static final String AUDIT_REPORT_VERIFY = "ONCALL_ROUTINE_REPORT_VERIFY";
    public static final String AUDIT_REPORT_SETTINGS_SAVE = "ONCALL_ROUTINE_REPORT_SETTINGS_SAVE";

    // ── Grafana ──────────────────────────────────────────────────────────────────────────────────
    /** Metrik pencereleri (etiket {@code window}) — kalıcı. */
    public static final List<String> METRIC_WINDOWS = List.of("30d");
}
