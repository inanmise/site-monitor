package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Kuantum geçişi paket E — saf kurallar: kalan gün, eşik CSV'si, geri sayım kararı, gerileme doğruluk tablosu. */
class PqcNoticeRulesTest {

    private static final Set<Integer> DEFAULT = Set.of(90, 60, 30, 14, 7);

    @Test
    @DisplayName("kalan gün İstanbul takvim günüdür; kural günü 0, sonrası negatif")
    void daysLeftIstanbul() {
        assertThat(PqcNoticeRules.daysLeft(Instant.parse("2026-12-12T09:00:00Z"))).isEqualTo(93);
        // 14 Mart 21:30 UTC = 15 Mart 00:30 İstanbul → kural günü
        assertThat(PqcNoticeRules.daysLeft(Instant.parse("2027-03-14T21:30:00Z"))).isZero();
        assertThat(PqcNoticeRules.daysLeft(Instant.parse("2027-03-14T20:30:00Z"))).isEqualTo(1);
        assertThat(PqcNoticeRules.daysLeft(Instant.parse("2027-03-20T09:00:00Z"))).isEqualTo(-5);
    }

    @ParameterizedTest(name = "[{index}] \"{0}\" geçerli={1}")
    @CsvSource(delimiter = '|', value = {
            "90,60,30,14,7|true",
            " 7 , 30 |true",
            "1|true",
            "365|true",
            "0|false",
            "366|false",
            "-5|false",
            "abc|false",
            "30,,7|false",
            "1.5|false",
            "''|false",
            "1,2,3,4,5,6,7,8,9,10,11,12|true",
            "1,2,3,4,5,6,7,8,9,10,11,12,13|false",
    })
    void parseStrict(String csv, boolean valid) {
        String v = "''".equals(csv) ? "" : csv;
        assertThat(PqcNoticeRules.parseStrict(v) != null).isEqualTo(valid);
    }

    @Test
    @DisplayName("yumuşak okuma geçersiz değeri varsayılana çevirir — bildirim sessizce kapanmaz")
    void parseLenient() {
        assertThat(PqcNoticeRules.parseLenient("bozuk")).containsExactlyInAnyOrderElementsOf(DEFAULT);
        assertThat(PqcNoticeRules.parseLenient(null)).containsExactlyInAnyOrderElementsOf(DEFAULT);
        assertThat(PqcNoticeRules.parseLenient("45")).containsExactly(45);
    }

    @Test
    @DisplayName("eşik kararı: en küçük uyan eşik gönderilir, büyük ve gönderilmemiş eşikler kapsanır (geç dağıtımda sel yok)")
    void decideCountdown() {
        // 95 gün: hiçbir eşik henüz yok
        assertThat(PqcNoticeRules.decideCountdown(95, DEFAULT, Set.of()).send()).isNull();
        // tam 90: 90 gönderilir
        assertThat(PqcNoticeRules.decideCountdown(90, DEFAULT, Set.of())).isEqualTo(new PqcNoticeRules.Countdown(90, List.of()));
        // geç dağıtım, 20 gün kaldı: yalnız 30; 60 ve 90 kapsanır
        assertThat(PqcNoticeRules.decideCountdown(20, DEFAULT, Set.of()))
                .isEqualTo(new PqcNoticeRules.Countdown(30, List.of(60, 90)));
        // 90 önceden gönderilmiş: yalnız 60 kapsanır
        assertThat(PqcNoticeRules.decideCountdown(20, DEFAULT, Set.of(90)).cover()).containsExactly(60);
        // 30 zaten satırlı: yeniden gönderim yok
        assertThat(PqcNoticeRules.decideCountdown(20, DEFAULT, Set.of(30, 60, 90)).send()).isNull();
        // son gün (1) → 7 gönderilir, kalan her şey kapsanır
        assertThat(PqcNoticeRules.decideCountdown(1, DEFAULT, Set.of(90, 60, 30, 14)))
                .isEqualTo(new PqcNoticeRules.Countdown(7, List.of()));
        // kural yürürlükte → hiçbir şey
        assertThat(PqcNoticeRules.decideCountdown(0, DEFAULT, Set.of())).isEqualTo(new PqcNoticeRules.Countdown(null, List.of()));
        assertThat(PqcNoticeRules.decideCountdown(-10, DEFAULT, Set.of())).isEqualTo(new PqcNoticeRules.Countdown(null, List.of()));
        assertThat(PqcNoticeRules.decideCountdown(20, Set.of(), Set.of()).send()).isNull();
    }

    @Test
    @DisplayName("her gün koşan tur: 93 → 0 arası her eşik takım başına tam bir kez")
    void dailyRunsEachThresholdOnce() {
        java.util.Set<Integer> claimed = new java.util.TreeSet<>();
        java.util.List<Integer> sent = new java.util.ArrayList<>();
        for (long d = 93; d >= -2; d--) {
            PqcNoticeRules.Countdown c = PqcNoticeRules.decideCountdown(d, DEFAULT, claimed);
            if (c.send() != null) { sent.add(c.send()); claimed.add(c.send()); }
            claimed.addAll(c.cover());
        }
        assertThat(sent).containsExactly(90, 60, 30, 14, 7);
    }

    @ParameterizedTest(name = "[{index}] {0} → {1} = {2}")
    @CsvSource(delimiter = '|', value = {
            // ilk tur yalnız tabanlar
            "|READY|SEED",
            "|CRITICAL|SEED",
            "|UNKNOWN|NONE",
            "|NOT_APPLICABLE|NONE",
            // gerilemeler
            "READY|PARTIAL|REGRESS",
            "READY|RISK|REGRESS",
            "READY|CRITICAL|REGRESS",
            "PARTIAL|RISK|REGRESS",
            "PARTIAL|CRITICAL|REGRESS",
            "RISK|CRITICAL|REGRESS",
            // iyileşmeler
            "CRITICAL|READY|IMPROVE",
            "RISK|PARTIAL|IMPROVE",
            // değişmeyen
            "READY|READY|NONE",
            "CRITICAL|CRITICAL|NONE",
            // bilinmeyen hiçbir zaman gerileme değildir, tabanı da sıfırlamaz
            "READY|UNKNOWN|NONE",
            "CRITICAL|UNKNOWN|NONE",
            "READY|NOT_APPLICABLE|NONE",
            "READY||NONE",
    })
    void regressionTruthTable(String stored, String current, PqcNoticeRules.Change expected) {
        assertThat(PqcNoticeRules.compare(stored, current)).isEqualTo(expected);
    }
}
