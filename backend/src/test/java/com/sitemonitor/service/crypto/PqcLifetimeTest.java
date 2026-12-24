package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kuantum paket K-C: sertifika ömrü hazırlığı ({@link PqcLifetime}) — CA/B Forum SC-081 süreleri (200 / 100 / 47 gün,
 * BR'ye göre başlangıç ve bitiş DAHİL), kovalar, yıllık yenileme yükü ve "elle yenileniyor olabilir" tahmini.
 */
class PqcLifetimeTest {

    private static Object[] g(String fp, String firstSeen, String notAfter) {
        return new Object[]{fp, firstSeen, notAfter};
    }

    @Test
    @DisplayName("sınırlar: tam 200 gün (dahil) uyar, bir saniye fazlası uymaz; kovalar 47 / 100 / 200 / 398")
    void regimeBoundaries() {
        // 200 gün tam: notAfter − notBefore + 1 sn = 200 × 86400
        PqcLifetime.Cert exact = PqcLifetime.of("2026-01-01T00:00:00Z", "2026-07-19T23:59:59Z", null, true);
        assertThat(exact.validitySeconds()).isEqualTo(200L * 86_400L);
        assertThat(exact.fits()).containsEntry("r200", true).containsEntry("r100", false).containsEntry("r47", false);
        assertThat(exact.bucket()).isEqualTo("le_200");

        PqcLifetime.Cert over = PqcLifetime.of("2026-01-01T00:00:00Z", "2026-07-20T00:00:00Z", null, true);
        assertThat(over.fits()).containsEntry("r200", false);
        assertThat(over.bucket()).isEqualTo("le_398");
        assertThat(over.validityDays()).isEqualTo(201);

        assertThat(PqcLifetime.bucketOf(47L * 86_400L)).isEqualTo("le_47");
        assertThat(PqcLifetime.bucketOf(47L * 86_400L + 1)).isEqualTo("le_100");
        assertThat(PqcLifetime.bucketOf(100L * 86_400L)).isEqualTo("le_100");
        assertThat(PqcLifetime.bucketOf(398L * 86_400L)).isEqualTo("le_398");
        assertThat(PqcLifetime.bucketOf(398L * 86_400L + 1)).isEqualTo("over_398");
    }

    @Test
    @DisplayName("okunamayan / ters tarih → bilinmiyor (oranlar null, asla 0)")
    void unknownValidity() {
        PqcLifetime.Cert u = PqcLifetime.of(null, "2026-07-20T00:00:00Z", null, true);
        assertThat(u.known()).isFalse();
        assertThat(u.fits()).containsEntry("r47", null);
        assertThat(u.currentRate()).isNull();
        assertThat(u.rates()).containsEntry("r47", null);
        assertThat(PqcLifetime.of("2026-08-01T00:00:00Z", "2026-07-01T00:00:00Z", null, true).known()).isFalse();
    }

    @Test
    @DisplayName("yük: geçmişten tempo (yenileme aralıklarının ortancası) varsa o, yoksa geçerlilik süresi; kural en az ceil(365/L)")
    void workload() {
        // 365 günlük sertifika, geçmiş yok → tempo = geçerlilik, bugün 1/yıl; 200 günde 2, 100 günde 4, 47 günde 8
        PqcLifetime.Cert year = PqcLifetime.of("2026-01-01T00:00:00Z", "2026-12-31T23:59:59Z", null, true);
        assertThat(year.cadenceSource()).isEqualTo(PqcLifetime.C_VALIDITY);
        assertThat(year.currentRate()).isEqualTo(1.0);
        assertThat(year.rates()).containsEntry("r200", 2.0).containsEntry("r100", 4.0).containsEntry("r47", 8.0);

        // 90 günlük ve 60 günde bir yenilenen (otomatik) → tempo geçmişten 60 gün; bugün ~6/yıl; 47 günde 8
        List<Object[]> auto = List.of(
                g("A", "2026-01-01T00:00:00", "2026-04-01T00:00:00"),
                g("B", "2026-03-02T00:00:00", "2026-05-31T00:00:00"),
                g("C", "2026-05-01T00:00:00", "2026-07-30T00:00:00"),
                g("D", "2026-06-30T00:00:00", "2026-09-28T00:00:00"));
        PqcLifetime.Cert le = PqcLifetime.of("2026-06-30T00:00:00Z", "2026-09-27T23:59:59Z", auto, true);
        assertThat(le.cadenceSource()).isEqualTo(PqcLifetime.C_HISTORY);
        assertThat(le.cadenceDays()).isEqualTo(60.0);
        assertThat(PqcLifetime.round1(le.currentRate())).isEqualTo(6.1);
        assertThat(le.rates().get("r100")).isEqualTo(le.currentRate());   // bugünkü tempo zaten sınırdan sık
        assertThat(le.rates().get("r47")).isEqualTo(8.0);
        assertThat(le.manualReasons()).isEmpty();
    }

    @Test
    @DisplayName("elle tahmini: uzun geçerlilik / düzensiz aralık / geçmişte hiç yenileme yok — okunamayan geçmişte iki geçmiş nedeni iddia edilmez")
    void manualHeuristic() {
        // uzun geçerlilik (>200 gün) tek başına yeter; alan bir geçerlilik süresinden uzun gözlendi → "yenileme yok" da
        PqcLifetime.Cert lng = PqcLifetime.of("2026-01-01T00:00:00Z", "2026-12-31T23:59:59Z",
                List.<Object[]>of(g("A", "2026-06-01T00:00:00", "2026-12-31T23:59:59")), true,
                Instant.parse("2027-06-02T00:00:00Z"), 490);
        assertThat(lng.manualReasons()).containsExactly(PqcLifetime.M_LONG_VALIDITY, PqcLifetime.M_NO_HISTORY);
        // gözlem anı verilmeden (4 bağımsız değişkenli biçim) "yenileme yok" iddia edilmez
        assertThat(PqcLifetime.of("2026-01-01T00:00:00Z", "2026-12-31T23:59:59Z",
                List.<Object[]>of(g("A", "2026-06-01T00:00:00", "2026-12-31T23:59:59")), true).manualReasons())
                .containsExactly(PqcLifetime.M_LONG_VALIDITY);

        // düzensiz: aralıklar 30, 90 gün (fark 60 > max(14, 0,25 × 60))
        List<Object[]> irregular = List.of(
                g("A", "2026-01-01T00:00:00", "2026-03-01T00:00:00"),
                g("B", "2026-01-31T00:00:00", "2026-04-01T00:00:00"),
                g("C", "2026-03-02T00:00:00", "2026-06-01T00:00:00"),
                g("D", "2026-05-31T00:00:00", "2026-08-29T00:00:00"));
        PqcLifetime.Cert irr = PqcLifetime.of("2026-05-31T00:00:00Z", "2026-08-28T23:59:59Z", irregular, true);
        assertThat(irr.manualReasons()).containsExactly(PqcLifetime.M_IRREGULAR);

        // düzenli: aralıklar 60, 61 gün → değil
        List<Object[]> regular = List.of(
                g("A", "2026-01-01T00:00:00", "2026-03-15T00:00:00"),
                g("B", "2026-03-02T00:00:00", "2026-05-15T00:00:00"),
                g("C", "2026-05-01T00:00:00", "2026-07-15T00:00:00"),
                g("D", "2026-07-01T00:00:00", "2026-09-15T00:00:00"));
        assertThat(PqcLifetime.of("2026-07-01T00:00:00Z", "2026-09-14T23:59:59Z", regular, true).manualReasons()).isEmpty();

        // geçmiş okunamadı → yalnız uzun geçerlilik söylenebilir
        PqcLifetime.Cert unread = PqcLifetime.of("2026-01-01T00:00:00Z", "2026-12-31T23:59:59Z", irregular, false);
        assertThat(unread.manualReasons()).containsExactly(PqcLifetime.M_LONG_VALIDITY);
        assertThat(unread.cadenceSource()).isEqualTo(PqcLifetime.C_VALIDITY);

        // alan geçmişte hiç görülmedi (grup yok) → "yenileme yok" iddia edilmez
        assertThat(PqcLifetime.of("2026-05-01T00:00:00Z", "2026-07-29T23:59:59Z", null, true).manualReasons()).isEmpty();
    }

    @Test
    @DisplayName("'yenileme yok' yalnız alan bir geçerlilik süresi kadar gözlendiyse: yeni eklenmiş alan ve saklama < geçerlilik → bilinmiyor")
    void noHistoryNeedsObservationAsLongAsValidity() {
        // 90 günlük sertifika, alan 10 gün önce eklendi (tek grup, yenileme yok) → henüz beklenmezdi
        List<Object[]> fresh = List.<Object[]>of(g("A", "2026-12-14T00:00:00", "2027-03-13T23:59:59"));
        PqcLifetime.Cert newDomain = PqcLifetime.of("2026-12-14T00:00:00Z", "2027-03-13T23:59:59Z", fresh, true,
                Instant.parse("2026-12-24T00:00:00Z"), 180);
        assertThat(newDomain.manualReasons()).isEmpty();

        // 365 günlük sertifika, alan 2 yıldır izleniyor ama geçmiş yalnız 180 gün saklanıyor → gözlenen 180 < 365
        List<Object[]> old = List.<Object[]>of(g("A", "2026-06-27T00:00:00", "2027-06-01T00:00:00"));
        PqcLifetime.Cert shortRetention = PqcLifetime.of("2026-06-01T00:00:00Z", "2027-05-31T23:59:59Z", old, true,
                Instant.parse("2026-12-24T00:00:00Z"), 180);
        assertThat(shortRetention.manualReasons()).containsExactly(PqcLifetime.M_LONG_VALIDITY);

        // 90 günlük sertifika, alan 120 gündür aynı parmak iziyle görülüyor (pencere 180) → gözlenen ≥ geçerlilik
        List<Object[]> stale = List.<Object[]>of(g("A", "2026-08-26T00:00:00", "2026-11-24T23:59:59"));
        PqcLifetime.Cert noRenewal = PqcLifetime.of("2026-08-26T00:00:00Z", "2026-11-24T23:59:59Z", stale, true,
                Instant.parse("2026-12-24T00:00:00Z"), 180);
        assertThat(noRenewal.manualReasons()).containsExactly(PqcLifetime.M_NO_HISTORY);

        // gözlenen süre hesap kuralı: pencereyle sınırlı, gelecekteki ilk görülme 0
        List<PqcRenewalHistory.Group> gs = List.of(new PqcRenewalHistory.Group("A",
                Instant.parse("2026-01-01T00:00:00Z"), null, false));
        assertThat(PqcLifetime.observedSeconds(gs, Instant.parse("2026-12-24T00:00:00Z"), 180))
                .isEqualTo(180L * PqcLifetime.DAY);
        assertThat(PqcLifetime.observedSeconds(gs, Instant.parse("2025-12-01T00:00:00Z"), 180)).isZero();
        assertThat(PqcLifetime.observedSeconds(gs, null, 180)).isNull();
        assertThat(PqcLifetime.observedSeconds(List.of(), Instant.parse("2026-12-24T00:00:00Z"), 180)).isNull();
    }

    @Test
    @DisplayName("ortanca ve listeler: çift sayıda aralıkta iki ortanın ortalaması; sıralar kalıcı")
    void medianAndLists() {
        assertThat(PqcLifetime.median(List.of(10.0, 30.0, 20.0, 40.0))).isEqualTo(25.0);
        assertThat(PqcLifetime.median(List.of())).isNull();
        assertThat(PqcLifetime.REGIMES).extracting(PqcLifetime.Regime::key).containsExactly("r200", "r100", "r47");
        assertThat(PqcLifetime.REGIMES).extracting(r -> r.from().toString())
                .containsExactly("2026-03-15", "2027-03-15", "2029-03-15");
        assertThat(PqcLifetime.MANUAL_REASONS).containsExactly("LONG_VALIDITY", "IRREGULAR", "NO_HISTORY");
        assertThat(PqcLifetime.BUCKETS).containsExactly("le_47", "le_100", "le_200", "le_398", "over_398");
    }
}
