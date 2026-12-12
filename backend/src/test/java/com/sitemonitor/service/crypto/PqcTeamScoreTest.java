package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Takım kuantum hazırlık puanı (paket F2): tek tanım, aşağı yuvarlama, bilinmeyen paydada değil, veri yok = null. */
class PqcTeamScoreTest {

    @ParameterizedTest(name = "K{0} R{1} P{2} H{3} B{4} → {5}")
    @CsvSource(nullValues = "null", value = {
            // kritik, risk, kısmi, hazır, bilinmeyen, puan, kararlı
            "0, 0, 0, 0, 0, null, 0",      // hiç kararlı yok → null (asla 0 / yeşil)
            "0, 0, 0, 0, 7, null, 0",      // yalnız bilinmeyen → null
            "0, 0, 0, 5, 0, 100, 5",
            "5, 0, 0, 0, 0, 0, 5",
            "0, 0, 4, 0, 0, 50, 4",        // kısmi 0,5
            "0, 4, 0, 0, 0, 25, 4",        // risk 0,25
            "1, 1, 1, 1, 9, 43, 4",        // (4+2+1+0)/16 = 43,75 → 43 (aşağı), bilinmeyen paydada değil
            "0, 0, 1, 9, 0, 95, 10",       // (36+2)/40 = 95
            "1, 0, 0, 9, 0, 90, 10",       // tam 90
            "1, 0, 1, 8, 0, 85, 10",       // (32+2)/40 = 85
            "0, 1, 0, 9, 0, 92, 10",       // (36+1)/40 = 92,5 → 92
            "1, 0, 0, 8, 0, 88, 9",        // 32/36 = 88,9 → 88 (hedef 90'ın altında görünür)
    })
    void table(int crit, int risk, int partial, int ready, int unknown, Integer score, int decided) {
        PqcTeamScore.Score s = PqcTeamScore.of(crit, risk, partial, ready, unknown);
        assertThat(s.score()).isEqualTo(score);
        assertThat(s.decided()).isEqualTo(decided);
        assertThat(s.unknown()).isEqualTo(unknown);
    }

    @Test
    @DisplayName("seviye haritasından: uygulanmaz sayılmaz, eksik anahtar 0, null harita → veri yok")
    void fromMap() {
        Map<String, Integer> lv = new LinkedHashMap<>();
        lv.put("CRITICAL", 1); lv.put("READY", 3); lv.put("UNKNOWN", 2); lv.put("NOT_APPLICABLE", 50);
        PqcTeamScore.Score s = PqcTeamScore.of(lv);
        assertThat(s.score()).isEqualTo(75);
        assertThat(s.decided()).isEqualTo(4);
        assertThat(s.unknown()).isEqualTo(2);
        assertThat(PqcTeamScore.of((Map<String, Integer>) null).score()).isNull();
    }

    @Test
    @DisplayName("aşağı yuvarlama hedef karşılaştırmasıyla tutarlı: puan ≥ hedef ⇔ tam oran ≥ hedef (bütün küçük kombinasyonlar)")
    void floorAgreesWithExactComparison() {
        for (int c = 0; c <= 6; c++) for (int r = 0; r <= 6; r++) for (int p = 0; p <= 6; p++) for (int h = 0; h <= 12; h++) {
            PqcTeamScore.Score s = PqcTeamScore.of(c, r, p, h, 0);
            int decided = c + r + p + h;
            if (decided == 0) { assertThat(s.score()).isNull(); continue; }
            long weighted = 4L * h + 2L * p + r;
            for (int target = 0; target <= 100; target += 5) {
                boolean exactMeets = weighted * 100 >= (long) target * decided * 4;
                assertThat(s.score() >= target).as("c%d r%d p%d h%d t%d", c, r, p, h, target).isEqualTo(exactMeets);
            }
        }
    }

    @Test
    @DisplayName("hedef: aralık dışı okuma varsayılana düşer; bilinmeyen puan hedefe göre karar vermez")
    void target() {
        assertThat(PqcTeamScore.targetOrDefault(80)).isEqualTo(80);
        assertThat(PqcTeamScore.targetOrDefault(0)).isZero();
        assertThat(PqcTeamScore.targetOrDefault(100)).isEqualTo(100);
        assertThat(PqcTeamScore.targetOrDefault(101)).isEqualTo(PqcTeamScore.DEFAULT_TARGET);
        assertThat(PqcTeamScore.targetOrDefault(-1)).isEqualTo(PqcTeamScore.DEFAULT_TARGET);
        assertThat(PqcTeamScore.belowTarget(null, 90)).isNull();
        assertThat(PqcTeamScore.belowTarget(89, 90)).isTrue();
        assertThat(PqcTeamScore.belowTarget(90, 90)).isFalse();
    }
}
