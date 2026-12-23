package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Kuantum geçişi CBOM'u (paket F3, 2026-12-12): görüntüleyenin sertifikalarının CycloneDX 1.6 kriptografi malzeme
 * listesi (Cryptography Bill of Materials).
 *
 * <p>Kaynak sayfanın KENDİ listesidir ({@link PqcOverviewService#rows}) — yeni ölçüm, yeni sorgu, dış istek yok; yalnız
 * sunucunun zaten bildiği alanlar yazılır, bilinmeyen alan YAZILMAZ (uydurulmaz):
 * <ul>
 *   <li>her kayıt için bir {@code certificate} bileşeni (konu / düzenleyen / geçerlilik, imza algoritması ve açık
 *       anahtar başvurusu, PQC hazırlık seviyesi ve nedenleri özellik olarak);</li>
 *   <li>ağ ucu olan her kayıt için bir {@code protocol} bileşeni (TLS sürümü, şifre takımı, seçilen anahtar değişimi
 *       grubu {@code cryptoRefArray} ile) ve {@code dependencies} içinde protokol → sertifika bağı;</li>
 *   <li>paylaşılan {@code algorithm} (imza, anahtar türü, anahtar değişimi grubu) ve {@code related-crypto-material}
 *       (açık anahtar türü + boyu) bileşenleri — tekil {@code bom-ref}.</li>
 * </ul>
 * Toplam bileşen {@value #MAX_COMPONENTS} ile sınırlıdır; aşılırsa kalan kayıtlar yazılmaz ve
 * {@code metadata.properties} {@code sitemonitor:truncated=true} der. Kişi / takım verisi yazılmaz.
 */
public final class PqcCbom {

    public static final String SPEC_VERSION = "1.6";
    public static final int MAX_COMPONENTS = 10_000;
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    private static final int MAX_TEXT = 1_000;

    private PqcCbom() {
    }

    /** Sonuç: belge + sayılar (denetim ve başlıklar için). */
    public record Result(Map<String, Object> bom, int certificates, int components, int rowsTotal, boolean truncated) {
    }

    /**
     * @param rows       sayfanın satırları (null → boş)
     * @param now        üretim anı
     * @param appVersion araç sürümü (boş → "unknown")
     * @param scope      {@code mine} | {@code all}
     * @param serial     belge kimliği (testler sabit verir)
     */
    public static Result build(List<CertificateDto> rows, Instant now, String appVersion, String scope, UUID serial) {
        List<CertificateDto> list = rows == null ? List.of() : rows;
        List<Map<String, Object>> components = new ArrayList<>();
        List<Map<String, Object>> deps = new ArrayList<>();
        Set<String> refs = new HashSet<>();
        Map<String, Map<String, Object>> shared = new LinkedHashMap<>();   // bom-ref → algoritma / anahtar bileşeni
        int certs = 0;
        int rowsTotal = 0;
        boolean truncated = false;

        for (CertificateDto c : list) {
            if (c == null) continue;
            rowsTotal++;
            if (truncated) continue;
            String domain = text(c.getDomain());
            if (domain == null) continue;
            boolean manual = PqcReadiness.NOT_APPLICABLE.equals(c.getPqcLevel()) || "upload".equals(c.getVia());
            Integer port = c.getPort();
            String endpoint = port == null ? domain : domain + ":" + port;

            // Bu kaydın getireceği yeni paylaşılan bileşenler (önce sayılır: tavan aşılacaksa kayıt hiç yazılmaz)
            Map<String, Map<String, Object>> fresh = new LinkedHashMap<>();
            String sigRef = algorithmRef(c.getSignatureAlgorithm(), signaturePrimitive(c.getSignatureAlgorithm()), shared, fresh);
            String keyAlgRef = algorithmRef(c.getPublicKeyAlgorithm(), keyPrimitive(c.getPublicKeyAlgorithm()), shared, fresh);
            String keyRef = keyRef(c.getPublicKeyAlgorithm(), c.getPublicKeySize(), keyAlgRef, shared, fresh);
            String kexGroup = manual ? null : text(c.pqcKexGroupValue());
            String kexRef = kexGroup == null ? null : algorithmRef(kexGroup, kexPrimitive(kexGroup), shared, fresh);
            int need = fresh.size() + 1 + (manual ? 0 : 1);
            if (components.size() + shared.size() + need > MAX_COMPONENTS) {
                truncated = true;
                continue;
            }
            shared.putAll(fresh);

            String certRef = unique("crypto/certificate/" + endpoint, refs);
            components.add(certificate(c, certRef, domain, endpoint, manual, sigRef, keyRef));
            certs++;
            if (!manual) {
                String protoRef = unique("crypto/protocol/tls/" + endpoint, refs);
                components.add(protocol(c, protoRef, endpoint, kexRef));
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("ref", protoRef);
                d.put("dependsOn", List.of(certRef));
                deps.add(d);
            }
        }
        List<Map<String, Object>> all = new ArrayList<>(shared.values());
        all.addAll(components);

        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("type", "application");
        tool.put("name", "SiteMonitor");
        tool.put("version", appVersion == null || appVersion.isBlank() ? "unknown" : appVersion);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("timestamp", ISO.format(now == null ? Instant.now() : now));
        meta.put("tools", Map.of("components", List.of(tool)));
        List<Map<String, Object>> mprops = new ArrayList<>();
        prop(mprops, "sitemonitor:scope", "all".equals(scope) ? "all" : "mine");
        prop(mprops, "sitemonitor:certificates", String.valueOf(certs));
        prop(mprops, "sitemonitor:records-total", String.valueOf(rowsTotal));
        prop(mprops, "sitemonitor:truncated", String.valueOf(truncated));
        prop(mprops, "sitemonitor:max-components", String.valueOf(MAX_COMPONENTS));
        prop(mprops, "sitemonitor:chrome-root-store-version", String.valueOf(ChromeRootStore.VERSION));
        prop(mprops, "sitemonitor:chrome-p256-ca-deadline", PqcOverviewService.DEADLINE.toString());
        meta.put("properties", mprops);

        Map<String, Object> bom = new LinkedHashMap<>();
        bom.put("bomFormat", "CycloneDX");
        bom.put("specVersion", SPEC_VERSION);
        bom.put("serialNumber", "urn:uuid:" + (serial == null ? UUID.randomUUID() : serial));
        bom.put("version", 1);
        bom.put("metadata", meta);
        bom.put("components", all);
        bom.put("dependencies", deps);
        return new Result(bom, certs, all.size(), rowsTotal, truncated);
    }

    private static Map<String, Object> certificate(CertificateDto c, String ref, String domain, String endpoint,
                                                   boolean manual, String sigRef, String keyRef) {
        Map<String, Object> cp = new LinkedHashMap<>();
        putIf(cp, "subjectName", text(c.getSubjectDn() != null ? c.getSubjectDn() : c.getSubject()));
        putIf(cp, "issuerName", text(c.getIssuerDn() != null ? c.getIssuerDn() : c.getIssuer()));
        putIf(cp, "notValidBefore", isoOrNull(c.getNotBefore()));
        putIf(cp, "notValidAfter", isoOrNull(c.getNotAfter()));
        putIf(cp, "signatureAlgorithmRef", sigRef);
        putIf(cp, "subjectPublicKeyRef", keyRef);
        cp.put("certificateFormat", "X.509");
        Map<String, Object> crypto = new LinkedHashMap<>();
        crypto.put("assetType", "certificate");
        crypto.put("certificateProperties", cp);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "cryptographic-asset");
        m.put("bom-ref", ref);
        m.put("name", domain);
        putIf(m, "description", text(c.getIssuerCn()) == null ? null : "Issuer: " + text(c.getIssuerCn()));
        m.put("cryptoProperties", crypto);
        List<Map<String, Object>> props = new ArrayList<>();
        prop(props, "sitemonitor:endpoint", endpoint);
        prop(props, "sitemonitor:source", manual ? "upload" : "network");
        String level = c.getPqcLevel() != null && PqcReadiness.LEVELS.contains(c.getPqcLevel())
                ? c.getPqcLevel() : PqcReadiness.UNKNOWN;
        prop(props, "sitemonitor:pqc-level", level);
        if (c.getPqcReasons() != null && !c.getPqcReasons().isEmpty()) {
            List<String> rs = new ArrayList<>();
            for (String r : c.getPqcReasons()) if (r != null && PqcReadiness.REASONS.contains(r)) rs.add(r);
            if (!rs.isEmpty()) prop(props, "sitemonitor:pqc-reasons", String.join(",", rs));
        }
        prop(props, "sitemonitor:chrome-p256-ca", text(c.pqcChainValue()));
        prop(props, "sitemonitor:chrome-p256-ca-link", text(c.pqcCaLinkValue()));
        prop(props, "sitemonitor:serial-number", text(c.getSerialNumber()));
        prop(props, "sitemonitor:sha256-fingerprint", text(c.getFingerprint()));
        if (c.getTier() != null) prop(props, "sitemonitor:tier", String.valueOf(c.getTier()));
        m.put("properties", props);
        return m;
    }

    private static Map<String, Object> protocol(CertificateDto c, String ref, String endpoint, String kexRef) {
        Map<String, Object> pp = new LinkedHashMap<>();
        pp.put("type", "tls");
        putIf(pp, "version", tlsVersion(c.pqcTlsVersionValue()));
        String suite = text(c.pqcCipherSuiteValue());
        if (suite != null) pp.put("cipherSuites", List.of(Map.of("name", suite)));
        if (kexRef != null) pp.put("cryptoRefArray", List.of(kexRef));
        Map<String, Object> crypto = new LinkedHashMap<>();
        crypto.put("assetType", "protocol");
        crypto.put("protocolProperties", pp);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "cryptographic-asset");
        m.put("bom-ref", ref);
        m.put("name", "TLS " + endpoint);
        m.put("cryptoProperties", crypto);
        List<Map<String, Object>> props = new ArrayList<>();
        prop(props, "sitemonitor:endpoint", endpoint);
        Boolean t13 = c.pqcTls13Value();
        prop(props, "sitemonitor:tls13-supported", t13 == null ? "unknown" : String.valueOf(t13));
        prop(props, "sitemonitor:pq-key-exchange-group", text(c.pqcKexGroupValue()));
        m.put("properties", props);
        return m;
    }

    /** Paylaşılan algoritma bileşeni; ad boşsa null (başvuru yazılmaz). */
    private static String algorithmRef(String rawName, String primitive, Map<String, Map<String, Object>> shared,
                                       Map<String, Map<String, Object>> fresh) {
        String name = text(rawName);
        if (name == null) return null;
        String ref = "crypto/algorithm/" + name;
        if (!shared.containsKey(ref) && !fresh.containsKey(ref)) {
            Map<String, Object> ap = new LinkedHashMap<>();
            ap.put("primitive", primitive);
            Map<String, Object> crypto = new LinkedHashMap<>();
            crypto.put("assetType", "algorithm");
            crypto.put("algorithmProperties", ap);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "cryptographic-asset");
            m.put("bom-ref", ref);
            m.put("name", name);
            m.put("cryptoProperties", crypto);
            fresh.put(ref, m);
        }
        return ref;
    }

    /** Açık anahtar (tür + boy); tür bilinmiyorsa null. */
    private static String keyRef(String alg, Integer size, String algRef, Map<String, Map<String, Object>> shared,
                                 Map<String, Map<String, Object>> fresh) {
        String a = text(alg);
        if (a == null) return null;
        boolean sized = size != null && size > 0;
        String name = sized ? a + "-" + size : a;
        String ref = "crypto/key/" + name;
        if (!shared.containsKey(ref) && !fresh.containsKey(ref)) {
            Map<String, Object> rp = new LinkedHashMap<>();
            rp.put("type", "public-key");
            putIf(rp, "algorithmRef", algRef);
            if (sized) rp.put("size", size);
            Map<String, Object> crypto = new LinkedHashMap<>();
            crypto.put("assetType", "related-crypto-material");
            crypto.put("relatedCryptoMaterialProperties", rp);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "cryptographic-asset");
            m.put("bom-ref", ref);
            m.put("name", name);
            m.put("cryptoProperties", crypto);
            fresh.put(ref, m);
        }
        return ref;
    }

    static String signaturePrimitive(String name) {
        return text(name) == null ? "unknown" : "signature";
    }

    static String keyPrimitive(String name) {
        String n = text(name);
        if (n == null) return "unknown";
        String u = n.toUpperCase(Locale.ROOT);
        if (u.startsWith("RSA")) return "pke";
        if (u.startsWith("EC") || u.contains("DSA") || u.startsWith("ED")) return "signature";
        return "unknown";
    }

    static String kexPrimitive(String group) {
        String u = group == null ? "" : group.toUpperCase(Locale.ROOT);
        return u.contains("MLKEM") || u.contains("KYBER") ? "kem" : "key-agree";
    }

    /** "TLSv1.3" / "TLS 1.2" → "1.3" / "1.2"; tanınmazsa null. */
    static String tlsVersion(String raw) {
        String t = text(raw);
        if (t == null) return null;
        String u = t.toUpperCase(Locale.ROOT).replace("TLSV", "").replace("TLS", "").trim();
        return u.matches("1\\.[0-3]") ? u : null;
    }

    private static String isoOrNull(String raw) {
        Instant i = PqcOverviewService.parseInstant(raw);
        return i == null ? null : ISO.format(i);
    }

    private static String unique(String base, Set<String> refs) {
        if (refs.add(base)) return base;
        for (int i = 2; i < 100_000; i++) {
            String r = base + "#" + i;
            if (refs.add(r)) return r;
        }
        String r = base + "#" + UUID.randomUUID();
        refs.add(r);
        return r;
    }

    private static String text(String v) {
        if (v == null) return null;
        String t = v.trim();
        if (t.isEmpty()) return null;
        return t.length() > MAX_TEXT ? t.substring(0, MAX_TEXT) : t;
    }

    private static void putIf(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }

    private static void prop(List<Map<String, Object>> props, String name, String value) {
        if (value == null) return;
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("name", name);
        p.put("value", value);
        props.add(p);
    }
}
