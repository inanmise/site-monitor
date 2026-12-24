package com.sitemonitor.service.mail;

import com.sitemonitor.service.PushText;
import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Row;
import com.sitemonitor.service.mail.MailTokens.Tone;

import java.util.ArrayList;
import java.util.List;

/**
 * Hatırlatma bildirimleri (2026-12-11) — e-posta + push metni TEK kaynak. Kinds: PRE (ön uyarı), DUE (zamanı geldi), OVERDUE
 * (gecikti, her gün), ESCALATE (takım yöneticisine — 3 gün sonra hâlâ açık), VALIDITY (yıllık "hâlâ geçerli mi"). Acil
 * işaretli hatırlatma konu / başlık / push metninde öne çıkar. Push metninde bağlantı ve serbest metin (notlar) YOK.
 */
public final class ReminderMail {

    private ReminderMail() { }

    /**
     * Girdi. {@code when} = "dd.MM.yyyy HH:mm" (İstanbul; saatsiz hatırlatmada yalnız "dd.MM.yyyy" — sistemin gönderim saati
     * hatırlatmanın saati değildir; tarihsizde null); {@code daysLeft} hedefe kalan takvim günü
     * (geçtiyse negatif; ön uyarıda 0 = "bugün"); {@code subtasksTotal/Done} alt görev özeti; {@code appUrl} boşsa bağlantı düğmesi çizilmez.
     */
    public record Info(String kind, long id, String title, String notes, String url, String listName, String priority,
                       boolean flagged, String when, long daysLeft, String teamName, boolean personal, int subtasksTotal,
                       int subtasksDone, String appUrl) { }

    /**
     * Kişisel hatırlatma postasının konu öneki — takım hatırlatmalarının konusu hiçbir zaman böyle başlamaz. Posta servisi
     * 421 sonucunu konu + alıcıyla günlük satırına eşler; kişisel postanın konusu takımınkiyle çakışsaydı sonuç takım satırına
     * yazılır ya da eşleşmeme uyarısı kişisel başlığı uygulama günlüğüne düşürürdü (inceleme 2026-12-24).
     */
    public static final String PERSONAL_SUBJECT_TR = "[Site Monitor] Kişisel hatırlatma #";
    public static final String PERSONAL_SUBJECT_EN = "[Site Monitor] Personal reminder #";

    public static String subject(Info in, boolean en) {
        String urgent = in.flagged() ? (en ? "URGENT · " : "ACİL · ") : "";
        if (in.personal()) {
            // "[Site Monitor] Kişisel hatırlatma #<id> · [ACİL · ]<durum>: <başlık>" — başlık yalnız sahibine giden postada;
            // "#<id>"e kadarki kısım günlük konusuyla (logSubject) aynıdır, uygulama günlüğü yalnız onu yazar (logSafeSubject).
            return (en ? PERSONAL_SUBJECT_EN : PERSONAL_SUBJECT_TR) + in.id() + " · " + urgent + personalHead(in, en)
                    + ": " + oneLine(in.title(), 120);
        }
        String head = switch (in.kind()) {
            case "PRE" -> in.daysLeft() <= 0 ? (en ? "Reminder due today" : "Hatırlatma: bugün")
                    : en ? "Reminder in " + days(in.daysLeft()) : "Hatırlatma: " + in.daysLeft() + " gün kaldı";
            case "DUE" -> en ? "Reminder due now" : "Hatırlatma zamanı geldi";
            case "OVERDUE" -> en ? "Reminder overdue " + days(-in.daysLeft()) : "Hatırlatma " + (-in.daysLeft()) + " gündür gecikiyor";
            case "ESCALATE" -> en ? "Team reminder still open" : "Takım hatırlatması hâlâ açık";
            case "VALIDITY" -> en ? "Is this reminder still needed?" : "Bu hatırlatma hâlâ geçerli mi?";
            default -> en ? "Reminder" : "Hatırlatma";
        };
        return "[Site Monitor] " + urgent + head + ": " + oneLine(in.title(), 120);
    }

    /** Kısa push metni: [ACİL] + başlık + zaman. Bağlantı / not yok. */
    public static String pushText(Info in, boolean en) {
        String urgent = in.flagged() ? (en ? "URGENT: " : "ACİL: ") : "";
        String when = in.when() == null ? "" : " — " + in.when();
        return urgent + oneLine(in.title(), 140) + when + state(in, en);
    }

    /**
     * Push metnini kişinin canlı mesaj tavanına ({@code UserPushService.messageCharLimit()}, en az 80) sığdırır: yalnız BAŞLIK
     * kısaltılır, zaman ve durum ("3 gün kaldı", "gecikiyor") hep kalır — push servisi taşan metni SONDAN kestiğinden uzun bir
     * başlık tarih ve durumu düşürüyordu (inceleme 2026-12-24). Ölçüm kanala giden biçimle ({@link PushText#pushSafe}) yapılır.
     * {@code limit <= 0} (bilinmiyor) → {@link #pushText} aynen. Döngü başlık uzunluğuyla (≤ 140) sınırlı.
     */
    public static String pushText(Info in, boolean en, int limit) {
        String full = pushText(in, en);
        if (limit <= 0 || PushText.pushSafe(full).length() <= limit) return full;
        String urgent = in.flagged() ? (en ? "URGENT: " : "ACİL: ") : "";
        String tail = (in.when() == null ? "" : " — " + in.when()) + state(in, en);
        String title = oneLine(in.title(), 140);
        String candidate = full;
        for (int keep = title.length() - 1; keep >= 1; keep--) {
            candidate = urgent + cut(title, keep).trim() + "…" + tail;
            if (PushText.pushSafe(candidate).length() <= limit) return candidate;
        }
        return candidate;   // tavan zaman + durumu bile almıyor (pratikte olmaz: en kötü ~50 karakter); servis keser
    }

    /**
     * Push'a giden metin. Kişisel hatırlatmada BAŞLIK YOK (2026-12-24): push satırı ({@code user_push_deliveries.message})
     * yöneticinin push günlüğünde okunur, kişisel hatırlatma yalnız sahibine aittir — "Kişisel hatırlatma — zaman (durum)";
     * başlık sahibine giden e-postada ve uygulamada. Takım hatırlatması {@link #pushText}.
     */
    public static String pushMessage(Info in, boolean en) {
        return pushMessage(in, en, 0);
    }

    /** {@link #pushMessage(Info, boolean)} — takım hatırlatmasında başlık {@code limit}'e sığdırılır ({@link #pushText(Info, boolean, int)}). */
    public static String pushMessage(Info in, boolean en, int limit) {
        if (!in.personal()) return pushText(in, en, limit);
        String urgent = in.flagged() ? (en ? "URGENT: " : "ACİL: ") : "";
        String when = in.when() == null ? "" : " — " + in.when();
        return urgent + (en ? "Personal reminder" : "Kişisel hatırlatma") + when + state(in, en);
    }

    /**
     * Bildirim günlüğüne ({@code notification_logs.subject}) yazılan konu. Kişisel hatırlatmada başlıksız —
     * "[Site Monitor] Kişisel hatırlatma #id" (günlük yöneticiye açık); takımda gönderilen konunun aynısı.
     */
    public static String logSubject(Info in) {
        return in.personal() ? PERSONAL_SUBJECT_TR + in.id() : subject(in, false);
    }

    /**
     * Uygulama günlüğüne / 421 geri yazım eşlemesine giden konu: kişisel hatırlatma postasında "#<id>"den sonrası (durum +
     * BAŞLIK) kesilir — sonuç {@link #logSubject} ile aynı olur, posta servisi kişisel postanın 421 sonucunu kendi günlük satırına
     * yazar. Başka her konu aynen döner. Doğrusal, düzenli ifade yok.
     */
    public static String logSafeSubject(String subject) {
        if (subject == null) return null;
        String prefix = subject.startsWith(PERSONAL_SUBJECT_TR) ? PERSONAL_SUBJECT_TR
                : subject.startsWith(PERSONAL_SUBJECT_EN) ? PERSONAL_SUBJECT_EN : null;
        if (prefix == null) return subject;
        int end = prefix.length();
        while (end < subject.length() && end - prefix.length() < 19 && subject.charAt(end) >= '0' && subject.charAt(end) <= '9') end++;
        return PERSONAL_SUBJECT_TR + subject.substring(prefix.length(), end);
    }

    /** Kişisel postanın konusundaki kısa durum ("Hatırlatma" öneki zaten var). */
    private static String personalHead(Info in, boolean en) {
        return switch (in.kind()) {
            case "PRE" -> in.daysLeft() <= 0 ? (en ? "due today" : "bugün")
                    : en ? "in " + days(in.daysLeft()) : in.daysLeft() + " gün kaldı";
            case "DUE" -> en ? "due now" : "zamanı geldi";
            case "OVERDUE" -> en ? "overdue " + days(-in.daysLeft()) : (-in.daysLeft()) + " gündür gecikiyor";
            case "VALIDITY" -> en ? "still needed?" : "hâlâ geçerli mi?";
            default -> en ? "reminder" : "hatırlatma";
        };
    }

    private static String state(Info in, boolean en) {
        return switch (in.kind()) {
            case "PRE" -> in.daysLeft() <= 0 ? (en ? " (today)" : " (bugün)")
                    : en ? " (in " + days(in.daysLeft()) + ")" : " (" + in.daysLeft() + " gün kaldı)";
            case "DUE" -> en ? " (due now)" : " (zamanı geldi)";
            case "OVERDUE" -> en ? " (overdue " + (-in.daysLeft()) + " d)" : " (" + (-in.daysLeft()) + " gündür gecikiyor)";
            default -> "";
        };
    }

    public static String pushTitle(Info in, boolean en) {
        return in.flagged() ? (en ? "Urgent reminder" : "Acil hatırlatma") : (en ? "Reminder" : "Hatırlatma");
    }

    public static MailDoc.Mail build(Info in, boolean en) {
        MailDoc d = MailDoc.create(subject(in, en)).preheader(pushText(in, en))
                .kicker(en ? "Reminder" : "Hatırlatma");
        List<Badge> badges = new ArrayList<>();
        if (in.flagged()) badges.add(Badge.solid(en ? "Urgent" : "Acil", Tone.DESTRUCTIVE));
        String pr = priorityText(in.priority(), en);
        if (pr != null) badges.add(Badge.tint(pr, "HIGH".equals(in.priority()) ? Tone.WARNING : Tone.INFO));
        if (in.listName() != null && !in.listName().isBlank()) badges.add(Badge.outline(oneLine(in.listName(), 80)));
        if (!badges.isEmpty()) d.badges(badges.toArray(new Badge[0]));
        d.title(oneLine(in.title(), 200), lead(in, en));
        if ("ESCALATE".equals(in.kind())) {
            d.alert(Tone.WARNING, en ? "Escalated to you" : "Size iletildi",
                    en ? "This team reminder passed its date 3 or more days ago and is still not marked done. You receive this as the "
                            + "team's manager / leader."
                       : "Bu takım hatırlatmasının tarihi 3 gün ya da daha önce geçti ve hâlâ tamamlandı olarak işaretlenmedi. Takımın "
                            + "yöneticisi / lideri olarak bilginize gönderildi.");
        } else if ("OVERDUE".equals(in.kind())) {
            d.alert(in.flagged() ? Tone.DESTRUCTIVE : Tone.WARNING, en ? "Overdue" : "Gecikti",
                    en ? "This reminder will be repeated every day until it is marked done."
                       : "Bu hatırlatma tamamlandı olarak işaretlenene dek her gün yinelenir.");
        } else if ("VALIDITY".equals(in.kind())) {
            d.alert(Tone.INFO, en ? "Still needed?" : "Hâlâ gerekli mi?",
                    en ? "This reminder has been open for a year. Open it in Site Monitor and choose \"Still valid\" or \"Remove\"."
                       : "Bu hatırlatma bir yıldır açık. Site Monitor'de açıp \"Geçerli\" ya da \"Kaldır\" seçin.");
        }
        List<Row> rows = new ArrayList<>();
        if (in.when() != null) rows.add(Row.of(en ? "Time" : "Zaman", in.when()));
        rows.add(Row.of(en ? "Owner" : "Sahibi", in.personal() ? (en ? "Personal" : "Kişisel")
                : (in.teamName() == null ? (en ? "Team" : "Takım") : in.teamName())));
        if (in.subtasksTotal() > 0) {
            rows.add(Row.of(en ? "Subtasks" : "Alt görevler", in.subtasksDone() + " / " + in.subtasksTotal()
                    + (en ? " done" : " tamamlandı")));
        }
        if (in.url() != null && !in.url().isBlank() && MailKit.safeHref(in.url())) {
            String u = in.url().trim();
            rows.add(new Row(en ? "Link" : "Bağlantı", MailKit.link(u, oneLine(u, 300)), u));
        }
        d.keyValue(rows);
        if (in.notes() != null && !in.notes().isBlank()) {
            d.heading(en ? "Notes" : "Notlar");
            d.paragraph(in.notes().length() > 2000 ? cut(in.notes(), 2000) + "…" : in.notes());
        }
        String base = in.appUrl() == null ? "" : in.appUrl().replaceAll("/+$", "");
        if (!base.isBlank()) {
            if ("VALIDITY".equals(in.kind())) {
                d.button(base + "/?tab=reminders&rm_id=" + in.id(), en ? "Open the reminder →" : "Hatırlatmayı aç →");
            } else {
                d.button(base + "/?tab=reminders&rm_id=" + in.id() + "&rm_act=complete",
                        en ? "Mark as done →" : "Tamamlandı olarak işaretle →");
            }
        }
        String why = "ESCALATE".equals(in.kind())
                ? (en ? "You received this e-mail because you are the manager or leader of the team that owns this reminder."
                      : "Bu e-posta, hatırlatmanın sahibi olan takımın yöneticisi ya da lideri olduğunuz için gönderildi.")
                : in.personal()
                ? (en ? "You received this e-mail because you created this personal reminder in Site Monitor."
                      : "Bu e-posta, Site Monitor'de bu kişisel hatırlatmayı oluşturduğunuz için gönderildi.")
                : (en ? "You received this e-mail because your team (or you, as the responsible person) owns this reminder."
                      : "Bu e-posta, hatırlatma takımınıza (ya da sorumlu kişi olarak size) ait olduğu için gönderildi.");
        d.footerWhyCustom(MailKit.esc(why), why);
        d.footerMeta(en ? "Site Monitor — reminders" : "Site Monitor — hatırlatmalar", "Site Monitor");
        return d.build();
    }

    static String lead(Info in, boolean en) {
        return switch (in.kind()) {
            // Ön uyarı hedef gününe kaldıysa (1 günlük uyarı gece yarısından sonra gitti) "0 gün kaldı" değil "bugün" yazar.
            case "PRE" -> in.daysLeft() <= 0 ? (en ? "Due today (" + in.when() + ")." : in.when() + " — bugün.")
                    : en ? "Due in " + days(in.daysLeft()) + " (" + in.when() + ")." : in.when() + " tarihine " + in.daysLeft() + " gün kaldı.";
            case "DUE" -> en ? "It is due now (" + in.when() + ")." : "Zamanı geldi (" + in.when() + ").";
            case "OVERDUE" -> en ? "It was due " + days(-in.daysLeft()) + " ago (" + in.when() + ") and is not done yet."
                    : in.when() + " tarihinde bitmesi gerekiyordu; " + (-in.daysLeft()) + " gündür tamamlanmadı.";
            case "ESCALATE" -> en ? "Due " + in.when() + ", still open." : in.when() + " tarihliydi, hâlâ açık.";
            case "VALIDITY" -> en ? "Please confirm whether this reminder is still needed." : "Bu hatırlatmanın hâlâ gerekli olup olmadığını teyit edin.";
            default -> "";
        };
    }

    static String priorityText(String p, boolean en) {
        if (p == null) return null;
        return switch (p) {
            case "LOW" -> en ? "Low priority" : "Düşük öncelik";
            case "MEDIUM" -> en ? "Medium priority" : "Orta öncelik";
            case "HIGH" -> en ? "High priority" : "Yüksek öncelik";
            default -> null;
        };
    }

    static String oneLine(String s, int max) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(Math.min(s.length(), max + 1));
        for (int i = 0; i < s.length() && b.length() < max; i++) {
            char c = s.charAt(i);
            b.append(c < 0x20 || c == 0x7f ? ' ' : c);
        }
        // Kesim bir vekil çiftin ortasına düşmesin (yarım emoji "?" olarak görünür).
        if (s.length() > max && b.length() > 0 && Character.isHighSurrogate(b.charAt(b.length() - 1))) b.setLength(b.length() - 1);
        String out = b.toString().trim();
        return s.length() > max ? out + "…" : out;
    }

    /** İlk {@code max} karakter — vekil çiftin ortasından kesmez (yüksek vekil sonda kalırsa o da düşer). */
    static String cut(String s, int max) {
        if (s == null || s.length() <= max) return s;
        int end = Math.max(0, max);
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end);
    }

    /** İngilizce gün sayısı: 1 → "1 day", diğerleri "N days" (Türkçe metin tekil / çoğul ayırmaz). */
    static String days(long n) {
        return n + (n == 1 ? " day" : " days");
    }
}
