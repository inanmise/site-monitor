package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.oncallroutine.OnCallRoutineCompliance.Tally;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nöbet rutini uyum kuralı (2026-12-11, paket D) — yönetici panosu, aylık rapor, yönetici özeti ve Grafana metriği aynı
 * sınıfı okur. Kural: yalnız sonuçlanmış günler payda; zamanında = tamamlanmış (tam / eksiklerle) ve geç değil; yüzde bir
 * ondalığa AŞAĞI (bir kaçırma varken asla %100); payda 0 → null (bilinmiyor, asla yeşil).
 */
class OnCallRoutineComplianceTest {

    @Test
    void addCountsOnlySettledStatuses() {
        Tally t = Tally.EMPTY
                .add(OnCallRoutineCodes.DAY_COMPLETED, false, 3)
                .add(OnCallRoutineCodes.DAY_COMPLETED, true, 1)
                .add(OnCallRoutineCodes.DAY_COMPLETED_PARTIAL, true, 2)
                .add(OnCallRoutineCodes.DAY_INCOMPLETE, true, 1)   // geç bayrağı tamamlanmamış günde sayılmaz
                .add(OnCallRoutineCodes.DAY_MISSED, true, 4)
                .add(OnCallRoutineCodes.DAY_OPEN, false, 5)        // açık gün sonuçlanmamış
                .add("NONE", false, 1)
                .add(null, false, 1)
                .add(OnCallRoutineCodes.DAY_COMPLETED, false, 0)   // n ≤ 0 yok sayılır
                .add(OnCallRoutineCodes.DAY_COMPLETED, false, -2);

        assertThat(t).isEqualTo(new Tally(4, 2, 1, 4, 3));
        assertThat(t.settled()).isEqualTo(11);
        assertThat(t.done()).isEqualTo(6);
        assertThat(t.onTime()).isEqualTo(3);
        // 3 / 11 = 27,27… → 27,2 (aşağı)
        assertThat(t.onTimePct()).isEqualTo(27.2);
        assertThat(t.onTimeRatio()).isEqualTo(3.0 / 11);
    }

    @Test
    void emptyIsUnknownNeverHundred() {
        assertThat(Tally.EMPTY.settled()).isZero();
        assertThat(Tally.EMPTY.onTimePct()).isNull();
        assertThat(Tally.EMPTY.onTimeRatio()).isNull();
        // Yalnız açık / satırsız günler: yine bilinmiyor.
        Tally open = Tally.EMPTY.add(OnCallRoutineCodes.DAY_OPEN, false, 7);
        assertThat(open.onTimePct()).isNull();
    }

    @Test
    void oneMissAmongManyIsNeverHundred() {
        Tally t = Tally.EMPTY.add(OnCallRoutineCodes.DAY_COMPLETED, false, 9999)
                .add(OnCallRoutineCodes.DAY_MISSED, false, 1);
        // 9999 / 10000 = 99,99 → 99,9; yukarı yuvarlansa 100 olurdu.
        assertThat(t.onTimePct()).isEqualTo(99.9);
        assertThat(t.onTimePct()).isLessThan(100.0);

        Tally late = Tally.EMPTY.add(OnCallRoutineCodes.DAY_COMPLETED, false, 9999)
                .add(OnCallRoutineCodes.DAY_COMPLETED, true, 1);
        assertThat(late.onTimePct()).isEqualTo(99.9);

        Tally all = Tally.EMPTY.add(OnCallRoutineCodes.DAY_COMPLETED, false, 5)
                .add(OnCallRoutineCodes.DAY_COMPLETED_PARTIAL, false, 2);
        assertThat(all.onTimePct()).isEqualTo(100.0);
        assertThat(all.onTimeRatio()).isEqualTo(1.0);
    }

    @Test
    void onTimeNeverNegative() {
        // Elle kurulmuş tutarsız sayaç (geç > tamamlanan): pay 0'ın altına düşmez.
        Tally t = new Tally(1, 0, 0, 2, 5);
        assertThat(t.onTime()).isZero();
        assertThat(t.onTimePct()).isEqualTo(0.0);
        assertThat(t.onTimeRatio()).isEqualTo(0.0);
    }

    @Test
    void plusSumsEveryCounter() {
        Tally a = new Tally(1, 2, 3, 4, 1);
        Tally b = new Tally(10, 20, 30, 40, 5);

        assertThat(a.plus(b)).isEqualTo(new Tally(11, 22, 33, 44, 6));
        assertThat(a.plus(null)).isSameAs(a);
        assertThat(Tally.EMPTY.plus(a)).isEqualTo(a);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
            "0,0,null",
            "5,0,null",
            "1,-3,null",
            "0,7,0.0",
            "1,3,33.3",
            "2,3,66.6",
            "1,1,100.0",
            "999,1000,99.9",
            "1,6,16.6",
            "5,6,83.3"
    })
    void pctFloorsToOneDecimal(long part, long whole, Double expected) {
        assertThat(OnCallRoutineCompliance.pct(part, whole)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
            "null,50.0,null",
            "50.0,null,null",
            "null,null,null",
            "83.3,66.6,16.7",
            "66.6,83.3,-16.7",
            "100.0,99.9,0.1",
            "50.0,50.0,0.0",
            "33.35,33.3,0.1"
    })
    void deltaRoundsHalfUpToOneDecimal(Double now, Double before, Double expected) {
        assertThat(OnCallRoutineCompliance.delta(now, before)).isEqualTo(expected);
    }
}
