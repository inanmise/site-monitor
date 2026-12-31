package com.sitemonitor.service.crypto;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Takım hızı (2026-12-24, paket K-D): bir takımın kritik sertifikalarını hedef güne (iç hedef, yoksa Chrome kural günü)
 * kadar bitirmek için GEREKEN haftalık azalma ile son {@value #WINDOW_DAYS} günün GERÇEK hızı (Theil–Sen, {@code pqc_daily}).
 * Saf hesap — sayfanın hız kartıyla ({@code pqcChartsModel.paceModel}) aynı kurallar:
 *
 * <ul>
 *   <li>geçmiş {@value #MIN_DAYS} günden kısaysa {@code collecting} (karar yok — asla yeşil değil);</li>
 *   <li>hedef günü geldiyse / geçtiyse {@code passed};</li>
 *   <li>kritik yok VE ölçülemeyen yok → {@code done}; kritik yok ama ölçülemeyen var ya da sayısı bilinmiyor →
 *       {@code zero_unknown} (yeşil değil);</li>
 *   <li>hız ölçülemedi → {@code unknown}; düz ya da artan seri → {@code behind}; azalan seri sıfıra hedeften önce
 *       iniyorsa {@code on_track}, yoksa {@code behind}.</li>
 * </ul>
 *
 * "Şimdi" özetin CANLI kritik sayısıdır (günlük görüntü günde bir yazılır); geçmiş ve hız görüntülerden gelir. Sayılar
 * ÖLÇÜLEN seviyelerdir — risk kabulü (istisna) günlük görüntüye de girmez, bu yüzden burada da düşülmez.
 */
public final class PqcTeamPace {

    private PqcTeamPace() {}

    /** Karar için gereken en kısa geçmiş (gün). */
    public static final int MIN_DAYS = 14;
    /** Gerçek hızın ölçüldüğü pencere (gün, son görüntüden geriye). */
    public static final int WINDOW_DAYS = 28;

    public static final String COLLECTING = "collecting";
    public static final String PASSED = "passed";
    public static final String DONE = "done";
    public static final String ZERO_UNKNOWN = "zero_unknown";
    public static final String UNKNOWN = "unknown";
    public static final String BEHIND = "behind";
    public static final String ON_TRACK = "on_track";
    /** Kararların tümü (sıra kalıcı; arayüz {@code pqp.tpace.verdict.<kod>}). */
    public static final List<String> VERDICTS = List.of(ON_TRACK, BEHIND, DONE, ZERO_UNKNOWN, UNKNOWN, COLLECTING, PASSED);

    /** Bir görüntü günü. */
    public record Point(LocalDate day, int critical) {}

    /**
     * @param points   takımın gün sıralı görüntüleri (boşluk olabilir)
     * @param live     özetin canlı kritik sayısı (null = son görüntününki kullanılır)
     * @param unknown  canlı ölçülemeyen sayısı (null = bilinmiyor)
     * @param today    bugün (İstanbul günü)
     * @param target   hedef gün
     */
    public static Map<String, Object> of(List<Point> points, Integer live, Integer unknown, LocalDate today,
                                         LocalDate target) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Point> pts = points == null ? List.of() : points.stream()
                .filter(p -> p != null && p.day() != null).sorted(java.util.Comparator.comparing(Point::day)).toList();
        out.put("target_date", target == null ? null : target.toString());
        if (pts.isEmpty() || target == null || today == null) {
            out.put("verdict", COLLECTING);
            out.put("have_days", 0);
            out.put("since", null);
            return out;
        }
        Point first = pts.get(0);
        Point last = pts.get(pts.size() - 1);
        long span = ChronoUnit.DAYS.between(first.day(), last.day());
        if (span < MIN_DAYS) {
            out.put("verdict", COLLECTING);
            out.put("have_days", span);
            out.put("since", first.day().toString());
            return out;
        }
        LocalDate anchor = today.isBefore(last.day()) ? last.day() : today;
        int current = live != null ? live : last.critical();
        Integer unknownCount = live != null ? unknown : null;
        long daysLeft = ChronoUnit.DAYS.between(anchor, target);
        out.put("current", current);
        out.put("days_left", daysLeft);
        out.put("last_day", last.day().toString());
        if (daysLeft <= 0) {
            out.put("verdict", PASSED);
            return out;
        }
        double weeksLeft = daysLeft / 7.0;
        out.put("weeks_left", round1(weeksLeft));
        out.put("required_weekly", round1(current / weeksLeft));
        LocalDate windowStart = last.day().minusDays(WINDOW_DAYS);
        List<double[]> window = new ArrayList<>();
        for (Point p : pts) {
            if (p.day().isBefore(windowStart)) continue;
            window.add(new double[] {ChronoUnit.DAYS.between(first.day(), p.day()), p.critical()});
        }
        Double slope = window.size() >= 2 ? theilSen(window) : null;
        out.put("actual_weekly", slope == null ? null : round1(slope == 0 ? 0 : -slope * 7));
        String verdict;
        if (current == 0) {
            verdict = unknownCount != null && unknownCount == 0 ? DONE : ZERO_UNKNOWN;
        } else if (slope == null) {
            verdict = UNKNOWN;
        } else if (slope >= 0) {
            verdict = BEHIND;
        } else {
            long zeroIn = (long) Math.ceil(current / -slope);
            verdict = zeroIn <= daysLeft ? ON_TRACK : BEHIND;
            if (ON_TRACK.equals(verdict)) out.put("zero_day", anchor.plusDays(zeroIn).toString());
        }
        out.put("verdict", verdict);
        return out;
    }

    /** Theil–Sen eğimi (gün başına): ikili eğimlerin medyanı; farklı x'li iki nokta yoksa null. ≤ 43 nokta beklenir. */
    static Double theilSen(List<double[]> pts) {
        List<Double> slopes = new ArrayList<>();
        for (int i = 0; i < pts.size(); i++) {
            for (int j = i + 1; j < pts.size(); j++) {
                double dx = pts.get(j)[0] - pts.get(i)[0];
                if (dx != 0) slopes.add((pts.get(j)[1] - pts.get(i)[1]) / dx);
            }
        }
        if (slopes.isEmpty()) return null;
        slopes.sort(Double::compare);
        int mid = slopes.size() / 2;
        return slopes.size() % 2 == 1 ? slopes.get(mid) : (slopes.get(mid - 1) + slopes.get(mid)) / 2;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
