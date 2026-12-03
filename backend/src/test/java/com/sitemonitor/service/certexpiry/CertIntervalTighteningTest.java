package com.sitemonitor.service.certexpiry;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** S1 madde 2 — sıklaştırma kuralının doğruluk tablosu (öncelik, eşik sınırı, plan penceresi, taban, İstanbul günü). */
class CertIntervalTighteningTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 3);

    private static String reason(String status, Integer days, int warn, boolean alarm, String plan) {
        return CertIntervalTightening.reason(status, days, warn, alarm, plan, TODAY);
    }

    @Test
    @DisplayName("öncelik: hata → açık alarm → süre → plan; hiçbiri yoksa null")
    void priority() {
        assertThat(reason("error", null, 30, true, "2026-12-03")).isEqualTo("error");
        assertThat(reason("valid", 5, 30, true, "2026-12-03")).isEqualTo("alert");
        assertThat(reason("warning", 5, 30, false, "2026-12-03")).isEqualTo("expiry");
        assertThat(reason("valid", 200, 30, false, "2026-12-03")).isEqualTo("plan");
        assertThat(reason("valid", 200, 30, false, null)).isNull();
        assertThat(reason(null, null, 30, false, null)).isNull();
    }

    @Test
    @DisplayName("süre: tier uyarı eşiğinde dahil, bir gün üstünde değil; dolmuş (negatif) dahil")
    void expiryBoundary() {
        assertThat(reason("warning", 30, 30, false, null)).isEqualTo("expiry");
        assertThat(reason("valid", 31, 30, false, null)).isNull();
        assertThat(reason("valid", 45, 45, false, null)).isEqualTo("expiry");
        assertThat(reason("expired", -3, 30, false, null)).isEqualTo("expiry");
    }

    @Test
    @DisplayName("plan penceresi: ±1 İstanbul günü; 2 gün uzak, bozuk tarih ve boş değer hayır")
    void planWindow() {
        assertThat(CertIntervalTightening.nearPlan("2026-12-02", TODAY)).isTrue();
        assertThat(CertIntervalTightening.nearPlan("2026-12-04", TODAY)).isTrue();
        assertThat(CertIntervalTightening.nearPlan("2026-12-03T10:00:00", TODAY)).isTrue();
        assertThat(CertIntervalTightening.nearPlan("2026-12-05", TODAY)).isFalse();
        assertThat(CertIntervalTightening.nearPlan("2026-11-30", TODAY)).isFalse();
        assertThat(CertIntervalTightening.nearPlan("2026-02-31", TODAY)).isFalse();
        assertThat(CertIntervalTightening.nearPlan("bad", TODAY)).isFalse();
        assertThat(CertIntervalTightening.nearPlan(null, TODAY)).isFalse();
        assertThat(CertIntervalTightening.nearPlan("2026-12-03", null)).isFalse();
    }

    @Test
    @DisplayName("taban: son kontrolden 55 dk geçmeden yeniden alınmaz; bilinmeyen son kontrol taban dışı")
    void floor() {
        Instant now = Instant.parse("2026-12-03T10:00:00Z");
        assertThat(CertIntervalTightening.FLOOR).isEqualTo(Duration.ofMinutes(55));
        assertThat(CertIntervalTightening.pastFloor(now.minus(Duration.ofMinutes(54)), now)).isFalse();
        assertThat(CertIntervalTightening.pastFloor(now.minus(Duration.ofMinutes(55)), now)).isTrue();
        assertThat(CertIntervalTightening.pastFloor(now.minus(Duration.ofHours(3)), now)).isTrue();
        assertThat(CertIntervalTightening.pastFloor(null, now)).isTrue();
    }

    @Test
    @DisplayName("bugün İstanbul gününe göre: UTC 21:30 ertesi gündür")
    void todayIsIstanbul() {
        assertThat(CertIntervalTightening.today(Instant.parse("2026-12-03T21:30:00Z"))).isEqualTo(LocalDate.of(2026, 12, 4));
        assertThat(CertIntervalTightening.today(Instant.parse("2026-12-03T20:59:59Z"))).isEqualTo(LocalDate.of(2026, 12, 3));
    }
}
