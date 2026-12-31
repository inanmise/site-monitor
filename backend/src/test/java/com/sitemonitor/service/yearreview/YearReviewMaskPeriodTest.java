package com.sitemonitor.service.yearreview;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Yıl Özeti (2026-12-31): kullanıcı adı maskeleme tablosu ve İstanbul yıl sınırı. Test verisi sahtedir.
 */
class YearReviewMaskPeriodTest {

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource(delimiter = '|', value = {
            "ab12cd|ab•••d",
            "abcd|ab•d",
            "abc|a••",
            "ab|a••",
            "a|a••",
            "abcdefghijklmnop|ab••••••p",
            "AB12CD|AB•••D"
    })
    @DisplayName("Maske: ilk 2 + son 1 görünür, arası • (en çok 6); 3 ve daha kısa adlar ilk harf + ••")
    void maskTable(String in, String out) {
        assertThat(YearReviewMask.mask(in)).isEqualTo(out);
    }

    @Test
    @DisplayName("Boş ya da null ad maskelenmiş yer tutucu döner, asla ham değer")
    void blankIsPlaceholder() {
        assertThat(YearReviewMask.mask(null)).isEqualTo("•••");
        assertThat(YearReviewMask.mask("  ")).isEqualTo("•••");
    }

    @Test
    @DisplayName("Türkçe harfler kod noktası olarak sayılır; maske adın ortasını hiçbir zaman göstermez")
    void codePoints() {
        String m = YearReviewMask.mask("çğışöü");
        assertThat(m).isEqualTo("çğ•••ü");
        assertThat(m).doesNotContain("ış");
    }

    @Test
    @DisplayName("İstanbul yıl sınırı: 2026 = UTC 2025-12-31T21:00:00 … 2026-12-31T21:00:00")
    void istanbulYearBounds() {
        YearReviewPeriod p = new YearReviewPeriod(2026);
        assertThat(p.fromUtc()).isEqualTo("2025-12-31T21:00:00");
        assertThat(p.toUtc()).isEqualTo("2026-12-31T21:00:00");
        assertThat(p.firstDay()).isEqualTo("2026-01-01");
        assertThat(p.lastDay()).isEqualTo("2026-12-31");
    }

    @Test
    @DisplayName("UTC metni İstanbul yerel saatine çevrilir; saat kovası (13 karakter) da okunur")
    void localTime() {
        assertThat(YearReviewPeriod.local("2025-12-31T21:30:00")).isEqualTo(LocalDateTime.of(2026, 1, 1, 0, 30));
        assertThat(YearReviewPeriod.local("2026-06-01T09")).isEqualTo(LocalDateTime.of(2026, 6, 1, 12, 0));
        assertThat(YearReviewPeriod.local("2026")).isNull();
        assertThat(YearReviewPeriod.local(null)).isNull();
        YearReviewPeriod p = new YearReviewPeriod(2026);
        assertThat(p.contains(YearReviewPeriod.local("2025-12-31T21:00:00"))).isTrue();
        assertThat(p.contains(YearReviewPeriod.local("2025-12-31T20:59:59"))).isFalse();
    }

    @Test
    @DisplayName("Geçerli yıl İstanbul saatine göre: UTC 31 Aralık 21:00 İstanbul'da yeni yıldır")
    void currentYear() {
        assertThat(YearReviewPeriod.currentYear(Instant.parse("2026-12-31T20:59:59Z"))).isEqualTo(2026);
        assertThat(YearReviewPeriod.currentYear(Instant.parse("2026-12-31T21:00:00Z"))).isEqualTo(2027);
    }
}
