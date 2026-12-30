package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Takım hızı (paket K-D): doğruluk tablosu — toplanıyor, geçti, bitti, bilinmiyor, geride, yolunda. */
class PqcTeamPaceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);
    private static final LocalDate TARGET = LocalDate.of(2027, 3, 15);

    /** Bugünden geriye {@code days} gün, her gün {@code start + step·i} kritik. */
    private static List<PqcTeamPace.Point> series(int days, int start, double step) {
        List<PqcTeamPace.Point> out = new ArrayList<>();
        for (int i = 0; i <= days; i++) {
            out.add(new PqcTeamPace.Point(TODAY.minusDays(days - i), (int) Math.round(start + step * i)));
        }
        return out;
    }

    @Test
    @DisplayName("geçmiş yok ya da 14 günden kısa → collecting (karar yok)")
    void collecting() {
        Map<String, Object> empty = PqcTeamPace.of(List.of(), 5, 0, TODAY, TARGET);
        assertThat(empty.get("verdict")).isEqualTo(PqcTeamPace.COLLECTING);
        assertThat(empty.get("have_days")).isEqualTo(0);
        assertThat(empty.get("target_date")).isEqualTo("2027-03-15");

        Map<String, Object> shortRun = PqcTeamPace.of(series(10, 20, -1), 10, 0, TODAY, TARGET);
        assertThat(shortRun.get("verdict")).isEqualTo(PqcTeamPace.COLLECTING);
        assertThat(shortRun.get("have_days")).isEqualTo(10L);
        assertThat(shortRun.get("since")).isEqualTo(TODAY.minusDays(10).toString());
        assertThat(PqcTeamPace.of(null, 1, 0, TODAY, TARGET).get("verdict")).isEqualTo(PqcTeamPace.COLLECTING);
        assertThat(PqcTeamPace.of(series(20, 5, 0), 5, 0, TODAY, null).get("verdict")).isEqualTo(PqcTeamPace.COLLECTING);
    }

    @Test
    @DisplayName("hedef günü geldi / geçti → passed")
    void passed() {
        Map<String, Object> o = PqcTeamPace.of(series(20, 5, 0), 5, 0, TODAY, TODAY);
        assertThat(o.get("verdict")).isEqualTo(PqcTeamPace.PASSED);
        assertThat(o.get("days_left")).isEqualTo(0L);
    }

    @Test
    @DisplayName("kritik 0: ölçülemeyen de 0 → done; ölçülemeyen var ya da bilinmiyor → zero_unknown (yeşil değil)")
    void zero() {
        assertThat(PqcTeamPace.of(series(20, 4, -0.2), 0, 0, TODAY, TARGET).get("verdict")).isEqualTo(PqcTeamPace.DONE);
        assertThat(PqcTeamPace.of(series(20, 4, -0.2), 0, 3, TODAY, TARGET).get("verdict"))
                .isEqualTo(PqcTeamPace.ZERO_UNKNOWN);
        assertThat(PqcTeamPace.of(series(20, 4, -0.2), 0, null, TODAY, TARGET).get("verdict"))
                .isEqualTo(PqcTeamPace.ZERO_UNKNOWN);
        // canlı sayı yok: son görüntü 0 ama ölçülemeyen bilinmiyor
        assertThat(PqcTeamPace.of(series(20, 0, 0), null, null, TODAY, TARGET).get("verdict"))
                .isEqualTo(PqcTeamPace.ZERO_UNKNOWN);
    }

    @Test
    @DisplayName("düz ya da artan seri → behind; yavaş azalan → behind; hızlı azalan → on_track + sıfır günü")
    void paceVerdicts() {
        Map<String, Object> flat = PqcTeamPace.of(series(28, 20, 0), 20, 0, TODAY, TARGET);
        assertThat(flat.get("verdict")).isEqualTo(PqcTeamPace.BEHIND);
        assertThat(flat.get("actual_weekly")).isEqualTo(0.0);
        assertThat(flat.get("current")).isEqualTo(20);
        assertThat(flat.get("days_left")).isEqualTo(81L);
        assertThat(flat.get("required_weekly")).isEqualTo(Math.round(20 / (81 / 7.0) * 10) / 10.0);

        assertThat(PqcTeamPace.of(series(28, 10, 0.5), 24, 0, TODAY, TARGET).get("verdict"))
                .isEqualTo(PqcTeamPace.BEHIND);

        // günde 0,1 azalma: 30 kritik 300 günde biter → hedefe yetişmez
        Map<String, Object> slow = PqcTeamPace.of(series(28, 33, -0.1), 30, 0, TODAY, TARGET);
        assertThat(slow.get("verdict")).isEqualTo(PqcTeamPace.BEHIND);

        // günde 1 azalma: 30 kritik 30 günde biter → yolunda
        Map<String, Object> fast = PqcTeamPace.of(series(28, 58, -1), 30, 0, TODAY, TARGET);
        assertThat(fast.get("verdict")).isEqualTo(PqcTeamPace.ON_TRACK);
        assertThat(fast.get("actual_weekly")).isEqualTo(7.0);
        assertThat(fast.get("zero_day")).isEqualTo(TODAY.plusDays(30).toString());
    }

    @Test
    @DisplayName("pencerede tek nokta → hız ölçülemedi → unknown; canlı sayı yoksa son görüntü kullanılır")
    void unknownAndLiveFallback() {
        List<PqcTeamPace.Point> sparse = List.of(new PqcTeamPace.Point(TODAY.minusDays(40), 9),
                new PqcTeamPace.Point(TODAY, 6));
        Map<String, Object> o = PqcTeamPace.of(sparse, 6, 0, TODAY, TARGET);
        assertThat(o.get("verdict")).isEqualTo(PqcTeamPace.UNKNOWN);
        assertThat(o.get("actual_weekly")).isNull();

        Map<String, Object> noLive = PqcTeamPace.of(series(28, 20, 0), null, null, TODAY, TARGET);
        assertThat(noLive.get("current")).isEqualTo(20);
    }

    @Test
    @DisplayName("Theil–Sen: aykırı değere dayanıklı medyan eğim; farklı x yoksa null")
    void theilSen() {
        assertThat(PqcTeamPace.theilSen(List.of(new double[] {0, 10}, new double[] {1, 9}, new double[] {2, 8},
                new double[] {3, 7}, new double[] {4, 100}))).isEqualTo(-1.0);
        assertThat(PqcTeamPace.theilSen(List.of(new double[] {1, 3}, new double[] {1, 5}))).isNull();
        assertThat(PqcTeamPace.VERDICTS).containsExactly("on_track", "behind", "done", "zero_unknown", "unknown",
                "collecting", "passed");
    }
}
