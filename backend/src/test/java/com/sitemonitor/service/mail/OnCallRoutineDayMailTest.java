package com.sitemonitor.service.mail;

import com.sitemonitor.service.PushText;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Nöbet rutini vardiya / gün bildirim metinleri (N-C, 2026-12-24): push, kanal özeti, yönetici e-postası. */
class OnCallRoutineDayMailTest {

    static final LocalDate DAY = LocalDate.of(2026, 12, 24);

    @Test
    @DisplayName("vardiya push metni: TR / EN tekil-çoğul, saatsiz biçim, ISO-8859-9 güvenli, sınıra sığar")
    void pushShift() {
        assertThat(OnCallRoutineDayMail.pushShift("Ödeme Ekibi", "08:00", "16:00", 3, false, 200))
                .isEqualTo("Ödeme Ekibi - 08:00-16:00 vardiyasında 3 görev bekliyor");
        assertThat(OnCallRoutineDayMail.pushShift("Payments", "08:00", "16:00", 1, true, 200))
                .isEqualTo("Payments - 1 task of the 08:00-16:00 shift is open");
        assertThat(OnCallRoutineDayMail.pushShift("Payments", null, null, 2, true, 200))
                .isEqualTo("Payments - 2 tasks of your shift are open");
        String longTeam = "Dijital Kanallar ve Ödeme Sistemleri Uygulama Geliştirme Müdürlüğü Takımı";
        String fitted = OnCallRoutineDayMail.pushShift(longTeam, "08:00", "16:00", 3, false, 80);
        assertThat(fitted.length()).isLessThanOrEqualTo(80);
        assertThat(fitted).contains("3 görev bekliyor");
        assertThat(PushText.pushSafe(fitted)).isEqualTo(fitted);
    }

    @Test
    @DisplayName("kanal özeti: sayılar, atlanan yalnız > 0, okunamayan sorun sayısı yazılmaz, bağlantı yalnız taban adresle")
    void summaryText() {
        var full = new OnCallRoutineDayMail.Summary("Ödeme Ekibi", 7L, DAY, "COMPLETED_PARTIAL", 10, 8, 2, 1,
                "https://sm.example.com/");
        String t = OnCallRoutineDayMail.summaryText(full);
        assertThat(t).startsWith("Ödeme Ekibi · 24.12.2026: 8/10 görev tamamlandı, 2 atlandı, 1 açık sorun.");
        assertThat(t).contains("https://sm.example.com/?tab=oncallroutines&or_team=7&or_day=2026-12-24");
        var plain = new OnCallRoutineDayMail.Summary("Ödeme Ekibi", 7L, DAY, "COMPLETED", 10, 10, 0, null, null);
        String p = OnCallRoutineDayMail.summaryText(plain);
        assertThat(p).doesNotContain("atlandı").doesNotContain("açık sorun").doesNotContain("Aç:");
        assertThat(OnCallRoutineDayMail.summaryLevel("COMPLETED")).isEqualTo("INFO");
        assertThat(OnCallRoutineDayMail.summaryLevel("INCOMPLETE")).isEqualTo("WARNING");
        assertThat(OnCallRoutineDayMail.summarySubject("Ödeme Ekibi", DAY)).contains("Ödeme Ekibi").contains("24.12.2026");
    }

    @Test
    @DisplayName("yönetici e-postası: vardiya sütunu yalnız vardiyalı şablonda, '+N daha', lider rolü, HTML ve metin aynı bilgiler")
    void managerMail() {
        var missed = List.of(
                new OnCallRoutineDayMail.Missed("Sabah", "Yedek kontrolü", "Sabah vardiyası", "Ayşe Yılmaz (Bankacılık / Uzman)"),
                new OnCallRoutineDayMail.Missed("Akşam", "Log temizliği", null, null));
        var in = new OnCallRoutineDayMail.Manager("Ödeme Ekibi", 7L, DAY, "INCOMPLETE", 10, 6, 1, 5, "Mehmet Demir", missed,
                true, true, "https://sm.example.com");
        MailDoc.Mail m = OnCallRoutineDayMail.manager(in, false);
        assertThat(m.html()).contains("Yedek kontrolü").contains("Sabah vardiyası").contains("Bütün gün").contains("atanmamış")
                .contains("+3 daha").contains("lideri").contains("or_day=2026-12-24");
        assertThat(m.text()).contains("Yedek kontrolü").contains("Sabah vardiyası");
        var noShifts = new OnCallRoutineDayMail.Manager("Payments", 7L, DAY, "MISSED", 4, 0, 0, 4, null, missed.subList(1, 2),
                false, false, null);
        MailDoc.Mail en = OnCallRoutineDayMail.manager(noShifts, true);
        assertThat(en.html()).doesNotContain(">Shift<").contains("not assigned").contains("the manager")
                .doesNotContain("Open the day");
        assertThat(OnCallRoutineDayMail.managerSubject("Payments", DAY, true))
                .isEqualTo("[Site Monitor] On-call routine not completed: Payments · 24 Dec 2026");
    }
}
