package com.sitemonitor.service;

import com.sitemonitor.service.mail.MailKit;
import com.sitemonitor.service.mail.WeeklyAvailabilityMail;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Haftalık erişilebilirlik postasının "İzlemeler" bölümü (R2, 2026-12-10): ayar kapalıyken (bölüm null) posta BİREBİR
 * eskisi; açıkken takımın bağımsız izlemeleri en kötü ilk, tür kırılımı ve geçen haftayla fark; envanteri olmayan takımın
 * postası izlemelerden yazılır.
 */
class WeeklyMonitorsMailTest {

    private static final String BASE = "https://sitemonitor.example.com";

    static WeeklyMonitorsCollector.Weekly sample() {
        List<WeeklyMonitorsCollector.Ref> refs = List.of(
                new WeeklyMonitorsCollector.Ref(1L, "http", "Ödeme API — " + EmailSamples.LONG_HOST),
                new WeeklyMonitorsCollector.Ref(2L, "ping", "Veri merkezi geçidi"),
                new WeeklyMonitorsCollector.Ref(3L, "http", "Kampanya sayfası"),
                new WeeklyMonitorsCollector.Ref(4L, "dbquery", "Bekleyen siparişler"));      // ölçüm yok
        Map<String, long[]> sums = Map.of(
                "HTTP|1", new long[]{ 1000, 970, 1000, 999 },
                "PING|2", new long[]{ 2000, 2000, 2000, 1990 },
                "HTTP|3", new long[]{ 500, 499, 0, 0 });
        return WeeklyMonitorsCollector.summarize(refs, sums, true);
    }

    private static WeeklyAvailabilityMail.Input input(WeeklyAvailabilitySamples.Case c, WeeklyMonitorsCollector.Weekly m,
                                                       boolean legacy) {
        return legacy
                ? new WeeklyAvailabilityMail.Input("Takım A", WeeklyAvailabilitySamples.WEEK, c.rows(), c.summary(), c.att(),
                        c.ps(), c.dep(), c.weak(), c.dom(), c.insights(), BASE + "/", "28.09.2026 10:00")
                : new WeeklyAvailabilityMail.Input("Takım A", WeeklyAvailabilitySamples.WEEK, c.rows(), c.summary(), c.att(),
                        c.ps(), c.dep(), c.weak(), c.dom(), c.insights(), BASE + "/", "28.09.2026 10:00", m);
    }

    @Test
    @DisplayName("özet: en kötü ilk, ölçülmeyen en kötü listesinde yok, tür kırılımı, toplam ve geçen hafta")
    void summarize() {
        WeeklyMonitorsCollector.Weekly w = sample();
        assertThat(w.monitorCount()).isEqualTo(4);
        assertThat(w.measuredCount()).isEqualTo(3);
        assertThat(w.worst()).extracting(WeeklyMonitorsCollector.Row::id).containsExactly(1L, 3L, 2L);
        assertThat(w.worst().get(0).pct()).isEqualTo(97.0);
        assertThat(w.worst().get(0).failed()).isEqualTo(30);
        assertThat(w.worst().get(1).prevPct()).isNull();                       // geçen hafta ölçüm yok → bilinmiyor, 0 değil
        assertThat(w.types()).extracting(WeeklyMonitorsCollector.TypeRow::type).containsExactly("http", "ping", "dbquery");
        assertThat(w.types().get(2).pct()).isNull();
        assertThat(w.pct()).isNotNull().isLessThan(100.0);
        assertThat(w.maintenanceExcluded()).isTrue();
        assertThat(WeeklyMonitorsCollector.bucket("2026-09-20T21:00:00Z")).isEqualTo("2026-09-20T21");
    }

    @Test
    @DisplayName("ayar kapalı (bölüm null): posta eski imzayla BİREBİR aynı; açıkken İzlemeler bölümü eklenir")
    void offIsByteIdentical() {
        WeeklyAvailabilitySamples.Case c = WeeklyAvailabilitySamples.typical();
        var legacy = WeeklyAvailabilityMail.build(input(c, null, true));
        var off = WeeklyAvailabilityMail.build(input(c, null, false));
        assertThat(off.html()).isEqualTo(legacy.html());
        assertThat(off.text()).isEqualTo(legacy.text());
        var on = WeeklyAvailabilityMail.build(input(c, sample(), false));
        String t = MailKit.plainTextFor(on.html());
        assertThat(t).contains("İZLEMELER").contains("4 bağımsız izleme").contains("Ödeme API")
                .contains("Türlere göre");
        assertThat(on.html()).isNotEqualTo(legacy.html());
    }

    @Test
    @DisplayName("envanteri olmayan takım: karar izlemelerden; domain KPI'ları yok; ölçüm yoksa VERİ YOK (yeşil değil)")
    void monitorsOnly() {
        WeeklyAvailabilitySamples.Case c = WeeklyAvailabilitySamples.noData();
        WeeklyAvailabilitySamples.Case empty = new WeeklyAvailabilitySamples.Case("x", List.of(), WeeklyAvailabilitySamples.summary(List.of()), null, null, null,
                null, null, null);
        String t = MailKit.plainTextFor(WeeklyAvailabilityMail.build(input(empty, sample(), false)).html());
        assertThat(t).contains("izlemelerin").contains("bağımsız izlemelerinden hesaplandı").contains("İZLEMELER");
        assertThat(t).containsAnyOf("SAĞLIKLI", "DİKKAT", "KRİTİK");
        WeeklyMonitorsCollector.Weekly unmeasured = WeeklyMonitorsCollector.summarize(
                List.of(new WeeklyMonitorsCollector.Ref(9L, "http", "Ölçümsüz")), Map.of(), false);
        assertThat(unmeasured.pct()).isNull();
        String none = MailKit.plainTextFor(WeeklyAvailabilityMail.build(input(empty, unmeasured, false)).html());
        assertThat(none).contains("VERİ YOK").doesNotContain("SAĞLIKLI");
    }
}
