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
 * Chrome'un 15 Mart 2027 kuralı (Chrome Security Team, "Keeping HTTPS connections safe in Chrome", 2026-12-03,
 * 2026-12-11 güncellemesi): "As of March 15, 2027, Chrome intends to stop trusting Certification Authority (CA) keys
 * using ECDSA P-256" — zinciri P-256 anahtarlı bir CA'ya çıkan site tam sayfa uyarı alır. 11 Aralık güncellemesi:
 * kural YALNIZ Chrome Root Store köküne zincirlenen sertifikalara uygulanır; kurum içi (özel) PKI'daki P-256 kök / ara
 * CA'lar engellenmez.
 *
 * <p><b>Kapsam:</b> zincirdeki HER CA (sunucunun gönderdiği ara sertifikalar + sunucu göndermediyse adı ve imzası eşleşen
 * kök) değerlendirilir. Yaprak (sunucunun kendi) anahtarı kurala girmez — duyuru onu yalnız ÖNERİR.
 * <ul>
 *   <li>{@code AFFECTED} — zincir Chrome Root Store'a bağlı ve en az bir CA anahtarı P-256; {@link Result#subjects()} o
 *       CA'ların adları, {@link Result#link()} hangi halka ({@code INTERMEDIATE} / {@code ROOT} / {@code BOTH}).</li>
 *   <li>{@code OK} — zincir Chrome Root Store'a bağlı, hiçbir CA P-256 değil.</li>
 *   <li>{@code PRIVATE} — zincir bilinen ama Chrome Root Store'da OLMAYAN bir köke çıkıyor (kurum içi PKI): kural
 *       uygulanmaz. {@link Result#subjects()} varsa bilgi amaçlı (özel zincirde de P-256 CA'lar).</li>
 *   <li>{@code UNKNOWN} — kök bulunamadı ya da Chrome kataloğu okunamadı (hüküm uydurulmaz).</li>
 * </ul>
 */
public final class ChromeP256CaRule {

    /** Kuralın Chrome'da yürürlüğe girdiği an (00:00 UTC). */
    public static final Instant ENFORCEMENT = Instant.parse("2027-03-15T00:00:00Z");

    public static final String AFFECTED = "AFFECTED";
    public static final String OK = "OK";
    public static final String PRIVATE = "PRIVATE";
    public static final String UNKNOWN = "UNKNOWN";

    /** Etkilenen halka (DB {@code chrome_p256_ca_link}). */
    public static final String LINK_INTERMEDIATE = "INTERMEDIATE";
    public static final String LINK_ROOT = "ROOT";
    public static final String LINK_BOTH = "BOTH";

    /** NIST P-256 (secp256r1) grup mertebesi — eğri adından bağımsız, kesin kimlik. */
    static final BigInteger P256_ORDER =
            new BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

    private static volatile Map<X500Principal, List<X509Certificate>> anchors;

    /**
     * @param status  {@code AFFECTED} / {@code OK} / {@code PRIVATE} / {@code UNKNOWN}
     * @param subjects P-256 anahtarlı CA adları (RFC 2253)
     * @param link    hangi halka P-256 — yalnız subjects doluyken; aksi hâlde null
     */
    public record Result(String status, List<String> subjects, String link) {
        public Result(String status, List<String> subjects) {
            this(status, subjects, null);
        }
    }

    private ChromeP256CaRule() {}

    /** Sunucunun gönderdiği zincirden hüküm ({@code served[0]} yaprak); bilinen kökler = JDK güven deposu. */
    public static Result evaluate(Certificate[] served) {
        return evaluate(served, List.of());
    }

    /**
     * Sunucunun gönderdiği zincirden hüküm; {@code extraRoots} kurumun ek güven kökleri (TrustEvaluator kurum CA
     * paketi) — "bilinen ama Chrome'da olmayan kök" = özel PKI kararını verebilmek için. Hata fırlatmaz.
     */
    public static Result evaluate(Certificate[] served, List<X509Certificate> extraRoots) {
        if (served == null || served.length == 0) return new Result(UNKNOWN, List.of());
        List<X509Certificate> chain = new ArrayList<>();
        for (Certificate c : served) {
            if (c instanceof X509Certificate x) chain.add(x);
        }
        try {
            return evaluate(chain, withExtra(anchors(), extraRoots), ChromeRootStore.get());
        } catch (RuntimeException e) {
            return new Result(UNKNOWN, List.of());
        }
    }

    /** Uygulamanın tuttuğu bir zincirden (yüklenen sertifika, {@code chain[0]} yaprak) hüküm. */
    public static Result evaluateChain(List<X509Certificate> chain, List<X509Certificate> extraRoots) {
        if (chain == null || chain.isEmpty()) return new Result(UNKNOWN, List.of());
        try {
            return evaluate(chain, withExtra(anchors(), extraRoots), ChromeRootStore.get());
        } catch (RuntimeException e) {
            return new Result(UNKNOWN, List.of());
        }
    }

    /** Test kolaylığı: verilen kökler HEM bilinen kök HEM Chrome kökü sayılır (eski iki parametreli davranış). */
    static Result evaluate(List<X509Certificate> chain, Map<X500Principal, List<X509Certificate>> trustAnchors) {
        List<X509Certificate> all = new ArrayList<>();
        if (trustAnchors != null) trustAnchors.values().forEach(all::addAll);
        return evaluate(chain, trustAnchors, new ChromeRootStore(all));
    }

    /**
     * SAF çekirdek: {@code chain[0]} yaprak; {@code knownRoots} ada göre bilinen kökler (JDK + kurum); {@code chrome}
     * Chrome Root Store kataloğu.
     */
    static Result evaluate(List<X509Certificate> chain, Map<X500Principal, List<X509Certificate>> knownRoots,
                           ChromeRootStore chrome) {
        if (chain == null || chain.isEmpty()) return new Result(UNKNOWN, List.of());
        List<String> affected = new ArrayList<>();
        boolean rootP256 = false, interP256 = false;
        boolean chromeAnchored = false;
        for (int i = 1; i < chain.size(); i++) {
            X509Certificate ca = chain.get(i);
            if (chrome != null && chrome.contains(ca)) chromeAnchored = true;   // sunulan kök / çapraz imzalı kopya
            if (isP256(ca.getPublicKey())) {
                affected.add(name(ca));
                if (selfSigned(ca)) rootP256 = true;
                else interP256 = true;
            }
        }
        X509Certificate top = chain.get(chain.size() - 1);
        X509Certificate root = null;
        if (selfSigned(top) && chain.size() > 1) {
            root = top;
        } else if (!selfSigned(top)) {
            root = chrome == null ? null : findIssuer(top, chrome.byName());
            if (root != null) chromeAnchored = true;
            if (root == null) root = findIssuer(top, knownRoots);
            if (root != null && isP256(root.getPublicKey())) {
                affected.add(name(root));
                rootP256 = true;
            }
        } else {
            root = top;                                   // kendinden imzalı yaprak: Chrome kökü değil
        }
        if (root != null && chrome != null && chrome.contains(root)) chromeAnchored = true;
        String link = !affected.isEmpty() ? (rootP256 && interP256 ? LINK_BOTH : rootP256 ? LINK_ROOT : LINK_INTERMEDIATE) : null;
        if (chromeAnchored) {
            return affected.isEmpty() ? new Result(OK, List.of()) : new Result(AFFECTED, List.copyOf(affected), link);
        }
        if (root == null || chrome == null || !chrome.loaded()) return new Result(UNKNOWN, List.of());
        return new Result(PRIVATE, List.copyOf(affected), link);
    }

    /** Anahtar ECDSA P-256 mı (mertebe karşılaştırması; brainpoolP256 vb. P-256 sayılmaz). */
    static boolean isP256(PublicKey key) {
        return key instanceof ECPublicKey ec && ec.getParams() != null && P256_ORDER.equals(ec.getParams().getOrder());
    }

    private static boolean selfSigned(X509Certificate c) {
        return c.getSubjectX500Principal().equals(c.getIssuerX500Principal());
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

    private static Map<X500Principal, List<X509Certificate>> withExtra(Map<X500Principal, List<X509Certificate>> base,
                                                                     List<X509Certificate> extra) {
        if (extra == null || extra.isEmpty()) return base;
        Map<X500Principal, List<X509Certificate>> m = new HashMap<>();
        base.forEach((k, v) -> m.put(k, new ArrayList<>(v)));
        for (X509Certificate c : extra) {
            if (c != null) m.computeIfAbsent(c.getSubjectX500Principal(), k -> new ArrayList<>()).add(c);
        }
        return m;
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
                // güven deposu yok → yalnız sunulan CA'lar ve Chrome kataloğu
            }
            anchors = Collections.unmodifiableMap(m);
            return anchors;
        }
    }
}
