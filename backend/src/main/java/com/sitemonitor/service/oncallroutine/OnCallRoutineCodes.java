package com.sitemonitor.service.oncallroutine;

import java.time.Duration;
import java.time.ZoneId;
import java.util.List;

/**
 * Nöbet rutinleri (2026-11-26) — kalıcı kodlar ve sabitler, TEK kaynak. Ön yüz ({@code routineServerContract.test.js}) bu
 * dosyadaki listeleri okur: hata kodları, olay türleri, gün / görev durumları, bildirim neden kodları ve sabitler. Adlar
 * KALICIDIR (veritabanında ve ön yüzde yazılı); yeni değer listenin SONUNA eklenir.
 */
public final class OnCallRoutineCodes {

    private OnCallRoutineCodes() {}

    public static final ZoneId TZ = ZoneId.of("Europe/Istanbul");

    // ── Bildirim tetikleyicileri / push türü / kilit ─────────────────────────────────────────────
    public static final String TRIGGER_DONE = "ONCALL_ROUTINE_DONE";
    public static final String TRIGGER_REMINDER = "ONCALL_ROUTINE_REMINDER";
    public static final String TRIGGER_HANDOVER = "ONCALL_ROUTINE_HANDOVER";
    public static final String PUSH_TYPE = "ONCALL_ROUTINE";
    public static final String LOCK_NAME = "oncall-routine";
    /** Rutin okuma izni (matris anahtarı; denetleyicinin {@code R_READ} değeri bununla aynı). */
    public static final String PERM_READ = "oncall_routines.read";
    /** Tamamlanma bildirimini hemen gönderen yan iş adı (kilitsiz; her bildirim sahiplenmeyle korunur). */
    public static final String NOTIFY_JOB_NAME = "oncall-routine-notify";

    // ── "Kişiye bildir" (2026-12-02) — tetikleyiciler, türler, sınırlar ─────────────────────────────
    public static final String TRIGGER_SHARE = "ONCALL_ROUTINE_SHARE";
    public static final String TRIGGER_SHARE_REMINDER = "ONCALL_ROUTINE_SHARE_REMINDER";
    public static final String TRIGGER_PROBLEM_RESOLVED = "ONCALL_ROUTINE_PROBLEM_RESOLVED";
    public static final String TRIGGER_PROBLEM_REPLY = "ONCALL_ROUTINE_PROBLEM_REPLY";
    public static final String TRIGGER_PROBLEM_ASSIGNED = "ONCALL_ROUTINE_PROBLEM_ASSIGNED";
    public static final List<String> SHARE_TRIGGERS = List.of(TRIGGER_SHARE, TRIGGER_SHARE_REMINDER, TRIGGER_PROBLEM_RESOLVED,
            TRIGGER_PROBLEM_REPLY, TRIGGER_PROBLEM_ASSIGNED);
    /** Sorun çözüm süresi aşımı (2026-12-11, paket B) — sorumluya push, iki katında yöneticiye e-posta + push. */
    public static final String TRIGGER_SLA = "ONCALL_ROUTINE_SLA";
    /** Gün özeti Teams / Slack kanalına (2026-12-24, N-C) — takımın bildirim grubu kanalı. */
    public static final String TRIGGER_SUMMARY = "ONCALL_ROUTINE_SUMMARY";
    /** Gün eksik / kaçırılmış kapandı — takım yöneticisine e-posta (2026-12-24, N-C). */
    public static final String TRIGGER_MANAGER = "ONCALL_ROUTINE_MANAGER";

    public static final String SHARE = "SHARE";
    public static final String SHARE_ASSIGN = "ASSIGN";
    public static final String SHARE_RESOLVED = "RESOLVED";
    public static final String SHARE_REPLY = "REPLY";
    public static final List<String> SHARE_KINDS = List.of("SHARE", "ASSIGN", "RESOLVED", "REPLY");

    public static final String SRC_PROBLEM = "PROBLEM";
    public static final String SRC_ITEM_NOTE = "ITEM_NOTE";
    public static final String SRC_DAY_NOTE = "DAY_NOTE";
    public static final List<String> SHARE_SOURCES = List.of("PROBLEM", "ITEM_NOTE", "DAY_NOTE");

    /** Alıcı ya da kanal atlanma nedenleri (yanıt ve satır) — kalıcı, ön yüz {@code or.share.reason.<KOD>}. */
    public static final List<String> SHARE_SKIP_REASONS = List.of(
            "SELF", "INACTIVE", "NOT_FOUND", "RECENTLY_NOTIFIED", "DUPLICATE", "NO_EMAIL", "MAIL_UNAVAILABLE", "PUSH_OFF",
            "OPTED_OUT", "PREFERENCE", "NO_USERNAME", "MAINTENANCE", "NOT_MEMBER", "ROUTINE_DELETED", "MODULE_HIDDEN",
            "ERROR");

    /** Tek gönderimde en çok alıcı. */
    public static final int MAX_SHARE_RECIPIENTS = 20;
    public static final int SHARE_MESSAGE_MAX = 500;
    /** Gönderen başına saatte en çok elle bildirim (DB sayımı — küme geneli). */
    public static final int SHARES_PER_HOUR = 30;
    /** Aynı kaynak + aynı alıcı bu süre içinde ikinci kez bildirilmez. */
    public static final Duration SHARE_REPEAT = Duration.ofMinutes(10);
    /** Görülmemiş bildirime TEK hatırlatma push'u bu süre sonra; gönderimden sonra bu pencere geçince hatırlatma yok. */
    public static final Duration SHARE_REMIND_AFTER = Duration.ofMinutes(30);
    public static final Duration SHARE_REMIND_WINDOW = Duration.ofHours(24);
    /** Yanıt e-postası alıcı başına sorun başına en çok bu aralıkla (birleştirilmiş). */
    public static final Duration REPLY_MAIL_GAP = Duration.ofMinutes(10);
    public static final int SHARE_EXCERPT_MAX = 1000;
    public static final int COMMENT_MAX = 2000;
    public static final int MAX_COMMENTS = 200;
    public static final int MAX_TASK_CONTACTS = 10;
    public static final int MAX_MESSAGE_TEMPLATES = 10;
    public static final int MESSAGE_TEMPLATE_MAX = 120;
    public static final int SHARE_SEARCH_MAX = 20;
    /** Kartta gösterilen en çok bildirim (sorun başına). */
    public static final int MAX_CARD_SHARES = 20;

    // ── Sınırlar ─────────────────────────────────────────────────────────────────────────────────
    public static final int EDIT_WINDOW_DAYS = 7;
    public static final int REMINDER_CATCHUP_MIN = 30;
    public static final int DUE_CATCHUP_MIN = 120;
    public static final int NOTICE_WINDOW_HOURS = 24;
    public static final Duration STALE_SENDING = Duration.ofMinutes(15);
    public static final int MAX_ATTEMPTS = 3;
    public static final Duration RETRY_AFTER = Duration.ofMinutes(10);
    /**
     * Hatırlatma push'u (REMINDER / SECTION / DUE) geçici bir hatayla kuyruğa alınamadıysa yuvanın penceresi içinde
     * {@link #RETRY_AFTER} sonra BİR KEZ daha denenir (2026-12-11 kullanıcı kararı) — toplam en çok 2 deneme.
     */
    public static final int REMINDER_MAX_ATTEMPTS = 2;
    public static final int MAX_TEMPLATE_VERSIONS = 200;
    public static final int MAX_IMAGES_PER_PROBLEM = 4;
    public static final long MAX_TEAM_IMAGE_BYTES = 200L * 1024 * 1024;
    public static final int EXPORT_MAX_ROWS = 20000;
    public static final int MAX_RANGE_DAYS = 366;
    /** Görev başına en çok kanıt görseli (paket A). */
    public static final int MAX_ITEM_IMAGES = 4;
    /** Devralma anahtarının ileri sınırı (gün). */
    public static final int ASSIGN_AHEAD_DAYS = 56;
    /** Devir paneli yeni dönemin ilk kaç iş gününde gösterilir (onaylanmadıysa). */
    public static final int HANDOVER_SHOW_WORKDAYS = 3;

    // ── Hata kodları (§4.4) ──────────────────────────────────────────────────────────────────────
    public static final List<String> ERROR_CODES = List.of(
            "ROUTINE_MODULE_HIDDEN", "TEAM_NOT_FOUND", "ROUTINE_NOT_CONFIGURED", "ROUTINE_PAUSED", "TASK_NOT_FOUND",
            "PERIOD_MISMATCH", "ITEM_CHANGED", "NOTE_CHANGED", "DAY_COMPLETED", "DAY_NOT_READY", "DAY_LOCKED",
            "DAY_IN_FUTURE", "NOT_WORKDAY", "CONCURRENT_MODIFICATION", "VERSION_NOT_FOUND", "PROBLEM_NOT_FOUND",
            "PROBLEM_IMAGE_LIMIT", "IMAGE_NOT_FOUND", "INCIDENT_NOT_FOUND", "HANDOVER_NOT_DUE", "ASSIGN_NOT_ALLOWED",
            "ASSIGNEE_NOT_MEMBER", "EXPORT_TOO_LARGE", "EXPORT_BUSY", "RATE_LIMITED", "VALIDATION_FAILED", "ROUTINE_DELETED",
            "ROUTINE_NOT_DELETED", "SHARE_SOURCE_NOT_FOUND", "SHARE_NO_RECIPIENT", "COMMENT_NOT_FOUND",
            "MESSAGE_TEMPLATES_MANAGER_ONLY", "EVIDENCE_REQUIRED", "VERIFY_NOT_MET", "VERIFY_UNAVAILABLE",
            "APPROVAL_SAME_PERSON", "APPROVAL_NOT_ALLOWED", "APPROVAL_NOT_NEEDED", "STEP_NOT_FOUND",
            "ITEM_IMAGE_LIMIT", "SHIFT_NOT_FOUND", "SHIFT_NOTE_NOT_ALLOWED", "TASK_MONITOR_MISSING",
            "MONITOR_CHECK_NOT_ALLOWED");

    // ── Olay türleri (§2.9) ──────────────────────────────────────────────────────────────────────
    public static final String EV_ITEM_DONE = "ITEM_DONE";
    public static final String EV_ITEM_PENDING = "ITEM_PENDING";
    public static final String EV_ITEM_SKIPPED = "ITEM_SKIPPED";
    public static final String EV_ITEM_NOTE = "ITEM_NOTE";
    public static final String EV_SECTION_DONE = "SECTION_DONE";
    public static final String EV_PROBLEM_OPEN = "PROBLEM_OPEN";
    public static final String EV_PROBLEM_UPDATE = "PROBLEM_UPDATE";
    public static final String EV_PROBLEM_RESOLVE = "PROBLEM_RESOLVE";
    public static final String EV_PROBLEM_REOPEN = "PROBLEM_REOPEN";
    public static final String EV_PROBLEM_DELETE = "PROBLEM_DELETE";
    public static final String EV_PROBLEM_IMAGE = "PROBLEM_IMAGE";
    public static final String EV_INCIDENT_LINK = "INCIDENT_LINK";
    public static final String EV_DAY_COMPLETE = "DAY_COMPLETE";
    public static final String EV_DAY_REOPEN = "DAY_REOPEN";
    public static final String EV_DAY_NOTE = "DAY_NOTE";
    public static final String EV_DAY_CLOSE = "DAY_CLOSE";
    public static final String EV_HANDOVER_NOTE = "HANDOVER_NOTE";
    public static final String EV_HANDOVER_ACK = "HANDOVER_ACK";
    public static final String EV_TAKEOVER = "TAKEOVER";
    public static final String EV_TAKEOVER_CLEAR = "TAKEOVER_CLEAR";
    /** Yumuşak silme (2026-12-02) — takım düzeyi olay (gün yok). */
    public static final String EV_ROUTINE_DELETE = "ROUTINE_DELETE";
    public static final String EV_ROUTINE_RESTORE = "ROUTINE_RESTORE";
    public static final String EV_ROUTINE_START_FRESH = "ROUTINE_START_FRESH";
    /** "Kişiye bildir" (2026-12-02). */
    public static final String EV_SHARE = "SHARE";
    public static final String EV_PROBLEM_ASSIGN = "PROBLEM_ASSIGN";
    public static final String EV_PROBLEM_COMMENT = "PROBLEM_COMMENT";
    public static final String EV_PROBLEM_COMMENT_DELETE = "PROBLEM_COMMENT_DELETE";
    /** Paket A (2026-12-11) — dört göz onayı ve kanıt görseli. */
    public static final String EV_ITEM_APPROVED = "ITEM_APPROVED";
    public static final String EV_ITEM_UNAPPROVED = "ITEM_UNAPPROVED";
    public static final String EV_ITEM_IMAGE = "ITEM_IMAGE";
    /** Sorunu izlemeye / alarma bağlama ya da bağı kaldırma (2026-12-11, paket B). */
    public static final String EV_PROBLEM_LINK = "PROBLEM_LINK";
    /** Vardiya devir notu ve görevi üyeye atama (2026-12-24, N-C). */
    public static final String EV_SHIFT_NOTE = "SHIFT_NOTE";
    public static final String EV_TASK_ASSIGN = "TASK_ASSIGN";
    /** Görevden izleme kontrolü kanıtı ve otomatik tamamlama (2026-12-25, N-B). */
    public static final String EV_ITEM_EVIDENCE = "ITEM_EVIDENCE";
    public static final String EV_ITEM_AUTO_DONE = "ITEM_AUTO_DONE";

    public static final List<String> EVENT_KINDS = List.of(
            "ITEM_DONE", "ITEM_PENDING", "ITEM_SKIPPED", "ITEM_NOTE", "SECTION_DONE", "PROBLEM_OPEN", "PROBLEM_UPDATE",
            "PROBLEM_RESOLVE", "PROBLEM_REOPEN", "PROBLEM_DELETE", "PROBLEM_IMAGE", "INCIDENT_LINK", "DAY_COMPLETE",
            "DAY_REOPEN", "DAY_NOTE", "DAY_CLOSE", "HANDOVER_NOTE", "HANDOVER_ACK", "TAKEOVER", "TAKEOVER_CLEAR",
            "ROUTINE_DELETE", "ROUTINE_RESTORE", "ROUTINE_START_FRESH", "SHARE", "PROBLEM_ASSIGN", "PROBLEM_COMMENT",
            "PROBLEM_COMMENT_DELETE", "ITEM_APPROVED", "ITEM_UNAPPROVED", "ITEM_IMAGE", "PROBLEM_LINK", "SHIFT_NOTE",
            "TASK_ASSIGN", "ITEM_EVIDENCE", "ITEM_AUTO_DONE");

    // ── Gün durumları (§1.6) ─────────────────────────────────────────────────────────────────────
    public static final String DAY_OPEN = "OPEN";
    public static final String DAY_COMPLETED = "COMPLETED";
    public static final String DAY_COMPLETED_PARTIAL = "COMPLETED_PARTIAL";
    public static final String DAY_INCOMPLETE = "INCOMPLETE";
    public static final String DAY_MISSED = "MISSED";
    public static final String DAY_NONE = "NONE";
    public static final String DAY_NOT_WORKDAY = "NOT_WORKDAY";
    public static final String DAY_FUTURE = "FUTURE";
    public static final String DAY_PAUSED = "PAUSED";
    /** Rutinin silinmiş olduğu gün (2026-12-02) — satırı olmayan ya da kapanmamış gün; yalnız telde. */
    public static final String DAY_DELETED = "DELETED";

    /** Satırda saklanan gün durumları. */
    public static final List<String> DAY_STATUSES = List.of("OPEN", "COMPLETED", "COMPLETED_PARTIAL", "INCOMPLETE", "MISSED");
    /** Yalnız telde görülen (satırı olmayan) gün durumları. */
    public static final List<String> WIRE_DAY_STATUSES = List.of("NONE", "NOT_WORKDAY", "FUTURE", "PAUSED", "DELETED");

    public static boolean completed(String dayStatus) {
        return DAY_COMPLETED.equals(dayStatus) || DAY_COMPLETED_PARTIAL.equals(dayStatus);
    }

    // ── Görev durumları (§1.7) ───────────────────────────────────────────────────────────────────
    public static final String PENDING = "PENDING";
    public static final String DONE = "DONE";
    public static final String SKIPPED = "SKIPPED";
    public static final String MISSED = "MISSED";
    public static final List<String> ITEM_STATES = List.of("PENDING", "DONE", "SKIPPED", "MISSED");

    public static boolean resolved(String state) {
        return DONE.equals(state) || SKIPPED.equals(state);
    }

    // ── Dönem / sıklık ───────────────────────────────────────────────────────────────────────────
    public static final String KIND_DAY = "DAY";
    public static final String KIND_WEEK = "WEEK";
    public static final String KIND_MONTH = "MONTH";
    public static final List<String> PERIOD_KINDS = List.of("DAY", "WEEK", "MONTH");
    /**
     * Sıklıklar (sıra kalıcı). {@code ONCE} (2026-12-24, N-A): tek seferlik görev — yalnız {@code once_date} günü (İstanbul) planlanır,
     * dönem türü DAY. Eski pod {@code ONCE}'u tanımaz: esnek okumada görevi düşürür (bkz. CLAUDE.md).
     */
    public static final List<String> FREQUENCIES = List.of("DAILY", "WEEKLY", "MONTHLY", "ONCE");
    public static final String FREQ_ONCE = "ONCE";

    /**
     * Koşullu günlük görev (2026-12-24, N-A; adlar kalıcı). Yalnız {@code DAILY} görevde: görev iş günü ancak koşul tutuyorsa gelir.
     * {@code AFTER_HOLIDAY} bir ya da daha çok resmî tatilden sonraki ilk iş günü; {@code AFTER_CRITICAL_ALERT} takımın önceki takvim
     * gününde açılmış KRİTİK alarmı; {@code AFTER_MAINTENANCE} önceki iş gününün başından bu yana biten takım bakım penceresi;
     * {@code MAINTENANCE_DAY} ("yalnız bakım günleri") takım bakım penceresinin o İstanbul gününe değdiği iş günleri.
     */
    public static final List<String> CONDITIONS = List.of("AFTER_HOLIDAY", "AFTER_CRITICAL_ALERT", "AFTER_MAINTENANCE", "MAINTENANCE_DAY");
    public static final String COND_AFTER_HOLIDAY = "AFTER_HOLIDAY";
    public static final String COND_AFTER_CRITICAL_ALERT = "AFTER_CRITICAL_ALERT";
    public static final String COND_AFTER_MAINTENANCE = "AFTER_MAINTENANCE";
    public static final String COND_MAINTENANCE_DAY = "MAINTENANCE_DAY";
    /** Koşul durumu (telde {@code condition_state}): tuttu / tutmadı / okunamadı. Bilinmeyen = görev gösterilir ama zorunlu değil. */
    public static final String COND_YES = "Y";
    public static final String COND_NO = "N";
    public static final String COND_UNKNOWN = "U";
    /** Tek seferlik görevin tarihi bugünden en çok bu kadar gün ileride olabilir (kayıtta denetlenir). */
    public static final int ONCE_MAX_AHEAD_DAYS = 366;
    /**
     * Şablon kaydı yanıtındaki uyarı (2026-12-24, N-A düzeltme): tatil takvimi okunamadığı için tek seferlik görevin günü
     * tatil denetimi yapılmadan kabul edildi (kayıt engellenmez, kalıcı kod).
     */
    public static final String WARN_ONCE_HOLIDAY_UNCHECKED = "ONCE_HOLIDAY_UNCHECKED";
    public static final List<String> MONTHLY_RULES = List.of("FIRST_WORKDAY", "LAST_WORKDAY", "DAY", "NTH_WEEKDAY");

    /** Sıklık → dönem türü. */
    public static String kindOf(String frequency) {
        if ("WEEKLY".equals(frequency)) return KIND_WEEK;
        if ("MONTHLY".equals(frequency)) return KIND_MONTH;
        return KIND_DAY;
    }

    // ── Görev satırı kaynağı ─────────────────────────────────────────────────────────────────────
    public static final String SRC_TOUCH = "TOUCH";
    public static final String SRC_COMPLETE = "COMPLETE";
    public static final String SRC_CLOSE = "CLOSE";

    // ── Sorun ────────────────────────────────────────────────────────────────────────────────────
    public static final List<String> SEVERITIES = List.of("LOW", "MEDIUM", "HIGH");
    public static final String PROBLEM_OPEN = "OPEN";
    public static final String PROBLEM_RESOLVED = "RESOLVED";
    public static final List<String> PROBLEM_STATUSES = List.of("OPEN", "RESOLVED");

    // ── Sorumlu kaynağı (§1.4) ───────────────────────────────────────────────────────────────────
    public static final String RESP_SCHEDULE = "SCHEDULE";
    public static final String RESP_OVERRIDE = "OVERRIDE";
    public static final String RESP_TAKEOVER_DAY = "TAKEOVER_DAY";
    public static final String RESP_TAKEOVER_WEEK = "TAKEOVER_WEEK";
    public static final String RESP_NONE = "NONE";
    /** Vardiya devralması (2026-12-24, N-C) — öncelik: gün devralması &gt; vardiya &gt; hafta &gt; çizelge. */
    public static final String RESP_TAKEOVER_SHIFT = "TAKEOVER_SHIFT";
    public static final List<String> RESPONSIBLE_SOURCES = List.of("SCHEDULE", "OVERRIDE", "TAKEOVER_DAY", "TAKEOVER_WEEK", "NONE",
            "TAKEOVER_SHIFT");

    // ── Devralma kapsamları ──────────────────────────────────────────────────────────────────────
    public static final String SCOPE_DAY = "DAY";
    public static final String SCOPE_WEEK = "WEEK";
    /** Vardiya devralması; anahtar {@code <yyyy-MM-dd>~<vardiya>} ({@link #shiftKey}). */
    public static final String SCOPE_SHIFT = "SHIFT";
    public static final List<String> ASSIGN_SCOPES = List.of("DAY", "WEEK", "SHIFT");

    /** Vardiya anahtarı (devralma ve bildirim): {@code <gün>~<vardiya kimliği>} — URL'de kodlama gerektirmez. */
    public static String shiftKey(java.time.LocalDate d, String shiftId) {
        return d + "~" + shiftId;
    }

    /** Vardiya devir notu en çok bu kadar karakter. */
    public static final int SHIFT_NOTE_MAX = 500;
    /** Görev atamasında "kimse" (o gün varsayılan atanan yok) satırda bu değerle yazılır. */
    public static final long ASSIGNEE_NOBODY = 0L;
    /** Atanan kaynağı (telde {@code assignee.source}). */
    public static final String ASSIGNEE_TEMPLATE = "template";
    public static final String ASSIGNEE_DAY = "day";

    // ── Kilit nedenleri (gün sayfası) ────────────────────────────────────────────────────────────
    public static final List<String> LOCKED_REASONS = List.of(
            "COMPLETED", "TOO_OLD", "FUTURE", "NO_PERMISSION", "PAUSED", "NOT_WORKDAY", "NOT_CONFIGURED", "DELETED");

    // ── Şablon sürüm kaynağı ─────────────────────────────────────────────────────────────────────
    public static final List<String> TEMPLATE_SOURCES = List.of("EDITOR", "IMPORT", "SAMPLE", "RESTORE", "FRESH");
    /** Sıfırdan başlama (2026-12-02) — silinmiş rutinin boş şablonla yeni sürümü. */
    public static final String SOURCE_FRESH = "FRESH";

    // ── Bildirimler (§2.10) ──────────────────────────────────────────────────────────────────────
    public static final String NOTICE_COMPLETE = "COMPLETE";
    public static final String NOTICE_REMINDER = "REMINDER";
    public static final String NOTICE_SECTION = "SECTION";
    public static final String NOTICE_DUE = "DUE";
    public static final String NOTICE_HANDOVER = "HANDOVER";
    /** Sorun çözüm süresi aşıldı — sorumluya push (2026-12-11, paket B). Anahtar {@code <sorun>@<açılış epoch sn>}. */
    public static final String NOTICE_SLA = "SLA";
    /** Sürenin İKİ katı — takım yöneticisine e-posta + push. */
    public static final String NOTICE_SLA_MANAGER = "SLA_MGR";
    /** Vardiya sonu hatırlatması (2026-12-24, N-C) — anahtar {@code <gün>~<vardiya>}; vardiya sorumlusuna push. */
    public static final String NOTICE_SHIFT_REMINDER = "SHIFT_REM";
    /** Gün özeti kanal gönderisi (N-C) — anahtar gün. */
    public static final String NOTICE_DAY_SUMMARY = "DAY_SUMMARY";
    /** Gün eksik / kaçırılmış kapandı, yöneticiye e-posta (N-C) — anahtar gün. */
    public static final String NOTICE_MANAGER = "MANAGER";
    public static final List<String> NOTICE_KINDS = List.of("COMPLETE", "REMINDER", "SECTION", "DUE", "HANDOVER", "SLA", "SLA_MGR",
            "SHIFT_REM", "DAY_SUMMARY", "MANAGER");

    public static final String N_SENDING = "SENDING";
    public static final String N_SENT = "SENT";
    public static final String N_PARTIAL = "PARTIAL";
    public static final String N_SKIPPED = "SKIPPED";
    public static final String N_FAILED = "FAILED";
    public static final String N_UNKNOWN = "UNKNOWN";
    public static final List<String> NOTICE_STATUSES = List.of("SENDING", "SENT", "PARTIAL", "SKIPPED", "FAILED", "UNKNOWN");

    public static final List<String> NOTICE_REASONS = List.of(
            "DISABLED", "MAINTENANCE", "NO_RESPONSIBLE", "RESPONSIBLE_INACTIVE", "NOTHING_PENDING", "NO_TEAM",
            "TEAM_INACTIVE", "CHANNELS_OFF", "NO_RECIPIENT", "MISSED", "INTERRUPTED", "ERROR", "MODULE_HIDDEN",
            "ROUTINE_DELETED", "NO_MANAGER", "RECIPIENT_INACTIVE", "NO_CHANNEL", "MAIL_OFF");

    // ── Sorun yönetimi (2026-12-11, paket B) ─────────────────────────────────────────────────────
    /** Çözüm süresi (saat) sınırları ve varsayılanları — önem başına. */
    public static final int SLA_MIN_HOURS = 1;
    public static final int SLA_MAX_HOURS = 720;
    public static final int SLA_DEFAULT_HIGH_HOURS = 4;
    public static final int SLA_DEFAULT_MEDIUM_HOURS = 24;
    public static final int SLA_DEFAULT_LOW_HOURS = 72;
    /** Aşım bu süreden eskiyse (iş durmuş, ayar yeni açılmış) bildirim GÖNDERİLMEZ — rozet yine "süre aşıldı" der. */
    public static final int SLA_NOTICE_WINDOW_HOURS = 24;
    /** Tekrarlayan sorun eşiği sınırları ve varsayılanları. */
    public static final int RECURRING_MIN_COUNT = 2;
    public static final int RECURRING_MAX_COUNT = 10;
    public static final int RECURRING_DEFAULT_COUNT = 3;
    public static final int RECURRING_MIN_DAYS = 7;
    public static final int RECURRING_MAX_DAYS = 90;
    public static final int RECURRING_DEFAULT_DAYS = 30;
    /** Sorun bağlantı türleri (kalıcı). */
    public static final String LINK_MONITOR = "MONITOR";
    public static final String LINK_ALERT = "ALERT";
    public static final List<String> LINK_KINDS = List.of("MONITOR", "ALERT");
    /** Bağlantı aramasında en çok sonuç. */
    public static final int LINK_SEARCH_MAX = 20;

    // ── Denetim türleri (§4.5) ───────────────────────────────────────────────────────────────────
    public static final String AUDIT_TEMPLATE_SAVE = "ONCALL_ROUTINE_TEMPLATE_SAVE";
    public static final String AUDIT_SETTINGS_SAVE = "ONCALL_ROUTINE_SETTINGS_SAVE";
    public static final String AUDIT_DAY_COMPLETE = "ONCALL_ROUTINE_DAY_COMPLETE";
    public static final String AUDIT_DAY_REOPEN = "ONCALL_ROUTINE_DAY_REOPEN";
    public static final String AUDIT_TAKEOVER = "ONCALL_ROUTINE_TAKEOVER";
    public static final String AUDIT_TAKEOVER_CLEAR = "ONCALL_ROUTINE_TAKEOVER_CLEAR";
    public static final String AUDIT_HANDOVER_ACK = "ONCALL_ROUTINE_HANDOVER_ACK";
    public static final String AUDIT_PROBLEM_DELETE = "ONCALL_ROUTINE_PROBLEM_DELETE";
    public static final String AUDIT_INCIDENT_LINK = "ONCALL_ROUTINE_INCIDENT_LINK";
    /** Sorun bir izlemeye / alarma bağlandı ya da bağ kaldırıldı (2026-12-11, paket B). */
    public static final String AUDIT_PROBLEM_LINK = "ONCALL_ROUTINE_PROBLEM_LINK";
    public static final String AUDIT_EXPORT = "ONCALL_ROUTINE_EXPORT";
    public static final String AUDIT_ADMIN_SETTINGS_SAVE = "ONCALL_ROUTINE_ADMIN_SETTINGS_SAVE";
    public static final String AUDIT_DELETE = "ONCALL_ROUTINE_DELETE";
    public static final String AUDIT_RESTORE = "ONCALL_ROUTINE_RESTORE";
    public static final String AUDIT_START_FRESH = "ONCALL_ROUTINE_START_FRESH";
    /** Rutin kalıcı silindi (2026-12-12; ayrıntı = tablo başına silinen satır sayısı). */
    public static final String AUDIT_PURGE = "ONCALL_ROUTINE_PURGE";

    /** Gün özeti / yönetici bildirimi yalnız bu kadar gün geriye bakar (ayar sonradan açılınca eski günler gitmez). */
    public static final int DAY_NOTICE_LOOKBACK_DAYS = 3;
    /** Gün kararı (tamamlama / kapanış) bundan eskiyse özet / yönetici bildirimi gönderilmez (ayar yeni açıldı, iş durmuştu). */
    public static final java.time.Duration DAY_NOTICE_WINDOW = java.time.Duration.ofHours(24);
    /** Vardiya hatırlatması vardiya bitiminden bu kadar önce (vardiya daha kısaysa başlangıcında). */
    public static final java.time.Duration SHIFT_REMINDER_LEAD = java.time.Duration.ofMinutes(30);
    /**
     * Vardiyalı günün kapanması son vardiyanın bitişinden bu kadar sonra (2026-12-25 inceleme): gün max(ertesi gün 00:30, son
     * vardiya bitişi + bu süre) anında kapanır — gece yarısını geçen vardiya sürerken görevleri kaçırıldı yazılmaz.
     */
    public static final java.time.Duration SHIFT_CLOSE_GRACE = java.time.Duration.ofMinutes(30);
    /** Yönetici e-postasında en çok kaçırılan görev satırı. */
    public static final int MANAGER_MAX_ROWS = 50;
}
