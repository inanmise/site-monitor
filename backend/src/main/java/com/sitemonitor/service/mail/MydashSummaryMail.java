package com.sitemonitor.service.mail;

import com.sitemonitor.service.MonitorTypeCatalog;
import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Cell;
import com.sitemonitor.service.mail.MailKit.Col;
import com.sitemonitor.service.mail.MailKit.Stat;
import com.sitemonitor.service.mail.MailTokens.Tone;
import com.sitemonitor.service.mydash.MydashMailRules;
import com.sitemonitor.service.mydash.MydashSummary;
import com.sitemonitor.service.mydash.MydashSummary.AlertRow;
import com.sitemonitor.service.mydash.MydashSummary.AlertsData;
import com.sitemonitor.service.mydash.MydashSummary.Block;
import com.sitemonitor.service.mydash.MydashSummary.CertRow;
import com.sitemonitor.service.mydash.MydashSummary.CertsData;
import com.sitemonitor.service.mydash.MydashSummary.MonitorRow;
import com.sitemonitor.service.mydash.MydashSummary.MonitorsData;
import com.sitemonitor.service.mydash.MydashSummary.ViewLink;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Kişisel Panom sabah özeti e-postası (P-D, 2026-12-25). Yalnız KİŞİNİN KENDİ izin / kapsamıyla kurulmuş özeti yazar
 * ({@link MydashSummary}); başka birinin verisi yoktur. Okunamayan bir blok "okunamadı" der (0 yazılmaz), yetkisi olmayan
 * blok bunu söyler. Saatler Türkiye saati. Kişinin diline göre TR / EN.
 */
public final class MydashSummaryMail {

    private MydashSummaryMail() { }

    /** Postanın girdisi. {@code base} null = bağlantı yazılmaz ({@link MydashMailRules#base}). */
    public record Info(MydashSummary summary, String personName, LocalDate day, String base) { }

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("dd.MM HH:mm");

    private static final Map<String, String> LABELS_EN = Map.ofEntries(
            Map.entry("cert", "Certificate"), Map.entry("domain", "Domain"), Map.entry("http", "HTTP/Website"),
            Map.entry("ping", "Ping"), Map.entry("port", "Port"), Map.entry("dns", "DNS"), Map.entry("keyword", "Keyword"),
            Map.entry("page", "Page integrity"), Map.entry("pagespeed", "Page speed"), Map.entry("scripted", "Synthetic (k6)"),
            Map.entry("dbquery", "Database query"), Map.entry("heartbeat", "Heartbeat (scheduled job)"),
            Map.entry(MonitorTypeCatalog.UPTIME_PAGE, "Accessibility"));

    public static String subject(LocalDate day, boolean en) {
        String d = day == null ? "" : " — " + DAY.format(day);
        return en ? "[Site Monitor] Morning summary" + d : "[Site Monitor] Sabah özeti" + d;
    }

    /** İzleme türü / alarm sayfası etiketi. */
    static String typeLabel(String type, boolean en) {
        if (type == null || type.isBlank()) return "—";
        if (en) return LABELS_EN.getOrDefault(type, type);
        if (MonitorTypeCatalog.UPTIME_PAGE.equals(type)) return "Erişilebilirlik";
        return MonitorTypeCatalog.label(type);
    }

    static String levelLabel(String level, boolean en) {
        if (level == null) return "—";
        return switch (level) {
            case "CRITICAL" -> en ? "Critical" : "Kritik";
            case "HIGH" -> en ? "High" : "Yüksek";
            case "WARNING" -> en ? "Warning" : "Uyarı";
            default -> level;
        };
    }

    static String levelColor(String level) {
        if ("CRITICAL".equals(level)) return MailTokens.DESTRUCTIVE;
        if ("HIGH".equals(level)) return MailTokens.WARNING;
        return null;
    }

    /** Saklı zaman damgası (UTC, bölgesiz ya da bölgeli) → Türkiye saati "gg.AA SS:dd"; okunamazsa "—". */
    static String stamp(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 40) return "—";
        try {
            Instant at;
            String s = raw.trim();
            if (s.endsWith("Z") || s.matches(".*[+-]\\d\\d:?\\d\\d$")) at = OffsetDateTime.parse(s).toInstant();
            else at = LocalDateTime.parse(s).toInstant(ZoneOffset.UTC);
            return STAMP.format(at.atZone(MydashMailRules.ZONE));
        } catch (RuntimeException e) {
            return "—";
        }
    }

    static String daysText(Integer days, boolean en) {
        if (days == null) return "—";
        if (days < 0) return en ? "expired " + (-days) + (days == -1 ? " day ago" : " days ago") : (-days) + " gün önce doldu";
        if (days == 0) return en ? "expires today" : "bugün bitiyor";
        return en ? days + (days == 1 ? " day" : " days") : days + " gün";
    }

    /** Ön başlık: bilinen sayılardan kısa bir satır (okunamayan blok yazılmaz). */
    static String preheader(MydashSummary s, boolean en) {
        List<String> parts = new ArrayList<>();
        if (s.alerts() != null && s.alerts().isOk()) {
            long n = s.alerts().data().total();
            parts.add(en ? n + (n == 1 ? " open alarm" : " open alarms") : n + " açık alarm");
        }
        if (s.monitors() != null && s.monitors().isOk()) {
            long n = s.monitors().data().down() + s.monitors().data().stale();
            parts.add(en ? n + (n == 1 ? " monitor with a problem" : " monitors with a problem") : n + " sorunlu izleme");
        }
        if (s.certs() != null && s.certs().isOk()) {
            long n = s.certs().data().expiring30();
            parts.add(en ? n + (n == 1 ? " certificate expiring within 30 days" : " certificates expiring within 30 days")
                    : n + " sertifika 30 gün içinde bitiyor");
        }
        if (parts.isEmpty()) return en ? "Your Personal dashboard summary" : "Kişisel Panom özetiniz";
        return String.join(" · ", parts);
    }

    public static MailDoc.Mail build(Info in, boolean en) {
        MydashSummary s = in.summary();
        String name = in.personName() == null || in.personName().isBlank() ? null : in.personName().trim();
        String board = s.dashboardName() == null || s.dashboardName().isBlank()
                ? (en ? "Personal dashboard" : "Kişisel Panom") : s.dashboardName().trim();
        MailDoc d = MailDoc.create(subject(in.day(), en))
                .preheader(preheader(s, en))
                .kicker(en ? "Morning summary" : "Sabah özeti");
        if (en) d.english();
        d.badges(Badge.outline(board));
        String day = in.day() == null ? "" : DAY.format(in.day());
        d.title(name == null ? (en ? "Good morning" : "Günaydın") : (en ? "Good morning, " : "Günaydın, ") + name,
                en ? day + " — the boxes of your Personal dashboard, as seen with your own permissions. The numbers show the moment "
                        + "this e-mail was prepared; open Site Monitor for the current state."
                   : day + " — Kişisel Panom'unuzdaki kutuların kendi yetkinizle görülen özeti. Sayılar e-postanın hazırlandığı anı "
                        + "gösterir; güncel durum için Site Monitor'ü açın.");
        if (s.dashboardFallback()) {
            d.alert(Tone.INFO, en ? "Main dashboard used" : "Ana pano kullanıldı",
                    en ? "The dashboard chosen for this summary no longer exists, so the main dashboard was summarised. "
                            + "You can choose another one in the subscription settings."
                       : "Bu özet için seçtiğiniz pano artık yok; ana pano özetlendi. Abonelik ayarlarından başka bir pano seçebilirsiniz.");
        }
        boolean any = false;
        if (s.alerts() != null) { alerts(d, s.alerts(), en); any = true; }
        if (s.monitors() != null) { monitors(d, s.monitors(), en); any = true; }
        if (s.certs() != null) { certs(d, s.certs(), en); any = true; }
        if (!any) {
            d.note(en ? "Your dashboard has no box that the e-mail summary can show (open alarms, monitor health, certificates)."
                    : "Panonuzda e-posta özetinin gösterebildiği kutu yok (açık alarmlar, izleme sağlığı, sertifikalar).");
        }
        if (s.otherBoxes() > 0) {
            d.note(en ? s.otherBoxes() + (s.otherBoxes() == 1 ? " more box" : " more boxes")
                            + " on your dashboard have no e-mail form; you can see them on the Personal dashboard."
                    : "Panonuzdaki " + s.otherBoxes() + " kutunun e-posta karşılığı yok; onları Kişisel Panom'da görebilirsiniz.");
        }
        views(d, s, in.base(), en);
        if (in.base() != null) d.button(in.base() + "/?tab=mydash", en ? "Open Personal dashboard →" : "Kişisel Panom'u aç →");
        String manage = MydashMailRules.manageUrl(in.base());
        String whyText = en ? "You received this e-mail because you turned on the morning summary of your Personal dashboard in "
                + "Site Monitor. You can change the time and content or turn it off in the subscription settings."
                : "Bu e-posta, Site Monitor'de Kişisel Panom sabah özetini açtığınız için gönderildi. Saati ve içeriği abonelik "
                + "ayarlarından değiştirebilir ya da özeti kapatabilirsiniz.";
        String whyHtml = MailKit.esc(whyText) + (manage == null ? ""
                : " " + MailKit.link(manage, en ? "Manage the subscription / unsubscribe" : "Aboneliği yönet / kapat"));
        d.footerWhyCustom(whyHtml, manage == null ? whyText
                : whyText + " " + (en ? "Manage the subscription / unsubscribe" : "Aboneliği yönet / kapat") + ": " + manage);
        d.footerMeta(en ? "Site Monitor — morning summary" : "Site Monitor — sabah özeti", "Site Monitor");
        return d.build();
    }

    private static boolean blockProblem(MailDoc d, Block<?> b, String heading, boolean en) {
        if (b.state() == MydashSummary.State.NO_ACCESS) {
            d.heading(heading);
            d.note(en ? "You do not have permission to see this part, so it is left out." : "Bu bölümü görme yetkiniz yok; özete alınmadı.");
            return true;
        }
        if (!b.isOk()) {
            d.heading(heading);
            d.alert(Tone.WARNING, en ? "Could not be read" : "Okunamadı",
                    en ? "This part could not be read while the e-mail was being prepared; no number is written for it. "
                            + "Check it in Site Monitor."
                       : "Bu bölüm e-posta hazırlanırken okunamadı; sayısı yazılmadı. Site Monitor'de kontrol edin.");
            return true;
        }
        return false;
    }

    private static void alerts(MailDoc d, Block<AlertsData> b, boolean en) {
        String heading = en ? "Open alarms" : "Açık alarmlar";
        if (blockProblem(d, b, heading, en)) return;
        AlertsData a = b.data();
        d.heading(heading);
        d.stats(List.of(
                Stat.of(en ? "Total" : "Toplam", String.valueOf(a.total())),
                new Stat(en ? "Critical" : "Kritik", String.valueOf(a.critical()), a.critical() > 0 ? MailTokens.DESTRUCTIVE : null, null),
                new Stat(en ? "High" : "Yüksek", String.valueOf(a.high()), a.high() > 0 ? MailTokens.WARNING : null, null),
                Stat.of(en ? "Warning" : "Uyarı", String.valueOf(a.warning())),
                Stat.of(en ? "Not acknowledged" : "Sahiplenilmemiş", String.valueOf(a.unacked()))));
        if (a.total() == 0) {
            d.paragraph(en ? "No open alarm." : "Açık alarm yok.");
            return;
        }
        List<List<Cell>> rows = new ArrayList<>();
        for (AlertRow r : a.top()) {
            rows.add(List.of(
                    Cell.of(r.domain() == null ? "—" : r.domain()),
                    Cell.of(typeLabel(r.page(), en)),
                    Cell.of(levelLabel(r.level(), en), levelColor(r.level()), levelColor(r.level()) != null),
                    Cell.of(stamp(r.createdAt())),
                    Cell.of(r.acknowledged() ? (en ? "Yes" : "Evet") : (en ? "No" : "Hayır"))));
        }
        d.table(List.of(Col.of(en ? "Target" : "Hedef"), Col.opt(en ? "Type" : "Tür"), Col.nw(en ? "Level" : "Seviye"),
                Col.nw(en ? "Opened" : "Açıldı"), Col.opt(en ? "Acknowledged" : "Sahiplenildi")), rows);
        if (a.total() > a.top().size()) {
            d.note(en ? "The " + a.top().size() + " most important of " + a.total() + " open alarms are listed; see all in Alarm history."
                    : a.total() + " açık alarmın en önemli " + a.top().size() + " tanesi listelendi; tümü Alarm Geçmişi'nde.");
        }
    }

    private static void monitors(MailDoc d, Block<MonitorsData> b, boolean en) {
        String heading = en ? "Monitor health (last 24 hours)" : "İzleme sağlığı (son 24 saat)";
        if (blockProblem(d, b, heading, en)) return;
        MonitorsData m = b.data();
        d.heading(heading);
        String rate = m.successRate() == null ? "—"
                : en ? fmtPct(m.successRate(), true) + "%" : "%" + fmtPct(m.successRate(), false);
        d.stats(List.of(
                Stat.of(en ? "Active monitors" : "Etkin izleme", String.valueOf(m.active())),
                new Stat(en ? "Down" : "Çalışmıyor", String.valueOf(m.down()), m.down() > 0 ? MailTokens.DESTRUCTIVE : null, null),
                new Stat(en ? "Stale" : "Gecikmiş", String.valueOf(m.stale()), m.stale() > 0 ? MailTokens.WARNING : null, null),
                Stat.of(en ? "Not measured" : "Ölçülmemiş", String.valueOf(m.unknown())),
                Stat.of(en ? "Success rate" : "Başarı oranı", rate)));
        if (m.partial()) {
            d.alert(Tone.WARNING, en ? "Partly read" : "Kısmen okundu",
                    en ? "Some monitor types or alarms could not be read; the numbers may be incomplete."
                       : "Bazı izleme türleri ya da alarmlar okunamadı; sayılar eksik olabilir.");
        }
        if (m.problems().isEmpty()) {
            if (!m.partial()) d.paragraph(en ? "No monitor is down or stale." : "Çalışmayan ya da gecikmiş izleme yok.");
            return;
        }
        List<List<Cell>> rows = new ArrayList<>();
        for (MonitorRow r : m.problems()) {
            boolean down = "down".equals(r.status());
            rows.add(List.of(
                    Cell.of(r.name() == null ? "—" : r.name()),
                    Cell.of(typeLabel(r.type(), en)),
                    Cell.of(down ? (en ? "Down" : "Çalışmıyor") : (en ? "Stale" : "Gecikmiş"),
                            down ? MailTokens.DESTRUCTIVE : MailTokens.WARNING, true),
                    Cell.of(r.teamName() == null ? "—" : r.teamName())));
        }
        d.table(List.of(Col.of(en ? "Monitor" : "İzleme"), Col.opt(en ? "Type" : "Tür"), Col.nw(en ? "Status" : "Durum"),
                Col.opt(en ? "Team" : "Takım")), rows);
        long problems = m.down() + m.stale();
        if (problems > m.problems().size()) {
            d.note(en ? "The first " + m.problems().size() + " of " + problems + " monitors with a problem are listed."
                    : problems + " sorunlu izlemenin ilk " + m.problems().size() + " tanesi listelendi.");
        }
    }

    static String fmtPct(double v, boolean en) {
        // Değer zaten AvailabilityMath.pct ile 1 haneye yuvarlanmış (hata varken asla 100 yazılmaz) — burada yeniden yuvarlanmaz.
        String s = String.format(Locale.ROOT, "%.1f", v);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return en ? s : s.replace('.', ',');
    }

    private static void certs(MailDoc d, Block<CertsData> b, boolean en) {
        String heading = en ? "Certificates" : "Sertifikalar";
        if (blockProblem(d, b, heading, en)) return;
        CertsData c = b.data();
        d.heading(heading);
        d.stats(List.of(
                Stat.of(en ? "Total" : "Toplam", String.valueOf(c.total())),
                new Stat(en ? "Expired" : "Süresi dolmuş", String.valueOf(c.expired()), c.expired() > 0 ? MailTokens.DESTRUCTIVE : null, null),
                new Stat(en ? "Within 7 days" : "7 gün içinde", String.valueOf(c.expiring7()), c.expiring7() > 0 ? MailTokens.DESTRUCTIVE : null, null),
                new Stat(en ? "Within 30 days" : "30 gün içinde", String.valueOf(c.expiring30()), c.expiring30() > 0 ? MailTokens.WARNING : null, null),
                Stat.of(en ? "Check errors" : "Hatalı kontrol", String.valueOf(c.errors()))));
        if (c.soonest().isEmpty()) {
            d.paragraph(en ? "No certificate expires within 30 days." : "30 gün içinde bitecek sertifika yok.");
            return;
        }
        List<List<Cell>> rows = new ArrayList<>();
        for (CertRow r : c.soonest()) {
            Integer days = r.daysRemaining();
            String color = days != null && days <= 7 ? MailTokens.DESTRUCTIVE : MailTokens.WARNING;
            rows.add(List.of(
                    Cell.of(r.domain() == null ? "—" : r.domain()),
                    Cell.of(daysText(days, en), color, true),
                    Cell.of(r.teamName() == null ? "—" : r.teamName())));
        }
        d.table(List.of(Col.of(en ? "Domain" : "Alan adı"), Col.nw(en ? "Remaining" : "Kalan"), Col.opt(en ? "Team" : "Takım")), rows);
    }

    private static void views(MailDoc d, MydashSummary s, String base, boolean en) {
        List<ViewLink> views = s.views() == null ? List.of() : s.views();
        if (views.isEmpty() && s.viewsMissing() == 0) return;
        d.heading(en ? "Saved views" : "Kayıtlı görünümler",
                en ? "Opening a link shows the list filtered with your own permissions." : "Bağlantıyı açınca liste kendi yetkinizle süzülür.");
        if (!views.isEmpty()) {
            List<String> html = new ArrayList<>();
            List<String> plain = new ArrayList<>();
            for (ViewLink v : views) {
                String label = v.name() + " · " + typeOrList(v.list(), en);
                html.add(v.url() == null ? MailKit.esc(label) : MailKit.link(v.url(), label));
                plain.add(v.url() == null ? label : label + " — " + v.url());
            }
            d.bulletsHtml(html, plain);
        }
        if (s.viewsMissing() > 0) {
            d.note(en ? s.viewsMissing() + (s.viewsMissing() == 1 ? " saved view" : " saved views")
                            + " chosen for this summary no longer exist; you can update the subscription."
                    : "Bu özet için seçtiğiniz " + s.viewsMissing() + " kayıtlı görünüm artık yok; aboneliği güncelleyebilirsiniz.");
        }
        if (base == null && !views.isEmpty()) {
            d.note(en ? "Links could not be written because the application address is not set." : "Uygulama adresi tanımlı olmadığı için bağlantı yazılamadı.");
        }
    }

    private static String typeOrList(String list, boolean en) {
        if (list == null) return "—";
        return switch (list) {
            case "monitoring" -> en ? "Monitoring dashboard" : "İzleme Panosu";
            case "alerthistory" -> en ? "Alarm history" : "Alarm Geçmişi";
            case "stats" -> en ? "Statistics" : "İstatistikler";
            case "incident-history" -> en ? "Incident & error history" : "Olay ve Hata Geçmişi";
            case "activity" -> en ? "Activity" : "Aktivite";
            case "incidents" -> en ? "Incidents" : "Olaylar";
            default -> typeLabel(list, en);
        };
    }
}
