package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Stat;

import java.time.Instant;
import java.util.List;

/**
 * Kişisel nöbet başlangıç hatırlatması (İ3 §12, 2026-12-03) — e-posta + push metni TEK kaynak. Kişiye gider (takıma değil);
 * yalnız kişinin kendi nöbet dilimi ve takımın o anki açık alarm sayısı yazılır. Saatler Türkiye saati; push metninde bağlantı
 * yok (push uygulaması kurum ağı dışında).
 */
public final class OnCallStartReminderMail {

    private OnCallStartReminderMail() { }

    /** Hatırlatma girdisi. {@code openAlerts} null = sayı okunamadı (yazılmaz, "0" denmez). */
    public record Info(String personName, String teamName, Instant start, Instant end, int minutesBefore, Long openAlerts,
                       String appUrl) { }

    public static String subject(Info in, boolean en) {
        String team = blank(in.teamName()) ? (en ? "your team" : "takımınız") : in.teamName().trim();
        return en ? "[Site Monitor] Your on-call starts " + OnCallWeeklyNoticeMail.dayTime(in.start(), true) + " · " + team
                : "[Site Monitor] Nöbetiniz başlıyor: " + OnCallWeeklyNoticeMail.dayTime(in.start(), false) + " · " + team;
    }

    /** "60 dk" / "2 sa" / "1 sa 30 dk" (EN "60 min" / "2 h"). */
    static String leadText(int minutes, boolean en) {
        int h = minutes / 60, m = minutes % 60;
        if (h == 0) return m + (en ? " min" : " dk");
        if (m == 0) return h + (en ? " h" : " sa");
        return h + (en ? " h " : " sa ") + m + (en ? " min" : " dk");
    }

    /**
     * Kısa push metni — önemli bilgi önde, takım adı sonda (push metni kişinin canlı sınırına göre sondan kısaltılır; uzun bir
     * AD takım adı çekirdeği kesmesin): "Nöbetiniz 60 dk sonra başlıyor (Pzt 09:00 - Pzt 09:00). Açık alarm: 3. Takım: X".
     */
    public static String pushText(Info in, boolean en) {
        String window = OnCallWeeklyNoticeMail.shortDayTime(in.start(), en) + " - " + OnCallWeeklyNoticeMail.shortDayTime(in.end(), en);
        String open = in.openAlerts() == null ? "" : (en ? " Open alarms: " : " Açık alarm: ") + in.openAlerts() + ".";
        String team = blank(in.teamName()) ? "" : (en ? " Team: " : " Takım: ") + in.teamName().trim();
        return en ? "Your on-call starts in " + leadText(in.minutesBefore(), true) + " (" + window + ")." + open + team
                : "Nöbetiniz " + leadText(in.minutesBefore(), false) + " sonra başlıyor (" + window + ")." + open + team;
    }

    public static MailDoc.Mail build(Info in, boolean en) {
        String team = blank(in.teamName()) ? (en ? "Team" : "Takım") : in.teamName().trim();
        MailDoc d = MailDoc.create(subject(in, en))
                .preheader(en ? "Your on-call starts in " + leadText(in.minutesBefore(), true)
                        : "Nöbetiniz " + leadText(in.minutesBefore(), false) + " sonra başlıyor")
                .kicker(en ? "On-call reminder" : "Nöbet hatırlatması");
        d.badges(Badge.outline(team));
        d.title(en ? "Your on-call starts in " + leadText(in.minutesBefore(), true)
                        : "Nöbetiniz " + leadText(in.minutesBefore(), false) + " sonra başlıyor",
                en ? "From " + OnCallWeeklyNoticeMail.dayTime(in.start(), true) + " until "
                        + OnCallWeeklyNoticeMail.dayTime(in.end(), true) + " you are on call for " + team + ". Times are Turkey time."
                   : OnCallWeeklyNoticeMail.dayTime(in.start(), false) + " – " + OnCallWeeklyNoticeMail.dayTime(in.end(), false)
                        + " arasında " + team + " takımının nöbetçisisiniz. Saatler Türkiye saatidir.");
        d.stats(List.of(
                Stat.of(en ? "Starts" : "Başlangıç", OnCallWeeklyNoticeMail.dayTime(in.start(), en)),
                Stat.of(en ? "Ends" : "Bitiş", OnCallWeeklyNoticeMail.dayTime(in.end(), en)),
                Stat.of(en ? "Team's open alarms" : "Takımın açık alarmı",
                        in.openAlerts() == null ? (en ? "could not be read" : "okunamadı") : String.valueOf(in.openAlerts()))));
        d.note(en ? "You turned this reminder on in Site Monitor (My activity → My on-call). You can change the time and channels "
                        + "or turn it off there."
                : "Bu hatırlatmayı Site Monitor'de açtınız (Etkinliklerim → Nöbetlerim). Zamanı ve kanalları oradan değiştirebilir "
                        + "ya da hatırlatmayı kapatabilirsiniz.");
        String base = in.appUrl() == null ? "" : in.appUrl().replaceAll("/+$", "");
        if (!base.isBlank()) d.button(base + "/?tab=myactivity&ma_sec=oncall", en ? "Open My on-call →" : "Nöbetlerim'i aç →");
        String why = en ? "You received this e-mail because you turned on the on-call start reminder in Site Monitor."
                : "Bu e-posta, Site Monitor'de nöbet başlangıç hatırlatmasını açtığınız için gönderildi.";
        d.footerWhyCustom(MailKit.esc(why), why);
        d.footerMeta(en ? "Site Monitor — on-call reminder" : "Site Monitor — nöbet hatırlatması", "Site Monitor");
        return d.build();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
