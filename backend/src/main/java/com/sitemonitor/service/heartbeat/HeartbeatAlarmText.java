package com.sitemonitor.service.heartbeat;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Nabız alarm metinleri (saf, 2026-11-26). Taramanın SweepItem hatası {@code [HB_LATE] …} biçimindedir: kod öneki
 * {@code MonitoringOutageService.classifyError}'da CONFIG sınıfına düşer — nabız alarmı ASLA ağ / kesinti sınıfı değildir
 * (filo kesinti bastırması, fırtına ve kesinti listeleri onu görmez). Cümleler ağ sözcüğü ("timeout", "connection",
 * "zaman aşımı", "bağlantı") İÇERMEZ — metin işaretleriyle sınıflanan eski yollar da onu ağ hatası sanmasın
 * ({@code HeartbeatAlarmTextTest.noNetworkWords}).
 */
public final class HeartbeatAlarmText {

    /** Alarm türleri — KALICI. Nabız alarmı İŞ alarmıdır: {@code DOWN_ALERT_TYPES}'a, fırtınaya, kesinti listelerine GİRMEZ. */
    public static final String TYPE_LATE = "HEARTBEAT_LATE", TYPE_FAIL = "HEARTBEAT_FAIL", TYPE_OVERRUN = "HEARTBEAT_OVERRUN";
    /** Taramanın besleme sırası (LATE → FAIL → OVERRUN). */
    public static final List<String> ALERT_TYPES = List.of(TYPE_LATE, TYPE_FAIL, TYPE_OVERRUN);

    /**
     * Alarm bağlamı anahtarları — tarama yazar, posta / 7/24 / alarm ayrıntısı okur ({@code EscalationService}
     * {@code RESOLVED_CONTEXT_KEYS} bunları saklar — {@link #CTX_LAST_SOURCE_IP} HARİÇ: kimlik izidir, saklanan
     * {@code context_json} alarm uçlarında maskesiz döner; posta değeri gönderim anında izleme satırından okur, 2026-12-03).
     * İleti ({@link #CTX_MESSAGE}) yalnız FAIL'de, ≤ 200, alımda maskelenmiş.
     */
    public static final String CTX_STATE = "hb_state", CTX_EXPECTED_AT = "expected_at", CTX_DEADLINE_AT = "deadline_at",
            CTX_LAST_SUCCESS_AT = "last_success_at", CTX_LAST_SIGNAL = "last_signal", CTX_MISSED = "missed_periods",
            CTX_SCHEDULE_TEXT = "schedule_text", CTX_RUN_STARTED_AT = "run_started_at",
            CTX_MAX_RUNTIME = "max_runtime_seconds", CTX_EXIT_CODE = "exit_code", CTX_MESSAGE = "hb_message",
            CTX_LATE_BY = "late_by_seconds", CTX_PURPOSE = "purpose", CTX_LAST_SOURCE_IP = "last_source_ip",
            CTX_RUN_ID = "run_id", CTX_DURATION_MS = "duration_ms";
    public static final List<String> CTX_KEYS = List.of(CTX_STATE, CTX_EXPECTED_AT, CTX_DEADLINE_AT, CTX_LAST_SUCCESS_AT,
            CTX_LAST_SIGNAL, CTX_MISSED, CTX_SCHEDULE_TEXT, CTX_RUN_STARTED_AT, CTX_MAX_RUNTIME, CTX_EXIT_CODE, CTX_MESSAGE,
            CTX_LATE_BY, CTX_PURPOSE, CTX_LAST_SOURCE_IP, CTX_RUN_ID, CTX_DURATION_MS);
    /** Bağlamdaki iletinin üst sınırı (karakter). */
    public static final int CTX_MESSAGE_MAX = 200;

    public static boolean isHeartbeatType(String alertType) {
        return alertType != null && alertType.startsWith("HEARTBEAT_");
    }

    public static final String CODE_LATE = "HB_LATE", CODE_FAIL = "HB_FAIL", CODE_OVERRUN = "HB_OVERRUN";
    /** Kalıcı kod listesi (ön yüz etkinlik süzgeci kodları). */
    public static final List<String> CODES = List.of(CODE_LATE, CODE_FAIL, CODE_OVERRUN);
    /** SweepItem ayrıntısı (sabit — doğrulama zinciri anahtarı değişmesin). */
    public static final String DETAIL = "nabız";

    private static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DHM = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(java.time.ZoneOffset.UTC);

    private HeartbeatAlarmText() {}

    /** {@code [KOD] cümle} — kod köşeli parantez içinde başta. */
    public static String itemError(String code, String sentence) {
        return "[" + code + "] " + (sentence == null ? "" : sentence);
    }

    /** {@code [HB_…]} önekli hata mı (MOS sınıflaması). */
    public static boolean isHeartbeatError(String error) {
        return error != null && error.startsWith("[HB_");
    }

    /** Hata metninin kod önekini atar (alarm iletisi / 7/24 metni için). */
    public static String stripCode(String error) {
        if (!isHeartbeatError(error)) return error;
        int end = error.indexOf(']');
        return end < 0 ? error : error.substring(end + 1).strip();
    }

    /** İstanbul saatiyle "HH:mm", başka günse "dd.MM.yyyy HH:mm" (referans güne göre). */
    public static String clock(Long ms, long referenceMs) {
        if (ms == null) return "—";
        ZonedDateTime z = Instant.ofEpochMilli(ms).atZone(ZONE);
        ZonedDateTime ref = Instant.ofEpochMilli(referenceMs).atZone(ZONE);
        return z.toLocalDate().equals(ref.toLocalDate()) ? HM.format(z) : DHM.format(z);
    }

    /** UTC ISO saniye ({@code yyyy-MM-dd'T'HH:mm:ss}); null → null. */
    public static String iso(Long ms) {
        return ms == null ? null : ISO.format(Instant.ofEpochMilli(ms));
    }

    /** Süre metni: "45 sn", "12 dk", "2 sa 5 dk", "3 gün 4 sa". */
    public static String duration(long seconds) {
        long s = Math.max(0L, seconds);
        if (s < 60) return s + " sn";
        long m = s / 60;
        if (m < 60) return m + " dk";
        long h = m / 60, mm = m % 60;
        if (h < 24) return mm == 0 ? h + " sa" : h + " sa " + mm + " dk";
        long d = h / 24, hh = h % 24;
        return hh == 0 ? d + " gün" : d + " gün " + hh + " sa";
    }

    /** LATE cümlesi: "Beklenen sinyal gelmedi (beklenen 02:00, en geç 02:15)" (+ kaçırılan dönem). */
    public static String lateSentence(Long dueMs, Long deadlineMs, int missedPeriods, long nowMs) {
        StringBuilder sb = new StringBuilder("Beklenen sinyal gelmedi (beklenen ").append(clock(dueMs, nowMs))
                .append(", en geç ").append(clock(deadlineMs, nowMs)).append(')');
        if (missedPeriods > 1) sb.append(" · ").append(missedPeriods).append(" dönem kaçırıldı");
        return sb.toString();
    }

    /** FAIL cümlesi: "İş başarısız bildirdi (çıkış kodu 2)". */
    public static String failSentence(Integer exitCode) {
        return exitCode == null ? "İş başarısız bildirdi" : "İş başarısız bildirdi (çıkış kodu " + exitCode + ")";
    }

    /** OVERRUN cümlesi: "Çalışma azami süreyi aştı (başlangıç 01:00, azami 30 dk)". */
    public static String overrunSentence(Long startMs, Integer maxRuntimeSeconds, long nowMs) {
        String max = maxRuntimeSeconds == null ? "—" : duration(maxRuntimeSeconds);
        return "Çalışma azami süreyi aştı (başlangıç " + clock(startMs, nowMs) + ", azami " + max + ")";
    }

    /** Arayüz / posta için zamanlama özeti: "Her 1 sa", "Cron 0 2 * * *" (+ pencere / tatil notu). */
    public static String scheduleText(com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec) {
        if (spec == null) return "—";
        boolean cron = com.sitemonitor.service.dbquery.DbQuerySchedule.MODE_CRON
                .equalsIgnoreCase(String.valueOf(spec.mode()).trim());
        StringBuilder sb = new StringBuilder();
        if (cron) sb.append("Cron ").append(spec.cron() == null ? "" : spec.cron().trim());
        else sb.append("Her ").append(duration(spec.intervalSeconds() == null ? 0 : spec.intervalSeconds()));
        if (spec.windows() != null && !spec.windows().isEmpty()) sb.append(" · izinli pencere");
        if (spec.blackouts() != null && !spec.blackouts().isEmpty()) sb.append(" · yasak pencere");
        if (spec.skipHolidays()) sb.append(" · tatillerde beklenmez");
        if (spec.skipDates() != null && !spec.skipDates().isEmpty()) sb.append(" · ek tarihler");
        return sb.append(" (İstanbul saati)").toString();
    }

    /** Alarm türü → kod. Bilinmeyen tür → null. */
    public static String codeOf(String alertType) {
        if (alertType == null) return null;
        return switch (alertType.toUpperCase(Locale.ROOT)) {
            case "HEARTBEAT_LATE" -> CODE_LATE;
            case "HEARTBEAT_FAIL" -> CODE_FAIL;
            case "HEARTBEAT_OVERRUN" -> CODE_OVERRUN;
            default -> null;
        };
    }
}
