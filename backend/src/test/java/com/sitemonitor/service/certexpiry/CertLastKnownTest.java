package com.sitemonitor.service.certexpiry;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** S1 madde 1 — "son bilinen bitiş" kural kaynağı: başarılı okuma, gün hesabı (negatif korunur), ayrıştırma sınırları. */
class CertLastKnownTest {

    private static final Instant NOW = Instant.parse("2026-12-03T09:00:00Z");

    private static Map<String, Object> result(String status, String notAfter) {
        Map<String, Object> m = new HashMap<>();
        m.put("status", status);
        m.put("not_after", notAfter);
        return m;
    }

    @Test
    @DisplayName("başarılı okuma: hata değil ve bitiş var; hata / boş bitiş / null değil")
    void isOkRead() {
        assertThat(CertLastKnown.isOkRead(result("valid", "2027-01-01T00:00:00"))).isTrue();
        assertThat(CertLastKnown.isOkRead(result("warning", "2027-01-01T00:00:00"))).isTrue();
        assertThat(CertLastKnown.isOkRead(result(null, "2027-01-01T00:00:00"))).isTrue();
        assertThat(CertLastKnown.isOkRead(result("error", "2027-01-01T00:00:00"))).isFalse();
        assertThat(CertLastKnown.isOkRead(result("valid", null))).isFalse();
        assertThat(CertLastKnown.isOkRead(result("valid", "  "))).isFalse();
        assertThat(CertLastKnown.isOkRead(null)).isFalse();
        Map<String, Object> notString = new HashMap<>();
        notString.put("status", "valid");
        notString.put("not_after", 12345L);
        assertThat(CertLastKnown.isOkRead(notString)).isFalse();
    }

    @Test
    @DisplayName("kalan gün: checker kuralı (floorDiv), dolmuşta negatif, bugün 0")
    void daysUntil() {
        assertThat(CertLastKnown.daysUntil("2026-12-15T09:00:00", NOW)).isEqualTo(12);
        assertThat(CertLastKnown.daysUntil("2026-12-15T08:59:59", NOW)).isEqualTo(11);
        assertThat(CertLastKnown.daysUntil("2026-12-03T20:00:00", NOW)).isZero();
        assertThat(CertLastKnown.daysUntil("2026-12-02T09:00:00", NOW)).isEqualTo(-1);
        assertThat(CertLastKnown.daysUntil("2026-12-01T09:00:01", NOW)).isEqualTo(-2);
        // ISO anı biçimi de okunur
        assertThat(CertLastKnown.daysUntil("2026-12-15T09:00:00Z", NOW)).isEqualTo(12);
    }

    @Test
    @DisplayName("çözülemeyen / aşırı uzun / boş değer null (asla 0 değil)")
    void unreadableIsNull() {
        assertThat(CertLastKnown.daysUntil(null, NOW)).isNull();
        assertThat(CertLastKnown.daysUntil("", NOW)).isNull();
        assertThat(CertLastKnown.daysUntil("not-a-date", NOW)).isNull();
        assertThat(CertLastKnown.daysUntil("2026-12-15T09:00:00".repeat(3), NOW)).isNull();
        assertThat(CertLastKnown.daysUntil("2026-12-15T09:00:00", null)).isNull();
        assertThat(CertLastKnown.parse("x".repeat(41))).isNull();
    }
}
