package com.sitemonitor.service.crypto;

import lombok.extern.slf4j.Slf4j;

import javax.security.auth.x500.X500Principal;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Chrome Root Store kataloğu (2026-12-11, Kuantum Geçişi paketi A): uygulamaya gömülü, tarihli kök listesi
 * ({@code crypto/chrome-root-store.pem}, Chromium {@code root_store.certs}, version_major {@value #VERSION}).
 *
 * <p><b>Neden:</b> Chrome'un 15 Mart 2027 ECDSA P-256 CA kuralı 11 Aralık güncellemesiyle YALNIZ Chrome Root Store'a
 * zincirlenen sertifikalara uygulanır — kurum içi (özel) PKI etkilenmez. JDK güven deposu bu soruya cevap değildir
 * (Chrome'da olmayan kökler içerir, kurum kökünü içermez). Yenileme: {@code scripts/refresh-chrome-root-store.sh}.
 *
 * <p>Ayrıştırma bağımlılıksız ve doğrusaldır (yalnız BEGIN / END işaretleri arası); okunamazsa katalog BOŞ döner ve
 * kural "Chrome'a bağlı" diyemediği için {@code UNKNOWN}/{@code PRIVATE} üretir — sessizce "etkilenmez" demez:
 * {@link #loaded()} false iken kural hüküm vermez (bkz. {@link ChromeP256CaRule}).
 */
@Slf4j
public final class ChromeRootStore {

    public static final int VERSION = 45;
    public static final String RETRIEVED = "2026-12-11";
    /**
     * Katalog tazeliği (2026-12-12, paket F3): gömülü liste bu kadar günden eskiyse Sistem Sağlığı uyarır — Chrome kök
     * listesini yılda birkaç kez günceller; yenileme {@code scripts/refresh-chrome-root-store.sh} + yeni sürüm.
     */
    public static final int STALE_AFTER_DAYS = 90;
    static final String RESOURCE = "/crypto/chrome-root-store.pem";
    private static final int MAX_CERTS = 1_000;

    private static volatile ChromeRootStore instance;

    private final Map<X500Principal, List<X509Certificate>> byName;
    private final Set<String> fingerprints;
    private final Set<String> subjectKeys;

    ChromeRootStore(List<X509Certificate> roots) {
        Map<X500Principal, List<X509Certificate>> m = new HashMap<>();
        Set<String> fps = new HashSet<>();
        Set<String> keys = new HashSet<>();
        for (X509Certificate c : roots) {
            m.computeIfAbsent(c.getSubjectX500Principal(), k -> new ArrayList<>()).add(c);
            String fp = sha256(c);
            if (fp != null) fps.add(fp);
            keys.add(subjectKey(c));
        }
        this.byName = Collections.unmodifiableMap(m);
        this.fingerprints = Collections.unmodifiableSet(fps);
        this.subjectKeys = Collections.unmodifiableSet(keys);
    }

    /** Gömülü katalog (bir kez, tembel). */
    public static ChromeRootStore get() {
        ChromeRootStore s = instance;
        if (s != null) return s;
        synchronized (ChromeRootStore.class) {
            if (instance == null) instance = new ChromeRootStore(load());
            return instance;
        }
    }

    /**
     * Gömülü kataloğun künyesi ve tazeliği (paket F3) — yalnız sabitlerden, G/Ç yok (katalog dosyası okunmaz). Yaş
     * {@code today} ile {@link #RETRIEVED} arasındaki gün; tarih okunamazsa {@code age_days} / {@code stale} null
     * (bilinmeyen asla "taze" ya da "bayat" iddia edilmez).
     */
    public static Map<String, Object> catalogStatus(java.time.LocalDate today) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("version", VERSION);
        m.put("retrieved", RETRIEVED);
        m.put("stale_after_days", STALE_AFTER_DAYS);
        Long age = null;
        try {
            if (today != null) age = java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.parse(RETRIEVED), today);
        } catch (java.time.format.DateTimeParseException e) {
            age = null;
        }
        m.put("age_days", age);
        m.put("stale", age == null ? null : age > STALE_AFTER_DAYS);
        return m;
    }

    /** Katalog okundu mu (en az bir kök)? Okunamadıysa kural "Chrome'a bağlı" kararını veremez. */
    public boolean loaded() {
        return !fingerprints.isEmpty();
    }

    public int size() {
        return fingerprints.size();
    }

    /** Ada göre kökler — kuralın "sunucunun göndermediği kökü bul" adımı. */
    public Map<X500Principal, List<X509Certificate>> byName() {
        return byName;
    }

    /** Sertifika Chrome kökü mü? Önce DER özeti, sonra aynı ad + aynı açık anahtar (çapraz imzalı kopya). */
    public boolean contains(X509Certificate c) {
        if (c == null) return false;
        String fp = sha256(c);
        return (fp != null && fingerprints.contains(fp)) || subjectKeys.contains(subjectKey(c));
    }

    static List<X509Certificate> load() {
        try (InputStream in = ChromeRootStore.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                log.warn("Chrome Root Store kataloğu bulunamadı ({}) — Chrome 2027 P-256 kuralı hüküm vermez", RESOURCE);
                return List.of();
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.US_ASCII));
        } catch (Exception e) {
            log.warn("Chrome Root Store kataloğu okunamadı — Chrome 2027 P-256 kuralı hüküm vermez: {}",
                    e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** PEM blokları (doğrusal tarama, en çok {@value #MAX_CERTS}); bozuk blok atlanır. */
    static List<X509Certificate> parse(String text) {
        List<X509Certificate> out = new ArrayList<>();
        if (text == null) return out;
        final String begin = "-----BEGIN CERTIFICATE-----";
        final String end = "-----END CERTIFICATE-----";
        int from = 0;
        CertificateFactory cf;
        try {
            cf = CertificateFactory.getInstance("X.509");
        } catch (Exception e) {
            return out;
        }
        while (out.size() < MAX_CERTS) {
            int b = text.indexOf(begin, from);
            if (b < 0) break;
            int e = text.indexOf(end, b + begin.length());
            if (e < 0) break;
            String body = text.substring(b + begin.length(), e).replaceAll("\\s", "");
            from = e + end.length();
            try {
                byte[] der = Base64.getDecoder().decode(body);
                out.add((X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der)));
            } catch (Exception ignored) {
                // bozuk blok — atla
            }
        }
        return out;
    }

    static String sha256(X509Certificate c) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(c.getEncoded()));
        } catch (Exception e) {
            return null;
        }
    }

    private static String subjectKey(X509Certificate c) {
        return c.getSubjectX500Principal().getName(X500Principal.CANONICAL) + "|"
                + Arrays.hashCode(c.getPublicKey().getEncoded()) + "|"
                + Base64.getEncoder().encodeToString(c.getPublicKey().getEncoded());
    }
}
