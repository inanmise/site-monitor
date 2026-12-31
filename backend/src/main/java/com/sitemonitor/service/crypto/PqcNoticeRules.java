package com.sitemonitor.service.crypto;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Kuantum geçişi paket E — bildirim kuralları (saf, tablo testli).
 *
 * <ul>
 *   <li><b>Kalan gün:</b> Chrome P-256 CA kuralının yürürlük günü ({@link PqcOverviewService#DEADLINE}) ile bugünün
 *       Europe/Istanbul takvim günü arasındaki gün farkı — Kuantum Geçişi sayfasının {@code days_left} kuralı.</li>
 *   <li><b>Geri sayım eşiği:</b> kalan gün {@code d} için gönderilecek eşik, {@code d ≤ t} olan EN KÜÇÜK eşiktir; ondan
 *       büyük eşikler "kapsandı" sayılır (geç dağıtımda 90 / 60 / 30 eşikleri art arda gitmez — sel yok). {@code d ≤ 0}
 *       (kural yürürlükte) → hiçbir şey.</li>
 *   <li><b>Gerileme:</b> karara bağlanmış seviyeler arasında kötüleşme (READY → PARTIAL / RISK / CRITICAL, PARTIAL → RISK /
 *       CRITICAL, RISK → CRITICAL). UNKNOWN / NOT_APPLICABLE / boş seviye KARARSIZDIR: hiçbir zaman gerileme sayılmaz ve
 *       saklanan son seviyenin yerini almaz (ölçüm eksikliği "geriledi" diye bildirilmez, iyileşme de sayılmaz).</li>
 * </ul>
 */
public final class PqcNoticeRules {

    private PqcNoticeRules() {}

    public static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");
    /** Varsayılan geri sayım eşikleri (gün). */
    public static final String DEFAULT_DAYS_CSV = "90,60,30,14,7";
    public static final int MIN_DAYS = 1;
    public static final int MAX_DAYS = 365;
    /** CSV'deki en çok eşik sayısı. */
    public static final int MAX_THRESHOLDS = 12;

    /** Chrome kuralına kalan gün (İstanbul takvim günü). Bugün yürürlük günüyse 0, geçtiyse negatif. */
    public static long daysLeft(Instant now) {
        LocalDate today = now.atZone(ORG_ZONE).toLocalDate();
        return ChronoUnit.DAYS.between(today, PqcOverviewService.DEADLINE);
    }

    /** Verilen hedef güne kalan gün (İstanbul takvim günü; paket K-D iç hedef tarihi). */
    public static long daysLeft(Instant now, LocalDate target) {
        LocalDate today = now.atZone(ORG_ZONE).toLocalDate();
        return ChronoUnit.DAYS.between(today, target == null ? PqcOverviewService.DEADLINE : target);
    }

    /**
     * Eşik CSV'sini katı okur (kayıt doğrulaması): her parça 1–365 tam sayı, en az bir, en çok {@link #MAX_THRESHOLDS}.
     * Geçersizse {@code null}. Boş / yalnız boşluk → {@code null}.
     */
    public static Set<Integer> parseStrict(String csv) {
        if (csv == null || csv.isBlank() || csv.length() > 200) return null;
        Set<Integer> out = new TreeSet<>();
        String[] parts = csv.split(",");
        if (parts.length > MAX_THRESHOLDS) return null;
        for (String p : parts) {
            String s = p.trim();
            if (s.isEmpty() || s.length() > 3) return null;
            for (int i = 0; i < s.length(); i++) {
                if (s.charAt(i) < '0' || s.charAt(i) > '9') return null;
            }
            int v = Integer.parseInt(s);
            if (v < MIN_DAYS || v > MAX_DAYS) return null;
            out.add(v);
        }
        return out.isEmpty() ? null : out;
    }

    /** Çalışma anında yumuşak okuma: geçersiz değer → varsayılan eşikler (bildirim hiçbir zaman sessizce kapanmaz). */
    public static Set<Integer> parseLenient(String csv) {
        Set<Integer> s = parseStrict(csv);
        return s != null ? s : parseStrict(DEFAULT_DAYS_CSV);
    }

    /**
     * Geri sayım kararı. {@code alreadyClaimed} = bu takım için satırı olan eşikler (gönderilmiş, kapsanmış, sahiplenilmiş).
     *
     * @return gönderilecek eşik ({@code null} = gönderilecek yok) ve "kapsandı" yazılacak, henüz satırı olmayan büyük eşikler.
     */
    public static Countdown decideCountdown(long daysLeft, Collection<Integer> thresholds, Collection<Integer> alreadyClaimed) {
        if (daysLeft <= 0 || thresholds == null || thresholds.isEmpty()) return new Countdown(null, List.of());
        Integer pick = null;
        for (Integer t : new TreeSet<>(thresholds)) {
            if (t != null && daysLeft <= t) { pick = t; break; }   // artan sırada ilk uyan = en küçük
        }
        if (pick == null) return new Countdown(null, List.of());
        Set<Integer> claimed = alreadyClaimed == null ? Set.of() : Set.copyOf(alreadyClaimed);
        List<Integer> cover = new ArrayList<>();
        for (Integer t : new TreeSet<>(thresholds)) {
            if (t != null && t > pick && !claimed.contains(t)) cover.add(t);
        }
        return new Countdown(claimed.contains(pick) ? null : pick, List.copyOf(cover));
    }

    /** Geri sayım kararı: {@code send} gönderilecek eşik (yoksa null), {@code cover} kapsanacak eşikler. */
    public record Countdown(Integer send, List<Integer> cover) { }

    /** Karara bağlanmış seviyenin sırası (READY 0 … CRITICAL 3); kararsız → -1. */
    public static int rank(String level) {
        if (level == null) return -1;
        return switch (level) {
            case PqcReadiness.READY -> 0;
            case PqcReadiness.PARTIAL -> 1;
            case PqcReadiness.RISK -> 2;
            case PqcReadiness.CRITICAL -> 3;
            default -> -1;
        };
    }

    public static boolean decided(String level) { return rank(level) >= 0; }

    /** Değişim türü. */
    public enum Change { NONE, SEED, REGRESS, IMPROVE }

    /**
     * Saklanan seviye ile şimdiki seviyeyi karşılaştırır. Saklanan yoksa ve şimdiki karara bağlıysa {@link Change#SEED}
     * (ilk tur yalnız tabanı yazar, bildirim yok). Şimdiki kararsızsa {@link Change#NONE} (saklanan korunur).
     */
    public static Change compare(String stored, String current) {
        if (!decided(current)) return Change.NONE;
        if (!decided(stored)) return Change.SEED;
        int a = rank(stored), b = rank(current);
        if (b > a) return Change.REGRESS;
        if (b < a) return Change.IMPROVE;
        return Change.NONE;
    }

    /**
     * Düzelme (paket G1, 2026-12-12): KRİTİK ya da RİSKLİ seviyeden HAZIR'a geçiş — sahip takımlara "düzeldi" bildirimi
     * gider. Diğer iyileşmeler (ör. Kritik → Kısmi, Kısmi → Hazır) yalnız kayıttır.
     */
    public static boolean isRecovery(String from, String to) {
        return PqcReadiness.READY.equals(to)
                && (PqcReadiness.CRITICAL.equals(from) || PqcReadiness.RISK.equals(from));
    }
}
