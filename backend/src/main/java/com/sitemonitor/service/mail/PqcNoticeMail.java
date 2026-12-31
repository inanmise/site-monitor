package com.sitemonitor.service.mail;

import com.sitemonitor.service.crypto.PqcReadiness;
import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Cell;
import com.sitemonitor.service.mail.MailKit.Col;
import com.sitemonitor.service.mail.MailKit.Stat;
import com.sitemonitor.service.mail.MailTokens.Tone;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Kuantum geçişi paket E (2026-12-12) — takım özet e-postaları (TEK kaynak; push metinleri de buradan).
 *
 * <ul>
 *   <li><b>Geri sayım:</b> Chrome'un 15 Mart 2027 P-256 CA kuralına kalan gün eşiğe (90 / 60 / 30 / 14 / 7) indiğinde,
 *       takımın KRİTİK seviyedeki sertifikaları (en çok {@link #MAX_ROWS} satır + "N tane daha").</li>
 *   <li><b>Gerileme:</b> sertifikanın kuantum hazırlık seviyesi kötüleştiğinde (ör. Hazır → Kritik) takım özeti.</li>
 * </ul>
 * Takım posta kutusunun dili yoktur: üretimde Türkçe ({@code en = false}); İngilizce sürüm örnek galerisi ve push içindir.
 * Derin bağlantı yalnız e-postada ({@code ?tab=quantum}); push metninde bağlantı yok.
 */
public final class PqcNoticeMail {

    private PqcNoticeMail() {}

    /** Tabloda gösterilen en çok satır; fazlası "N tane daha" olarak söylenir. */
    public static final int MAX_ROWS = 30;

    /**
     * Tek sertifika satırı. Geri sayımda {@code fromLevel} boş, {@code toLevel} = şimdiki seviye; gerilemede ikisi dolu.
     * {@code ca} = zinciri etkileyen CA (ya da veren CA).
     */
    public record Row(String domain, Integer port, Integer tier, String fromLevel, String toLevel, String ca) { }

    // ── Geri sayım ──────────────────────────────────────────────────────

    public static String countdownSubject(String teamName, long daysLeft, int certCount, boolean en) {
        return countdownSubject(teamName, daysLeft, certCount, en, null);
    }

    /**
     * Paket K-D (2026-12-24): {@code internalTarget} doluysa geri sayım kurumun İÇ HEDEF tarihine sayılır ve metin
     * bunu söyler ("iç hedef tarihine N gün"); null = Chrome kural günü (eski metin birebir).
     */
    public static String countdownSubject(String teamName, long daysLeft, int certCount, boolean en, LocalDate internalTarget) {
        String team = blank(teamName) ? "" : " · " + teamName;
        if (internalTarget != null) {
            return en
                    ? "[Site Monitor] Quantum transition: " + daysLeft + (daysLeft == 1 ? " day" : " days")
                            + " to the internal target · " + certCount
                            + (certCount == 1 ? " critical certificate" : " critical certificates") + team
                    : "[Site Monitor] Kuantum geçişi: iç hedef tarihine " + daysLeft + " gün · " + certCount
                            + " kritik sertifika" + team;
        }
        return en
                ? "[Site Monitor] Quantum transition: " + daysLeft + (daysLeft == 1 ? " day" : " days")
                        + " to the Chrome rule · " + certCount
                        + (certCount == 1 ? " critical certificate" : " critical certificates") + team
                : "[Site Monitor] Kuantum geçişi: Chrome kuralına " + daysLeft + " gün · " + certCount + " kritik sertifika" + team;
    }

    public static MailDoc.Mail countdown(String teamName, long daysLeft, int threshold, List<Row> rows, int total,
                                         String appUrl, boolean en) {
        return countdown(teamName, daysLeft, threshold, rows, total, appUrl, en, null);
    }

    /** {@code internalTarget} doluysa kalan gün iç hedefe sayılır; Chrome tarihi de metinde kalır. */
    public static MailDoc.Mail countdown(String teamName, long daysLeft, int threshold, List<Row> rows, int total,
                                         String appUrl, boolean en, LocalDate internalTarget) {
        List<Row> shown = rows == null ? List.of() : rows.subList(0, Math.min(rows.size(), MAX_ROWS));
        int all = Math.max(total, shown.size());
        Tone tone = daysLeft <= 30 ? Tone.DESTRUCTIVE : Tone.WARNING;
        MailDoc d = MailDoc.create(countdownSubject(teamName, daysLeft, all, en, internalTarget))
                .preheader(internalTarget != null
                        ? (en ? daysLeft + " days left until your organisation's internal target date · " + all + " critical"
                              : "Kurumun iç hedef tarihine " + daysLeft + " gün kaldı · " + all + " kritik sertifika")
                        : en
                        ? daysLeft + " days left until Chrome distrusts P-256 CA chains · " + all + " critical"
                        : "Chrome'un P-256 CA zincirlerine güvenmemesine " + daysLeft + " gün kaldı · " + all + " kritik sertifika")
                .kicker(en ? "Quantum transition" : "Kuantum geçişi");
        d.badges(Badge.tint(en ? daysLeft + " DAYS LEFT" : daysLeft + " GÜN KALDI", tone),
                Badge.outline(blank(teamName) ? "Site Monitor" : teamName));
        d.title((blank(teamName) ? "" : teamName + " — ")
                        + (en ? "certificates Chrome will warn about" : "Chrome'un uyarı göstereceği sertifikalar"),
                en ? "From 15 March 2027 Chrome no longer trusts public certificate chains whose CA key is ECDSA P-256 "
                        + "(Chrome Root Store). The certificates below are on such a chain; renew them with a CA whose chain "
                        + "does not use P-256 before the date."
                   : "15 Mart 2027'den itibaren Chrome, CA anahtarı ECDSA P-256 olan herkese açık sertifika zincirlerine "
                        + "(Chrome Root Store) güvenmiyor. Aşağıdaki sertifikalar böyle bir zincirde; tarihten önce zinciri "
                        + "P-256 kullanmayan bir CA ile yenileyin.");
        if (internalTarget != null) {
            String day = internalTarget.toString();
            d.note(en ? "Your organisation set an internal target date of " + day + ", earlier than Chrome's 15 March 2027. "
                            + "The countdown counts to the internal target."
                      : "Kurumunuz Chrome'un 15 Mart 2027 tarihinden önce bir iç hedef tarihi belirledi: " + day
                            + ". Geri sayım bu iç hedefe göre yapılır.");
        }
        d.stats(List.of(new Stat(en ? "Days left" : "Kalan gün", String.valueOf(daysLeft), tone.strong, null),
                new Stat(en ? "Critical certificates" : "Kritik sertifika", String.valueOf(all), Tone.DESTRUCTIVE.strong, null)));
        d.table(columns(en, false), cells(shown, appUrl, en, false));
        if (all > shown.size()) {
            d.note(en ? "And " + (all - shown.size()) + " more — see the Quantum transition page for the full list."
                      : "Ve " + (all - shown.size()) + " sertifika daha — tam liste Kuantum Geçişi sayfasında.");
        }
        d.note(en ? "This notice is sent once per threshold (" + threshold + " days this time); a missed larger threshold is "
                        + "not sent afterwards."
                  : "Bu bildirim her eşikte bir kez gider (bu kez " + threshold + " gün); kaçırılan daha büyük eşik sonradan "
                        + "gönderilmez.");
        String base = base(appUrl);
        if (!base.isBlank()) d.button(base + "/?tab=quantum", en ? "Open Quantum transition →" : "Kuantum Geçişi'ni aç →");
        String why = en
                ? "You receive this e-mail because your team owns certificates that Chrome will warn about after "
                        + "15 March 2027. Administrators can turn it off under Settings → General → Quantum transition."
                : "Bu e-posta, takımınızın sorumlu olduğu sertifikalar 15 Mart 2027'den sonra Chrome'da uyarı göstereceği "
                        + "için gönderildi. Yöneticiler Ayarlar → Genel → Kuantum geçişi bölümünden kapatabilir.";
        d.footerWhyCustom(MailKit.esc(why), why);
        d.footerMeta(en ? "Site Monitor — Quantum transition" : "Site Monitor — Kuantum geçişi", "Site Monitor");
        return d.build();
    }

    /** Geri sayım push metni (bağlantısız). */
    public static String countdownPush(long daysLeft, int certCount, boolean en) {
        return countdownPush(daysLeft, certCount, en, null);
    }

    /** {@code internalTarget} doluysa push iç hedefe kalan günü söyler. */
    public static String countdownPush(long daysLeft, int certCount, boolean en, LocalDate internalTarget) {
        if (internalTarget != null) {
            return en
                    ? daysLeft + (daysLeft == 1 ? " day" : " days") + " to the internal target: " + certCount
                            + (certCount == 1 ? " certificate is critical" : " certificates are critical")
                    : "İç hedef tarihine " + daysLeft + " gün: " + certCount + " sertifika kritik";
        }
        return en
                ? daysLeft + (daysLeft == 1 ? " day" : " days") + " to the Chrome P-256 rule: " + certCount
                        + (certCount == 1 ? " certificate is critical" : " certificates are critical")
                : "Chrome P-256 kuralına " + daysLeft + " gün: " + certCount + " sertifika kritik";
    }

    // ── Gerileme ────────────────────────────────────────────────────────

    public static String regressionSubject(String teamName, List<Row> rows, boolean en) {
        int n = rows == null ? 0 : rows.size();
        if (n == 1) {
            Row r = rows.get(0);
            return (en ? "[Site Monitor] Quantum readiness dropped: " : "[Site Monitor] Kuantum hazırlığı geriledi: ")
                    + r.domain() + " " + levelName(r.fromLevel(), en) + " → " + levelName(r.toLevel(), en);
        }
        return (en ? "[Site Monitor] Quantum readiness dropped · " + n + " certificates"
                   : "[Site Monitor] Kuantum hazırlığı geriledi · " + n + " sertifika")
                + (blank(teamName) ? "" : " · " + teamName);
    }

    public static MailDoc.Mail regression(String teamName, List<Row> rows, String appUrl, boolean en) {
        List<Row> all = rows == null ? List.of() : rows;
        List<Row> shown = all.subList(0, Math.min(all.size(), MAX_ROWS));
        String worst = worstLevel(all);
        Tone tone = toneOf(worst);
        MailDoc d = MailDoc.create(regressionSubject(teamName, all, en))
                .preheader(en ? "Quantum readiness of " + all.size() + " certificates dropped"
                              : all.size() + " sertifikanın kuantum hazırlığı geriledi")
                .kicker(en ? "Quantum transition" : "Kuantum geçişi");
        d.badges(Badge.tint(en ? all.size() + " DROPPED" : all.size() + " GERİLEME", tone),
                Badge.outline(blank(teamName) ? "Site Monitor" : teamName));
        d.title((blank(teamName) ? "" : teamName + " — ") + (en ? "quantum readiness dropped" : "kuantum hazırlığı geriledi"),
                en ? "The quantum readiness level of the certificates below got worse since the last check (for example a "
                        + "renewal moved them onto a P-256 CA chain, or TLS 1.3 / post-quantum key exchange was turned off)."
                   : "Aşağıdaki sertifikaların kuantum hazırlık seviyesi son kontrolden bu yana kötüleşti (örneğin yenileme "
                        + "onları P-256 CA zincirine taşıdı ya da TLS 1.3 / kuantum sonrası anahtar değişimi kapandı).");
        d.stats(List.of(Stat.of(en ? "Dropped" : "Gerileyen", String.valueOf(all.size())),
                new Stat(en ? "Worst level" : "En kötü seviye", worst == null ? "—" : levelName(worst, en), tone.strong, null)));
        d.table(columns(en, true), cells(shown, appUrl, en, true));
        if (all.size() > shown.size()) {
            d.note(en ? "And " + (all.size() - shown.size()) + " more — see the Quantum transition page."
                      : "Ve " + (all.size() - shown.size()) + " sertifika daha — Kuantum Geçişi sayfasında.");
        }
        d.note(en ? "Sent once per drop; improvements and unmeasured checks (unknown level) are not notified."
                  : "Her gerilemede bir kez gider; iyileşme ve ölçülemeyen kontrol (bilinmeyen seviye) bildirilmez.");
        String base = base(appUrl);
        if (!base.isBlank()) d.button(base + "/?tab=quantum", en ? "Open Quantum transition →" : "Kuantum Geçişi'ni aç →");
        String why = en
                ? "You receive this e-mail because the quantum readiness of certificates your team owns dropped. "
                        + "Administrators can turn it off under Settings → General → Quantum transition."
                : "Bu e-posta, takımınızın sorumlu olduğu sertifikaların kuantum hazırlığı gerilediği için gönderildi. "
                        + "Yöneticiler Ayarlar → Genel → Kuantum geçişi bölümünden kapatabilir.";
        d.footerWhyCustom(MailKit.esc(why), why);
        d.footerMeta(en ? "Site Monitor — Quantum transition" : "Site Monitor — Kuantum geçişi", "Site Monitor");
        return d.build();
    }

    /** Gerileme push metni (bağlantısız). */
    public static String regressionPush(List<Row> rows, boolean en) {
        if (rows != null && rows.size() == 1) {
            Row r = rows.get(0);
            return en ? "Quantum readiness of " + r.domain() + " dropped: " + levelName(r.fromLevel(), true) + " → "
                            + levelName(r.toLevel(), true)
                      : r.domain() + " kuantum hazırlığı geriledi: " + levelName(r.fromLevel(), false) + " → "
                            + levelName(r.toLevel(), false);
        }
        int n = rows == null ? 0 : rows.size();
        return en ? "Quantum readiness of " + n + " certificates dropped" : n + " sertifikanın kuantum hazırlığı geriledi";
    }

    // ── Düzelme (paket G1, 2026-12-12) ─────────────────────────────────

    public static String recoverySubject(String teamName, List<Row> rows, boolean en) {
        int n = rows == null ? 0 : rows.size();
        if (n == 1) {
            Row r = rows.get(0);
            return (en ? "[Site Monitor] Quantum readiness fixed: " : "[Site Monitor] Kuantum hazırlığı düzeldi: ")
                    + r.domain() + " " + levelName(r.fromLevel(), en) + " → " + levelName(r.toLevel(), en);
        }
        return (en ? "[Site Monitor] Quantum readiness fixed · " + n + " certificates"
                   : "[Site Monitor] Kuantum hazırlığı düzeldi · " + n + " sertifika")
                + (blank(teamName) ? "" : " · " + teamName);
    }

    /**
     * Düzelme özeti: Kritik ya da Riskli seviyeden Hazır'a geçen sertifikalar — "yapılan iş doğrulandı" bildirimi
     * (sertifikanın son kontrolü hazır ölçtü). Tablo ve sınırlar gerilemeyle aynı.
     */
    public static MailDoc.Mail recovery(String teamName, List<Row> rows, String appUrl, boolean en) {
        List<Row> all = rows == null ? List.of() : rows;
        List<Row> shown = all.subList(0, Math.min(all.size(), MAX_ROWS));
        long fromCritical = all.stream().filter(r -> PqcReadiness.CRITICAL.equals(r.fromLevel())).count();
        MailDoc d = MailDoc.create(recoverySubject(teamName, all, en))
                .preheader(en ? all.size() + " certificates are now quantum-ready"
                              : all.size() + " sertifika artık kuantum geçişine hazır")
                .kicker(en ? "Quantum transition" : "Kuantum geçişi");
        d.badges(Badge.tint(en ? all.size() + " FIXED" : all.size() + " DÜZELDİ", Tone.SUCCESS),
                Badge.outline(blank(teamName) ? "Site Monitor" : teamName));
        d.title((blank(teamName) ? "" : teamName + " — ") + (en ? "quantum readiness fixed" : "kuantum hazırlığı düzeldi"),
                en ? "The last check measured the certificates below as Ready: they were Critical or At risk before. The work "
                        + "on them (renewal with a CA outside P-256, TLS 1.3 or post-quantum key exchange) is confirmed."
                   : "Son kontrol aşağıdaki sertifikaları Hazır ölçtü; önceden Kritik ya da Riskli idiler. Üzerlerinde yapılan "
                        + "iş (P-256 dışı bir CA ile yenileme, TLS 1.3 ya da kuantum sonrası anahtar değişimi) doğrulandı.");
        d.stats(List.of(new Stat(en ? "Fixed" : "Düzelen", String.valueOf(all.size()), Tone.SUCCESS.strong, null),
                Stat.of(en ? "Were critical" : "Kritikten", String.valueOf(fromCritical))));
        d.table(columns(en, true), cells(shown, appUrl, en, true));
        if (all.size() > shown.size()) {
            d.note(en ? "And " + (all.size() - shown.size()) + " more — see the Quantum transition page."
                      : "Ve " + (all.size() - shown.size()) + " sertifika daha — Kuantum Geçişi sayfasında.");
        }
        d.note(en ? "Sent once per fix. If a certificate drops again you get a separate regression notice."
                  : "Her düzelmede bir kez gider. Sertifika yeniden gerilerse ayrıca gerileme bildirimi gelir.");
        String base = base(appUrl);
        if (!base.isBlank()) d.button(base + "/?tab=quantum", en ? "Open Quantum transition →" : "Kuantum Geçişi'ni aç →");
        String why = en
                ? "You receive this e-mail because certificates your team owns moved from Critical or At risk to Ready. "
                        + "Administrators can turn it off under Settings → General → Quantum transition."
                : "Bu e-posta, takımınızın sorumlu olduğu sertifikalar Kritik ya da Riskli seviyeden Hazır'a geçtiği için "
                        + "gönderildi. Yöneticiler Ayarlar → Genel → Kuantum geçişi bölümünden kapatabilir.";
        d.footerWhyCustom(MailKit.esc(why), why);
        d.footerMeta(en ? "Site Monitor — Quantum transition" : "Site Monitor — Kuantum geçişi", "Site Monitor");
        return d.build();
    }

    /** Düzelme push metni (bağlantısız). */
    public static String recoveryPush(List<Row> rows, boolean en) {
        if (rows != null && rows.size() == 1) {
            Row r = rows.get(0);
            return en ? "Quantum readiness of " + r.domain() + " fixed: " + levelName(r.fromLevel(), true) + " → "
                            + levelName(r.toLevel(), true)
                      : r.domain() + " kuantum hazırlığı düzeldi: " + levelName(r.fromLevel(), false) + " → "
                            + levelName(r.toLevel(), false);
        }
        int n = rows == null ? 0 : rows.size();
        return en ? n + " certificates are now quantum-ready" : n + " sertifika artık kuantum geçişine hazır";
    }

    // ── ortak ───────────────────────────────────────────────────────────

    public static String levelName(String level, boolean en) {
        if (level == null) return "—";
        return switch (level) {
            case PqcReadiness.CRITICAL -> en ? "Critical" : "Kritik";
            case PqcReadiness.RISK -> "Risk";
            case PqcReadiness.PARTIAL -> en ? "Partially ready" : "Kısmen hazır";
            case PqcReadiness.READY -> en ? "Ready" : "Hazır";
            case PqcReadiness.UNKNOWN -> en ? "Unknown" : "Bilinmiyor";
            case PqcReadiness.NOT_APPLICABLE -> en ? "Not applicable" : "Uygulanmaz";
            default -> level;
        };
    }

    static String worstLevel(List<Row> rows) {
        String worst = null;
        for (Row r : rows) {
            if (com.sitemonitor.service.crypto.PqcNoticeRules.rank(r.toLevel())
                    > com.sitemonitor.service.crypto.PqcNoticeRules.rank(worst)) worst = r.toLevel();
        }
        return worst;
    }

    static Tone toneOf(String level) {
        if (PqcReadiness.CRITICAL.equals(level)) return Tone.DESTRUCTIVE;
        if (PqcReadiness.RISK.equals(level)) return Tone.WARNING;
        return Tone.INFO;
    }

    private static List<Col> columns(boolean en, boolean regression) {
        List<Col> cols = new ArrayList<>();
        cols.add(Col.of(en ? "Certificate" : "Sertifika"));
        cols.add(Col.nw(regression ? (en ? "Level" : "Seviye") : (en ? "Tier" : "Katman")));
        cols.add(Col.opt("CA"));
        return cols;
    }

    private static List<List<Cell>> cells(List<Row> rows, String appUrl, boolean en, boolean regression) {
        String base = base(appUrl);
        List<List<Cell>> out = new ArrayList<>();
        for (Row r : rows) {
            String label = r.domain() + (r.port() != null && r.port() != 443 ? ":" + r.port() : "");
            String url = base.isBlank() ? "" : base + "/?tab=dashboard&domain=" + urlEncode(r.domain()) + "&open=cert";
            Cell second = regression
                    ? Cell.of(levelName(r.fromLevel(), en) + " → " + levelName(r.toLevel(), en), toneOf(r.toLevel()).strong, true)
                    : Cell.of(r.tier() == null ? "—" : (en ? "Tier " : "Katman ") + r.tier());
            out.add(List.of(url.isBlank() ? Cell.of(label) : Cell.html(MailKit.link(url, label), label),
                    second, Cell.of(blank(r.ca()) ? "—" : r.ca())));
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
