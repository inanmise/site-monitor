package com.sitemonitor.service.crypto;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sertifika ömrü hazırlığı (2026-12-24, kuantum paket K-C) — SAF hesap. Herkese açık TLS sertifikalarının azami geçerlilik
 * süresi kademeli kısalıyor; her sertifika için bugünkü geçerlilik süresi, sonraki sınırlara uyup uymadığı ve her rejimde
 * yılda kaç yenileme gerekeceği hesaplanır.
 *
 * <p>Kaynak: CA/Browser Forum Ballot SC-081v3 (TLS Baseline Requirements §6.3.2) — azami geçerlilik 15 Mart 2026'dan
 * itibaren düzenlenen sertifikalarda 200 gün, 15 Mart 2027'den itibaren 100 gün, 15 Mart 2029'dan itibaren 47 gün.
 * Geçerlilik BR kuralıyla sayılır: {@code notAfter − notBefore + 1 sn} (iki uç dahil); {@code ≤ L × 86 400 sn} sınıra uyar.
 *
 * <p>Yıllık yenileme: bugünkü tempo geçmişten (ardışık yenilemeler arasındaki aralıkların ORTANCASI, en az iki yenileme),
 * yoksa geçerlilik süresinden (sertifika bitişinde yenilenir varsayımı). Bir rejimde gereken = max(bugünkü tempo,
 * ⌈365 / L⌉). "Muhtemelen elle yenileniyor" bir TAHMİNDİR, asla gerçek olarak gösterilmez: geçerlilik 200 günden uzun,
 * yenileme aralıkları düzensiz ya da okunabilen geçmişte hiç yenileme yok. "Hiç yenileme yok" yalnız alan, sertifikanın
 * geçerlilik süresi kadar GÖZLENMİŞSE söylenir (gözlenen = şimdi − alanın en eski grubunun ilk görülmesi, en çok geçmiş
 * penceresi): yeni eklenmiş alan ya da saklaması geçerlilikten kısa geçmiş "yenilenmedi" sayılmaz, bilinmiyor kalır.
 */
public final class PqcLifetime {

    private PqcLifetime() {}

    /** Rejim: anahtar ({@code r200} …), azami gün, yürürlük günü. */
    public record Regime(String key, int days, LocalDate from) { }

    /** Rejimler (sıra kalıcı; arayüz eşi {@code pqcRenewalModel.LIFETIME_REGIMES}). */
    public static final List<Regime> REGIMES = List.of(
            new Regime("r200", 200, LocalDate.of(2026, 3, 15)),
            new Regime("r100", 100, LocalDate.of(2027, 3, 15)),
            new Regime("r47", 47, LocalDate.of(2029, 3, 15)));

    /** Geçerlilik dilimleri (sıra kalıcı): ≤ 47, ≤ 100, ≤ 200, ≤ 398 (bugüne dek azami), > 398 gün. */
    public static final List<String> BUCKETS = List.of("le_47", "le_100", "le_200", "le_398", "over_398");

    public static final String M_LONG_VALIDITY = "LONG_VALIDITY";
    public static final String M_IRREGULAR = "IRREGULAR";
    public static final String M_NO_HISTORY = "NO_HISTORY";
    /** "Muhtemelen elle" nedenleri (sıra kalıcı; arayüz eşi {@code pqcRenewalModel.MANUAL_REASONS}). */
    public static final List<String> MANUAL_REASONS = List.of(M_LONG_VALIDITY, M_IRREGULAR, M_NO_HISTORY);

    /** Bugünkü tempo kaynağı. */
    public static final String C_HISTORY = "history";
    public static final String C_VALIDITY = "validity";

    /** Bu günden uzun geçerlilik "elle yenileme olası" sayılır (ilk rejimin sınırı). */
    public static final int LONG_VALIDITY_DAYS = 200;
    /** Düzensizlik: aralıkların en büyüğü − en küçüğü bu günden VE ortancanın bu oranından büyük. */
    public static final long IRREGULAR_MIN_SPREAD_DAYS = 14;
    public static final double IRREGULAR_SPREAD_RATIO = 0.25;
    /** Tempo en az bir gün sayılır (yük dengeleyicide karışık sertifika gibi bozuk geçmiş oranı patlatmasın). */
    static final double MIN_CADENCE_DAYS = 1.0;
    static final long DAY = 86_400L;

    /** Sertifikanın ömür hükmü. Geçerlilik okunamazsa {@code validitySeconds} null ve oranlar null (bilinmiyor). */
    public record Cert(Long validitySeconds, Integer validityDays, String bucket, Map<String, Boolean> fits,
                       Double cadenceDays, String cadenceSource, List<String> manualReasons,
                       Double currentRate, Map<String, Double> rates) {
        public boolean known() { return validitySeconds != null; }
        public boolean manualLikely() { return manualReasons != null && !manualReasons.isEmpty(); }
    }

    /** Gözlem penceresi bilinmeden ({@code now} yok): "geçmişte yenileme yok" asla söylenmez. */
    public static Cert of(String notBefore, String notAfter, List<Object[]> domainGroups, boolean historyReadable) {
        return of(notBefore, notAfter, domainGroups, historyReadable, null, 0);
    }

    /**
     * @param notBefore       sertifikanın başlangıcı (DTO metni)
     * @param notAfter        bitişi
     * @param domainGroups    alanın ham parmak izi grupları (null = görülmedi)
     * @param historyReadable geçmiş okunabildi mi (false → tempo yalnız geçerlilikten, IRREGULAR / NO_HISTORY iddia edilmez)
     * @param now             hesap anı (null → gözlenen süre bilinmez, NO_HISTORY iddia edilmez)
     * @param historyDays     geçmiş penceresi (gün; ≤ 0 = sınırsız) — gözlenen süre bunu aşamaz
     */
    public static Cert of(String notBefore, String notAfter, List<Object[]> domainGroups, boolean historyReadable,
                          Instant now, int historyDays) {
        Instant nb = PqcOverviewService.parseInstant(notBefore);
        Instant na = PqcOverviewService.parseInstant(notAfter);
        Long seconds = nb != null && na != null && !na.isBefore(nb) ? Duration.between(nb, na).getSeconds() + 1 : null;
        Integer days = seconds == null ? null : (int) ((seconds + DAY - 1) / DAY);
        String bucket = seconds == null ? null : bucketOf(seconds);
        Map<String, Boolean> fits = new LinkedHashMap<>();
        for (Regime r : REGIMES) fits.put(r.key(), seconds == null ? null : seconds <= r.days() * DAY);

        List<PqcRenewalHistory.Group> gs = historyReadable ? PqcRenewalHistory.of(domainGroups) : List.of();
        List<Instant> renewals = PqcRenewalHistory.renewalTimes(gs);
        List<Double> intervals = new ArrayList<>();
        for (int i = 1; i < renewals.size(); i++) {
            intervals.add(Duration.between(renewals.get(i - 1), renewals.get(i)).getSeconds() / (double) DAY);
        }
        Double median = median(intervals);

        Double cadence;
        String source;
        if (median != null) {
            cadence = Math.max(MIN_CADENCE_DAYS, median);
            source = C_HISTORY;
        } else if (days != null && days > 0) {
            cadence = (double) days;
            source = C_VALIDITY;
        } else {
            cadence = null;
            source = null;
        }
        Double current = cadence == null ? null : 365.0 / cadence;
        Map<String, Double> rates = new LinkedHashMap<>();
        for (Regime r : REGIMES) rates.put(r.key(), current == null ? null : Math.max(current, Math.ceil(365.0 / r.days())));

        List<String> manual = new ArrayList<>();
        if (seconds != null && seconds > LONG_VALIDITY_DAYS * DAY) manual.add(M_LONG_VALIDITY);
        if (intervals.size() >= 2 && median != null) {
            double spread = Collections.max(intervals) - Collections.min(intervals);
            if (spread > Math.max(IRREGULAR_MIN_SPREAD_DAYS, IRREGULAR_SPREAD_RATIO * median)) manual.add(M_IRREGULAR);
        }
        if (historyReadable && !gs.isEmpty() && renewals.isEmpty() && seconds != null) {
            Long observed = observedSeconds(gs, now, historyDays);
            // Gözlenen süre geçerlilikten kısaysa yenileme henüz beklenmezdi: bilinmiyor, iddia yok.
            if (observed != null && observed >= seconds) manual.add(M_NO_HISTORY);
        }
        return new Cert(seconds, days, bucket, fits, cadence, source, List.copyOf(manual), current, rates);
    }

    /**
     * Alanın gözlendiği süre (saniye): {@code now} − en eski grubun ilk görülmesi, en çok {@code historyDays} gün; anı yoksa
     * ya da grup yoksa null (bilinmiyor). Grup listesi ilk görülmeye göre sıralıdır.
     */
    static Long observedSeconds(List<PqcRenewalHistory.Group> gs, Instant now, int historyDays) {
        if (now == null || gs == null || gs.isEmpty() || gs.get(0).firstSeen() == null) return null;
        long seen = Duration.between(gs.get(0).firstSeen(), now).getSeconds();
        if (seen < 0) seen = 0;
        return historyDays > 0 ? Math.min(seen, historyDays * DAY) : seen;
    }

    static String bucketOf(long seconds) {
        if (seconds <= 47 * DAY) return "le_47";
        if (seconds <= 100 * DAY) return "le_100";
        if (seconds <= 200 * DAY) return "le_200";
        if (seconds <= 398 * DAY) return "le_398";
        return "over_398";
    }

    static Double median(List<Double> values) {
        if (values == null || values.isEmpty()) return null;
        List<Double> v = new ArrayList<>(values);
        Collections.sort(v);
        int n = v.size();
        return n % 2 == 1 ? v.get(n / 2) : (v.get(n / 2 - 1) + v.get(n / 2)) / 2.0;
    }

    /** Bir ondalığa yuvarlar (null kalır). */
    public static Double round1(Double v) {
        return v == null ? null : Math.round(v * 10.0) / 10.0;
    }
}
