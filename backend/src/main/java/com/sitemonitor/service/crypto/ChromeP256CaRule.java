package com.sitemonitor.service.crypto;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.math.BigInteger;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.security.auth.x500.X500Principal;

/**
 * Chrome'un 15 Mart 2027 kuralı (Chrome Security Team, "Keeping HTTPS connections safe in Chrome", 2026-12-03):
 * "As of March 15, 2027, Chrome intends to stop trusting Certification Authority (CA) keys using ECDSA P-256" —
 * zinciri P-256 anahtarlı bir CA'ya çıkan site tam sayfa uyarı alır; yeni sertifika P-256 OLMAYAN bir CA'dan
 * alınmalıdır.
 *
 * <p><b>Kapsam (bilerek temkinli):</b> duyuru "CA anahtarı" der, kök / ara ayrımı yapmaz; bu yüzden zincirdeki HER CA
 * sertifikası (sunucunun gönderdiği ara sertifikalar + sunucu göndermediyse JDK güven deposunda adı ve imzası eşleşen
 * kök) değerlendirilir. Yaprak (sunucunun kendi) anahtarı kurala girmez — duyuru onu yalnız ÖNERİR.
 * <ul>
 *   <li>{@code AFFECTED} — en az bir CA anahtarı P-256 (secp256r1); {@link Result#subjects()} o CA'ların adları.</li>
 *   <li>{@code OK} — sunulan zincirde CA vardı ve hiçbiri P-256 değil.</li>
 *   <li>{@code UNKNOWN} — sunucu yalnız yaprağı gönderdi ve kök güven deposunda bulunamadı (hüküm uydurulmaz).</li>
 * </ul>
 */
public final class ChromeP256CaRule {

    /** Kuralın Chrome'da yürürlüğe girdiği an (00:00 UTC). */
    public static final Instant ENFORCEMENT = Instant.parse("2027-03-15T00:00:00Z");

    public static final String AFFECTED = "AFFECTED";
    public static final String OK = "OK";
    public static final String UNKNOWN = "UNKNOWN";

    /** NIST P-256 (secp256r1) grup mertebesi — eğri adından bağımsız, kesin kimlik. */
    static final BigInteger P256_ORDER =
            new BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

    private static volatile Map<X500Principal, List<X509Certificate>> anchors;

    public record Result(String status, List<String> subjects) {}

    private ChromeP256CaRule() {}

    /** Sunucunun gönderdiği zincirden hüküm ({@code served[0]} yaprak). Hata fırlatmaz. */
    public static Result evaluate(Certificate[] served) {
        if (served == null || served.length == 0) return new Result(UNKNOWN, List.of());
        List<X509Certificate> chain = new ArrayList<>();
        for (Certificate c : served) {
            if (c instanceof X509Certificate x) chain.add(x);
        }
        return evaluate(chain, anchors());
    }

    /** SAF çekirdek (test edilebilir): {@code chain[0]} yaprak; {@code trustAnchors} ada göre kökler. */
    static Result evaluate(List<X509Certificate> chain, Map<X500Principal, List<X509Certificate>> trustAnchors) {
        if (chain == null || chain.isEmpty()) return new Result(UNKNOWN, List.of());
        List<String> affected = new ArrayList<>();
        boolean sawCa = false;
        for (int i = 1; i < chain.size(); i++) {
            sawCa = true;
            if (isP256(chain.get(i).getPublicKey())) affected.add(name(chain.get(i)));
        }
        X509Certificate top = chain.get(chain.size() - 1);
        boolean topSelfSigned = top.getSubjectX500Principal().equals(top.getIssuerX500Principal());
        if (!topSelfSigned || chain.size() == 1) {
            X509Certificate root = findIssuer(top, trustAnchors);
            if (root != null) {
                sawCa = true;
                if (isP256(root.getPublicKey())) affected.add(name(root));
            }
        }
        if (!affected.isEmpty()) return new Result(AFFECTED, List.copyOf(affected));
        return new Result(sawCa ? OK : UNKNOWN, List.of());
    }

    /** Anahtar ECDSA P-256 mı (mertebe karşılaştırması; brainpoolP256 vb. P-256 sayılmaz). */
    static boolean isP256(PublicKey key) {
        return key instanceof ECPublicKey ec && ec.getParams() != null && P256_ORDER.equals(ec.getParams().getOrder());
    }

    private static X509Certificate findIssuer(X509Certificate cert, Map<X500Principal, List<X509Certificate>> anchors) {
        if (anchors == null) return null;
        for (X509Certificate candidate : anchors.getOrDefault(cert.getIssuerX500Principal(), List.of())) {
            try {
                cert.verify(candidate.getPublicKey());
                return candidate;
            } catch (Exception ignored) {
                // aynı adlı başka kök (yeniden anahtarlanmış) — sıradakini dene
            }
        }
        return null;
    }

    private static String name(X509Certificate c) {
        return c.getSubjectX500Principal().getName(X500Principal.RFC2253);
    }

    /** JDK varsayılan güven deposu, ada göre (bir kez, tembel). Okunamazsa boş. */
    private static Map<X500Principal, List<X509Certificate>> anchors() {
        Map<X500Principal, List<X509Certificate>> a = anchors;
        if (a != null) return a;
        synchronized (ChromeP256CaRule.class) {
            if (anchors != null) return anchors;
            Map<X500Principal, List<X509Certificate>> m = new HashMap<>();
            try {
                TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init((KeyStore) null);
                for (TrustManager tm : tmf.getTrustManagers()) {
                    if (tm instanceof X509TrustManager x) {
                        for (X509Certificate c : x.getAcceptedIssuers()) {
                            m.computeIfAbsent(c.getSubjectX500Principal(), k -> new ArrayList<>()).add(c);
                        }
                    }
                }
            } catch (Exception ignored) {
                // güven deposu yok → yalnız sunulan CA'lar değerlendirilir
            }
            anchors = Collections.unmodifiableMap(m);
            return anchors;
        }
    }
}
