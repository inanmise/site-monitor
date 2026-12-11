package com.sitemonitor.service.report;

import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter.AuditData;
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter.DayLine;
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter.ProblemLine;
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter.TrailRow;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Denetim izi PDF'i (2026-12-11 inceleme #1, #6): notlar / nedenler dar sütuna sıkıştırılıp sessizce kesilmez — satırın altına
 * tam genişlikte, gerekirse sayfa aşarak EKSİKSİZ basılır; gün olayları ayrı bölümdür; sütuna sığmayan hücre kısaltıldığında
 * bu söylenir.
 */
class OnCallRoutineReportPdfWriterTest {

    static String text(byte[] pdf) throws Exception {
        try (PDDocument d = Loader.loadPDF(pdf, "", null, null, IOUtils.createMemoryOnlyStreamCache())) {
            return new PDFTextStripper().getText(d).replaceAll("\s+", " ");
        }
    }

    /** Ayrı ayrı bulunabilen 600 sözcük (~6 000 karakter): ilki BASLANGIC, sonuncusu BITISZZ. */
    static String longNote() {
        StringBuilder sb = new StringBuilder("BASLANGIC");
        for (int i = 1; i < 599; i++) sb.append(" kelime").append(i);
        return sb.append(" BITISZZ").toString();
    }

    @Test
    @DisplayName("uzun not tam basılır: ilk ve son sözcük PDF'te, 'kısaltıldı' notu yok")
    void longDetailPrintedInFull() throws Exception {
        String note = longNote();
        List<TrailRow> rows = List.of(new TrailRow("23.11", "Gün", "Yedekleme denetimi", "Yapıldı", "Kişi A", "09:10",
                "Not: " + note));
        List<ProblemLine> probs = List.of(new ProblemLine("23.11", "Yedekleme", "Yüksek", "Açık", "Kişi A", "—",
                "Sorun notu SORUNBAS " + note.replace("BITISZZ", "SORUNSON")));
        byte[] pdf = OnCallRoutineReportPdfWriter.auditTrail(new AuditData("ORA-20261126-ABCDEF12", "Takım", "23.11 – 26.11",
                "Kişi A", "26.11.2026 09:30", "ab".repeat(32), rows, probs, List.of()));
        String s = text(pdf);
        assertThat(s).contains("BASLANGIC").contains("BITISZZ").contains("kelime598");
        assertThat(s).contains("SORUNBAS").contains("SORUNSON");
        assertThat(s).doesNotContain("sütuna sığmadığı");
    }

    @Test
    @DisplayName("gün olayları kendi bölümünde; sütuna sığmayan hücre kısaltılınca söylenir")
    void dayEventsAndTruncatedCellNote() throws Exception {
        List<DayLine> days = List.of(
                new DayLine("23.11", "Gün eksiklerle tamamlandı (geç)", "Kişi A", "24.11 08:00", "Zorunlu 5, yapılan 3. NEDENBURADA"),
                new DayLine("24.11", "Nöbet devralındı", "Kişi B", "24.11 09:00", "Devralan: Kişi B"));
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 400; i++) huge.append("Uzunbaşlık").append(i).append(' ');
        List<TrailRow> rows = new ArrayList<>();
        rows.add(new TrailRow("23.11", "Gün", huge.toString(), "Yapıldı", "Kişi A", "09:10", null));
        byte[] pdf = OnCallRoutineReportPdfWriter.auditTrail(new AuditData("ORA-20261126-ABCDEF12", "Takım", "23.11 – 26.11",
                "Kişi A", "26.11.2026 09:30", "ab".repeat(32), rows, List.of(), days));
        String s = text(pdf);
        assertThat(s).contains("Gün olayları").contains("Gün eksiklerle tamamlandı (geç)").contains("NEDENBURADA")
                .contains("Nöbet devralındı");
        assertThat(s).contains("sütuna sığmadığı için kısaltıldı");
    }
}
