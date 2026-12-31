package com.sitemonitor.service.mydash;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitemonitor.service.UserPreferencesService;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Sabah özeti aboneliğinin SAF kuralları (P-D, 2026-12-25): gönderim saati, hafta içi kuralı, gönderim penceresi, pano
 * kutusu → özet bloğu eşlemesi ve kayıtlı görünüm referansları. Sunucu çağrısı yapmaz; servis, denetleyici ve testler
 * aynı kuralları buradan okur.
 */
public final class MydashMailRules {

    private MydashMailRules() { }

    /** Gönderim saatleri Türkiye saatidir (sabit UTC+3). */
    public static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");
    public static final String DEFAULT_TIME = "08:00";
    /** Gönderim penceresi: seçilen saatten sonra 3 saat (pod yeniden başlasa da o gün bir kez gider; geç kalan gün atlanır). */
    public static final Duration SEND_WINDOW = Duration.ofHours(3);
    public static final int MAX_VIEWS = 5;
    public static final int MAX_VIEW_NAME = UserPreferencesService.MAX_VIEW_NAME;
    public static final Pattern TIME = Pattern.compile("^([01]\\d|2[0-3]):([0-5]\\d)$");
    /** Pano kimliği biçimi (UserPreferencesService pano kimliği kuralıyla aynı). */
    public static final Pattern DASHBOARD_ID = Pattern.compile("^[a-z0-9-]{1,40}$");

    /**
     * Varsayılan pano düzeni — ön yüz {@code myDashModel.DEFAULT_TYPES} ile AYNI (kapı {@code mydashMail.test.js} bu satırı
     * okur). Saklı pano düzeni yoksa özet bu kutulardan türetilir.
     */
    public static final List<String> DEFAULT_TYPES = List.of("alerts_open", "cert_expiring", "monitor_health", "oncall", "status_services", "storms", "activity");

    /** Açık alarm bloğunu besleyen kutular. */
    public static final Set<String> ALERT_WIDGETS = Set.of("noc_light", "alerts_open", "stat_alarms_critical",
            "stat_alarm_oldest", "stat_alarms_unacked", "alert_trend", "noisy_monitors");
    /** İzleme sağlığı bloğunu besleyen kutular. */
    public static final Set<String> MONITOR_WIDGETS = Set.of("monitor_health", "type_heatmap", "team_matrix",
            "stat_monitors_down", "stat_monitors_stale", "stat_success_rate", "stat_teams_failing");
    /** Sertifika bloğunu besleyen kutular. */
    public static final Set<String> CERT_WIDGETS = Set.of("cert_expiring", "stat_certs_expired", "stat_certs_week",
            "stat_certs_month", "stat_cert_errors");

    /**
     * Adres-tabanlı kayıtlı görünüm listeleri — ön yüz {@code userPrefsModel.URL_VIEW_TABS} ile AYNI küme (kapı
     * {@code mydashMail.test.js}). Durum-tabanlı listeler (Tüm Sertifikalar, Envanter …) bağlantıyla açılamaz, seçilemez.
     */
    public static final Set<String> VIEW_LISTS = buildViewLists();

    private static Set<String> buildViewLists() {
        Set<String> s = new LinkedHashSet<>(UserPreferencesService.MONITOR_TYPES);
        s.addAll(List.of("monitoring", "alerthistory", "stats", "incident-history", "activity", "incidents"));
        return Set.copyOf(s);
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Kayıtlı görünüm referansı: liste anahtarı (= sekme) + görünüm adı. */
    public record ViewRef(String list, String name) { }

    /** Bugünün (ya da dünün, pencere taşıyorsa) gönderim dilimi. */
    public record Due(LocalDate day, Instant start, Instant windowEnd) { }

    public static boolean validTime(String t) {
        return t != null && TIME.matcher(t).matches();
    }

    /** Saklı saat okunamazsa varsayılan (hoşgörülü okuma — bozuk bir satır gönderimi durdurmaz). */
    public static LocalTime timeOf(String t) {
        return LocalTime.parse(validTime(t) ? t : DEFAULT_TIME);
    }

    static boolean weekend(LocalDate d) {
        return d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY;
    }

    /**
     * Şu an açık olan gönderim dilimi ya da {@code null}. Bugün ve dün denenir (gece yarısını aşan pencere): dilim
     * {@code [gün saat, + 3 sa)} içindeyse ve hafta içi kuralı izin veriyorsa o günün dilimidir.
     */
    public static Due due(String time, boolean weekdaysOnly, Instant now) {
        if (now == null) return null;
        LocalTime lt = timeOf(time);
        LocalDate today = now.atZone(ZONE).toLocalDate();
        for (LocalDate d : List.of(today, today.minusDays(1))) {
            if (weekdaysOnly && weekend(d)) continue;
            Instant start = d.atTime(lt).atZone(ZONE).toInstant();
            Instant end = start.plus(SEND_WINDOW);
            if (!now.isBefore(start) && now.isBefore(end)) return new Due(d, start, end);
        }
        return null;
    }

    /**
     * Sonraki gönderimin başlangıcı (ekranda "sonraki gönderim"). {@code doneDay} bu güne ait talep var demektir (o gün
     * yeniden gönderilmez). 8 gün içinde bulunamazsa {@code null}.
     */
    public static Instant nextSend(String time, boolean weekdaysOnly, Instant now, LocalDate doneDay) {
        if (now == null) return null;
        LocalTime lt = timeOf(time);
        LocalDate today = now.atZone(ZONE).toLocalDate();
        for (int i = -1; i <= 8; i++) {
            LocalDate d = today.plusDays(i);
            if (weekdaysOnly && weekend(d)) continue;
            if (d.equals(doneDay)) continue;
            Instant start = d.atTime(lt).atZone(ZONE).toInstant();
            if (start.plus(SEND_WINDOW).isAfter(now)) return start;
        }
        return null;
    }

    /** Saklı görünüm referansları (hoşgörülü: bozuk / fazla / tekrar edilen girdiler düşer, en çok {@link #MAX_VIEWS}). */
    public static List<ViewRef> parseViews(String json) {
        List<ViewRef> out = new ArrayList<>();
        if (json == null || json.isBlank()) return out;
        try {
            List<Map<String, Object>> raw = JSON.readValue(json, new TypeReference<List<Map<String, Object>>>() { });
            Set<String> seen = new LinkedHashSet<>();
            for (Map<String, Object> m : raw) {
                if (out.size() >= MAX_VIEWS) break;
                if (m == null || !(m.get("list") instanceof String list) || !(m.get("name") instanceof String name)) continue;
                if (!VIEW_LISTS.contains(list) || name.isBlank() || name.length() > MAX_VIEW_NAME) continue;
                if (seen.add(list + "\u0000" + name)) out.add(new ViewRef(list, name));
            }
        } catch (Exception e) {
            return new ArrayList<>();
        }
        return out;
    }

    public static String viewsJson(List<ViewRef> refs) {
        if (refs == null || refs.isEmpty()) return null;
        List<Map<String, String>> out = new ArrayList<>();
        for (ViewRef r : refs) out.add(Map.of("list", r.list(), "name", r.name()));
        try {
            return JSON.writeValueAsString(out);
        } catch (Exception e) {
            return null;
        }
    }

    /** Kök adres (sondaki / atılır); yoksa {@code null} — postada bağlantı yazılmaz. */
    public static String base(String appUrl) {
        if (appUrl == null || appUrl.isBlank()) return null;
        String b = appUrl.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b.startsWith("http://") || b.startsWith("https://") ? b : null;
    }

    /** Görünüm bağlantısı = ön yüz {@code viewLink}: {@code ?tab=<liste>&<parametreler, tab ve boşlar hariç>}. */
    public static String viewUrl(String base, String list, Map<String, ?> params) {
        if (base == null || list == null) return null;
        StringBuilder sb = new StringBuilder(base).append("/?tab=").append(enc(list));
        if (params != null) {
            int n = 0;
            for (Map.Entry<String, ?> e : params.entrySet()) {
                if (++n > 40) break;
                String k = e.getKey();
                Object v = e.getValue();
                if (k == null || k.isBlank() || "tab".equals(k) || v == null) continue;
                String s = String.valueOf(v);
                if (s.isEmpty() || s.length() > 400) continue;
                sb.append('&').append(enc(k)).append('=').append(enc(s));
            }
        }
        return sb.toString();
    }

    /** "Aboneliği yönet / iptal et" bağlantısı (Kişisel Panom, abonelik penceresi açık). */
    public static String manageUrl(String base) {
        return base == null ? null : base + "/?tab=mydash&md_mail=1";
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
