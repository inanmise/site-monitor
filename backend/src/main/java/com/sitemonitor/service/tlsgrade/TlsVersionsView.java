package com.sitemonitor.service.tlsgrade;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.TlsProfile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Desteklenen TLS sürümleri — liste satırı görünümü (2026-12-24, kart "protokol şeridi" + Tüm Sertifikalar süzgeci).
 *
 * <p>YENİ ÖLÇÜM YOK: TLS profili ({@code tls_profiles}, {@link TlsProfile}) ve son kontrolün anlaştığı sürüm
 * ({@code latest_checks.tls_version}) liste kurulurken {@link TlsGradeService#snapshot} ile TEK toplu okumayla gelir;
 * bu sınıf onları satır alanına çevirir ve süzgeç / facet / sıralama / CSV kuralını TEK yerde tutar (arayüz aynası
 * {@code components/tlsversions/tlsVersionsModel.js}, ortak doğruluk tablosu {@code TlsVersionsViewTest.TABLE}).
 *
 * <p>Satır alanı {@code tls_versions}:
 * <ul>
 *   <li>profil var: {@code "1.0".."1.3"} = {@code on | off | unknown}, {@code status} (OK / PARTIAL / FAILED / BLOCKED),
 *       {@code probed_at}, {@code via}, {@code ocsp}, {@code weak_cipher} (+ {@code weak_cipher_suite}),
 *       {@code preferred_cipher};</li>
 *   <li>profil yok (henüz ölçülmedi): yalnız {@code {"status":"PENDING"}};</li>
 *   <li>elle yüklenen sertifika / profil okunamadı: alan YAZILMAZ (bilinmiyor — asla "kapalı" sayılmaz); okuma hatasında
 *       satır {@code tls_versions_unreadable} taşır. Alanı olmayan satır HİÇBİR süzgece (bilinmiyor dahil) uymaz.</li>
 * </ul>
 * Profilin bilinmeyen dediği sürüm son kontrolde anlaşılan sürümse {@code on} sayılır (sunucu o sürümle el sıkıştı).
 * Profilin KAPALI dediği sürüm son kontrolde anlaşıldıysa iki ölçüm çelişir: sürüm {@code unknown} yazılır ve
 * {@code conflict} listesine girer (arayüz "profil ile son bağlantı çelişiyor — yeniden ölçün" der; asla yeşil değil).
 */
public final class TlsVersionsView {

    /** Sürümler (şerit sırası). */
    public static final List<String> VERSIONS = List.of("1.0", "1.1", "1.2", "1.3");
    public static final String ON = "on";
    public static final String OFF = "off";
    public static final String UNKNOWN = "unknown";
    /** Profil hiç yok (iş turu henüz ölçmedi). */
    public static final String STATUS_PENDING = "PENDING";
    /** Profil "kapalı" dediği hâlde son kontrolün anlaştığı sürümler (satır alanında liste; boşsa anahtar yok). */
    public static final String CONFLICT = "conflict";

    /** Süzgeç değerleri (sıra kalıcı; arayüz listesi aynı). */
    public static final List<String> FILTERS = List.of("legacy_on", "no_tls13", "tls13_only", "unknown");

    /** Satıra yazılan şifre takımı adlarının üst sınırı (yük küçük kalsın). */
    static final int CIPHER_MAX = 100;

    private TlsVersionsView() { }

    /** Profil + anlaşılan sürüm → satır alanı. Profil yoksa {@code {"status":"PENDING"}}. */
    public static Map<String, Object> of(TlsProfile p, String negotiated) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (p == null) {
            m.put("status", STATUS_PENDING);
            return m;
        }
        List<String> conflict = new ArrayList<>(1);
        m.put("1.0", versionState(p.getTls10(), "1.0", negotiated, conflict));
        m.put("1.1", versionState(p.getTls11(), "1.1", negotiated, conflict));
        m.put("1.2", versionState(p.getTls12(), "1.2", negotiated, conflict));
        m.put("1.3", versionState(p.getTls13(), "1.3", negotiated, conflict));
        m.put("status", p.getStatus() == null || p.getStatus().isBlank() ? STATUS_PENDING : p.getStatus());
        if (!conflict.isEmpty()) m.put(CONFLICT, List.copyOf(conflict));
        if (p.getProbedAt() != null && !p.getProbedAt().isBlank()) m.put("probed_at", p.getProbedAt());
        if (p.getVia() != null && !p.getVia().isBlank()) m.put("via", p.getVia());
        m.put("ocsp", triState(p.getOcspStapling()));
        String weak = triState(p.getWeakCipher());
        m.put("weak_cipher", weak);
        if (ON.equals(weak) && p.getWeakCipherSuite() != null && !p.getWeakCipherSuite().isBlank()) {
            m.put("weak_cipher_suite", clip(p.getWeakCipherSuite()));
        }
        if (p.getPreferredCipher() != null && !p.getPreferredCipher().isBlank()) m.put("preferred_cipher", clip(p.getPreferredCipher()));
        return m;
    }

    /** {@code SSLSession.getProtocol()} → "1.0".."1.3"; tanınmayan (SSLv3, boş) → null. */
    public static String negotiated(String tlsVersion) {
        if (tlsVersion == null) return null;
        String v = tlsVersion.trim().toUpperCase(Locale.ROOT).replace(" ", "");
        return switch (v) {
            case "TLSV1", "TLSV1.0" -> "1.0";
            case "TLSV1.1" -> "1.1";
            case "TLSV1.2" -> "1.2";
            case "TLSV1.3" -> "1.3";
            default -> null;
        };
    }

    static String triState(String yesNo) {
        if (TlsProfile.YES.equals(yesNo)) return ON;
        if (TlsProfile.NO.equals(yesNo)) return OFF;
        return UNKNOWN;
    }

    /**
     * Profil durumu + son bağlantı: bilinmiyor + anlaşıldı → açık; KAPALI + anlaşıldı → çelişki (bilinmiyor, listeye girer).
     */
    private static String versionState(String yesNo, String version, String negotiated, List<String> conflict) {
        String s = triState(yesNo);
        if (!version.equals(negotiated)) return s;
        if (UNKNOWN.equals(s)) return ON;
        if (OFF.equals(s)) {
            conflict.add(version);
            return UNKNOWN;
        }
        return s;
    }

    private static String clip(String s) {
        String t = s.trim();
        return t.length() > CIPHER_MAX ? t.substring(0, CIPHER_MAX) : t;
    }

    // ── Satır okuma (süzgeç / facet / sıralama / CSV) ──────────────────────────────────────────

    public static boolean manual(CertificateDto c) {
        return c != null && "MANUAL".equalsIgnoreCase(c.getCertSource());
    }

    /** Sürümün durumu; alan yoksa ya da sürüm yazılmamışsa {@code unknown}. */
    public static String state(Map<String, Object> m, String version) {
        if (m == null) return UNKNOWN;
        Object v = m.get(version);
        return ON.equals(v) || OFF.equals(v) ? (String) v : UNKNOWN;
    }

    /**
     * Ağdan kontrol edilen satırın alanı VAR ve hiçbir sürümün durumu bilinmiyor (henüz ölçülmedi ya da ölçüm başarısız).
     * Alanı olmayan satır (profil okunamadı, eski yanıt) "ölçülmedi" DEĞİLDİR — hiçbir süzgece uymaz.
     */
    public static boolean isUnknown(CertificateDto c) {
        if (c == null || manual(c)) return false;
        Map<String, Object> m = c.getTlsVersions();
        if (m == null) return false;
        for (String v : VERSIONS) if (!UNKNOWN.equals(state(m, v))) return false;
        return true;
    }

    /** Profil okuması hata verdiği için sürümleri okunamayan ağ satırı ({@code tls_versions_unreadable}). */
    public static boolean unreadable(CertificateDto c) {
        return c != null && !manual(c) && c.getTlsVersions() == null && Boolean.TRUE.equals(c.getTlsVersionsUnreadable());
    }

    /** Profil ile son bağlantının çeliştiği sürümler (boş liste = çelişki yok). */
    public static List<String> conflicts(Map<String, Object> m) {
        if (m == null || !(m.get(CONFLICT) instanceof List<?> l)) return List.of();
        List<String> out = new ArrayList<>(l.size());
        for (Object o : l) if (o instanceof String v && VERSIONS.contains(v)) out.add(v);
        return out;
    }

    public static boolean legacyOn(CertificateDto c) {
        if (c == null || manual(c)) return false;
        Map<String, Object> m = c.getTlsVersions();
        return ON.equals(state(m, "1.0")) || ON.equals(state(m, "1.1"));
    }

    public static boolean noTls13(CertificateDto c) {
        return c != null && !manual(c) && OFF.equals(state(c.getTlsVersions(), "1.3"));
    }

    /** Yalnız TLS 1.3: 1.0, 1.1 ve 1.2 KAPALI (ölçülmüş), 1.3 açık. Bilinmeyen eski sürüm "yalnız 1.3" sayılmaz. */
    public static boolean tls13Only(CertificateDto c) {
        if (c == null || manual(c)) return false;
        Map<String, Object> m = c.getTlsVersions();
        return OFF.equals(state(m, "1.0")) && OFF.equals(state(m, "1.1")) && OFF.equals(state(m, "1.2"))
                && ON.equals(state(m, "1.3"));
    }

    /** Süzgeç: boş / tanınmayan değer = süzgeç yok (bozuk bağlantı listeyi boşaltmasın); elle yüklenen satır hiçbirine uymaz. */
    public static boolean matches(CertificateDto c, String filter) {
        String f = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
        if (f.isEmpty() || !FILTERS.contains(f)) return true;
        return switch (f) {
            case "legacy_on" -> legacyOn(c);
            case "no_tls13" -> noTls13(c);
            case "tls13_only" -> tls13Only(c);
            default -> isUnknown(c);
        };
    }

    /**
     * Sıralama anahtarı (artan = sorunlu önce): eski sürüm açık 0, TLS 1.3 kapalı 1, diğer ölçülmüş 2, bilinmiyor / alan
     * yok (okunamadı) 3, elle 4.
     */
    public static int rank(CertificateDto c) {
        if (c == null || manual(c)) return 4;
        if (c.getTlsVersions() == null) return 3;
        if (legacyOn(c)) return 0;
        if (noTls13(c)) return 1;
        if (isUnknown(c)) return 3;
        return 2;
    }

    /** CSV hücresi: elle yüklenen satırda boş (uygulanmaz), aksi halde {@code on | off | unknown}. */
    public static String csvState(CertificateDto c, String version) {
        if (c == null || manual(c)) return "";
        return state(c.getTlsVersions(), version);
    }
}
