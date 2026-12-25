package com.sitemonitor.service.mail;

import com.sitemonitor.service.mydash.MydashSummary;
import com.sitemonitor.service.mydash.MydashSummary.AlertRow;
import com.sitemonitor.service.mydash.MydashSummary.AlertsData;
import com.sitemonitor.service.mydash.MydashSummary.Block;
import com.sitemonitor.service.mydash.MydashSummary.CertRow;
import com.sitemonitor.service.mydash.MydashSummary.CertsData;
import com.sitemonitor.service.mydash.MydashSummary.MonitorRow;
import com.sitemonitor.service.mydash.MydashSummary.MonitorsData;
import com.sitemonitor.service.mydash.MydashSummary.ViewLink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Sabah özeti e-postası (P-D, 2026-12-25): okunamayan blok sayı yazmaz, yetkisiz blok bunu söyler, TR / EN, abonelik bağlantısı. */
class MydashSummaryMailTest {

    private static final String BASE = "https://sm.example.com";
    private static final LocalDate DAY = LocalDate.of(2026, 12, 25);

    private static MydashSummary full() {
        return new MydashSummary("Sabah panosu", false,
                Block.ok(new AlertsData(7, 1, 2, 4, 5, List.of(
                        new AlertRow("http", "odeme.example.com", "CRITICAL", "2026-12-25T03:10:00", false)))),
                Block.ok(new MonitorsData(40, 2, 1, 0, 99.5, List.of(
                        new MonitorRow("http", "Mobil şube", "down", "Ödeme")), false)),
                Block.ok(new CertsData(12, 1, 2, 4, 0, List.of(new CertRow("eski.example.com", -2, "Ödeme")))),
                0, List.of(new ViewLink("http", "Kritik", BASE + "/?tab=http&stat=down")), 0);
    }

    @Test
    @DisplayName("Konu ve içerik: Türkçe — gün, kişi, bloklar, İstanbul saati, kayıtlı görünüm bağlantısı, abonelik bağlantısı")
    void turkish() {
        var m = MydashSummaryMail.build(new MydashSummaryMail.Info(full(), "Ayşe Yılmaz", DAY, BASE), false);
        assertThat(MydashSummaryMail.subject(DAY, false)).isEqualTo("[Site Monitor] Sabah özeti — 25.12.2026");
        assertThat(m.text()).contains("Günaydın, Ayşe Yılmaz", "AÇIK ALARMLAR", "odeme.example.com", "Kritik",
                "25.12 06:10", "İZLEME SAĞLIĞI", "Mobil şube", "%99,5", "SERTİFİKALAR", "2 gün önce doldu", "Kritik · HTTP",
                "Neden bu e-postayı aldınız?", "Aboneliği yönet / kapat: " + BASE + "/?tab=mydash&md_mail=1");
        assertThat(m.html()).contains("Açık alarmlar", "İzleme sağlığı", "Sertifikalar", "Neden bu e-postayı aldınız?");
        assertThat(m.html()).contains(BASE + "/?tab=http&amp;stat=down", BASE + "/?tab=mydash&amp;md_mail=1",
                "Aboneliği yönet / kapat");
    }

    @Test
    @DisplayName("İngilizce: aynı yapı, İngilizce metin")
    void english() {
        var m = MydashSummaryMail.build(new MydashSummaryMail.Info(full(), null, DAY, BASE), true);
        assertThat(MydashSummaryMail.subject(DAY, true)).isEqualTo("[Site Monitor] Morning summary — 25.12.2026");
        assertThat(m.text()).contains("Good morning", "OPEN ALARMS", "MONITOR HEALTH", "CERTIFICATES", "SAVED VIEWS",
                "Critical", "99.5%", "expired 2 days ago", "Why did you receive this e-mail?",
                "Manage the subscription / unsubscribe: " + BASE + "/?tab=mydash&md_mail=1");
        assertThat(m.text()).doesNotContain("Günaydın", "Açık alarm", "İ", "Neden bu e-postayı");
        assertThat(m.html()).contains("Open alarms", "Why did you receive this e-mail?").doesNotContain("Neden bu e-postayı");
    }

    @Test
    @DisplayName("Okunamayan blok 'okunamadı' der ve SAYI yazmaz; yetkisiz blok yetki yok der; seçilen pano yoksa not")
    void unreadableAndNoAccess() {
        MydashSummary s = new MydashSummary(null, true, Block.noAccess(), Block.unreadable(), null, 3, List.of(), 2);
        var m = MydashSummaryMail.build(new MydashSummaryMail.Info(s, "Ayşe", DAY, BASE), false);
        assertThat(m.text()).contains("Bu bölümü görme yetkiniz yok", "Okunamadı", "Ana pano kullanıldı",
                "3 kutunun e-posta karşılığı yok", "2 kayıtlı görünüm artık yok");
        assertThat(m.text()).doesNotContain("Etkin izleme", "Başarı oranı", "Çalışmayan ya da gecikmiş izleme yok");
        assertThat(MydashSummaryMail.preheader(s, false)).isEqualTo("Kişisel Panom özetiniz");
    }

    @Test
    @DisplayName("Kısmi izleme okuması 'kısmen okundu' der, 'sorun yok' demez; adres yoksa bağlantı yazılmaz")
    void partialAndNoBase() {
        MydashSummary s = new MydashSummary(null, false, null,
                Block.ok(new MonitorsData(10, 0, 0, 0, null, List.of(), true)), null, 0,
                List.of(new ViewLink("http", "Kritik", null)), 0);
        var m = MydashSummaryMail.build(new MydashSummaryMail.Info(s, "Ayşe", DAY, null), false);
        assertThat(m.text()).contains("Kısmen okundu", "bağlantı yazılamadı");
        assertThat(m.text()).doesNotContain("Çalışmayan ya da gecikmiş izleme yok", "md_mail");
        assertThat(m.html()).doesNotContain("href=\"null");
    }

    @Test
    @DisplayName("Yardımcılar: zaman damgası İstanbul'a, okunamaz damga '—', gün metni, yüzde biçimi")
    void helpers() {
        assertThat(MydashSummaryMail.stamp("2026-12-25T03:10:00")).isEqualTo("25.12 06:10");
        assertThat(MydashSummaryMail.stamp("2026-12-25T03:10:00Z")).isEqualTo("25.12 06:10");
        assertThat(MydashSummaryMail.stamp("bozuk")).isEqualTo("—");
        assertThat(MydashSummaryMail.stamp(null)).isEqualTo("—");
        assertThat(MydashSummaryMail.daysText(0, false)).isEqualTo("bugün bitiyor");
        assertThat(MydashSummaryMail.daysText(1, true)).isEqualTo("1 day");
        assertThat(MydashSummaryMail.daysText(-1, true)).isEqualTo("expired 1 day ago");
        assertThat(MydashSummaryMail.fmtPct(99.0, false)).isEqualTo("99");
        assertThat(MydashSummaryMail.fmtPct(99.9, false)).isEqualTo("99,9");
    }
}
