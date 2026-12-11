package com.sitemonitor.service.oncallroutine;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Nöbet rutini UYUM kuralı (2026-12-11, paket D) — yönetici panosu, aylık rapor, yönetici özeti bölümü ve Grafana metriği
 * AYNI kuralı kullanır (tek kaynak, saf).
 *
 * <p><b>Sonuçlanmış gün</b>: geçmiş (bugünden önce) ve durumu {@code COMPLETED}, {@code COMPLETED_PARTIAL},
 * {@code INCOMPLETE} ya da {@code MISSED} olan gün satırı. Açık (yeniden açılmış, düzenleme penceresinde) gün ve satırı
 * olmayan gün sayılmaz — iş günü kapanışı her beklenen günü satırla kapatır ({@code OnCallRoutineJob}), görevi olmayan gün
 * satır almaz. <b>Zamanında</b>: tamamlanmış (tam ya da eksiklerle) ve geç değil.
 *
 * <p>Yüzdeler bir ondalığa AŞAĞI yuvarlanır (bir kaçırma varken asla %100); sonuçlanmış gün yoksa null ("bilinmiyor" —
 * asla yeşil değil). Takımın İstatistikler ekranı beklenen iş günlerini sayar (satırı olmayan beklenen gün dahil) — günler
 * kapandıktan sonra iki kural aynı sonucu verir.
 */
public final class OnCallRoutineCompliance {

    private OnCallRoutineCompliance() {}

    /** Sayaçlar (değişmez). */
    public record Tally(int completed, int partial, int incomplete, int missed, int late) {

        public static final Tally EMPTY = new Tally(0, 0, 0, 0, 0);

        /** Bir gün satırı (ya da {@code n} adet aynı satır) ekler; sonuçlanmamış durum yok sayılır. */
        public Tally add(String status, boolean lateFlag, int n) {
            if (status == null || n <= 0) return this;
            return switch (status) {
                case OnCallRoutineCodes.DAY_COMPLETED -> new Tally(completed + n, partial, incomplete, missed, late + (lateFlag ? n : 0));
                case OnCallRoutineCodes.DAY_COMPLETED_PARTIAL -> new Tally(completed, partial + n, incomplete, missed,
                        late + (lateFlag ? n : 0));
                case OnCallRoutineCodes.DAY_INCOMPLETE -> new Tally(completed, partial, incomplete + n, missed, late);
                case OnCallRoutineCodes.DAY_MISSED -> new Tally(completed, partial, incomplete, missed + n, late);
                default -> this;
            };
        }

        public Tally plus(Tally o) {
            if (o == null) return this;
            return new Tally(completed + o.completed, partial + o.partial, incomplete + o.incomplete, missed + o.missed,
                    late + o.late);
        }

        /** Sonuçlanmış gün sayısı (payda). */
        public int settled() {
            return completed + partial + incomplete + missed;
        }

        /** Tamamlanan (tam + eksiklerle) gün. */
        public int done() {
            return completed + partial;
        }

        /** Zamanında tamamlanan gün (pay). */
        public int onTime() {
            return Math.max(0, completed + partial - late);
        }

        /** Zamanında tamamlama yüzdesi; payda 0 → null. */
        public Double onTimePct() {
            return pct(onTime(), settled());
        }

        /** Zamanında tamamlama oranı (0–1, Grafana); payda 0 → null. */
        public Double onTimeRatio() {
            int s = settled();
            return s <= 0 ? null : (double) onTime() / s;
        }
    }

    /** Bir ondalığa aşağı yuvarlanmış yüzde; payda 0 → null. */
    public static Double pct(long part, long whole) {
        if (whole <= 0) return null;
        return BigDecimal.valueOf(part).multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(whole), 1, RoundingMode.FLOOR).doubleValue();
    }

    /** İki yüzde farkı (puan, bir ondalık); biri bilinmiyorsa null. */
    public static Double delta(Double now, Double before) {
        if (now == null || before == null) return null;
        return BigDecimal.valueOf(now).subtract(BigDecimal.valueOf(before)).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }
}
