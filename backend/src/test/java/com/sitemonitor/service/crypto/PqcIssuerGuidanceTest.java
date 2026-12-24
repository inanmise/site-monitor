package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kuantum paket K-C: veren CA rehber kataloğu — GTS WE1–WE5 tam eşleşme (Türkçe katlama, Mozilla bug 2104141), diğerleri
 * genel metin, ilk güvenli gün (kesim gününün ertesi: 12 Ocak 2027).
 */
class PqcIssuerGuidanceTest {

    @Test
    @DisplayName("WE1–WE5 tam ad eşleşir (büyük/küçük harf ve Türkçe İ/ı katlanır); WE6–WE10 ve benzerleri genel metne düşer")
    void catalogMatch() {
        for (String cn : new String[] {"WE1", "WE2", "WE3", "WE4", "WE5", " we1 ", "we5"}) {
            assertThat(PqcIssuerGuidance.of(cn).code()).as(cn).isEqualTo(PqcIssuerGuidance.GTS_WE_P256);
            assertThat(PqcIssuerGuidance.of(cn).next()).as(cn).isEqualTo("WE6–WE10");
            assertThat(PqcIssuerGuidance.of(cn).cutoff()).as(cn).isEqualTo(LocalDate.of(2027, 1, 12));
        }
        for (String cn : new String[] {"WE6", "WE10", "WE51", "WE", "WE 1", "E5"}) {
            assertThat(PqcIssuerGuidance.of(cn).code()).as(cn).isEqualTo(PqcIssuerGuidance.GENERIC);
        }
        assertThat(PqcIssuerGuidance.of("Sectigo ECC Domain Validation").code()).isEqualTo(PqcIssuerGuidance.GENERIC);
        assertThat(PqcIssuerGuidance.of("Sectigo ECC Domain Validation").issuer()).isEqualTo("Sectigo ECC Domain Validation");
        assertThat(PqcIssuerGuidance.of(null).issuer()).isNull();
        assertThat(PqcIssuerGuidance.of("   ").issuer()).isNull();
        assertThat(PqcIssuerGuidance.of(null).cutoff()).isNull();
    }

    @Test
    @DisplayName("ilk güvenli güne kalan gün İstanbul günüyle sayılır: kesim günü (11 Ocak) 1 gün kalır, 12 Ocak 0, sonra negatif")
    void daysLeft() {
        PqcIssuerGuidance.Guidance we = PqcIssuerGuidance.of("WE3");
        assertThat(PqcIssuerGuidance.daysLeft(we, LocalDate.of(2027, 1, 1))).isEqualTo(11L);
        assertThat(PqcIssuerGuidance.daysLeft(we, LocalDate.of(2027, 1, 11))).isEqualTo(1L);
        assertThat(PqcIssuerGuidance.daysLeft(we, LocalDate.of(2027, 1, 12))).isZero();
        assertThat(PqcIssuerGuidance.daysLeft(we, LocalDate.of(2027, 1, 20))).isEqualTo(-8L);
        assertThat(PqcIssuerGuidance.daysLeft(PqcIssuerGuidance.of("X"), LocalDate.of(2027, 1, 1))).isNull();
    }

    @Test
    @DisplayName("API biçimi: kod, veren, ilk güvenli gün (ISO), kalan gün, sonraki ara sertifikalar")
    void apiShape() {
        Map<String, Object> m = PqcIssuerGuidance.api(PqcIssuerGuidance.of("WE2"), LocalDate.of(2026, 12, 24));
        assertThat(m).containsEntry("code", "GTS_WE_P256").containsEntry("issuer", "WE2")
                .containsEntry("cutoff", "2027-01-12").containsEntry("cutoff_days_left", 19L)
                .containsEntry("next", "WE6–WE10");
        Map<String, Object> g = PqcIssuerGuidance.api(PqcIssuerGuidance.of("Other CA"), LocalDate.of(2026, 12, 24));
        assertThat(g).containsEntry("code", "GENERIC").containsEntry("cutoff", null).containsEntry("cutoff_days_left", null);
        assertThat(PqcIssuerGuidance.CODES).containsExactly("GTS_WE_P256", "GENERIC");
    }
}
