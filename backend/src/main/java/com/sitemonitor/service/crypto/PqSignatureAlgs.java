package com.sitemonitor.service.crypto;

import java.security.Signature;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Kuantum sonrası (PQ) İMZA algoritmalarının tanınması (2026-12-24, kuantum geçişi paket K-A madde 4). YALNIZ BİLGİ:
 * hiçbir güven, seviye ya da alarm kararı bunu okumaz; özel PKI'da ML-DSA / SLH-DSA ile imzalanmış sertifikaları
 * "PQ imza" olarak etiketlemek için.
 *
 * <p>Tanıma iki yoldan: JVM'in verdiği ad ({@code X509Certificate#getSigAlgName} — JDK 24+ ML-DSA'yı adıyla verir) ya
 * da ad bilinmediğinde dönen noktalı OID. OID'ler NIST CSOR "Computer Security Objects Register" imza yayından
 * ({@code 2.16.840.1.101.3.4.3}, 2026-12-24 doğrulandı; RFC 9881 ML-DSA, RFC 9909 SLH-DSA sertifika profilleri):
 * <ul>
 *   <li>{@code .17 / .18 / .19} = id-ml-dsa-44 / -65 / -87</li>
 *   <li>{@code .20 … .31} = id-slh-dsa-sha2-128s, -128f, -192s, -192f, -256s, -256f, id-slh-dsa-shake-128s, -128f,
 *       -192s, -192f, -256s, -256f</li>
 *   <li>{@code .32 / .33 / .34} = id-hash-ml-dsa-44 / -65 / -87-with-sha512</li>
 *   <li>{@code .35 … .46} = id-hash-slh-dsa-* (parametre adı burada genel "HashSLH-DSA" — tahmin edilmez)</li>
 * </ul>
 * Ön-standart Dilithium / SPHINCS+ OID'leri bilerek TANINMAZ (ML-DSA / SLH-DSA değiller).
 */
public final class PqSignatureAlgs {

    public static final String ML_DSA = "ML-DSA";
    public static final String SLH_DSA = "SLH-DSA";
    /** Aile adları (kalıcı; istemci aynası {@code pqcModel.PQ_SIGNATURE_FAMILIES}). */
    public static final List<String> FAMILIES = List.of(ML_DSA, SLH_DSA);

    /** NIST imza yayı. */
    static final String NIST_SIG_ARC = "2.16.840.1.101.3.4.3.";

    private static final Map<Integer, String> LABELS = Map.ofEntries(
            Map.entry(17, "ML-DSA-44"), Map.entry(18, "ML-DSA-65"), Map.entry(19, "ML-DSA-87"),
            Map.entry(20, "SLH-DSA-SHA2-128s"), Map.entry(21, "SLH-DSA-SHA2-128f"),
            Map.entry(22, "SLH-DSA-SHA2-192s"), Map.entry(23, "SLH-DSA-SHA2-192f"),
            Map.entry(24, "SLH-DSA-SHA2-256s"), Map.entry(25, "SLH-DSA-SHA2-256f"),
            Map.entry(26, "SLH-DSA-SHAKE-128s"), Map.entry(27, "SLH-DSA-SHAKE-128f"),
            Map.entry(28, "SLH-DSA-SHAKE-192s"), Map.entry(29, "SLH-DSA-SHAKE-192f"),
            Map.entry(30, "SLH-DSA-SHAKE-256s"), Map.entry(31, "SLH-DSA-SHAKE-256f"),
            Map.entry(32, "HashML-DSA-44"), Map.entry(33, "HashML-DSA-65"), Map.entry(34, "HashML-DSA-87"));

    /** Ad / OID başına "bu JVM doğrulayabilir mi" önbelleği (anahtar yalnız tanınan algoritmalar; tavanlı). */
    private static final Map<String, Boolean> VERIFIABLE = new ConcurrentHashMap<>();
    private static final int VERIFIABLE_CACHE_MAX = 64;
    private static final int MAX_NAME = 60;

    private PqSignatureAlgs() {
    }

    /** Tanınan PQ imza: aile + gösterim etiketi. */
    public record Match(String family, String label) {
    }

    /**
     * SAF: imza algoritması adı ya da noktalı OID → PQ imza eşleşmesi; tanınmayan / boş / fazla uzun → {@code null}.
     */
    public static Match of(String sigAlg) {
        if (sigAlg == null) return null;
        String v = sigAlg.trim();
        if (v.isEmpty() || v.length() > MAX_NAME) return null;
        if (v.startsWith("OID.")) v = v.substring(4);
        if (v.startsWith(NIST_SIG_ARC)) {
            String tail = v.substring(NIST_SIG_ARC.length());
            int arc = parseArc(tail);
            if (arc < 0) return null;
            String label = LABELS.get(arc);
            if (label != null) return new Match(arc <= 19 || (arc >= 32 && arc <= 34) ? ML_DSA : SLH_DSA, label);
            if (arc >= 35 && arc <= 46) return new Match(SLH_DSA, "HashSLH-DSA");
            return null;
        }
        String u = v.toUpperCase(Locale.ROOT).replace('_', '-');
        String compact = u.replace("-", "");
        if (compact.contains("MLDSA")) return new Match(ML_DSA, v);
        if (compact.contains("SLHDSA")) return new Match(SLH_DSA, v);
        return null;
    }

    /** SAF: yalnız aile ({@link #FAMILIES} üyesi) ya da null. */
    public static String family(String sigAlg) {
        Match m = of(sigAlg);
        return m == null ? null : m.family();
    }

    /**
     * Bu JVM'deki sağlayıcılar bu imza algoritmasını doğrulayabilir mi ({@link Signature#getInstance} ile, sonuç
     * önbellekli). PQ imza değilse {@code null}. "Hayır" = sertifika zinciri bu sunucuda doğrulanamaz; güven kuralı yine
     * bugünkü gibi işler (doğrulanamayan bağ güvenilir sayılmaz).
     */
    public static Boolean verifiable(String sigAlg) {
        Match m = of(sigAlg);
        if (m == null) return null;
        String key = sigAlg.trim();
        Boolean cached = VERIFIABLE.get(key);
        if (cached != null) return cached;
        boolean ok = tryInstance(key) || tryInstance(m.label());
        if (VERIFIABLE.size() < VERIFIABLE_CACHE_MAX) VERIFIABLE.put(key, ok);
        return ok;
    }

    private static boolean tryInstance(String name) {
        try {
            Signature.getInstance(name);
            return true;
        } catch (Exception | LinkageError e) {
            return false;
        }
    }

    private static int parseArc(String tail) {
        if (tail.isEmpty() || tail.length() > 3) return -1;
        int n = 0;
        for (int i = 0; i < tail.length(); i++) {
            char c = tail.charAt(i);
            if (c < '0' || c > '9') return -1;
            n = n * 10 + (c - '0');
        }
        return n;
    }

    /** Harita alanları: {@code pq_signature} (etiket) + {@code pq_signature_family} + {@code pq_signature_verifiable}. */
    public static void put(Map<String, Object> m, String sigAlg) {
        Match match = of(sigAlg);
        if (match == null) return;
        m.put("pq_signature", match.label());
        m.put("pq_signature_family", match.family());
        m.put("pq_signature_verifiable", verifiable(sigAlg));
    }
}
