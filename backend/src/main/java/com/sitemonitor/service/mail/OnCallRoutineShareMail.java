package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Row;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Nöbet rutini "Kişiye bildir" (2026-12-02) — kişiye giden e-posta ve push metinleri TEK kaynak. E-posta alıcının diline
 * göre (push dili; yoksa Türkçe); düz metin = HTML içeriği (MailDoc). Push metni bağlantı ve kullanıcı serbest metni TAŞIMAZ
 * (yalnız takım, kişi adı, kaynak türü, önem) — push uygulaması şirket ağının dışında. Takım dışı alıcının e-postasında
 * "Nöbet Rutinleri'nde aç" düğmesi yoktur (rutin erişimi açılmaz).
 */
public final class OnCallRoutineShareMail {

    private OnCallRoutineShareMail() {}

    static final int TITLE_MAX = 80;
    static final int NAME_MAX = 60;
    /** Push metnindeki kişi adı sınırı: en uzun gövde + takımsız hâl sınırın en düşük değerine (80) sığar. */
    static final int PUSH_NAME_MAX = 24;
    static final int MAX_REPLIES = 10;
    static final int EXCERPT_MAX = 1000;
    static final int MESSAGE_MAX = 1000;
    static final int REPLY_MAX = 500;

    private static final String DAY_NOTE = "DAY_NOTE";
    private static final String ITEM_NOTE = "ITEM_NOTE";

    /** Yanıt satırı: yazan, damga (UTC {@code yyyy-MM-ddTHH:mm:ss}), metin. */
    public record Reply(String author, String at, String body) { }

    /**
     * Gönderimin içeriği. {@code kind} SHARE | ASSIGN | RESOLVED | REPLY; {@code sourceKind} PROBLEM | ITEM_NOTE | DAY_NOTE;
     * {@code message} gönderenin mesajı (çözüldü bildiriminde çözüm notu); {@code replies} yalnız REPLY özetinde,
     * {@code replyCount} özetteki toplam yanıt sayısı (listelenenden çok olabilir).
     */
    public record Share(String kind, String sourceKind, String teamName, Long teamId, String day, String title, String severity,
                        String excerpt, String message, String senderName, boolean external, Long problemId, Long recipientId,
                        List<Reply> replies, int replyCount, String appUrl) {
        public Share {
            replies = replies == null ? List.of() : List.copyOf(replies);
        }
    }

    // ── Konu ─────────────────────────────────────────────────────────────────────────────────

    public static String subject(Share s, boolean en) {
        return (en ? "[Site Monitor] On-call routine: " : "[Site Monitor] Nöbet rutini: ") + OnCallRoutineMail.team(s.teamName(), en)
                + " · " + label(s, en);
    }

    static String label(Share s, boolean en) {
        String t = titleOf(s, en);
        return switch (kindOf(s)) {
            case "ASSIGN" -> (en ? "Problem assigned to you: " : "Sorun size atandı: ") + t;
            case "RESOLVED" -> (en ? "Problem resolved: " : "Sorun çözüldü: ") + t;
            case "REPLY" -> (s.replyCount() > 1
                    ? (en ? s.replyCount() + " new replies: " : s.replyCount() + " yeni yanıt: ")
                    : (en ? "New reply: " : "Yeni yanıt: ")) + t;
            default -> switch (sourceOf(s)) {
                case ITEM_NOTE -> (en ? "Task note: " : "Görev notu: ") + t;
                case DAY_NOTE -> (en ? "Day note · " : "Gün notu · ") + dayText(s.day(), en);
                default -> (en ? "Problem: " : "Sorun: ") + t;
            };
        };
    }

    static String kindOf(Share s) {
        return s.kind() == null ? "SHARE" : s.kind();
    }

    static String sourceOf(Share s) {
        return s.sourceKind() == null ? "PROBLEM" : s.sourceKind();
    }

    /** Başlık: görev adı (≤ 80); görevsiz sorunda "Genel sorun", gün notunda "Gün notu". */
    static String titleOf(Share s, boolean en) {
        String t = s.title() == null ? "" : s.title().trim();
        if (t.isEmpty()) {
            return DAY_NOTE.equals(sourceOf(s)) ? (en ? "Day note" : "Gün notu") : (en ? "General problem" : "Genel sorun");
        }
        return OnCallRoutineMail.clip(t, TITLE_MAX);
    }

    static String sourceLabel(String sourceKind, boolean en) {
        return switch (sourceKind == null ? "PROBLEM" : sourceKind) {
            case ITEM_NOTE -> en ? "Task note" : "Görev notu";
            case DAY_NOTE -> en ? "Day note" : "Gün notu";
            default -> en ? "Problem" : "Sorun";
        };
    }

    static String dayText(String day, boolean en) {
        if (day == null) return "—";
        try {
            return OnCallRoutineMail.date(LocalDate.parse(day), en);
        } catch (RuntimeException e) {
            return day;
        }
    }

    static String name(String n, boolean en, int max) {
        String v = n == null || n.isBlank() ? (en ? "Someone" : "Bir kişi") : n.trim();
        return OnCallRoutineMail.clip(v, max);
    }

    // ── E-posta ──────────────────────────────────────────────────────────────────────────────

    public static MailDoc.Mail mail(Share s, boolean en) {
        String team = OnCallRoutineMail.team(s.teamName(), en);
        String sender = name(s.senderName(), en, NAME_MAX);
        String kind = kindOf(s);
        String src = sourceOf(s);
        String h1 = switch (kind) {
            case "ASSIGN" -> en ? sender + " assigned a problem to you" : sender + " bir sorunu size atadı";
            case "RESOLVED" -> en ? sender + " marked a problem resolved" : sender + " bir sorunu çözüldü olarak işaretledi";
            case "REPLY" -> s.replyCount() > 1
                    ? (en ? s.replyCount() + " new replies to a problem" : "Bir soruna " + s.replyCount() + " yeni yanıt")
                    : (en ? "New reply to a problem" : "Bir soruna yeni yanıt");
            default -> switch (src) {
                case ITEM_NOTE -> en ? sender + " shared a task note with you" : sender + " sizinle bir görev notu paylaştı";
                case DAY_NOTE -> en ? sender + " shared a day note with you" : sender + " sizinle bir gün notu paylaştı";
                default -> en ? sender + " shared a problem with you" : sender + " sizinle bir sorun paylaştı";
            };
        };
        MailDoc d = MailDoc.create(subject(s, en))
                .preheader(team + " · " + titleOf(s, en))
                .kicker(en ? "On-call routine" : "Nöbet rutini");
        d.badges(Badge.outline(team));
        d.title(h1, team + " · " + dayText(s.day(), en));
        List<Row> rows = new ArrayList<>();
        rows.add(Row.of(en ? "Team" : "Takım", team));
        rows.add(Row.of(en ? "Day" : "Gün", dayText(s.day(), en)));
        rows.add(Row.of(en ? "Record" : "Kayıt", sourceLabel(src, en)));
        if (!DAY_NOTE.equals(src)) rows.add(Row.of(en ? "Task" : "Görev", titleOf(s, en)));
        if (s.severity() != null && !s.severity().isBlank()) {
            rows.add(Row.of(en ? "Severity" : "Önem", OnCallRoutineMail.severity(s.severity(), en)));
        }
        if (!"REPLY".equals(kind)) {
            String role = switch (kind) {
                case "RESOLVED" -> en ? "Resolved by" : "Çözen";
                case "ASSIGN" -> en ? "Assigned by" : "Atayan";
                default -> en ? "Sent by" : "Gönderen";
            };
            rows.add(Row.of(role, sender));
        }
        d.keyValue(rows);
        if (s.excerpt() != null && !s.excerpt().isBlank()) {
            d.heading(switch (src) {
                case ITEM_NOTE -> en ? "Task note" : "Görev notu";
                case DAY_NOTE -> en ? "Day note" : "Gün notu";
                default -> en ? "Problem note" : "Sorun notu";
            });
            d.paragraph(OnCallRoutineMail.clip(s.excerpt().trim(), EXCERPT_MAX));
        }
        if (s.message() != null && !s.message().isBlank()) {
            d.heading("RESOLVED".equals(kind) ? (en ? "Resolution note" : "Çözüm notu")
                    : (en ? "Message from the sender" : "Gönderenin mesajı"));
            d.paragraph(OnCallRoutineMail.clip(s.message().trim(), MESSAGE_MAX));
        }
        if (!s.replies().isEmpty()) {
            d.heading(en ? "Replies" : "Yanıtlar");
            List<Reply> all = s.replies();
            List<Reply> list = all.size() <= MAX_REPLIES ? all : all.subList(all.size() - MAX_REPLIES, all.size());
            List<String> lines = new ArrayList<>(list.size());
            for (Reply r : list) {
                lines.add(name(r.author(), en, NAME_MAX) + " · " + stamp(r.at(), en) + ": "
                        + OnCallRoutineMail.clip(r.body() == null ? "" : r.body().trim(), REPLY_MAX));
            }
            d.bullets(lines);
            int more = Math.max(s.replyCount(), all.size()) - list.size();
            if (more > 0) {
                d.paragraph(en ? "+" + more + " more — see Site Monitor." : "+" + more + " yanıt daha — Site Monitor'de.");
            }
        }
        String url = link(s);
        if (s.external()) {
            d.note(en ? sender + " shared this with you. You cannot see this team's on-call routine, so no link is attached."
                    : "Bu bilgiyi size " + sender + " iletti. Bu takımın nöbet rutinini görme yetkiniz olmadığı için bağlantı eklenmedi.");
        } else if (url != null) {
            d.button(url, en ? "Open in On-call routines →" : "Nöbet Rutinleri'nde aç →");
        }
        String why = switch (kind) {
            case "ASSIGN" -> en ? "You received this e-mail because a problem of the team " + team + " was assigned to you."
                    : "Bu e-posta, " + team + " takımının bir sorunu size atandığı için gönderildi.";
            case "RESOLVED" -> en ? "You received this e-mail because you were notified about this problem or it was assigned to you."
                    : "Bu e-posta, bu sorun size bildirildiği ya da atandığı için gönderildi.";
            case "REPLY" -> en ? "You received this e-mail because you opened, were notified about or are assigned to this problem."
                    : "Bu e-posta, bu sorunu açtığınız, size bildirildiği ya da atandığı için gönderildi.";
            default -> en ? "You received this e-mail because " + sender + " chose you in Site Monitor's On-call routines."
                    : "Bu e-posta, " + sender + " sizi Site Monitor'ün Nöbet Rutinleri sayfasında seçtiği için gönderildi.";
        };
        d.footerWhyCustom(MailKit.esc(why), why);
        d.footerMeta(en ? "Site Monitor — on-call routine" : "Site Monitor — nöbet rutini", "Site Monitor");
        return d.build();
    }

    /** "Nöbet Rutinleri'nde aç" bağlantısı; taban adres yoksa ya da takım bilinmiyorsa null. */
    static String link(Share s) {
        String base = s.appUrl() == null ? "" : s.appUrl().trim();
        int end = base.length();
        while (end > 0 && base.charAt(end - 1) == '/') end--;
        base = base.substring(0, end);
        if (base.isEmpty() || s.teamId() == null) return null;
        StringBuilder url = new StringBuilder(base).append("/?tab=oncallroutines&or_team=").append(s.teamId());
        if (isDay(s.day())) url.append("&or_day=").append(s.day());
        if (s.problemId() != null) url.append("&or_problem=").append(s.problemId());
        String kind = kindOf(s);
        if (s.recipientId() != null && ("SHARE".equals(kind) || "ASSIGN".equals(kind))) url.append("&or_share=").append(s.recipientId());
        return url.toString();
    }

    static boolean isDay(String d) {
        if (d == null || d.length() != 10) return false;
        try {
            LocalDate.parse(d);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static String stamp(String utc, boolean en) {
        if (utc == null || utc.isBlank()) return "—";
        try {
            LocalDateTime t = LocalDateTime.ofInstant(LocalDateTime.parse(utc).toInstant(ZoneOffset.UTC), OnCallRoutineMail.TZ);
            return OnCallRoutineMail.shortDate(t.toLocalDate(), en) + " " + pad(t.getHour()) + ":" + pad(t.getMinute());
        } catch (RuntimeException e) {
            return "—";
        }
    }

    private static String pad(int n) {
        return n < 10 ? "0" + n : String.valueOf(n);
    }

    // ── Push (serbest metin ve bağlantı YOK) ─────────────────────────────────────────────────

    private static Function<String, String> withTeam(String tail) {
        return team -> team == null || team.isEmpty() ? tail : team + " - " + tail;
    }

    /** Elle bildirim / atama / çözüldü bildirimi push'u. Gövde (takımsız) her zaman ≤ 80 karakter. */
    public static String push(String kind, String sourceKind, String team, String sender, String severity, boolean en, int limit) {
        String who = name(sender, en, PUSH_NAME_MAX);
        String sev = severity == null || severity.isBlank() ? "" : " (" + OnCallRoutineMail.severity(severity, en) + ")";
        String src = sourceKind == null ? "PROBLEM" : sourceKind;
        String tail = switch (kind == null ? "SHARE" : kind) {
            case "ASSIGN" -> en ? who + " assigned an on-call routine problem to you" + sev
                    : who + " bir nöbet rutini sorununu size atadı" + sev;
            case "RESOLVED" -> en ? who + " resolved an on-call routine problem" + sev
                    : who + " bir nöbet rutini sorununu çözdü" + sev;
            default -> switch (src) {
                case ITEM_NOTE -> en ? who + " shared an on-call routine task note with you"
                        : who + " sizinle bir nöbet rutini görev notu paylaştı";
                case DAY_NOTE -> en ? who + " shared an on-call routine day note with you"
                        : who + " sizinle bir nöbet rutini gün notu paylaştı";
                default -> en ? who + " shared an on-call routine problem with you" + sev
                        : who + " sizinle bir nöbet rutini sorunu paylaştı" + sev;
            };
        };
        return OnCallRoutineMail.fit(team, withTeam(tail), limit);
    }

    /** Yanıt push'u (yazanın adı; yanıt metni push'a girmez). */
    public static String pushReply(String team, String author, boolean en, int limit) {
        String who = name(author, en, PUSH_NAME_MAX);
        String tail = en ? who + " replied to an on-call routine problem" : who + " bir nöbet rutini sorununa yanıt yazdı";
        return OnCallRoutineMail.fit(team, withTeam(tail), limit);
    }

    /** Görülmemiş bildirimin TEK hatırlatması. */
    public static String pushReminder(String team, String sender, boolean en, int limit) {
        String prefix = en ? "Reminder: " : "Hatırlatma: ";
        String who = name(sender, en, PUSH_NAME_MAX);
        String tail = en ? "unseen on-call routine notice (" + who + ")" : "görülmemiş nöbet rutini bildirimi (" + who + ")";
        return prefix + OnCallRoutineMail.fit(team, withTeam(tail), limit - prefix.length());
    }
}
