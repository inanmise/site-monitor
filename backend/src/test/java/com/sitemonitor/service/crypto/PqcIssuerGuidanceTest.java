package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Kuantum paket K-C: veren CA rehber kataloğu — WE1 tam eşleşme (Türkçe katlama), diğerleri genel metin, kesim günü. */
class PqcIssuerGuidanceTest {

    @Test
    @DisplayName("WE1 tam ad eşleşir (büyük/küçük harf ve Türkçe İ/ı katlanır); WE10 ve benzerleri genel metne düşer")
    void catalogMatch() {
        assertThat(PqcIssuerGuidance.of("WE1").code()).isEqualTo(PqcIssuerGuidance.GTS_WE1);
        assertThat(PqcIssuerGuidance.of(" we1 ").code()).isEqualTo(PqcIssuerGuidance.GTS_WE1);
        assertThat(PqcIssuerGuidance.of("WE1").next()).isEqualTo("WE6–WE10");
        assertThat(PqcIssuerGuidance.of("WE10").code()).isEqualTo(PqcIssuerGuidance.GENERIC);
        assertThat(PqcIssuerGuidance.of("WE6").code()).isEqualTo(PqcIssuerGuidance.GENERIC);
        assertThat(PqcIssuerGuidance.of("Sectigo ECC Domain Validation").code()).isEqualTo(PqcIssuerGuidance.GENERIC);
        assertThat(PqcIssuerGuidance.of("Sectigo ECC Domain Validation").issuer()).isEqualTo("Sectigo ECC Domain Validation");
        assertThat(PqcIssuerGuidance.of(null).issuer()).isNull();
        assertThat(PqcIssuerGuidance.of("   ").issuer()).isNull();
        assertThat(PqcIssuerGuidance.of(null).cutoff()).isNull();
    }

    @Test
    @DisplayName("kesim gününe kalan gün İstanbul günüyle sayılır; geçince negatif; kesimsiz rehberde null")
    void daysLeft() {
        PqcIssuerGuidance.Guidance we1 = PqcIssuerGuidance.of("WE1");
        assertThat(PqcIssuerGuidance.daysLeft(we1, LocalDate.of(2027, 1, 1))).isEqualTo(10L);
        assertThat(PqcIssuerGuidance.daysLeft(we1, LocalDate.of(2027, 1, 11))).isZero();
        assertThat(PqcIssuerGuidance.daysLeft(we1, LocalDate.of(2027, 1, 20))).isEqualTo(-9L);
        assertThat(PqcIssuerGuidance.daysLeft(PqcIssuerGuidance.of("X"), LocalDate.of(2027, 1, 1))).isNull();
    }

    @Test
    @DisplayName("API biçimi: kod, veren, kesim (ISO gün), kalan gün, sonraki ara sertifikalar")
    void apiShape() {
        Map<String, Object> m = PqcIssuerGuidance.api(PqcIssuerGuidance.of("WE1"), LocalDate.of(2026, 12, 24));
        assertThat(m).containsEntry("code", "GTS_WE1").containsEntry("issuer", "WE1")
                .containsEntry("cutoff", "2027-01-11").containsEntry("cutoff_days_left", 18L)
                .containsEntry("next", "WE6–WE10");
        Map<String, Object> g = PqcIssuerGuidance.api(PqcIssuerGuidance.of("Other CA"), LocalDate.of(2026, 12, 24));
        assertThat(g).containsEntry("code", "GENERIC").containsEntry("cutoff", null).containsEntry("cutoff_days_left", null);
        assertThat(PqcIssuerGuidance.CODES).containsExactly("GTS_WE1", "GENERIC");
    }
}
