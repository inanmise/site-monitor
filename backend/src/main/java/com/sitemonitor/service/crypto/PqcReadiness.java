package com.sitemonitor.service.crypto;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Bir uç noktanın kuantum geçişi hazırlık seviyesi (2026-12-11, kuantum geçişi paket A). SAF, okuma anında hesaplanır
 * (DB'ye yazılmaz) — kural değişirse eski kayıtlar da yeni kuralla okunur.
 *
 * <p>Seviyeler (kötüden iyiye; {@link #LEVELS} sırası kalıcı):
 * <ul>
 *   <li>{@code CRITICAL} — zincir Chrome Root Store'a bağlı ve bir CA anahtarı ECDSA P-256: 15 Mart 2027'den sonra Chrome
 *       tam sayfa uyarı gösterir ({@link ChromeP256CaRule#AFFECTED}).</li>
 *   <li>{@code RISK} — sunucu TLS 1.3 ya da hibrit kuantum sonrası anahtar değişimi (X25519MLKEM768) sunmuyor:
 *       "bugün kaydet, yarın çöz" riski.</li>
 *   <li>{@code PARTIAL} — anahtar değişimi hazır, zincir temiz; yalnız sunucunun kendi anahtarı P-256 (Chrome önerir,
 *       zorlamaz).</li>
 *   <li>{@code READY} — PQ anahtar değişimi var, zincir temiz.</li>
 *   <li>{@code UNKNOWN} — karar için gereken ölçüm yok (anahtar değişimi ölçülmedi / okunamadı, zincir hükmü yok).
 *       Bilinmeyen ASLA hazır sayılmaz.</li>
 *   <li>{@code NOT_APPLICABLE} — yüklenen (elle) sertifika: anahtar değişimi ölçülemez; yalnız zincir hükmü sayılır
 *       (zincir etkileniyorsa yine {@code CRITICAL}).</li>
 * </ul>
 *
 * <p>Nedenler ({@link #REASONS} sırası kalıcı, UI {@code pqc.reason.<KOD>}):
 * {@code CHROME_P256_CA}, {@code NO_TLS13}, {@code NO_PQ_KEX}, {@code LEAF_P256}, {@code KEX_UNMEASURED},
 * {@code CHAIN_UNKNOWN}, {@code PRIVATE_PKI}, {@code LARGE_HELLO_DROPPED} (2026-12-12, paket F4: hibrit ClientHello yolda
 * düşürülüyor — küçük klasik ClientHello cevap alıyor; {@code RISK}).
 */
public final class PqcReadiness {

    public static final String CRITICAL = "CRITICAL";
    public static final String RISK = "RISK";
    public static final String PARTIAL = "PARTIAL";
    public static final String READY = "READY";
    public static final String UNKNOWN = "UNKNOWN";
    public static final String NOT_APPLICABLE = "NOT_APPLICABLE";

    /** Kötüden iyiye; bilinmeyen ve uygulanmaz sonda. Sıra kalıcı (UI süzgeci ve grafik sırası). */
    public static final List<String> LEVELS = List.of(CRITICAL, RISK, PARTIAL, READY, UNKNOWN, NOT_APPLICABLE);

    public static final String R_CHROME_P256_CA = "CHROME_P256_CA";
    public static final String R_NO_TLS13 = "NO_TLS13";
    public static final String R_NO_PQ_KEX = "NO_PQ_KEX";
    public static final String R_LEAF_P256 = "LEAF_P256";
    public static final String R_KEX_UNMEASURED = "KEX_UNMEASURED";
    public static final String R_CHAIN_UNKNOWN = "CHAIN_UNKNOWN";
    public static final String R_PRIVATE_PKI = "PRIVATE_PKI";
    public static final String R_LARGE_HELLO_DROPPED = "LARGE_HELLO_DROPPED";

    public static final List<String> REASONS = List.of(R_CHROME_P256_CA, R_NO_TLS13, R_NO_PQ_KEX, R_LEAF_P256,
            R_KEX_UNMEASURED, R_CHAIN_UNKNOWN, R_PRIVATE_PKI, R_LARGE_HELLO_DROPPED);

    /** @param level  {@link #LEVELS} üyesi
     *  @param reasons {@link #REASONS} sırasında, tekrarsız */
    public record Result(String level, List<String> reasons) {}

    private PqcReadiness() {}

    /**
     * @param chromeP256   {@link ChromeP256CaRule} hükmü (null = ölçülmedi)
     * @param pqKex        {@link PqKeyExchangeProbe.Result} adı (null = ölçülmedi)
     * @param tls13        TLS 1.3 seçildi mi (null = bilinmiyor)
     * @param leafKeyAlg   yaprak açık anahtar algoritması ("EC", "RSA"…; null = bilinmiyor)
     * @param leafKeySize  yaprak anahtar boyu (bit; null = bilinmiyor)
     * @param manual       yüklenen (elle) sertifika mı
     */
    public static Result evaluate(String chromeP256, String pqKex, Boolean tls13, String leafKeyAlg,
                                  Integer leafKeySize, boolean manual) {
        return evaluate(chromeP256, pqKex, tls13, leafKeyAlg, leafKeySize, manual, null);
    }

    /**
     * @param helloCompat büyük (hibrit) ClientHello uyumu ({@link PqKeyExchangeProbe#COMPAT_OK} / {@code failed} /
     *                    {@code unknown}; null = ölçülmedi). Yalnız {@code failed} sayılır: {@link #R_LARGE_HELLO_DROPPED}
     *                    → {@link #RISK}; anahtar değişimi o zaman ölçülemediği için {@link #R_KEX_UNMEASURED} yazılmaz
     *                    (düşürme nedeni zaten söyleniyor).
     */
    public static Result evaluate(String chromeP256, String pqKex, Boolean tls13, String leafKeyAlg,
                                  Integer leafKeySize, boolean manual, String helloCompat) {
        String chain = norm(chromeP256);
        String kex = norm(pqKex);
        List<String> reasons = new ArrayList<>();
        boolean affected = ChromeP256CaRule.AFFECTED.equals(chain);
        if (affected) reasons.add(R_CHROME_P256_CA);
        boolean noTls13 = !manual && Boolean.FALSE.equals(tls13);
        if (noTls13) reasons.add(R_NO_TLS13);
        boolean noPq = !manual && !noTls13 && PqKeyExchangeProbe.Result.NOT_SUPPORTED.name().equals(kex);
        if (noPq) reasons.add(R_NO_PQ_KEX);
        boolean leafP256 = leafKeyAlg != null && leafKeySize != null && leafKeySize == 256
                && (leafKeyAlg.equalsIgnoreCase("EC") || leafKeyAlg.equalsIgnoreCase("ECDSA"));
        if (leafP256) reasons.add(R_LEAF_P256);
        boolean helloDropped = !manual && PqKeyExchangeProbe.COMPAT_FAILED.equalsIgnoreCase(
                helloCompat == null ? "" : helloCompat.trim());
        boolean kexUnknown = !manual && !noTls13 && !noPq && !helloDropped
                && !PqKeyExchangeProbe.Result.SUPPORTED.name().equals(kex);
        if (kexUnknown) reasons.add(R_KEX_UNMEASURED);
        boolean chainUnknown = chain == null || ChromeP256CaRule.UNKNOWN.equals(chain);
        if (chainUnknown) reasons.add(R_CHAIN_UNKNOWN);
        if (ChromeP256CaRule.PRIVATE.equals(chain)) reasons.add(R_PRIVATE_PKI);
        if (helloDropped) reasons.add(R_LARGE_HELLO_DROPPED);

        String level;
        if (affected) level = CRITICAL;
        else if (manual) level = chainUnknown ? UNKNOWN : NOT_APPLICABLE;
        else if (noTls13 || noPq || helloDropped) level = RISK;
        else if (kexUnknown || chainUnknown) level = UNKNOWN;
        else if (leafP256) level = PARTIAL;
        else level = READY;
        return new Result(level, List.copyOf(reasons));
    }

    private static String norm(String s) {
        return s == null || s.isBlank() ? null : s.trim().toUpperCase(Locale.ROOT);
    }
}
