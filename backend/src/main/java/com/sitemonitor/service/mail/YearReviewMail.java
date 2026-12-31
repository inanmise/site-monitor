package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Btn;
import com.sitemonitor.service.mail.MailKit.Variant;
import com.sitemonitor.service.mail.MailTokens.Tone;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Yıl Özeti duyuru postası (2026-12-31). Kurum içi kullanıcılara elle gönderilir: global yönetici {@code .eml} olarak
 * indirir, Outlook'ta açıp alıcıları kendisi seçer (toplu gönderim YOK). Gövde, yıl özeti yanıtının ({@code
 * YearReviewService.get}) kendisinden kurulur — sayfa ile aynı sayılar.
 *
 * <p>Kurallar: okunamayan bölüm "okunamadı" der, asla 0 yazmaz; bilinmeyen değer "—"; kişi listesi (en çok giriş
 * yapanlar) postaya KONMAZ — postayı herkes alır, maskeli tanıtıcı bile tanınabilir. Takım adları teşekkür bölümünde
 * yer alır. Marka "Site Monitor" (iki kelime).
 */
public final class YearReviewMail {

    private YearReviewMail() { }

    /** Teşekkür bölümünde gösterilen en çok takım adı (gerisi "+N"). */
    public static final int MAX_TEAMS = 40;
    /** Postadaki en çok öne çıkan başlık. */
    public static final int MAX_HIGHLIGHTS = 12;

    public static String subject(int year, String lang) {
        return en(lang) ? "[Site Monitor] " + year + " Year in Review" : "[Site Monitor] " + year + " Yıl Özeti";
    }

    /**
     * @param data    yıl özeti yanıtı (bölümler + {@code texts})
     * @param lang    "tr" | "en"
     * @param baseUrl uygulama adresi ({@code site.monitor.app.base-url}); http(s) değilse düğme konmaz
     */
    @SuppressWarnings("unchecked")
    public static MailDoc.Mail build(Map<String, Object> data, String lang, String baseUrl) {
        boolean en = en(lang);
        int year = data.get("year") instanceof Number n ? n.intValue() : LocalDate.now(ZoneId.of("Europe/Istanbul")).getYear();
        Map<String, Object> texts = map(data.get("texts"));
        Map<String, Object> sections = map(data.get("sections"));
        String intro = str(texts == null ? null : texts.get("intro"));
        String base = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        boolean links = base.startsWith("http://") || base.startsWith("https://");

        MailDoc d = MailDoc.create(subject(year, lang)).wide()
                .preheader(en ? "How " + year + " went at Site Monitor — the numbers, the teams and what changed."
                        : year + " Site Monitor'de nasıl geçti — rakamlar, takımlar ve üründe neler değişti.")
                .kicker(en ? "Site Monitor · Year in Review" : "Site Monitor · Yıl Özeti")
                .title(en ? year + " at Site Monitor" : year + " Site Monitor'de nasıl geçti",
                        intro == null ? null : intro);

        String asOf = asOf(data, en);
        if (asOf != null) d.note(asOf);

        // ── Kullanım ─────────────────────────────────────────────────────────────
        Map<String, Object> usage = map(sections == null ? null : sections.get("usage"));
        d.heading(en ? "Usage" : "Kullanım", en ? "Successful sign-ins during the year" : "Yıl boyunca başarılı girişler");
        if (!ok(usage)) {
            unreadable(d, en);
        } else {
            List<MailKit.Kpi> k = new ArrayList<>();
            k.add(kpi(en ? "People who signed in" : "Giriş yapan kişi", num(usage.get("users"), en), null));
            k.add(kpi(en ? "Sessions" : "Oturum", num(usage.get("sessions"), en), null));
            k.add(kpi(en ? "Sessions per person" : "Kişi başına oturum", dec(usage.get("avg_sessions"), en),
                    en ? "average" : "ortalama"));
            Object nu = usage.get("new_users_total");
            k.add(kpi(en ? "New people" : "İlk kez giren", atLeast(Boolean.TRUE.equals(usage.get("new_users_truncated")), num(nu, en), en),
                    en ? "first sign-in this year" : "ilk girişi bu yıl"));
            d.kpis(k);
            Map<String, Object> busiest = map(usage.get("busiest_day"));
            if (busiest != null && busiest.get("day") != null) {
                String line = (en ? "Busiest day: " : "En yoğun gün: ") + day(str(busiest.get("day")), en) + " · "
                        + num(busiest.get("sessions"), en) + (en ? " sessions" : " oturum");
                d.paragraph(line);
            }
        }

        // ── Ekranlar ─────────────────────────────────────────────────────────────
        Map<String, Object> screens = map(sections == null ? null : sections.get("screens"));
        if (screens != null && "ok".equals(screens.get("state"))) {
            String scope = range(str(screens.get("covered_from")), str(screens.get("covered_to")), en);
            d.heading(en ? "Screens" : "Ekranlar",
                    (en ? "Screen use is kept for a limited time; this covers " : "Ekran kullanımı sınırlı süre tutulur; bu bölüm şu aralığı kapsar: ")
                            + (scope == null ? "—" : scope));
            List<MailKit.Kpi> k = new ArrayList<>();
            k.add(kpi(en ? "Hours on screen" : "Ekranda geçen saat", dec(screens.get("hours"), en), en ? "approximate" : "yaklaşık"));
            k.add(kpi(en ? "Screens used" : "Kullanılan ekran", num(screens.get("screens_used"), en), null));
            k.add(kpi(en ? "Busiest month" : "En kalabalık ay", num(screens.get("peak_people"), en), en ? "people" : "kişi"));
            d.kpis(k);
        }

        // ── İzleme ───────────────────────────────────────────────────────────────
        Map<String, Object> mon = map(sections == null ? null : sections.get("monitoring"));
        d.heading(en ? "Monitoring" : "İzleme", en ? "Monitors today, checks during the year" : "Bugünkü izlemeler, yıl boyunca yapılan kontroller");
        if (!ok(mon)) {
            unreadable(d, en);
        } else {
            List<MailKit.Kpi> k = new ArrayList<>();
            k.add(kpi(en ? "Active monitors" : "Etkin izleme", Boolean.FALSE.equals(mon.get("complete")) ? "—" : num(mon.get("active"), en),
                    en ? "certificates included" : "sertifikalar dahil"));
            k.add(kpi(en ? "Checks" : "Kontrol", num(mon.get("checks"), en), null));
            k.add(kpi(en ? "Average availability" : "Ortalama erişilebilirlik", pct(mon.get("availability_pct"), en),
                    Boolean.TRUE.equals(mon.get("maintenance_excluded")) ? (en ? "planned maintenance excluded" : "planlı bakım hariç") : null));
            d.kpis(k);
        }

        // ── Alarmlar ve bildirimler ─────────────────────────────────────────────
        Map<String, Object> al = map(sections == null ? null : sections.get("alarms"));
        Map<String, Object> no = map(sections == null ? null : sections.get("notifications"));
        d.heading(en ? "Alarms and notifications" : "Alarmlar ve bildirimler");
        if (!ok(al)) {
            unreadable(d, en);
        } else {
            List<MailKit.Kpi> k = new ArrayList<>();
            k.add(kpi(en ? "Alarms opened" : "Açılan alarm", num(al.get("opened"), en), null));
            k.add(kpi(en ? "Alarms closed" : "Kapanan alarm", num(al.get("closed"), en), null));
            k.add(kpi(en ? "Time to acknowledge" : "Sahiplenme süresi", duration(al.get("mtta_minutes"), en), en ? "median" : "ortanca"));
            k.add(kpi(en ? "Time to resolve" : "Çözülme süresi", duration(al.get("mttr_minutes"), en), en ? "median" : "ortanca"));
            d.kpis(k);
        }
        if (ok(no)) {
            List<MailKit.Kpi> k = new ArrayList<>();
            k.add(kpi(en ? "E-mails sent" : "Gönderilen e-posta", num(no.get("email"), en), null));
            k.add(kpi(en ? "Push notifications" : "Push bildirimi", num(no.get("push"), en), null));
            k.add(kpi(en ? "Calls to 24/7" : "7/24 bildirimi", num(no.get("noc"), en), null));
            k.add(kpi(en ? "Calmed by storm grouping" : "Fırtınada gruplanan", num(no.get("storm_prevented"), en),
                    en ? "alarms grouped into one notice" : "tek bildirimde toplanan alarm"));
            d.kpis(k);
        }

        // ── Sertifikalar ─────────────────────────────────────────────────────────
        Map<String, Object> cert = map(sections == null ? null : sections.get("certificates"));
        if (ok(cert)) {
            Map<String, Object> ren = map(cert.get("renewals"));
            if (ren != null && ren.get("renewals") instanceof Number) {
                String hint = Boolean.TRUE.equals(ren.get("clamped"))
                        ? (en ? "since " : "") + day(str(ren.get("from")), en) + (en ? "" : " tarihinden beri")
                        : null;
                d.heading(en ? "Certificates" : "Sertifikalar");
                List<MailKit.Kpi> k = new ArrayList<>();
                k.add(kpi(en ? "Certificates renewed" : "Yenilenen sertifika", num(ren.get("renewals"), en), hint));
                k.add(kpi(en ? "Renewed before expiry" : "Süresi dolmadan yenilenen", num(ren.get("before_expiry"), en), null));
                d.kpis(k);
            } else if (map(cert.get("errors")) != null && "retention".equals(map(cert.get("errors")).get("renewals"))) {
                // Saklama süresi dışında: 0 yazılmaz, neden söylenir.
                d.heading(en ? "Certificates" : "Sertifikalar");
                d.note(en ? "Renewed certificates could not be read — this year's records are past the retention period."
                        : "Yenilenen sertifika sayısı okunamadı — bu yılın kayıtları saklama süresi dışında.");
            }
        }

        // ── Süreçler ─────────────────────────────────────────────────────────────
        Map<String, Object> pr = map(sections == null ? null : sections.get("processes"));
        d.heading(en ? "Processes and teams" : "Süreçler ve takımlar");
        if (!ok(pr)) {
            unreadable(d, en);
        } else {
            List<MailKit.Kpi> k = new ArrayList<>();
            k.add(kpi(en ? "Incident records" : "Olay kaydı", num(pr.get("incidents"), en), null));
            k.add(kpi(en ? "Postmortems" : "Postmortem", num(pr.get("postmortems"), en), null));
            k.add(kpi(en ? "Actions completed" : "Tamamlanan aksiyon", num(pr.get("actions_done"), en), null));
            k.add(kpi(en ? "Weekly reports approved" : "Onaylanan haftalık rapor", num(pr.get("weekly_reports"), en), null));
            k.add(kpi(en ? "Channel reports sent" : "Gönderilen kanal raporu", num(pr.get("channel_reports"), en), null));
            k.add(kpi(en ? "On-call routine days" : "Tamamlanan rutin günü", num(pr.get("routine_days"), en), null));
            d.kpis(k);
        }

        // ── Ürün ─────────────────────────────────────────────────────────────────
        Map<String, Object> prod = map(sections == null ? null : sections.get("product"));
        d.heading(en ? "What changed in the product" : "Üründe neler değişti");
        if (ok(prod)) {
            List<MailKit.Kpi> k = new ArrayList<>();
            k.add(kpi(en ? "Releases" : "Sürüm", num(prod.get("releases"), en), null));
            k.add(kpi(en ? "New features" : "Yeni özellik", num(prod.get("feat"), en), null));
            k.add(kpi(en ? "Fixes" : "Düzeltme", num(prod.get("fix"), en), null));
            d.kpis(k);
        } else {
            unreadable(d, en);
        }
        List<Map<String, Object>> hs = texts == null ? List.of() : list(texts.get("highlights"));
        if (!hs.isEmpty()) {
            List<String> html = new ArrayList<>();
            List<String> plain = new ArrayList<>();
            int n = 0;
            for (Map<String, Object> h : hs) {
                if (n++ >= MAX_HIGHLIGHTS) break;
                String title = str(h.get("title"));
                String body = str(h.get("body"));
                if (title == null) continue;
                html.add("<strong>" + MailKit.esc(title) + "</strong>" + (body == null ? "" : " — " + MailKit.esc(body)));
                plain.add(title + (body == null ? "" : " — " + body));
            }
            if (!html.isEmpty()) d.bulletsHtml(html, plain);
        }

        // ── Teşekkür ─────────────────────────────────────────────────────────────
        Map<String, Object> th = map(sections == null ? null : sections.get("thanks"));
        String thanks = str(texts == null ? null : texts.get("thanks"));
        d.heading(en ? "Thank you" : "Teşekkürler");
        if (thanks != null) d.paragraph(thanks);
        if (ok(th)) {
            List<String> facts = new ArrayList<>();
            boolean fbCut = Boolean.TRUE.equals(th.get("feedback_truncated"));
            boolean tmCut = Boolean.TRUE.equals(th.get("teams_truncated"));
            if (th.get("feedback") instanceof Number f && f.longValue() > 0) {
                facts.add(en ? atLeast(fbCut, num(f, true), true) + " reports and suggestions sent through \"Report an issue\""
                        : "\"Sorun bildir\" ile gelen " + atLeast(fbCut, num(f, false), false) + " bildirim ve öneri");
            }
            if (th.get("team_count") instanceof Number tc && tc.longValue() > 0) {
                facts.add(en ? atLeast(tmCut, num(tc, true), true) + " teams used Site Monitor this year"
                        : "Bu yıl " + atLeast(tmCut, num(tc, false), false) + " takım Site Monitor'ü kullandı");
            }
            if (!facts.isEmpty()) d.bullets(facts);
            List<Object> teams = th.get("teams") instanceof List<?> l ? (List<Object>) l : List.of();
            if (!teams.isEmpty()) {
                List<String> names = new ArrayList<>();
                for (Object t : teams) {
                    if (names.size() >= MAX_TEAMS) break;
                    if (t != null && !String.valueOf(t).isBlank()) names.add(String.valueOf(t));
                }
                if (teams.size() > names.size()) names.add("+" + (teams.size() - names.size()));
                d.chips(names);
            }
        }

        // ── Davet ────────────────────────────────────────────────────────────────
        String invite = str(texts == null ? null : texts.get("invite"));
        d.alert(Tone.INFO, en ? "Let's shape " + (year + 1) + " together" : (year + 1) + " yılını birlikte şekillendirelim",
                invite == null ? (en ? "Send us your ideas with \"Report an issue\" in the app."
                        : "Fikirlerinizi uygulamadaki \"Sorun bildir\" seçeneğiyle bize iletin.") : invite);
        if (links) {
            d.buttons(null, List.of(new Btn(base + "/?tab=yearreview&yr_y=" + year,
                    en ? "Open the Year in Review" : "Yıl Özeti'ni aç", Variant.PRIMARY)));
        }
        String why = en
                ? "This e-mail is the year-end summary of Site Monitor, prepared for the people and teams who use it."
                : "Bu posta, Site Monitor'ü kullanan kişiler ve takımlar için hazırlanan yıl sonu özetidir.";
        d.footerWhyCustom(MailKit.esc(why), why)
         .footerMeta(en ? "Site Monitor — Year in Review " + year : "Site Monitor — " + year + " Yıl Özeti", null);
        return d.build();
    }

    // ── yardımcılar ─────────────────────────────────────────────────────────────

    static boolean en(String lang) {
        return "en".equalsIgnoreCase(lang == null ? "" : lang.trim());
    }

    static boolean ok(Map<String, Object> section) {
        return section != null && !"unreadable".equals(section.get("state"));
    }

    private static void unreadable(MailDoc d, boolean en) {
        d.note(en ? "This section could not be read when the summary was prepared." : "Bu bölüm özet hazırlanırken okunamadı.");
    }

    private static MailKit.Kpi kpi(String label, String value, String hint) {
        return new MailKit.Kpi(label, value, null, null, null, hint);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(Object o) {
        if (!(o instanceof List<?> l)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object x : l) if (x instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
        return out;
    }

    static String str(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : s;
    }

    private static Locale locale(boolean en) {
        return en ? Locale.forLanguageTag("en-GB") : Locale.forLanguageTag("tr-TR");
    }

    /** Tam sayı; sayı değilse "—" (bilinmeyen değer asla 0 yazılmaz). */
    static String num(Object v, boolean en) {
        if (!(v instanceof Number n)) return "—";
        return NumberFormat.getIntegerInstance(locale(en)).format(n.longValue());
    }

    /** Bir ondalıklı sayı. */
    static String dec(Object v, boolean en) {
        if (!(v instanceof Number n)) return "—";
        NumberFormat f = NumberFormat.getNumberInstance(locale(en));
        f.setMaximumFractionDigits(1);
        f.setMinimumFractionDigits(0);
        return f.format(n.doubleValue());
    }

    /** Yüzde: TR "%99,95", EN "99.95%" (iki ondalığa kadar, aşağı yuvarlanmış değer sunucudan gelir). */
    static String pct(Object v, boolean en) {
        if (!(v instanceof Number n)) return "—";
        NumberFormat f = NumberFormat.getNumberInstance(locale(en));
        f.setMaximumFractionDigits(2);
        f.setMinimumFractionDigits(0);
        f.setRoundingMode(RoundingMode.DOWN);
        String s = f.format(new BigDecimal(String.valueOf(n)));
        return en ? s + "%" : "%" + s;
    }

    /** Dakika → "1 sa 5 dk" / "1 h 5 min"; bir günden uzunsa gün + saat. */
    static String duration(Object v, boolean en) {
        if (!(v instanceof Number n)) return "—";
        long m = Math.round(n.doubleValue());
        if (m < 1) return en ? "< 1 min" : "< 1 dk";
        if (m < 60) return m + (en ? " min" : " dk");
        long h = m / 60;
        if (h < 24) {
            long r = m % 60;
            return h + (en ? " h" : " sa") + (r == 0 ? "" : " " + r + (en ? " min" : " dk"));
        }
        long dd = h / 24, rh = h % 24;
        return dd + (en ? " d" : " g") + (rh == 0 ? "" : " " + rh + (en ? " h" : " sa"));
    }

    private static final DateTimeFormatter DAY_TR = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("tr-TR"));
    private static final DateTimeFormatter DAY_EN = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("en-GB"));

    /** "2026-10-02" → "2 Ekim 2026" / "2 October 2026"; okunamazsa olduğu gibi. */
    static String day(String iso, boolean en) {
        if (iso == null) return "—";
        try {
            return LocalDate.parse(iso.length() > 10 ? iso.substring(0, 10) : iso).format(en ? DAY_EN : DAY_TR);
        } catch (RuntimeException e) {
            return iso;
        }
    }

    /** Satır sınırı aşıldıysa sayı alt sınırdır: "en az N" / "at least N". */
    private static String atLeast(boolean cut, String value, boolean en) {
        if (!cut || value == null || "—".equals(value)) return value;
        return (en ? "at least " : "en az ") + value;
    }

    private static String range(String from, String to, boolean en) {
        if (from == null || to == null) return null;
        return day(from, en) + " – " + day(to, en);
    }

    /** Süren yıl: "Rakamlar 31 Aralık 2026 itibarıyla" notu; biten yıl için null. */
    private static String asOf(Map<String, Object> data, boolean en) {
        if (!Boolean.TRUE.equals(data.get("live"))) return null;
        String at = str(data.get("computed_at"));
        if (at == null) return null;
        String d = day(at, en);
        return en ? "The year is not over yet; figures are as of " + d + "." : "Yıl henüz bitmedi; rakamlar " + d + " itibarıyladır.";
    }
}
