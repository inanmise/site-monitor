package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Cell;
import com.sitemonitor.service.mail.MailKit.Col;
import com.sitemonitor.service.mail.MailKit.Stat;
import com.sitemonitor.service.mail.MailTokens.Tone;
import com.sitemonitor.service.noc.NocMailComposer;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * İ2 (2026-12-03) bildirim postaları — titreşim özeti (§14), kimseye ulaşmayan alarm (§11) ve bakım sonu doğrulaması
 * özeti (§10). Hepsi bilgilendirmedir (yeni alarm türü değildir); düz metin eşi MailDoc ile üretilir. Zamanlar İstanbul.
 * Kişi verisi yalnız alıcıya aittir; başka takımın ayrıntısı taşınmaz (alarm no + takım adı + durum).
 */
public final class AlertNoiseMails {

    private AlertNoiseMails() {}

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
    private static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");

    // ── §14 Titreşim özeti ─────────────────────────────────────────────────────────────────────────

    /** Özetteki tek alarm. {@code openedAt} = UTC ISO; {@code resolved} = şu an kapalı mı. */
    public record FlapRow(long alertId, String domain, String alertType, String level, String openedAt, boolean resolved) {}

    public static String flapSubject(String teamName, String hourLabel, int count) {
        return "[Site Monitor] Titreşen alarmlar · " + count + " açılış · " + hourLabel
                + (blank(teamName) ? "" : " · " + teamName);
    }

    /**
     * @param hourLabel  özetin kapsadığı İstanbul saati ("03.12.2026 14:00–15:00")
     * @param omitted    listede gösterilmeyen (tavan üstü) açılış sayısı
     */
    public static MailDoc.Mail flapDigest(String teamName, String hourLabel, List<FlapRow> rows, int omitted, String appUrl) {
        List<FlapRow> all = rows == null ? List.of() : rows;
        int total = all.size() + Math.max(0, omitted);
        long stillOpen = all.stream().filter(r -> !r.resolved()).count();
        MailDoc d = MailDoc.create(flapSubject(teamName, hourLabel, total))
                .preheader(total + " alarm açılışı titreşim freni nedeniyle tek tek bildirilmedi — " + hourLabel)
                .kicker("Titreşim özeti");
        d.badges(Badge.tint(total + " AÇILIŞ", Tone.WARNING), Badge.outline(blank(teamName) ? "Site Monitor" : teamName));
        d.title((blank(teamName) ? "" : teamName + " — ") + "Titreşen alarmlar",
                "Aşağıdaki alarmlar kısa sürede defalarca açılıp kapandığı için her açılış ayrı ayrı bildirilmedi. Bu özet, "
                        + hourLabel + " arasında bildirilmeyen açılışları toplar.");
        d.stats(List.of(Stat.of("Açılış", String.valueOf(total)),
                new Stat("Şu an açık", String.valueOf(stillOpen), stillOpen > 0 ? Tone.DESTRUCTIVE.strong : Tone.SUCCESS.strong, null)));
        String base = trimBase(appUrl);
        List<List<Cell>> cells = new ArrayList<>();
        for (FlapRow r : all) {
            String url = base.isBlank() ? "" : base + "/?tab=alerthistory&alert=" + r.alertId();
            cells.add(List.of(
                    url.isBlank() ? Cell.of(r.domain()) : Cell.html(MailKit.link(url, r.domain()), r.domain()),
                    Cell.of(NocMailComposer.problemLabel(r.alertType(), null)),
                    Cell.of(when(r.openedAt())),
                    Cell.of(r.resolved() ? "Kapandı" : "Açık", (r.resolved() ? Tone.SUCCESS : Tone.DESTRUCTIVE).strong, true)));
        }
        d.table(List.of(Col.of("Hedef"), Col.opt("Sorun"), Col.nw("Açılış"), Col.nw("Durum")), cells);
        if (omitted > 0) d.note("Listede gösterilmeyen " + omitted + " açılış daha var — tamamı Alarm Geçmişi'nde.");
        d.note("Ne yapılmalı: titreyen izlemenin teyit sayısını ya da eşiğini gözden geçirin; kesinti gerçekse alarm açık "
                + "kalınca normal yeniden uyarılar sürer.");
        if (!base.isBlank()) d.button(base + "/?tab=alerthistory&view=open", "Alarm Geçmişi'ni aç →");
        String why = "Bu e-posta, takımınızın titreşen (kısa sürede tekrar tekrar açılan) alarmlarının özetidir. Titreşim freni "
                + "Ayarlar → Genel → Alarm gürültüsü ve ulaşma bölümünden yönetilir.";
        d.footerWhyCustom(why, why);
        d.footerMeta("Site Monitor — Titreşim özeti", "Site Monitor");
        return d.build();
    }

    // ── §11 Kimseye ulaşmayan alarm ────────────────────────────────────────────────────────────────

    public static String unreachedSubject(String domain, long alertId) {
        return "[Site Monitor] Kimseye ulaşmayan alarm: " + (blank(domain) ? "#" + alertId : domain) + " (#" + alertId + ")";
    }

    /**
     * @param teamNames sahip takım adları
     * @param reasons   teslim edilmeme nedenleri (bildirim günlüğü durumları, en çok 5)
     * @param audience  {@code LEADER_ONCALL} | {@code GLOBAL_ADMINS}
     */
    public static MailDoc.Mail unreached(long alertId, String domain, String alertType, String level, String openedAt,
                                         List<String> teamNames, List<String> reasons, String audience, String appUrl) {
        String teams = teamNames == null || teamNames.isEmpty() ? "—" : String.join(", ", teamNames);
        MailDoc d = MailDoc.create(unreachedSubject(domain, alertId))
                .preheader("#" + alertId + " alarmı açıldı ama hiçbir kanaldan kimseye teslim edilmedi — " + teams)
                .kicker("Kimseye ulaşmayan alarm");
        d.badges(Badge.tint(levelWord(level), "CRITICAL".equalsIgnoreCase(level) ? Tone.DESTRUCTIVE : Tone.WARNING),
                Badge.outline(teams));
        d.title("Bu alarm kimseye ulaşmadı",
                "Alarm açıldı ancak e-posta, push, webhook ve 7/24 kanallarının hiçbirinden teslim edilmedi. "
                        + ("GLOBAL_ADMINS".equals(audience)
                        ? "Takımın lideri ya da nöbetçisi tanımlı olmadığı için global yöneticilere bildiriliyor."
                        : "Sahip takımın lideri ve nöbetçisi olduğunuz için bildiriliyor."));
        List<MailKit.Row> kv = new ArrayList<>();
        kv.add(MailKit.Row.of("Alarm", "#" + alertId));
        kv.add(MailKit.Row.of("Hedef", blank(domain) ? "—" : domain));
        kv.add(MailKit.Row.of("Sorun", NocMailComposer.problemLabel(alertType, null)));
        kv.add(MailKit.Row.of("Seviye", levelWord(level)));
        kv.add(MailKit.Row.of("Takım", teams));
        kv.add(MailKit.Row.of("Açılış", when(openedAt)));
        d.keyValue(kv);
        List<String> rs = reasons == null || reasons.isEmpty() ? List.of("Bildirim kaydı yok") : reasons;
        d.heading("Neden ulaşmadı");
        d.bullets(rs);
        d.note("Ne yapılmalı: alarmı inceleyin ve takımın bildirim ayarlarını (takım e-posta adresi, bildirim grubu, push, "
                + "eskalasyon kişileri) düzeltin. Bu bildirim her alarm için bir kez gider.");
        String base = trimBase(appUrl);
        if (!base.isBlank()) d.button(base + "/?tab=alerthistory&alert=" + alertId, "Alarmı aç →");
        String why = "Bu e-posta, hiçbir kanaldan teslim edilmeyen YÜKSEK / KRİTİK alarmlar için güvenlik ağı bildirimidir. "
                + "Ayarlar → Genel → Alarm gürültüsü ve ulaşma bölümünden yönetilir.";
        d.footerWhyCustom(why, why);
        d.footerMeta("Site Monitor — Kimseye ulaşmayan alarm", "Site Monitor");
        return d.build();
    }

    // ── §10 Bakım sonu doğrulaması ────────────────────────────────────────────────────────────────

    /** Doğrulama satırı: {@code state} = healthy | failing | unchecked | unreadable (son kontrol okunamadı). */
    public record VerifyRow(String name, String typeLabel, String state, String lastCheckedAt) {}

    public static String verifySubject(String windowName, int failing, int unchecked) {
        return verifySubject(windowName, failing, unchecked, 0);
    }

    public static String verifySubject(String windowName, int failing, int unchecked, int unreadable) {
        String tail = failing > 0 ? failing + " hedef hâlâ sorunlu" : unchecked > 0 ? "kontrol bekleyen hedef var"
                : unreadable > 0 ? "bazı hedeflerin durumu okunamadı" : "tümü sağlıklı";
        return "[Site Monitor] Bakım sonu doğrulaması: " + (blank(windowName) ? "bakım penceresi" : windowName) + " · " + tail;
    }

    public static MailDoc.Mail verifySummary(String windowName, String endedAt, List<VerifyRow> rows, int openAlarms,
                                             int omitted, String appUrl) {
        return verifySummary(windowName, endedAt, rows, openAlarms, omitted, 0, appUrl);
    }

    public static MailDoc.Mail verifySummary(String windowName, String endedAt, List<VerifyRow> rows, int openAlarms,
                                             int omitted, int paused, String appUrl) {
        List<VerifyRow> all = rows == null ? List.of() : rows;
        long healthy = all.stream().filter(r -> "healthy".equals(r.state())).count();
        long failing = all.stream().filter(r -> "failing".equals(r.state())).count();
        long unchecked = all.stream().filter(r -> "unchecked".equals(r.state())).count();
        long unreadable = all.stream().filter(r -> "unreadable".equals(r.state())).count();
        int total = all.size() + Math.max(0, omitted);
        Tone tone = failing > 0 ? Tone.DESTRUCTIVE : unchecked > 0 || unreadable > 0 ? Tone.WARNING : Tone.SUCCESS;
        MailDoc d = MailDoc.create(verifySubject(windowName, (int) failing, (int) unchecked, (int) unreadable))
                .preheader(total + " hedef: " + healthy + " sağlıklı, " + failing + " sorunlu, " + unchecked + " kontrol bekliyor"
                        + (unreadable > 0 ? ", " + unreadable + " okunamadı" : ""))
                .kicker("Bakım sonu doğrulaması");
        d.badges(Badge.tint(failing > 0 ? "SORUN VAR" : unchecked > 0 ? "BEKLİYOR" : unreadable > 0 ? "DURUM BİLİNMİYOR" : "SAĞLIKLI", tone),
                Badge.outline(blank(windowName) ? "Bakım penceresi" : windowName));
        d.title("Bakım bitti — hedefler geri geldi mi?",
                "Bakım penceresi " + when(endedAt) + " itibarıyla bitti. Hedef izlemeler bitişten hemen sonra yeniden kontrol "
                        + "edildi; sonuçlar aşağıda.");
        d.stats(List.of(Stat.of("Hedef", String.valueOf(total)),
                new Stat("Sağlıklı", String.valueOf(healthy), Tone.SUCCESS.strong, null),
                new Stat("Sorunlu", String.valueOf(failing), failing > 0 ? Tone.DESTRUCTIVE.strong : Tone.NEUTRAL.strong, null),
                new Stat("Bekliyor", String.valueOf(unchecked), unchecked > 0 ? Tone.WARNING.strong : Tone.NEUTRAL.strong, null)));
        List<List<Cell>> cells = new ArrayList<>();
        for (VerifyRow r : all) {
            Tone t = "failing".equals(r.state()) ? Tone.DESTRUCTIVE : "healthy".equals(r.state()) ? Tone.SUCCESS
                    : "unreadable".equals(r.state()) ? Tone.NEUTRAL : Tone.WARNING;
            String label = "failing".equals(r.state()) ? "Sorunlu" : "healthy".equals(r.state()) ? "Sağlıklı"
                    : "unreadable".equals(r.state()) ? "Son kontrol okunamadı" : "Henüz kontrol edilmedi";
            cells.add(List.of(Cell.of(r.name()), Cell.of(r.typeLabel()),
                    Cell.of(blank(r.lastCheckedAt()) ? "—" : when(r.lastCheckedAt())), Cell.of(label, t.strong, true)));
        }
        d.table(List.of(Col.of("İzleme"), Col.opt("Tür"), Col.nw("Son kontrol"), Col.nw("Durum")), cells);
        if (omitted > 0) d.note("Listede gösterilmeyen " + omitted + " hedef daha var.");
        if (paused > 0) d.note(paused + " duraklatılmış izleme listelenmedi — duraklatılmış izleme kontrol edilmez.");
        if (openAlarms > 0) {
            d.note(openAlarms + " hedefte açık alarm var; alarm kuralları (teyit, kurtarma) her zamanki gibi işliyor.");
        }
        d.note("\"Henüz kontrol edilmedi\": izlemenin aralığı uzun ya da kontrolü sırada; sonuç Site Monitor'de görünür.");
        String base = trimBase(appUrl);
        if (!base.isBlank()) d.button(base + "/?tab=maintenance", "Bakım pencerelerini aç →");
        String why = "Bu e-posta, \"Bitişte doğrula ve özet gönder\" seçeneği açık bakım penceresinin bitişinde gönderildi. "
                + "Seçenek bakım penceresi formundan kapatılabilir.";
        d.footerWhyCustom(why, why);
        d.footerMeta("Site Monitor — Bakım sonu doğrulaması", "Site Monitor");
        return d.build();
    }

    // ── Ortak ─────────────────────────────────────────────────────────────────────────────────────

    public static String levelWord(String level) {
        return switch (level == null ? "" : level.toUpperCase(java.util.Locale.ROOT)) {
            case "CRITICAL" -> "KRİTİK";
            case "HIGH" -> "YÜKSEK";
            default -> "UYARI";
        };
    }

    /** UTC ISO → İstanbul "gg.aa.yyyy SS:dd"; çözülemezse ham değer. */
    public static String when(String iso) {
        if (blank(iso)) return "—";
        try {
            return LocalDateTime.parse(iso.length() > 19 ? iso.substring(0, 19) : iso)
                    .atZone(ZoneOffset.UTC).withZoneSameInstant(ORG_ZONE).format(WHEN);
        } catch (RuntimeException e) {
            return iso;
        }
    }

    private static String trimBase(String appUrl) {
        return appUrl == null ? "" : appUrl.replaceAll("/+$", "");
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
