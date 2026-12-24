package com.sitemonitor.service.mail;

import com.sitemonitor.service.crypto.PqcReadiness;
import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Cell;
import com.sitemonitor.service.mail.MailKit.Col;
import com.sitemonitor.service.mail.MailKit.Stat;
import com.sitemonitor.service.mail.MailTokens.Tone;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Kuantum geçişi haftalık takım özeti (2026-12-12, paket G1) — e-posta ve push metni TEK kaynak.
 *
 * <p>İçerik: takımın sorumlu olduğu (SY ∪ UG) sertifikaların seviye sayıları, geçen haftaya göre kritik / hazır değişimi
 * (günlük görüntüden, SY kovası — okunamazsa "okunamadı", geçmiş birikmediyse "karşılaştırma yok"; asla sahte 0),
 * Chrome kuralına kalan gün, son 7 günde düzelen / gerileyen sertifika sayısı (okunamazsa "okunamadı") ve en çok
 * {@link #TOP} kritik sertifika (katman, sonra alan adı). Bilinmeyen hiçbir zaman "hazır" sayılmaz. Push metni
 * bağlantısızdır.
 */
public final class PqcWeeklyMail {

    private PqcWeeklyMail() {}

    public static final int TOP = 5;

    /** Kritik sertifika satırı. */
    public record Row(String domain, Integer port, Integer tier, String ca) { }

    /**
     * Geçen haftaya göre değişim. {@code state}: {@code ok} (iki gün de okundu), {@code none} (geçmiş birikmedi),
     * {@code unreadable} (okuma hatası). Sayılar yalnız {@code ok} iken dolu. Günlük geçmiş ({@code pqc_daily}) takımı SY
     * takımı olduğu sertifikalarla tutar; seviye sayıları ise SY ∪ UG — {@code ugOnly} = takımın yalnız UG olarak sorumlu olduğu
     * ve bu yüzden karşılaştırmada OLMAYAN sertifika adedi (metinde söylenir; inceleme 2026-12-24).
     */
    public record Delta(String state, Integer criticalNow, Integer criticalPrev, Integer readyNow, Integer readyPrev, int ugOnly) {
        public Delta(String state, Integer criticalNow, Integer criticalPrev, Integer readyNow, Integer readyPrev) {
            this(state, criticalNow, criticalPrev, readyNow, readyPrev, 0);
        }
        public static Delta none() { return new Delta("none", null, null, null, null); }
        public static Delta unreadable() { return new Delta("unreadable", null, null, null, null); }
        public boolean ok() { return "ok".equals(state); }
        public Delta withUgOnly(int n) { return new Delta(state, criticalNow, criticalPrev, readyNow, readyPrev, Math.max(0, n)); }
    }

    /**
     * Özet verisi. {@code levels} = {@link PqcReadiness#LEVELS} sırasıyla sayılar; {@code improved} / {@code regressed}
     * null = okunamadı.
     */
    public record Summary(Map<String, Integer> levels, int total, long daysLeft, Delta delta, Integer improved,
                          Integer regressed, List<Row> topCritical) {
        public int count(String level) {
            Integer v = levels == null ? null : levels.get(level);
            return v == null ? 0 : v;
        }
    }

    public static String subject(String teamName, Summary s, boolean en) {
        int crit = s.count(PqcReadiness.CRITICAL);
        String team = blank(teamName) ? "" : " · " + teamName;
        return en
                ? "[Site Monitor] Weekly quantum summary · " + crit + " critical · " + daysText(s.daysLeft(), true) + team
                : "[Site Monitor] Haftalık kuantum özeti · " + crit + " kritik · " + daysText(s.daysLeft(), false) + team;
    }

    public static MailDoc.Mail build(String teamName, Summary s, String appUrl, boolean en) {
        int crit = s.count(PqcReadiness.CRITICAL);
        int risk = s.count(PqcReadiness.RISK);
        int ready = s.count(PqcReadiness.READY);
        Tone tone = crit > 0 ? Tone.DESTRUCTIVE : risk > 0 ? Tone.WARNING : Tone.INFO;
        MailDoc d = MailDoc.create(subject(teamName, s, en)).wide()
                .preheader(en ? crit + " critical, " + risk + " at risk, " + ready + " ready · " + daysText(s.daysLeft(), true)
                              : crit + " kritik, " + risk + " riskli, " + ready + " hazır · " + daysText(s.daysLeft(), false))
                .kicker(en ? "Quantum transition" : "Kuantum geçişi");
        d.badges(Badge.tint(en ? "WEEKLY SUMMARY" : "HAFTALIK ÖZET", tone),
                Badge.outline(blank(teamName) ? "Site Monitor" : teamName));
        d.title((blank(teamName) ? "" : teamName + " — ") + (en ? "weekly quantum summary" : "haftalık kuantum özeti"),
                en ? "Quantum readiness of the certificates your team owns (owner and application team). From 15 March 2027 "
                        + "Chrome no longer trusts public chains whose CA key is ECDSA P-256; Critical certificates must be "
                        + "renewed before that date."
                   : "Takımınızın sorumlu olduğu (sorumlu ve uygulama takımı) sertifikaların kuantum hazırlığı. 15 Mart "
                        + "2027'den itibaren Chrome, CA anahtarı ECDSA P-256 olan herkese açık zincirlere güvenmiyor; Kritik "
                        + "sertifikalar bu tarihten önce yenilenmeli.");
        Tone dayTone = s.daysLeft() <= 0 ? Tone.DESTRUCTIVE : s.daysLeft() <= 30 ? Tone.DESTRUCTIVE : Tone.WARNING;
        d.stats(List.of(
                new Stat(en ? "Critical" : "Kritik", String.valueOf(crit), crit > 0 ? Tone.DESTRUCTIVE.strong : null, null),
                new Stat(en ? "At risk" : "Riskli", String.valueOf(risk), risk > 0 ? Tone.WARNING.strong : null, null),
                Stat.of(en ? "Ready" : "Hazır", String.valueOf(ready)),
                new Stat(en ? "Days left" : "Kalan gün", s.daysLeft() <= 0 ? "0" : String.valueOf(s.daysLeft()),
                        dayTone.strong, null)));
        d.note(levelLine(s, en));
        d.note(deltaLine(s.delta(), en));
        d.note(changeLine(s.improved(), s.regressed(), en));
        List<Row> top = s.topCritical() == null ? List.of() : s.topCritical();
        if (!top.isEmpty()) {
            d.table(columns(en), cells(top, appUrl, en));
            if (crit > top.size()) {
                d.note(en ? "And " + (crit - top.size()) + " more critical certificates — see the Quantum transition page."
                          : "Ve " + (crit - top.size()) + " kritik sertifika daha — tam liste Kuantum Geçişi sayfasında.");
            }
        } else {
            d.note(en ? "Your team has no critical certificate this week." : "Takımınızın bu hafta kritik sertifikası yok.");
        }
        String base = base(appUrl);
        if (!base.isBlank()) d.button(base + "/?tab=quantum", en ? "Open Quantum transition →" : "Kuantum Geçişi'ni aç →");
        String why = en
                ? "You receive this e-mail because your team turned on the weekly quantum summary. Team managers can turn "
                        + "it off on the Quantum transition page (Weekly summary)."
                : "Bu e-posta, takımınız haftalık kuantum özetini açtığı için gönderildi. Takım yöneticileri Kuantum Geçişi "
                        + "sayfasındaki \"Haftalık özet\" penceresinden kapatabilir.";
        d.footerWhyCustom(MailKit.esc(why), why);
        d.footerMeta(en ? "Site Monitor — Quantum transition" : "Site Monitor — Kuantum geçişi", "Site Monitor");
        return d.build();
    }

    /** Push metni (bağlantısız). */
    public static String push(Summary s, boolean en) {
        int crit = s.count(PqcReadiness.CRITICAL);
        int risk = s.count(PqcReadiness.RISK);
        int ready = s.count(PqcReadiness.READY);
        return en
                ? "Weekly quantum summary: " + crit + " critical, " + risk + " at risk, " + ready + " ready; "
                        + daysText(s.daysLeft(), true)
                : "Haftalık kuantum özeti: " + crit + " kritik, " + risk + " riskli, " + ready + " hazır; "
                        + daysText(s.daysLeft(), false);
    }

    static String daysText(long days, boolean en) {
        if (days <= 0) return en ? "the Chrome rule is in effect" : "Chrome kuralı yürürlükte";
        return en ? days + (days == 1 ? " day" : " days") + " to the Chrome rule" : "Chrome kuralına " + days + " gün";
    }

    static String levelLine(Summary s, boolean en) {
        int partial = s.count(PqcReadiness.PARTIAL);
        int unknown = s.count(PqcReadiness.UNKNOWN);
        int na = s.count(PqcReadiness.NOT_APPLICABLE);
        return en
                ? "All " + s.total() + " certificates: " + partial + " partly ready, " + unknown + " not measured yet"
                        + (na > 0 ? ", " + na + " uploaded (chain only)" : "") + "."
                : "Toplam " + s.total() + " sertifika: " + partial + " kısmen hazır, " + unknown + " henüz ölçülmedi"
                        + (na > 0 ? ", " + na + " yüklenen (yalnız zincir)" : "") + ".";
    }

    static String deltaLine(Delta d, boolean en) {
        if (d == null || "unreadable".equals(d.state())) {
            return en ? "Change since last week: could not be read (daily history unreadable)."
                      : "Geçen haftaya göre değişim: okunamadı (günlük geçmiş okunamadı).";
        }
        if (!d.ok()) {
            return en ? "Change since last week: no comparison yet (daily history is still building up)."
                      : "Geçen haftaya göre değişim: henüz karşılaştırma yok (günlük geçmiş birikiyor).";
        }
        // Karşılaştırma günlük geçmişten (takımın SY olduğu sertifikalar); yukarıdaki seviye sayıları SY ∪ UG — fark söylenir.
        String scope = d.ugOnly() <= 0 ? ""
                : en ? " Not included: " + d.ugOnly() + " certificate(s) your team owns only as the UG team (the daily history is"
                        + " kept per SY team)."
                     : " Karşılaştırmaya dahil değil: takımınızın yalnız UG takımı olarak sorumlu olduğu " + d.ugOnly()
                        + " sertifika (günlük geçmiş SY takımına göre tutulur).";
        return en
                ? "Change since last week (certificates where your team is the SY team): critical "
                        + signed(d.criticalNow() - d.criticalPrev())
                        + " (" + d.criticalPrev() + " → " + d.criticalNow() + "), ready " + signed(d.readyNow() - d.readyPrev())
                        + " (" + d.readyPrev() + " → " + d.readyNow() + ")." + scope
                : "Geçen haftaya göre değişim (SY takımı olduğunuz sertifikalar): kritik " + signed(d.criticalNow() - d.criticalPrev())
                        + " (" + d.criticalPrev() + " → " + d.criticalNow() + "), hazır " + signed(d.readyNow() - d.readyPrev())
                        + " (" + d.readyPrev() + " → " + d.readyNow() + ")." + scope;
    }

    static String changeLine(Integer improved, Integer regressed, boolean en) {
        if (improved == null || regressed == null) {
            return en ? "Changes in the last 7 days: could not be read." : "Son 7 günün değişiklikleri: okunamadı.";
        }
        return en ? "Last 7 days: " + improved + " certificates improved, " + regressed + " regressed."
                  : "Son 7 gün: " + improved + " sertifika iyileşti, " + regressed + " sertifika geriledi.";
    }

    private static String signed(int v) {
        return v > 0 ? "+" + v : v == 0 ? "±0" : String.valueOf(v);
    }

    private static List<Col> columns(boolean en) {
        List<Col> cols = new ArrayList<>();
        cols.add(Col.of(en ? "Critical certificate" : "Kritik sertifika"));
        cols.add(Col.nw(en ? "Tier" : "Katman"));
        cols.add(Col.opt("CA"));
        return cols;
    }

    private static List<List<Cell>> cells(List<Row> rows, String appUrl, boolean en) {
        String base = base(appUrl);
        List<List<Cell>> out = new ArrayList<>();
        for (Row r : rows) {
            String label = r.domain() + (r.port() != null && r.port() != 443 ? ":" + r.port() : "");
            String url = base.isBlank() ? "" : base + "/?tab=dashboard&domain=" + urlEncode(r.domain()) + "&open=cert";
            out.add(List.of(url.isBlank() ? Cell.of(label) : Cell.html(MailKit.link(url, label), label),
                    Cell.of(r.tier() == null ? "—" : (en ? "Tier " : "Katman ") + r.tier()),
                    Cell.of(blank(r.ca()) ? "—" : r.ca())));
        }
        return out;
    }

    private static String base(String appUrl) {
        return appUrl == null ? "" : appUrl.replaceAll("/+$", "");
    }

    private static String urlEncode(String s) {
        return java.net.URLEncoder.encode(s == null ? "" : s, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
