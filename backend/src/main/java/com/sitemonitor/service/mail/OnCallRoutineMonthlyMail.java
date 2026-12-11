package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Cell;
import com.sitemonitor.service.mail.MailKit.Col;
import com.sitemonitor.service.mail.MailKit.Stat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Nöbet rutini AYLIK UYUM RAPORU e-postası (2026-12-11, paket D) — takım yöneticisine (yoksa takımı yöneten müdürlere) ayın
 * 1'i 09:00'da; ayrıntı ekteki PDF'te. Türkçe (alıcı yöneticidir; rapor dili sabit).
 */
public final class OnCallRoutineMonthlyMail {

    private OnCallRoutineMonthlyMail() { }

    /** Görev satırı (başlık, değer). */
    public record TaskLine(String title, int value) { }

    public record Info(Long teamId, String teamName, String monthLabel, Double onTimePct, Double prevOnTimePct, int settled,
                       int completed, int partial, int incomplete, int missed, int late, Integer problemsOpened,
                       Integer problemsResolved, Integer problemsOpenNow, List<TaskLine> mostSkipped, List<TaskLine> mostProblems,
                       String recipientNote, String appUrl, String fileName) { }

    public static String subject(String teamName, String monthLabel) {
        return "[Site Monitor] Nöbet rutini aylık uyum raporu: " + team(teamName) + " · " + monthLabel;
    }

    public static MailDoc.Mail build(Info in) {
        String team = team(in.teamName());
        MailDoc d = MailDoc.create(subject(in.teamName(), in.monthLabel()))
                .preheader("Zamanında tamamlanma " + pct(in.onTimePct()) + " · " + in.settled() + " iş günü")
                .kicker("Nöbet rutini aylık raporu");
        d.badges(Badge.outline(team));
        d.title(team + " — " + in.monthLabel(), "Önceki ayın nöbet rutini uyum özeti. Ayrıntı ekteki PDF'tedir ("
                + (in.fileName() == null ? "PDF" : in.fileName()) + ").");
        d.stats(List.of(
                Stat.of("Zamanında tamamlanma", pct(in.onTimePct())),
                Stat.of("Önceki ay", pct(in.prevOnTimePct())),
                Stat.of("Kaçırılan gün", String.valueOf(in.missed())),
                Stat.of("Açık sorun", in.problemsOpenNow() == null ? "—" : String.valueOf(in.problemsOpenNow()))));
        List<List<Cell>> rows = new ArrayList<>();
        rows.add(List.of(Cell.of("Tamamlanan", null, true), Cell.of(String.valueOf(in.completed()))));
        rows.add(List.of(Cell.of("Eksiklerle tamamlanan", null, true), Cell.of(String.valueOf(in.partial()))));
        rows.add(List.of(Cell.of("Geç tamamlanan", null, true), Cell.of(String.valueOf(in.late()))));
        rows.add(List.of(Cell.of("Eksik kalan", null, true), Cell.of(String.valueOf(in.incomplete()))));
        rows.add(List.of(Cell.of("Kaçırılan", null, true), Cell.of(String.valueOf(in.missed()))));
        rows.add(List.of(Cell.of("Ay içinde açılan sorun", null, true), Cell.of(num(in.problemsOpened()))));
        rows.add(List.of(Cell.of("Ay içinde çözülen sorun", null, true), Cell.of(num(in.problemsResolved()))));
        d.table(List.of(Col.of("Ölçü"), Col.nw("Değer")), rows, false);
        if (!in.mostSkipped().isEmpty()) {
            d.heading("En çok atlanan görevler");
            d.bullets(lines(in.mostSkipped(), "kez atlandı"));
        }
        if (!in.mostProblems().isEmpty()) {
            d.heading("En çok sorun bulan görevler");
            d.bullets(lines(in.mostProblems(), "sorun"));
        }
        String base = in.appUrl() == null ? "" : in.appUrl().replaceAll("/+$", "");
        if (!base.isBlank() && in.teamId() != null) {
            d.button(base + "/?tab=oncallroutines&or_team=" + in.teamId() + "&or_view=stats", "Nöbet rutinini aç →");
        }
        if (in.recipientNote() != null && !in.recipientNote().isBlank()) d.note(in.recipientNote());
        d.note("Bu raporu takımınız açtı; Nöbet Rutinleri → Ayarlar → \"Aylık uyum raporu\" ile kapatılabilir.");
        String why = "Bu e-posta, " + team + " takımının nöbet rutini aylık uyum raporu açık olduğu için gönderildi.";
        d.footerWhyCustom(MailKit.esc(why), why);
        d.footerMeta("Site Monitor — nöbet rutini", "Site Monitor");
        return d.build();
    }

    private static List<String> lines(List<TaskLine> in, String unit) {
        List<String> out = new ArrayList<>();
        for (TaskLine t : in) out.add((t.title() == null || t.title().isBlank() ? "—" : t.title()) + " — " + t.value() + " " + unit);
        return out;
    }

    static String team(String teamName) {
        return teamName == null || teamName.isBlank() ? "Takım" : teamName.trim();
    }

    static String pct(Double p) {
        return p == null ? "—" : "%" + String.format(Locale.ROOT, "%.1f", p).replace('.', ',');
    }

    private static String num(Integer n) {
        return n == null ? "okunamadı" : String.valueOf(n);
    }
}
