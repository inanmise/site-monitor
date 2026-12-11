package com.sitemonitor.service.report;

import java.io.IOException;
import java.util.List;

import static com.sitemonitor.service.report.PdfCanvas.*;

/**
 * Nöbet rutinleri PDF'leri (2026-12-11, paket D): AYLIK UYUM RAPORU ve DENETİM İZİ RAPORU. Türkçe, gömülü Roboto (Türkçe
 * harfler). Veri katmanı {@code service.oncallroutine} içinde hazırlanır; bu sınıf yalnız çizer.
 *
 * <p>Denetim izi PDF'i kapakta rapor kimliğini, oluşturanı, oluşturma anını ve VERİ ÖZETİNİ (SHA-256) basar; belge başlığı
 * rapor kimliğini taşır (doğrulama ekranı yüklenen PDF'ten okur). Bu bir kurumsal e-imza DEĞİLDİR — belgede yazılıdır.
 */
public final class OnCallRoutineReportPdfWriter {

    private OnCallRoutineReportPdfWriter() { }

    /** Belge başlığının öneki — doğrulama bu önekten sonraki rapor kimliğini okur. */
    public static final String AUDIT_TITLE_PREFIX = "Nöbet rutini denetim izi ";

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Aylık uyum raporu
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Görev satırı (başlık, değer, toplam). */
    public record TaskStat(String title, String section, int value, int occurrences) { }

    public record MonthlyData(String teamName, String monthLabel, String generatedAt, String recipientNote,
                              int completed, int partial, int incomplete, int missed, int late,
                              Double onTimePct, Double prevOnTimePct,
                              Integer problemsOpened, Integer problemsResolved, Integer problemsOpenNow,
                              List<TaskStat> mostSkipped, List<TaskStat> mostProblems, boolean tasksUnreadable) { }

    public static byte[] monthly(MonthlyData d) throws IOException {
        try (PdfCanvas c = new PdfCanvas()) {
            c.setDocumentTitle("Nöbet rutini aylık uyum raporu — " + d.teamName() + " — " + d.monthLabel());
            c.newPage();
            cover(c, "Nöbet Rutini Aylık Uyum Raporu", d.teamName() + "  ·  " + d.monthLabel(),
                    "Üretim: " + d.generatedAt() + " (Europe/Istanbul)");
            section(c, "Özet");
            int settled = d.completed() + d.partial() + d.incomplete() + d.missed();
            kv(c, "Zamanında tamamlanma", pct(d.onTimePct()) + (d.prevOnTimePct() == null ? ""
                    : "   (önceki ay " + pct(d.prevOnTimePct()) + ")"));
            kv(c, "Sonuçlanan iş günü", String.valueOf(settled));
            kv(c, "Tamamlanan", String.valueOf(d.completed()));
            kv(c, "Eksiklerle tamamlanan", String.valueOf(d.partial()));
            kv(c, "Geç tamamlanan", String.valueOf(d.late()));
            kv(c, "Eksik kalan", String.valueOf(d.incomplete()));
            kv(c, "Kaçırılan", String.valueOf(d.missed()));
            section(c, "Sorunlar");
            kv(c, "Ay içinde açılan", num(d.problemsOpened()));
            kv(c, "Ay içinde çözülen", num(d.problemsResolved()));
            kv(c, "Şu an açık", num(d.problemsOpenNow()));
            section(c, "En çok atlanan görevler");
            taskTable(c, d.mostSkipped(), "Atlanan", d.tasksUnreadable());
            section(c, "En çok sorun bulan görevler");
            taskTable(c, d.mostProblems(), "Sorun", d.tasksUnreadable());
            section(c, "Alıcı ve yöntem");
            para(c, d.recipientNote());
            para(c, "Zamanında tamamlanma = (tamamlanan + eksiklerle tamamlanan − geç tamamlanan) ÷ sonuçlanan iş günü. "
                    + "Sonuçlanan gün: tamamlanan, eksiklerle tamamlanan, eksik kalan ya da kaçırılan gün. Hafta sonu, tatil, "
                    + "duraklatılmış ve silinmiş günler sayılmaz.");
            return c.finish();
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Denetim izi raporu
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * Görev işareti satırı (görüntü metinleri hazırdır). {@code detail} (atlama nedeni, not, ölçüm, onay) dar bir sütuna
     * SIĞDIRILMAZ: satırın altına TAM GENİŞLİKTE, gerekirse sayfa aşarak eksiksiz basılır (2026-12-11 inceleme #1).
     */
    public record TrailRow(String day, String period, String task, String state, String by, String at, String detail) { }

    /** Sorun satırı (görüntü metinleri hazırdır); {@code text} (not + çözüm notu) satırın altına tam genişlikte basılır. */
    public record ProblemLine(String day, String task, String severity, String status, String opened, String resolved,
                              String text) { }

    /**
     * Gün olayı satırı (2026-12-11 inceleme #6): gün tamamlama / eksiklerle tamamlama, geç tamamlama, yeniden açma, sistem
     * kapanışı, devralma, devir notu okundu ve gün notu. {@code detail} tam genişlikte basılır.
     */
    public record DayLine(String day, String event, String by, String at, String detail) { }

    public record AuditData(String uid, String teamName, String rangeLabel, String createdBy, String createdAt,
                            String dataSha256, List<TrailRow> items, List<ProblemLine> problems, List<DayLine> days) {
        /** Gün olayları olmadan (eski çağıranlar / testler). */
        public AuditData(String uid, String teamName, String rangeLabel, String createdBy, String createdAt,
                         String dataSha256, List<TrailRow> items, List<ProblemLine> problems) {
            this(uid, teamName, rangeLabel, createdBy, createdAt, dataSha256, items, problems, List.of());
        }
    }

    /** Ayrıntı metni (not / neden) satırının en çok satırı — ~140 karakter / satır; en uzun ayrıntı (≈ 6 000 karakter) sığar. */
    static final int DETAIL_MAX_LINES = 120;

    /** Tablo hücresinin en çok satırı (görev adı + bölüm ≈ 400 karakter sığar). */
    static final int CELL_MAX_LINES = 10;

    public static byte[] auditTrail(AuditData d) throws IOException {
        try (PdfCanvas c = new PdfCanvas()) {
            c.setDocumentTitle(AUDIT_TITLE_PREFIX + d.uid());
            c.setRunningHeader(d.teamName() + " · " + d.rangeLabel(), "Rapor " + d.uid());
            c.newPage();
            cover(c, "Nöbet Rutini Denetim İzi", d.teamName() + "  ·  " + d.rangeLabel(),
                    "Rapor " + d.uid() + "  ·  " + d.createdBy() + "  ·  " + d.createdAt() + " (Europe/Istanbul)");
            List<DayLine> days = d.days() == null ? List.of() : d.days();
            section(c, "Belge bilgisi");
            kv(c, "Rapor kimliği", d.uid());
            kv(c, "Oluşturan", d.createdBy());
            kv(c, "Oluşturma anı", d.createdAt() + " (Europe/Istanbul)");
            kv(c, "Görev işareti", String.valueOf(d.items().size()));
            kv(c, "Gün olayı", String.valueOf(days.size()));
            kv(c, "Sorun", String.valueOf(d.problems().size()));
            c.ensureSpace(30);
            c.text(c.bold, 8.5f, MARGIN, c.y, "Veri özeti (SHA-256)", LABEL);
            c.y -= 12;
            c.text(c.regular, 8f, MARGIN, c.y, d.dataSha256(), INK);
            c.y -= 14;
            para(c, "Bu belge kurumsal e-imza DEĞİLDİR. Site Monitor bu raporu kaydetti; dosyanın değişmediği Nöbet "
                    + "rutinleri → \"PDF doğrula\" ekranında dosya yüklenerek ya da yukarıdaki özet yapıştırılarak denetlenebilir. "
                    + "Notlar ve nedenler satırın altında tam metin olarak yer alır.");
            section(c, "Gün olayları");
            float[] w0 = { 60, 190, 140, CONTENT_W - 60 - 190 - 140 };
            String[] h0 = { "Gün", "Olay", "Kişi", "Zaman" };
            table(c, w0, h0, days.stream().map(r -> new String[] { r.day(), r.event(), r.by(), r.at() }).toList(),
                    days.stream().map(DayLine::detail).toList(), "Aralıkta gün olayı yok.");
            section(c, "Görev işaretleri");
            float[] w = { 56, 56, CONTENT_W - 56 - 56 - 64 - 110 - 76, 64, 110, 76 };
            String[] h = { "Gün", "Dönem", "Görev", "Durum", "İşaretleyen", "Zaman" };
            table(c, w, h, d.items().stream().map(r -> new String[] { r.day(), r.period(), r.task(), r.state(), r.by(), r.at() })
                    .toList(), d.items().stream().map(TrailRow::detail).toList(), "Aralıkta işaretlenmiş görev yok.");
            section(c, "Sorunlar");
            float[] w2 = { 56, CONTENT_W - 56 - 50 - 56 - 120 - 120, 50, 56, 120, 120 };
            String[] h2 = { "Gün", "Görev", "Önem", "Durum", "Açan", "Çözen" };
            table(c, w2, h2, d.problems().stream().map(r -> new String[] { r.day(), r.task(), r.severity(), r.status(),
                    r.opened(), r.resolved() }).toList(), d.problems().stream().map(ProblemLine::text).toList(),
                    "Aralıkta sorun yok.");
            return c.finish();
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Ortak çizim
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    private static void cover(PdfCanvas c, String title, String sub, String meta) throws IOException {
        float top = c.y;
        c.rect(0, top - 64, PAGE.getWidth(), 64 + MARGIN, new float[] { 15 / 255f, 23 / 255f, 42 / 255f });
        c.text(c.bold, 16f, MARGIN, top - 14, c.clip(title, CONTENT_W, c.bold, 16f), WHITE);
        c.text(c.regular, 10f, MARGIN, top - 32, c.clip(sub, CONTENT_W, c.regular, 10f),
                new float[] { 203 / 255f, 213 / 255f, 225 / 255f });
        c.text(c.regular, 7.5f, MARGIN, top - 48, c.clip(meta, CONTENT_W, c.regular, 7.5f),
                new float[] { 148 / 255f, 163 / 255f, 184 / 255f });
        c.y = top - 84;
    }

    private static void section(PdfCanvas c, String title) throws IOException {
        c.ensureSpace(40);
        c.y -= 6;
        c.text(c.bold, 11.5f, MARGIN, c.y, title, INK);
        c.y -= 6;
        c.line(MARGIN, c.y, MARGIN + CONTENT_W, RULE);
        c.y -= 14;
    }

    private static void kv(PdfCanvas c, String k, String v) throws IOException {
        List<String> lines = c.wrapCell(v == null ? "—" : v, CONTENT_W - 170, c.regular, 9f, 4);
        if (lines.isEmpty()) lines = List.of("—");
        c.ensureSpace(12f * lines.size() + 2);
        c.text(c.regular, 9f, MARGIN, c.y, k, LABEL);
        for (String l : lines) {
            c.text(c.bold, 9f, MARGIN + 170, c.y, l, INK);
            c.y -= 12;
        }
    }

    private static void para(PdfCanvas c, String s) throws IOException {
        if (s == null || s.isBlank()) return;
        for (String l : c.wrap(s, CONTENT_W, c.regular, 8.5f, 12)) {
            c.ensureSpace(12);
            c.text(c.regular, 8.5f, MARGIN, c.y, l, LABEL);
            c.y -= 11;
        }
        c.y -= 4;
    }

    private static void taskTable(PdfCanvas c, List<TaskStat> rows, String valueLabel, boolean unreadable) throws IOException {
        if (unreadable) {
            para(c, "Görev sayıları okunamadı.");
            return;
        }
        float[] w = { CONTENT_W - 180, 90, 90 };
        String[] h = { "Görev", valueLabel, "Toplam" };
        table(c, w, h, rows.stream().map(r -> new String[] {
                r.section() == null || r.section().isBlank() ? r.title() : r.title() + " (" + r.section() + ")",
                String.valueOf(r.value()), String.valueOf(r.occurrences()) }).toList(), "Kayıt yok.");
    }

    /** Ayrıntısız basit tablo (aylık rapor). */
    static int table(PdfCanvas c, float[] w, String[] header, List<String[]> rows, String empty) throws IOException {
        return table(c, w, header, rows, null, empty);
    }

    /**
     * Tablo: hücreler kelime sınırında sarılır (≤ {@link #CELL_MAX_LINES} satır), sayfa taşarsa başlık yeniden çizilir.
     * {@code details} verilirse her satırın boş olmayan ayrıntısı satırın ALTINA tam genişlikte, satır satır (sayfa aşarak) basılır — ayrıntı dar sütunda
     * kesilmez. Sığmayıp "…" ile kesilen hücre sayılır; varsa tablonun altına "N hücre kısaltıldı" notu düşülür
     * (sessiz kesme yok; 2026-12-11 inceleme #1). Kesilen hücre sayısını döndürür.
     */
    static int table(PdfCanvas c, float[] w, String[] header, List<String[]> rows, List<String> details, String empty)
            throws IOException {
        if (rows.isEmpty()) {
            para(c, empty);
            return 0;
        }
        float size = 7.5f;
        float lh = 9.5f;
        int truncated = 0;
        header(c, w, header);
        int i = 0;
        for (int ri = 0; ri < rows.size(); ri++) {
            String[] r = rows.get(ri);
            int lines = 1;
            @SuppressWarnings("unchecked")
            List<String>[] cells = new List[w.length];
            for (int k = 0; k < w.length; k++) {
                PdfCanvas.Wrapped wr = c.wrapCellChecked(k < r.length && r[k] != null ? r[k] : "", w[k] - 6, c.regular, size,
                        CELL_MAX_LINES);
                if (wr.truncated()) truncated++;
                cells[k] = wr.lines();
                lines = Math.max(lines, cells[k].size());
            }
            String det = details == null || ri >= details.size() ? null : details.get(ri);
            List<String> detLines = List.of();
            if (det != null && !det.isBlank()) {
                PdfCanvas.Wrapped wd = c.wrapCellChecked(det, CONTENT_W - 18, c.regular, size, DETAIL_MAX_LINES);
                if (wd.truncated()) truncated++;
                detLines = wd.lines();
            }
            float rh = lines * lh + 4;
            // Satır + ayrıntının ilk satırı aynı sayfada başlar (ayrıntı satırdan kopmaz).
            float first = detLines.isEmpty() ? 0 : lh;
            if (c.y - rh - first < BOTTOM) {
                c.newPage();
                header(c, w, header);
            }
            boolean zebra = i++ % 2 == 1;
            if (zebra) c.rect(MARGIN, c.y - rh + lh - 2, CONTENT_W, rh, ZEBRA);
            float x = MARGIN;
            for (int k = 0; k < w.length; k++) {
                float yy = c.y;
                for (String l : cells[k]) {
                    c.text(c.regular, size, x + 3, yy, l, INK);
                    yy -= lh;
                }
                x += w[k];
            }
            c.y -= rh;
            for (String l : detLines) {
                if (c.y - lh < BOTTOM) {
                    c.newPage();
                    header(c, w, header);
                }
                c.text(c.regular, size, MARGIN + 15, c.y, l, LABEL);
                c.y -= lh;
            }
            if (!detLines.isEmpty()) c.y -= 3;
        }
        c.y -= 6;
        if (truncated > 0) {
            para(c, truncated + " hücre sütuna sığmadığı için kısaltıldı (\"…\"); tam metin Site Monitor'deki kayıtta.");
        }
        return truncated;
    }

    private static void header(PdfCanvas c, float[] w, String[] h) throws IOException {
        c.ensureSpace(30);
        c.rect(MARGIN, c.y - 4, CONTENT_W, 14, RULE);
        float x = MARGIN;
        for (int k = 0; k < w.length; k++) {
            c.text(c.bold, 7.5f, x + 3, c.y, c.clip(h[k], w[k] - 6, c.bold, 7.5f), INK);
            x += w[k];
        }
        c.y -= 14;
    }

    private static String pct(Double p) {
        return p == null ? "—" : String.format(java.util.Locale.ROOT, "%%%.1f", p).replace('.', ',');
    }

    private static String num(Integer n) {
        return n == null ? "okunamadı" : String.valueOf(n);
    }
}
