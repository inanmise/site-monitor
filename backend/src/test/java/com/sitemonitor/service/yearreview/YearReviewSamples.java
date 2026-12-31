package com.sitemonitor.service.yearreview;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Yıl Özeti için SAHTE, gerçekçi bir yanıt (posta şablonu, e-posta galerisi ve denetleyici testleri ortak kullanır).
 * Hiçbir değer gerçek bir kişiye / takıma ait değildir.
 */
public final class YearReviewSamples {

    private YearReviewSamples() { }

    /** Tam yanıt: bölümler + metinler (TR ya da EN varsayılanları). */
    public static Map<String, Object> payload(int year, boolean live, String lang) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("year", year);
        data.put("live", live);
        data.put("computed_at", year + "-12-31T09:00:00Z");
        data.put("source", live ? "live" : "snapshot");
        data.put("period", Map.of("from", year + "-01-01", "to", year + "-12-31", "through", year + "-12-31"));
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("usage", usage(year));
        s.put("screens", screens(year));
        s.put("monitoring", monitoring(year));
        s.put("alarms", alarms(year));
        s.put("notifications", ok(Map.of("email", 18240, "push", 9310, "noc", 412, "storm_prevented", 1350)));
        s.put("certificates", certificates());
        s.put("processes", ok(Map.ofEntries(Map.entry("incidents", 64), Map.entry("postmortems", 21),
                Map.entry("actions", 88), Map.entry("actions_done", 71), Map.entry("actions_open", 17),
                Map.entry("weekly_reports", 312), Map.entry("channel_reports", 96),
                Map.entry("channel_report_channels", 14), Map.entry("routine_days", 240),
                Map.entry("routine_teams", 6), Map.entry("reminders_done", 133), Map.entry("teams", 28))));
        Map<String, Object> thanks = new LinkedHashMap<>();
        thanks.put("state", "ok");
        thanks.put("feedback", 47);
        thanks.put("feedback_people", 31);
        thanks.put("feedback_categories", Map.of("BUG", 19, "SUGGESTION", 22, "OTHER", 6));
        thanks.put("feedback_teams", List.of("Takım A", "Takım B"));
        thanks.put("teams", List.of("Ağ Operasyon Takımı", "Dijital Kanallar Takımı", "Takım A", "Takım B"));
        thanks.put("team_count", 4);
        s.put("thanks", thanks);
        s.put("product", ok(Map.of("releases", 281, "feat", 168, "fix", 104, "perf", 9,
                "first_version", "20.1.0", "first_at", year + "-05-16", "last_version", "20.281.0",
                "last_at", year + "-12-31")));
        data.put("sections", s);
        String l = YearReviewTexts.normLang(lang);
        YearReviewTexts.Defaults d = YearReviewTexts.defaults(year, l);
        YearReviewTexts.Texts t = new YearReviewTexts.Texts(l, d.intro(), d.thanks(), d.invite(), d.highlights(), 0,
                null, null, false);
        data.put("texts", t.toMap());
        return data;
    }

    private static Map<String, Object> ok(Map<String, Object> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", "ok");
        out.putAll(m);
        return out;
    }

    private static Map<String, Object> usage(int year) {
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("state", "ok");
        u.put("users", 412);
        u.put("sessions", 58210);
        u.put("avg_sessions", 141.3);
        u.put("busiest_day", Map.of("day", year + "-11-18", "weekday", 2, "sessions", 610));
        u.put("audit_from", year + "-05-16");
        List<Map<String, Object>> monthly = new ArrayList<>();
        for (int m = 1; m <= 12; m++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("month", String.format("%04d-%02d", year, m));
            row.put("users", m < 5 ? null : 100 + m * 20);
            row.put("sessions", m < 5 ? null : 3000 + m * 400);
            row.put("new_users", m < 5 ? null : 10 + m);
            monthly.add(row);
        }
        u.put("monthly", monthly);
        u.put("new_users_total", 188);
        u.put("methods", Map.of("LDAP", 41000, "LOCAL", 900, "OTP_PUSH", 3100, "OTP_EMAIL", 420,
                "REMEMBER_ME", 12790, "UNKNOWN", 0));
        u.put("methods_estimated", false);
        List<List<Integer>> heat = new ArrayList<>();
        for (int d = 0; d < 7; d++) {
            List<Integer> row = new ArrayList<>();
            for (int h = 0; h < 24; h++) row.add(d < 5 && h >= 8 && h <= 18 ? 200 + h : 5);
            heat.add(row);
        }
        u.put("heatmap", heat);
        u.put("top_users", List.of(
                Map.of("user", "ab•••c", "team", "Takım A", "sessions", 2210),
                Map.of("user", "de•••f", "team", "Takım B", "sessions", 1980)));
        u.put("teams", List.of(Map.of("team", "Takım A", "members", 20, "active", 18, "pct", 90.0)));
        u.put("truncated", false);
        return u;
    }

    private static Map<String, Object> screens(int year) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("state", "ok");
        s.put("covered_from", year + "-10-02");
        s.put("covered_to", year + "-12-31");
        s.put("screens_used", 47);
        s.put("visits", 92010);
        s.put("hours", 7340.5);
        s.put("peak_people", 286);
        s.put("top", List.of(Map.of("tab", "dashboard", "visits", 22000, "hours", 1800.0, "people", 240),
                Map.of("tab", "alerthistory", "visits", 11000, "hours", 900.0, "people", 180)));
        s.put("monthly", List.of(Map.of("month", year + "-10", "people", 250),
                Map.of("month", year + "-11", "people", 286), Map.of("month", year + "-12", "people", 270)));
        return s;
    }

    private static Map<String, Object> monitoring(int year) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", "ok");
        m.put("types", List.of(Map.of("type", "http", "total", 420, "active", 401),
                Map.of("type", "cert", "total", 900, "active", 880)));
        m.put("total", 1320);
        m.put("active", 1281);
        m.put("complete", true);
        m.put("checks", 48_200_000L);
        m.put("availability_pct", 99.87);
        m.put("maintenance_excluded", true);
        List<Map<String, Object>> monthly = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("month", String.format("%04d-%02d", year, i));
            row.put("checks", i < 5 ? null : 4_000_000L + i * 10_000L);
            monthly.add(row);
        }
        m.put("checks_monthly", monthly);
        m.put("checks_by_type", List.of(Map.of("type", "http", "checks", 12_000_000L, "availability_pct", 99.9)));
        return m;
    }

    private static Map<String, Object> alarms(int year) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("state", "ok");
        a.put("opened", 6120);
        a.put("closed", 6040);
        a.put("by_level", Map.of("CRITICAL", 820, "HIGH", 1900, "WARNING", 3400));
        a.put("top_types", List.of(Map.of("type", "HTTP_DOWN", "count", 1400), Map.of("type", "PING_DOWN", "count", 980)));
        List<Map<String, Object>> monthly = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("month", String.format("%04d-%02d", year, i));
            row.put("opened", i < 5 ? null : 600 + i);
            monthly.add(row);
        }
        a.put("monthly", monthly);
        a.put("mtta_minutes", 7.0);
        a.put("mtta_avg_minutes", 19.4);
        a.put("mtta_sample", 2210);
        a.put("mttr_minutes", 42.0);
        a.put("mttr_avg_minutes", 118.0);
        a.put("mttr_sample", 5900);
        a.put("covered_from", year + "-05-16");
        a.put("truncated", false);
        return a;
    }

    private static Map<String, Object> certificates() {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("state", "ok");
        c.put("network", 880);
        c.put("uploaded", 20);
        c.put("renewals", Map.of("renewals", 214, "before_expiry", 201, "after_expiry", 13, "lapses", 4,
                "from", "2026-07-04", "clamped", true, "retention_days", 180));
        c.put("tls_grades", Map.of("A+", 300, "A", 410, "B", 90, "F", 6));
        c.put("quantum", Map.of("day", "2026-12-31", "CRITICAL", 120, "RISK", 300, "PARTIAL", 200,
                "READY", 180, "UNKNOWN", 80, "NOT_APPLICABLE", 20));
        return c;
    }

    /** Bir bölümü "okunamadı" yapar (posta / sayfa okunamadı durumunu dener). */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> withUnreadable(Map<String, Object> data, String section) {
        Map<String, Object> s = new LinkedHashMap<>((Map<String, Object>) data.get("sections"));
        s.put(section, Map.of("state", "unreadable", "error", "DataAccessResourceFailureException"));
        Map<String, Object> out = new LinkedHashMap<>(data);
        out.put("sections", s);
        return out;
    }
}
