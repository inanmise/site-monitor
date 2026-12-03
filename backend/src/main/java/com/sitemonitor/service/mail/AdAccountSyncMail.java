package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Cell;
import com.sitemonitor.service.mail.MailKit.Col;
import com.sitemonitor.service.mail.MailKit.Stat;
import com.sitemonitor.service.mail.MailTokens.Tone;
import com.sitemonitor.service.userlife.UserImpactService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Gece AD hesap eşitlemesi e-postaları (Y2, 2026-12-03). İki tür:
 * <ul>
 *   <li>{@link #deactivated} — AD'de kapalı / bulunamayan / süresi dolmuş olduğu için pasife alınan kişiler ve her birinin
 *       ayrılış etkisi (7/24 arama listesi, eskalasyon, nöbet, bildirim grubu …): yöneticinin hemen el atması gereken yerler.
 *       Takım yöneticisi YALNIZ yönettiği takımların kişilerini görür (çağıran listeyi süzer).</li>
 *   <li>{@link #aborted} — eşik aşıldığı için tur durdu, hiçbir hesap değişmedi (yanlış base DN / filtre koruması).</li>
 * </ul>
 * Düz metin eşi MailDoc'tan; kişi adları sararak tam yazılır.
 */
public final class AdAccountSyncMail {

    private AdAccountSyncMail() {}

    /** Bir kişi: kullanıcı adı, görünen ad, neden (DISABLED | NOT_FOUND | EXPIRED), birincil takım adı, etki satırları. */
    public record Person(String username, String name, String reason, String teamName, List<String> impact, int critical) { }

    public static String subjectDeactivated(int count) {
        return "[Site Monitor] AD eşitlemesi: " + count + " hesap pasife alındı";
    }

    public static String subjectAborted() {
        return "[Site Monitor] AD eşitlemesi durduruldu — hiçbir hesap değişmedi";
    }

    public static MailDoc.Mail deactivated(String recipientName, List<Person> people, boolean globalView, String bindNote,
                                           String appUrl) {
        List<Person> all = people == null ? List.of() : people;
        int critical = 0;
        for (Person p : all) critical += p.critical();
        MailDoc d = MailDoc.create(subjectDeactivated(all.size()))
                .preheader(all.size() + " hesap pasife alındı" + (critical > 0 ? ", " + critical + " kritik etki" : ""))
                .kicker("AD hesap eşitlemesi");
        d.badges(Badge.tint(critical > 0 ? critical + " KRİTİK ETKİ" : all.size() + " HESAP",
                critical > 0 ? Tone.DESTRUCTIVE : Tone.WARNING), Badge.outline("Site Monitor"));
        d.title("Hesaplar AD'ye göre pasife alındı",
                greet(recipientName) + "gece AD eşitlemesi aşağıdaki hesapları Active Directory'de devre dışı, silinmiş ya da süresi "
                        + "dolmuş bulduğu için Site Monitor'de pasife aldı: açık oturumları kapandı, beni hatırla belirteçleri "
                        + "silindi. Kişinin bıraktığı boşlukları (7/24 arama listesi, eskalasyon kişisi, nöbet, bildirim grubu) "
                        + "aşağıdaki ayrıntıya göre kapatın."
                        + (globalView ? "" : " Bu listede yalnız yönettiğiniz takımların kişileri var."));
        d.stats(List.of(Stat.of("Pasife alınan", String.valueOf(all.size())), Stat.of("Kritik etki", String.valueOf(critical))));
        List<List<Cell>> rows = new ArrayList<>();
        for (Person p : all) {
            String impact = p.impact() == null || p.impact().isEmpty() ? "Görünen bir etki yok" : String.join(" · ", p.impact());
            rows.add(List.of(Cell.of(personText(p), null, true), Cell.of(reasonText(p.reason())),
                    Cell.of(impact, p.critical() > 0 ? Tone.DESTRUCTIVE.strong : null, p.critical() > 0)));
        }
        if (!rows.isEmpty()) d.table(List.of(Col.of("Kişi"), Col.nw("Neden"), Col.of("Etki")), rows);
        if (bindNote != null && !bindNote.isBlank()) d.alert(Tone.WARNING, "AD bağlama hesabı", bindNote);
        String base = appUrl == null ? "" : appUrl.replaceAll("/+$", "");
        if (!base.isBlank()) d.button(base + "/?tab=admin&g_tab=users&g_status=passive", "Pasif kullanıcıları aç →");
        String why = "Bu e-posta, gece AD hesap eşitlemesi " + (globalView ? "hesapları pasife aldığı ve siz global yönetici olduğunuz"
                : "yönettiğiniz takımlardan hesapları pasife aldığı") + " için gönderildi. Eşitleme Ayarlar → Genel → Kullanıcı yaşam "
                + "döngüsü bölümünden kapatılabilir.";
        d.footerWhyCustom(why, why);
        d.footerMeta("Site Monitor — AD hesap eşitlemesi", "Site Monitor");
        return d.build();
    }

    public static MailDoc.Mail aborted(String recipientName, int affected, int total, int pct, int min, List<Person> sample,
                                       String appUrl) {
        List<Person> list = sample == null ? List.of() : sample;
        MailDoc d = MailDoc.create(subjectAborted())
                .preheader(affected + " / " + total + " hesap etkilenecekti — eşik aşıldı")
                .kicker("AD hesap eşitlemesi");
        d.badges(Badge.tint("DURDURULDU", Tone.WARNING), Badge.outline("Site Monitor"));
        d.title("AD eşitlemesi güvenlik eşiğinde durdu",
                greet(recipientName) + "gece AD eşitlemesi " + total + " etkin AD hesabından " + affected + " tanesini pasife "
                        + "alacaktı. Bu, ayarlı eşiğin (%" + pct + " ve en az " + min + " hesap) üstünde olduğu için tur durdu ve "
                        + "HİÇBİR hesap değişmedi. Böyle bir sayı çoğunlukla AD ayarındaki bir hatadan (yanlış arama tabanı / "
                        + "filtre, yetkisini yitirmiş bağlama hesabı) gelir. Ayarı denetleyin; kayıtlar gerçekten kapandıysa eşiği "
                        + "geçici olarak yükseltip eşitlemeyi elle başlatın.");
        d.stats(List.of(Stat.of("Etkilenecek", String.valueOf(affected)), Stat.of("Etkin AD hesabı", String.valueOf(total)),
                Stat.of("Eşik", "%" + pct + " · en az " + min)));
        List<List<Cell>> rows = new ArrayList<>();
        for (Person p : list) rows.add(List.of(Cell.of(personText(p), null, true), Cell.of(reasonText(p.reason()))));
        if (!rows.isEmpty()) {
            d.heading("İlk " + rows.size() + " hesap", "Tur durduğu için bu hesaplar pasife ALINMADI.");
            d.table(List.of(Col.of("Kişi"), Col.nw("AD durumu")), rows);
        }
        String base = appUrl == null ? "" : appUrl.replaceAll("/+$", "");
        if (!base.isBlank()) d.button(base + "/?tab=admin&g_tab=users&g_adsync=1", "AD eşitlemesini aç →");
        String why = "Bu e-posta, gece AD hesap eşitlemesi güvenlik eşiğinde durduğu ve siz global yönetici olduğunuz için gönderildi.";
        d.footerWhyCustom(why, why);
        d.footerMeta("Site Monitor — AD hesap eşitlemesi", "Site Monitor");
        return d.build();
    }

    public static String reasonText(String reason) {
        if (reason == null) return "—";
        return switch (reason) {
            case "DISABLED" -> "AD'de devre dışı";
            case "NOT_FOUND" -> "AD'de bulunamadı";
            case "EXPIRED" -> "AD hesabının süresi doldu";
            default -> reason;
        };
    }

    static String personText(Person p) {
        String name = p.name() == null || p.name().isBlank() ? p.username() : p.name();
        String team = p.teamName() == null || p.teamName().isBlank() ? "" : " — " + p.teamName();
        return name + (p.username() != null && !p.username().equalsIgnoreCase(name) ? " (" + p.username() + ")" : "") + team;
    }

    private static String greet(String name) {
        return name == null || name.isBlank() ? "Merhaba, " : "Merhaba " + name + ", ";
    }

    /**
     * Etki kalemini kısa Türkçe satıra çevirir (yalnız uyarı / kritik kalemler; bilgi kalemleri dökülmez). {@code teamNames}
     * takım adları; bilinmeyen kategori → null (yazılmaz).
     */
    public static String impactLine(UserImpactService.Item i, Map<Long, String> teamNames) {
        if (i == null || UserImpactService.SEV_INFO.equals(i.severity())) return null;
        String team = i.teamId() == null ? "" : teamNames.getOrDefault(i.teamId(), "#" + i.teamId());
        Map<String, Object> f = i.fields();
        boolean critical = UserImpactService.SEV_CRITICAL.equals(i.severity());
        return switch (i.category()) {
            case "TEAM_LEADER" -> team + " takım lideri";
            case "TEAM_MANAGER" -> team + " müdürü";
            case "ESCALATION_CONTACT" -> team + " eskalasyon kişisi" + (critical ? " (bir seviyede tek kişi)" : "");
            case "ONCALL_MEMBER" -> team + " nöbet çizelgesinde" + (Boolean.TRUE.equals(f.get("on_call_now")) ? ", ŞU AN nöbetçi" : "")
                    + (Boolean.TRUE.equals(f.get("sole_member")) ? ", tek üye" : "");
            case "ONCALL_OVERRIDE" -> team + " nöbet değişikliği" + (Boolean.TRUE.equals(f.get("active_now")) ? " (şu an)" : "");
            case "NOC_CALL_LIST" -> team + " 7/24 arama listesi" + (critical ? " (tek kişi)" : "");
            case "NOTIFICATION_GROUP" -> team + " bildirim grubu " + str(f.get("group_name")) + (critical ? " (başka alıcı kalmıyor)" : "");
            case "TEAM_ADDRESS" -> team + " takım adresi" + (critical ? " (başka alıcı kalmıyor)" : "");
            case "EXEC_SUMMARY" -> team + " yönetici özeti alıcısı";
            case "PO_APPROVER" -> team + " teknik hata raporu onaylayıcısı" + (critical ? " (son onaylayıcı)" : "");
            case "INCIDENT_ACTIONS" -> str(f.get("open")) + " açık olay aksiyonu";
            case "ALERT_FORWARD" -> team + " alarm iletimi üyesi" + (critical ? " (tek üye)" : "");
            case "GRANT_RECEIVED" -> team + " erişim paylaşımı (" + str(f.get("level")) + ")";
            case "GRANT_GIVEN" -> team + " paylaşımını veren";
            case "ROUTINE_ASSIGNMENT" -> team + " nöbet rutini devralması";
            default -> null;
        };
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
