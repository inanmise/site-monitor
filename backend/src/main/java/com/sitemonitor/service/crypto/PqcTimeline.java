package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kuantum geçişi yol haritası (2026-12-24, paket K-D): kilometre taşları + görüntüleyenin envanterinde her birinden
 * etkilenen sertifika sayısı. TÜM tarihler bu TEK sabit tabloda, her biri kaynağıyla (uydurma tarih yok); sayılar
 * özetin AYNI önbellekli satırlarından, AYNI geçişte ({@link Tally}) — ek sorgu yok. Ölçülemeyen satır {@code unknown},
 * kabul edilmiş risk ({@code pqc_exceptions}, bitmemiş) {@code accepted}; ikisi de {@code count}'a girmez.
 *
 * <p>Anahtarlar KALICI (arayüz {@code pqcRoadmapModel.MILESTONE_KEYS}, metin {@code pqp.road.m.<KEY>}).
 * {@code YEAR_END} kesinliği: kaynak "yılın sonuna kadar / yıldan sonra" der — gün olarak yılın son günü gösterilir.
 */
public final class PqcTimeline {

    private PqcTimeline() {}

    public enum Precision { DAY, YEAR_END }

    /** Bir kilometre taşının sayım kuralı. */
    public enum Rule {
        /** Kök Chrome Root Store'da, CA anahtarı ECDSA P-256 olan zincir ({@link ChromeP256CaRule#AFFECTED}). */
        CHROME_P256,
        /** Yaprakta TLS istemci kimlik doğrulaması (id-kp-clientAuth) — herkese açık, ağdan okunan satırlar. */
        SERVER_AUTH_ONLY,
        /** Sertifika ömrü rejimi (K-C {@link PqcLifetime#REGIMES}) — sonraki yenilemede sığmayacak bilinen sertifikalar. */
        LIFETIME,
        /** Hibrit PQ anahtar değişimi yok (TLS 1.3 yok ya da PQ grup seçilmiyor) — ağ satırları. */
        NO_PQ_KEX,
        /** 112 bit güvenlikli kuantuma açık anahtar (RSA &lt; 3072, EC &lt; 256). */
        QV_112,
        /** Kuantuma açık her anahtar (RSA, EC, EdDSA, DSA). */
        QV_ALL
    }

    public record Milestone(String key, LocalDate date, Precision precision, Rule rule, String lifetimeKey,
                            String sourceUrl) { }

    public static final String CHROME_P256_CA = "CHROME_P256_CA";
    public static final String CRP_SERVER_AUTH_ONLY = "CRP_SERVER_AUTH_ONLY";
    public static final String LIFETIME_200 = "LIFETIME_200";
    public static final String LIFETIME_100 = "LIFETIME_100";
    public static final String LIFETIME_47 = "LIFETIME_47";
    public static final String EU_CRITICAL_2030 = "EU_CRITICAL_2030";
    public static final String NIST_DEPRECATE = "NIST_DEPRECATE";
    public static final String NIST_DISALLOW = "NIST_DISALLOW";

    /**
     * Tarih tablosu (tarih sırası; aynı günde tablo sırası). Kaynaklar (erişim 2026-12-24):
     * <ul>
     *   <li>{@code LIFETIME_*}: CA/Browser Forum Ballot SC-081 (TLS sertifika ömrü 200 → 100 → 47 gün) —
     *       https://cabforum.org/2025/04/11/ballot-sc081v3-introduce-schedule-of-reducing-validity-and-data-reuse-periods/
     *       (tarihler {@link PqcLifetime#REGIMES} ile AYNI; tek kaynak orası).</li>
     *   <li>{@code CHROME_P256_CA}: Chrome Root Program — 15 Mart 2027'den sonra CA anahtarı ECDSA P-256 olan zincirler
     *       ({@link PqcOverviewService#DEADLINE}) — https://googlechrome.github.io/chromerootprogram/</li>
     *   <li>{@code CRP_SERVER_AUTH_ONLY}: Chrome Root Program Policy v1.8 §1.3.2 — 15 Mart 2027'den itibaren abone
     *       sertifikaları yalnız id-kp-serverAuth taşır — https://googlechrome.github.io/chromerootprogram/crp/policy</li>
     *   <li>{@code EU_CRITICAL_2030}: AB koordineli PQC yol haritası (NIS İşbirliği Grubu, 23 Haziran 2025) — kritik
     *       altyapı 2030 sonuna kadar — https://digital-strategy.ec.europa.eu/en/news/eu-reinforces-its-cybersecurity-post-quantum-cryptography</li>
     *   <li>{@code NIST_DEPRECATE} / {@code NIST_DISALLOW}: NIST IR 8547 (nihai, 27 Ekim 2026) — 112 bit kuantuma açık
     *       algoritmalar 2030'dan sonra kullanımdan kalkar, tümü 2035'ten sonra yasak — https://csrc.nist.gov/pubs/ir/8547/final</li>
     * </ul>
     */
    public static final List<Milestone> MILESTONES = List.of(
            new Milestone(LIFETIME_200, PqcLifetime.REGIMES.get(0).from(), Precision.DAY, Rule.LIFETIME, "r200",
                    "https://cabforum.org/2025/04/11/ballot-sc081v3-introduce-schedule-of-reducing-validity-and-data-reuse-periods/"),
            new Milestone(CHROME_P256_CA, PqcOverviewService.DEADLINE, Precision.DAY, Rule.CHROME_P256, null,
                    "https://googlechrome.github.io/chromerootprogram/"),
            new Milestone(CRP_SERVER_AUTH_ONLY, LocalDate.of(2027, 3, 15), Precision.DAY, Rule.SERVER_AUTH_ONLY, null,
                    "https://googlechrome.github.io/chromerootprogram/crp/policy"),
            new Milestone(LIFETIME_100, PqcLifetime.REGIMES.get(1).from(), Precision.DAY, Rule.LIFETIME, "r100",
                    "https://cabforum.org/2025/04/11/ballot-sc081v3-introduce-schedule-of-reducing-validity-and-data-reuse-periods/"),
            new Milestone(LIFETIME_47, PqcLifetime.REGIMES.get(2).from(), Precision.DAY, Rule.LIFETIME, "r47",
                    "https://cabforum.org/2025/04/11/ballot-sc081v3-introduce-schedule-of-reducing-validity-and-data-reuse-periods/"),
            new Milestone(EU_CRITICAL_2030, LocalDate.of(2030, 12, 31), Precision.YEAR_END, Rule.NO_PQ_KEX, null,
                    "https://digital-strategy.ec.europa.eu/en/news/eu-reinforces-its-cybersecurity-post-quantum-cryptography"),
            new Milestone(NIST_DEPRECATE, LocalDate.of(2030, 12, 31), Precision.YEAR_END, Rule.QV_112, null,
                    "https://csrc.nist.gov/pubs/ir/8547/final"),
            new Milestone(NIST_DISALLOW, LocalDate.of(2035, 12, 31), Precision.YEAR_END, Rule.QV_ALL, null,
                    "https://csrc.nist.gov/pubs/ir/8547/final"));

    public static final List<String> KEYS = MILESTONES.stream().map(Milestone::key).toList();

    /** EKU adları {@code CertificateFacts.EKU_NAMES} — istemci kimlik doğrulaması. */
    static final String EKU_CLIENT_AUTH = "TLS Web Client";

    /** Bir satırın bir kuralda hükmü: SAYILIR, SAYILMAZ, BİLİNMİYOR ya da KAPSAM DIŞI. */
    enum Verdict { COUNT, CLEAR, UNKNOWN, NA }

    /** Saf hüküm (lifetime hariç — o K-C özetinden gelir). */
    static Verdict verdict(Rule rule, CertificateDto c) {
        String level = c.getPqcLevel();
        boolean uploaded = PqcReadiness.NOT_APPLICABLE.equals(level);
        return switch (rule) {
            case CHROME_P256 -> {
                String cp = c.pqcChainValue();
                if (ChromeP256CaRule.AFFECTED.equals(cp)) yield Verdict.COUNT;
                if (ChromeP256CaRule.OK.equals(cp) || ChromeP256CaRule.PRIVATE.equals(cp)) yield Verdict.CLEAR;
                yield Verdict.UNKNOWN;
            }
            case SERVER_AUTH_ONLY -> {
                if (uploaded || ChromeP256CaRule.PRIVATE.equals(c.pqcChainValue())) yield Verdict.NA;
                List<String> eku = c.getExtKeyUsage();
                if (eku == null || eku.isEmpty()) yield Verdict.UNKNOWN;
                yield eku.contains(EKU_CLIENT_AUTH) ? Verdict.COUNT : Verdict.CLEAR;
            }
            case NO_PQ_KEX -> {
                if (uploaded) yield Verdict.NA;
                List<String> rs = c.getPqcReasons() == null ? List.of() : c.getPqcReasons();
                if (rs.contains(PqcReadiness.R_NO_PQ_KEX) || rs.contains(PqcReadiness.R_NO_TLS13)) yield Verdict.COUNT;
                if (rs.contains(PqcReadiness.R_KEX_UNMEASURED) || c.pqcKexGroupValue() == null
                        || c.pqcKexGroupValue().isBlank()) yield Verdict.UNKNOWN;
                yield Verdict.CLEAR;
            }
            case QV_112, QV_ALL -> {
                CryptoClassifier.KeyBucket kb = CryptoClassifier.keyBucket(c.getPublicKeyAlgorithm(), c.getPublicKeySize());
                CryptoClassifier.PqcStatus st = CryptoClassifier.pqcStatus(kb,
                        CryptoClassifier.sigHash(c.getSignatureAlgorithm()));
                if (st == CryptoClassifier.PqcStatus.UNKNOWN) yield Verdict.UNKNOWN;
                if (st != CryptoClassifier.PqcStatus.VULNERABLE) yield Verdict.CLEAR;
                if (rule == Rule.QV_ALL) yield Verdict.COUNT;
                yield weak112(kb) == null ? Verdict.UNKNOWN : (weak112(kb) ? Verdict.COUNT : Verdict.CLEAR);
            }
            case LIFETIME -> Verdict.NA;
        };
    }

    /** 112 bit güvenlik: RSA 2048 (ve altı), P-256 altı EC. {@code null} = boy bilinmiyor. */
    static Boolean weak112(CryptoClassifier.KeyBucket kb) {
        return switch (kb) {
            case RSA_1024, RSA_LT2048, RSA_2048 -> true;
            case RSA_3072, RSA_4096, EC_P256, EC_P384, EC_P521, ED25519, ED448 -> false;
            case RSA_OTHER, EC_OTHER, DSA -> null;
            default -> null;
        };
    }

    /** Özet geçişinde satır satır toplanır. */
    public static final class Tally {
        private final Map<String, int[]> counts = new LinkedHashMap<>();   // [count, unknown, accepted, considered]

        public Tally() {
            for (Milestone m : MILESTONES) counts.put(m.key(), new int[4]);
        }

        /** @param accepted satırın bitmemiş bir kabul edilmiş riski var mı */
        public void add(CertificateDto c, boolean accepted) {
            if (c == null) return;
            for (Milestone m : MILESTONES) {
                if (m.rule() == Rule.LIFETIME) continue;
                Verdict v = verdict(m.rule(), c);
                if (v == Verdict.NA) continue;
                int[] a = counts.get(m.key());
                a[3]++;
                if (v == Verdict.UNKNOWN) a[1]++;
                else if (v == Verdict.COUNT) {
                    if (accepted) a[2]++;
                    else a[0]++;
                }
            }
        }

        /**
         * Çıktı bloğu. {@code lifetime} = K-C özetinin {@code lifetime} bloğu (null = yazılmadı → ömür satırlarının sayısı
         * bilinmiyor, null). Kabul edilmiş risk ömür satırlarına uygulanmaz ({@code accepted} null).
         */
        public Map<String, Object> toMap(LocalDate today, Map<String, Object> lifetime) {
            return toMap(today, lifetime, true);
        }

        /**
         * @param acceptedKnown kabul edilmiş risk kaydı okunabildi mi — {@code false} (kayıt servisi yok ya da okunamadı) →
         *                      {@code accepted} {@code null} (bilinmiyor; asla 0)
         */
        @SuppressWarnings("unchecked")
        public Map<String, Object> toMap(LocalDate today, Map<String, Object> lifetime, boolean acceptedKnown) {
            Map<String, Map<String, Object>> regimes = new LinkedHashMap<>();
            Integer lifetimeUnknown = null;
            boolean lifetimeOk = false;
            if (lifetime != null && lifetime.get("regimes") instanceof List<?> rs) {
                lifetimeOk = true;
                if (lifetime.get("unknown") instanceof Number n) lifetimeUnknown = n.intValue();
                for (Object o : rs) if (o instanceof Map<?, ?> r && r.get("key") != null) regimes.put(String.valueOf(r.get("key")), (Map<String, Object>) r);
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (Milestone m : MILESTONES) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("key", m.key());
                row.put("date", m.date().toString());
                row.put("precision", m.precision().name());
                row.put("in_force", !today.isBefore(m.date()));
                row.put("days_left", ChronoUnit.DAYS.between(today, m.date()));
                row.put("source_url", m.sourceUrl());
                if (m.rule() == Rule.LIFETIME) {
                    Map<String, Object> r = regimes.get(m.lifetimeKey());
                    Object over = r == null ? null : r.get("over");
                    row.put("count", lifetimeOk && over instanceof Number n ? n.intValue() : null);
                    row.put("unknown", lifetimeOk ? lifetimeUnknown : null);
                    row.put("accepted", null);
                } else {
                    int[] a = counts.get(m.key());
                    row.put("count", a[0]);
                    row.put("unknown", a[1]);
                    row.put("accepted", acceptedKnown ? a[2] : null);
                    row.put("considered", a[3]);
                }
                out.add(row);
            }
            Map<String, Object> block = new LinkedHashMap<>();
            // Europe/Istanbul bugünü: istemci "kaç gün kaldı" / hatırlatma ön dolgusunu tarayıcının saatine göre değil bununla
            // hesaplar (inceleme 2026-12-31; alan yoksa — eski sunucu — istemci kendi İstanbul gününe düşer)
            block.put("today", today.toString());
            block.put("milestones", out);
            return block;
        }
    }
}
