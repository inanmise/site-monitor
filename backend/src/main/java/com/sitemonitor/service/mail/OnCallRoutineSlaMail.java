package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Stat;
import com.sitemonitor.service.mail.MailTokens.Tone;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Nöbet rutini sorun çözüm süresi bildirimi (2026-12-11, paket B) — e-posta + push metni TEK kaynak. Süre dolunca sorumluya
 * push; iki katı dolunca takım yöneticisine e-posta + push. Push metninde bağlantı ve serbest metin YOK (push uygulaması
 * kurum ağı dışında; sorun notu yalnız e-postada).
 */
public final class OnCallRoutineSlaMail {

    private OnCallRoutineSlaMail() { }

    /** Süre dolduğundaki sorumluya bildirimin durumu (yönetici e-postasındaki cümle bunu söyler; inceleme 2026-12-11 B9). */
    public enum OverdueNotice {
        /** Push sorumluya kuyruğa alındı. */
        NOTIFIED,
        /** Bildirim gitmedi (sorumlu yok / pasif / kişinin tercihi / kanal kapalı / hata). */
        NOT_NOTIFIED,
        /** Karar satırı okunamadı ya da yok (ör. eşik penceresi dışında kaldı) — cümle yazılmaz. */
        UNKNOWN
    }

    /**
     * Bildirim girdisi. {@code responsibleName} null = sorumlu yok / okunamadı ("atanmamış" yazılır). {@code recipientIsLeader}
     * = alıcı takım LİDERİ (yönetici tanımlı değil ya da pasif); {@code overdue} = süre dolduğundaki sorumlu bildiriminin durumu.
     */
    public record Info(String teamName, Long teamId, Long problemId, String severity, String taskTitle, String note,
                       Instant openedAt, int hours, Instant now, String responsibleName, String appUrl, boolean recipientIsLeader,
                       OverdueNotice overdue) {
        public Info(String teamName, Long teamId, Long problemId, String severity, String taskTitle, String note,
                    Instant openedAt, int hours, Instant now, String responsibleName, String appUrl) {
            this(teamName, teamId, problemId, severity, taskTitle, note, openedAt, hours, now, responsibleName, appUrl, false,
                    OverdueNotice.NOTIFIED);
        }
    }

    /** Yönetici e-postası gövdesindeki "sorumluya bildirildi mi" cümlesi (boş = yazılmaz). */
    static String overdueSentence(OverdueNotice o, boolean en) {
        if (o == OverdueNotice.NOTIFIED) {
            return en ? " the person responsible was notified when the time ran out." : " süre dolduğunda sorumluya bildirildi.";
        }
        if (o == OverdueNotice.NOT_NOTIFIED) {
            return en ? " the person responsible could not be notified when the time ran out (no responsible person, inactive "
                    + "account or push turned off)."
                    : " süre dolduğunda sorumluya bildirim gidemedi (sorumlu yok, hesap pasif ya da push kapalı).";
        }
        return ".";
    }

    static String severity(String s, boolean en) {
        if ("HIGH".equals(s)) return en ? "High" : "Yüksek";
        if ("LOW".equals(s)) return en ? "Low" : "Düşük";
        return en ? "Medium" : "Orta";
    }

    /** "4 sa" / "1 gün 2 sa" (EN "4 h" / "1 d 2 h"). */
    static String hoursText(long hours, boolean en) {
        long d = hours / 24, h = hours % 24;
        if (d == 0) return h + (en ? " h" : " sa");
        if (h == 0) return d + (en ? " d" : " gün");
        return d + (en ? " d " : " gün ") + h + (en ? " h" : " sa");
    }

    public static String managerSubject(Info in, boolean en) {
        String team = blank(in.teamName()) ? (en ? "team" : "takım") : in.teamName().trim();
        String what = blank(in.taskTitle()) ? (en ? "problem without a task" : "görevsiz sorun") : in.taskTitle().trim();
        return en ? "[Site Monitor] Problem past twice its resolution time: " + team + " · " + what
                : "[Site Monitor] Sorun çözüm süresinin iki katını aştı: " + team + " · " + what;
    }

    /** Sorumluya push: "{takım} - sorun çözüm süresi doldu (Yüksek önem, 4 sa)". */
    public static String pushOverdue(Info in, boolean en, int limit) {
        String tail = en ? "problem resolution time is over (" + severity(in.severity(), true) + ", " + hoursText(in.hours(), true) + ")"
                : "sorunun çözüm süresi doldu (" + severity(in.severity(), false) + " önem, " + hoursText(in.hours(), false) + ")";
        return OnCallRoutineMail.fit(in.teamName(), t -> t == null || t.isEmpty() ? tail : t + " - " + tail, limit);
    }

    /** Yöneticiye push: "{takım} - sorun çözüm süresinin iki katı doldu (Yüksek önem, 8 sa)". */
    public static String pushEscalated(Info in, boolean en, int limit) {
        String tail = en ? "problem is past twice its resolution time (" + severity(in.severity(), true) + ", "
                + hoursText(2L * in.hours(), true) + ")"
                : "sorun çözüm süresinin iki katını aştı (" + severity(in.severity(), false) + " önem, "
                + hoursText(2L * in.hours(), false) + ")";
        return OnCallRoutineMail.fit(in.teamName(), t -> t == null || t.isEmpty() ? tail : t + " - " + tail, limit);
    }

    public static MailDoc.Mail managerMail(Info in, boolean en) {
        String team = blank(in.teamName()) ? (en ? "Team" : "Takım") : in.teamName().trim();
        long openHours = in.openedAt() == null || in.now() == null ? -1
                : Math.max(0, Duration.between(in.openedAt(), in.now()).toHours());
        MailDoc d = MailDoc.create(managerSubject(in, en))
                .preheader(en ? "A problem in the on-call routine is still open past twice its resolution time"
                        : "Nöbet rutinindeki bir sorun çözüm süresinin iki katını aştı, hâlâ açık")
                .kicker(en ? "On-call routine" : "Nöbet rutini");
        d.badges(Badge.outline(team), Badge.tint(severity(in.severity(), en), "HIGH".equals(in.severity()) ? Tone.DESTRUCTIVE : Tone.WARNING));
        d.title(en ? "A problem is past twice its resolution time" : "Bir sorun çözüm süresinin iki katını aştı",
                en ? "The team " + team + " set a resolution time of " + hoursText(in.hours(), true) + " for "
                        + severity(in.severity(), true).toLowerCase(java.util.Locale.ROOT) + " severity problems. This problem "
                        + "is still open" + (in.overdue() == OverdueNotice.UNKNOWN ? "" : ";") + overdueSentence(in.overdue(), true)
                   : team + " takımı " + severity(in.severity(), false).toLowerCase(java.util.Locale.forLanguageTag("tr"))
                        + " önemli sorunlar için " + hoursText(in.hours(), false) + " çözüm süresi belirledi. Bu sorun hâlâ açık"
                        + (in.overdue() == OverdueNotice.UNKNOWN ? "" : ";") + overdueSentence(in.overdue(), false));
        d.stats(List.of(
                Stat.of(en ? "Opened" : "Açılış", OnCallWeeklyNoticeMail.dayTime(in.openedAt(), en)),
                Stat.of(en ? "Open for" : "Açık süre", openHours < 0 ? "—" : hoursText(openHours, en)),
                Stat.of(en ? "Responsible" : "Sorumlu", blank(in.responsibleName()) ? (en ? "not assigned" : "atanmamış")
                        : in.responsibleName().trim())));
        String what = blank(in.taskTitle()) ? (en ? "Problem without a task" : "Görevsiz sorun") : in.taskTitle().trim();
        String note = in.note() == null ? "" : in.note().trim();
        if (note.length() > 500) note = note.substring(0, 499) + "…";
        d.alert(Tone.WARNING, what, note.isEmpty() ? (en ? "(no note)" : "(not yok)") : note);
        d.note(en ? "Times are Turkey time. The team can change or turn off the resolution times in On-call routines → Settings."
                : "Saatler Türkiye saatidir. Takım çözüm sürelerini Nöbet Rutinleri → Ayarlar'dan değiştirebilir ya da kapatabilir.");
        String base = in.appUrl() == null ? "" : stripSlash(in.appUrl());
        if (!base.isBlank()) {
            d.button(base + "/?tab=oncallroutines&or_team=" + in.teamId() + "&or_problem=" + in.problemId(),
                    en ? "Open the problem →" : "Sorunu aç →");
        }
        String why = in.recipientIsLeader()
                ? (en ? "You received this e-mail because you are the leader of the team " + team
                        + " in Site Monitor and the team has no active manager."
                        : "Bu e-posta, Site Monitor'de " + team + " takımının lideri olduğunuz ve takımın etkin bir yöneticisi "
                        + "olmadığı için gönderildi.")
                : (en ? "You received this e-mail because you are the manager of the team " + team + " in Site Monitor."
                        : "Bu e-posta, Site Monitor'de " + team + " takımının yöneticisi olduğunuz için gönderildi.");
        d.footerWhyCustom(MailKit.esc(why), why);
        d.footerMeta(en ? "Site Monitor — on-call routine" : "Site Monitor — nöbet rutini", "Site Monitor");
        return d.build();
    }

    private static String stripSlash(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') end--;
        return s.substring(0, end);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
