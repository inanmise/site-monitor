package com.sitemonitor.service.mail;

import com.sitemonitor.service.PushText;
import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Cell;
import com.sitemonitor.service.mail.MailKit.Col;
import com.sitemonitor.service.mail.MailKit.Stat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Nöbet rutini vardiya / gün bildirimleri (2026-12-24, paket N-C) — TEK kaynak: vardiya hatırlatması push metni, Teams / Slack
 * gün özeti ve "gün tamamlanmadı" yönetici e-postası. Push ve kanal metninde kullanıcı serbest metni (vardiya adı, not) yoktur;
 * yönetici e-postası görev ve vardiya adlarını yazar (e-posta takım yöneticisine gider), görev açıklaması / bağlantısı yazmaz.
 */
public final class OnCallRoutineDayMail {

    private OnCallRoutineDayMail() {}

    /** Kaçırılan (yapılmamış) görev satırı; {@code shift} vardiya adı (vardiyasız şablon / bütün gün görevi: null). */
    public record Missed(String section, String task, String shift, String responsible) { }

    /** Yönetici e-postasının içeriği. {@code leader} = alıcı takım yöneticisi değil lider (yönetici yok / pasif). */
    public record Manager(String teamName, Long teamId, LocalDate date, String status, int required, int done, int skipped,
                          int missedTotal, String dayResponsible, List<Missed> missed, boolean shifts, boolean leader,
                          String appUrl) {
        public Manager {
            missed = missed == null ? List.of() : List.copyOf(missed);
        }
    }

    /** Gün özeti (kanal gönderisi). {@code problemsOpen} null = okunamadı (yazılmaz). */
    public record Summary(String teamName, Long teamId, LocalDate date, String status, int required, int done, int skipped,
                          Integer problemsOpen, String appUrl) { }

    // ── Vardiya hatırlatması (push) ──────────────────────────────────────────────────────────

    /** "Takım - 08:00-16:00 vardiyasında 3 görev bekliyor" (saatler bilinmiyorsa "vardiyanda"). */
    public static String pushShift(String team, String from, String to, int pending, boolean en, int limit) {
        String span = from == null || to == null ? null : from + "-" + to;
        String tail;
        if (en) {
            String what = pending == 1 ? " task" : " tasks";
            String verb = pending == 1 ? " is open" : " are open";
            tail = span == null ? pending + what + " of your shift" + verb : pending + what + " of the " + span + " shift" + verb;
        } else {
            tail = span == null ? "vardiyanda " + pending + " görev bekliyor" : span + " vardiyasında " + pending + " görev bekliyor";
        }
        return OnCallRoutineMail.fit(team, t -> t == null || t.isEmpty() ? tail : t + " - " + tail, limit);
    }

    // ── Gün özeti (Teams / Slack) ────────────────────────────────────────────────────────────

    public static String summarySubject(String teamName, LocalDate date) {
        return "[Site Monitor] Nöbet rutini gün özeti: " + OnCallRoutineMail.team(teamName, false) + " · "
                + OnCallRoutineMail.date(date, false);
    }

    /** Kanal metni (Türkçe; takım kanalının dili yoktur): sayılar, durum ve bağlantı. */
    public static String summaryText(Summary in) {
        StringBuilder t = new StringBuilder();
        t.append(OnCallRoutineMail.team(in.teamName(), false)).append(" · ").append(OnCallRoutineMail.date(in.date(), false))
                .append(": ").append(in.done()).append('/').append(in.required()).append(" görev tamamlandı");
        if (in.skipped() > 0) t.append(", ").append(in.skipped()).append(" atlandı");
        if (in.problemsOpen() != null) t.append(", ").append(in.problemsOpen()).append(" açık sorun");
        t.append(". Durum: ").append(OnCallRoutineMail.dayStatus(in.status(), false)).append('.');
        String base = base(in.appUrl());
        if (!base.isBlank() && in.teamId() != null) {
            t.append("\nAç: ").append(base).append("/?tab=oncallroutines&or_team=").append(in.teamId()).append("&or_day=")
                    .append(in.date());
        }
        return t.toString();
    }

    /** Kanal seviyesi: tam tamamlandı → INFO, aksi WARNING. */
    public static String summaryLevel(String status) {
        return "COMPLETED".equals(status) ? "INFO" : "WARNING";
    }

    // ── Yönetici e-postası ───────────────────────────────────────────────────────────────────

    public static String managerSubject(String teamName, LocalDate date, boolean en) {
        String team = OnCallRoutineMail.team(teamName, en);
        return (en ? "[Site Monitor] On-call routine not completed: " : "[Site Monitor] Nöbet rutini tamamlanmadı: ") + team + " · "
                + OnCallRoutineMail.date(date, en);
    }

    public static MailDoc.Mail manager(Manager in, boolean en) {
        String team = OnCallRoutineMail.team(in.teamName(), en);
        MailDoc d = MailDoc.create(managerSubject(in.teamName(), in.date(), en))
                .preheader(en ? in.missedTotal() + (in.missedTotal() == 1 ? " task was" : " tasks were") + " not done · " + in.done()
                        + "/" + in.required() + " done"
                        : in.missedTotal() + " görev yapılmadı · " + in.done() + "/" + in.required() + " tamamlandı")
                .kicker(en ? "On-call routine" : "Nöbet rutini");
        d.badges(Badge.outline(team), Badge.tint(OnCallRoutineMail.dayStatus(in.status(), en), MailTokens.Tone.WARNING));
        String resp = in.dayResponsible() == null ? (en ? "not assigned" : "atanmamış") : in.dayResponsible();
        d.title(en ? team + " — daily routine of " + OnCallRoutineMail.date(in.date(), true) + " was not completed"
                        : team + " — " + OnCallRoutineMail.date(in.date(), false) + " günlük rutini tamamlanmadı",
                en ? "When the day closed, " + in.missedTotal() + (in.missedTotal() == 1 ? " task was" : " tasks were")
                        + " still not done. On call for the day: " + resp + "."
                        : "Gün kapandığında " + in.missedTotal() + " görev hâlâ yapılmamıştı. Günün nöbetçisi: " + resp + ".");
        d.stats(List.of(
                Stat.of(en ? "Done" : "Tamamlanan", in.done() + "/" + in.required()),
                Stat.of(en ? "Skipped" : "Atlanan", String.valueOf(in.skipped())),
                Stat.of(en ? "Not done" : "Yapılmayan", String.valueOf(in.missedTotal()))));
        if (!in.missed().isEmpty()) {
            d.heading(en ? "Tasks not done" : "Yapılmayan görevler");
            List<Col> cols = new ArrayList<>();
            cols.add(Col.of(en ? "Section" : "Bölüm"));
            cols.add(Col.of(en ? "Task" : "Görev"));
            if (in.shifts()) cols.add(Col.of(en ? "Shift" : "Vardiya"));
            cols.add(Col.of(en ? "Responsible" : "Sorumlu"));
            List<List<Cell>> rows = new ArrayList<>();
            for (Missed m : in.missed()) {
                List<Cell> r = new ArrayList<>();
                r.add(Cell.of(m.section() == null || m.section().isBlank() ? "—" : m.section()));
                r.add(Cell.of(OnCallRoutineMail.clip(m.task(), 300), null, true));
                if (in.shifts()) r.add(Cell.of(m.shift() == null ? (en ? "Whole day" : "Bütün gün") : m.shift()));
                r.add(Cell.of(m.responsible() == null ? (en ? "not assigned" : "atanmamış") : m.responsible()));
                rows.add(r);
            }
            d.table(cols, rows, true);
            if (in.missedTotal() > in.missed().size()) {
                int more = in.missedTotal() - in.missed().size();
                d.paragraph(en ? "+" + more + " more — see Site Monitor." : "+" + more + " daha — Site Monitor'de.");
            }
        }
        String base = base(in.appUrl());
        if (!base.isBlank() && in.teamId() != null) {
            d.button(base + "/?tab=oncallroutines&or_team=" + in.teamId() + "&or_day=" + in.date(),
                    en ? "Open the day →" : "Günü aç →");
        }
        d.note(en ? "Your team turned this notice on; it can be turned off in On-call routines → Settings → Manager notice."
                : "Bu bildirimi takımınız açtı; Nöbet Rutinleri → Ayarlar → Yönetici bildirimi'nden kapatılabilir.");
        String role = in.leader() ? (en ? "the leader" : "lideri") : (en ? "the manager" : "yöneticisi");
        String why = en ? "You received this e-mail because you are " + role + " of the team " + team
                + " and the team's on-call routine closed without being completed."
                : "Bu e-posta, " + team + " takımının " + role + " olduğunuz ve takımın nöbet rutini tamamlanmadan kapandığı için gönderildi.";
        d.footerWhyCustom(MailKit.esc(why), why);
        d.footerMeta(en ? "Site Monitor — on-call routine" : "Site Monitor — nöbet rutini", "Site Monitor");
        return d.build();
    }

    private static String base(String appUrl) {
        if (appUrl == null) return "";
        String b = appUrl.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    /** Push metni ISO-8859-9 kanalına uyar (kapı testi). */
    static String safe(String s) {
        return PushText.pushSafe(s);
    }
}
