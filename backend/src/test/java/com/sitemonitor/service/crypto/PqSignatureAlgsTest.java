package com.sitemonitor.service.crypto;

import com.sitemonitor.service.manualcert.ManualCertificateHierarchy;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ML-DSA / SLH-DSA imza tanıma (2026-12-24, kuantum geçişi paket K-A madde 4). OID'ler NIST CSOR imza yayından
 * ({@code 2.16.840.1.101.3.4.3}); yalnız bilgi — güven kararı değişmez.
 */
class PqSignatureAlgsTest {

    @ParameterizedTest(name = "[{index}] {0} → {1} / {2}")
    @DisplayName("NIST OID'leri: ML-DSA .17–.19, SLH-DSA .20–.31, HashML-DSA .32–.34, HashSLH-DSA .35–.46")
    @CsvSource(delimiter = '|', value = {
            "2.16.840.1.101.3.4.3.17|ML-DSA|ML-DSA-44",
            "2.16.840.1.101.3.4.3.18|ML-DSA|ML-DSA-65",
            "2.16.840.1.101.3.4.3.19|ML-DSA|ML-DSA-87",
            "2.16.840.1.101.3.4.3.20|SLH-DSA|SLH-DSA-SHA2-128s",
            "2.16.840.1.101.3.4.3.21|SLH-DSA|SLH-DSA-SHA2-128f",
            "2.16.840.1.101.3.4.3.25|SLH-DSA|SLH-DSA-SHA2-256f",
            "2.16.840.1.101.3.4.3.26|SLH-DSA|SLH-DSA-SHAKE-128s",
            "2.16.840.1.101.3.4.3.31|SLH-DSA|SLH-DSA-SHAKE-256f",
            "2.16.840.1.101.3.4.3.32|ML-DSA|HashML-DSA-44",
            "2.16.840.1.101.3.4.3.34|ML-DSA|HashML-DSA-87",
            "2.16.840.1.101.3.4.3.35|SLH-DSA|HashSLH-DSA",
            "2.16.840.1.101.3.4.3.46|SLH-DSA|HashSLH-DSA",
            "OID.2.16.840.1.101.3.4.3.18|ML-DSA|ML-DSA-65",
            "ML-DSA-65|ML-DSA|ML-DSA-65",
            "ML_DSA_87|ML-DSA|ML_DSA_87",
            "SLH-DSA-SHA2-128f|SLH-DSA|SLH-DSA-SHA2-128f",
            "ML-DSA|ML-DSA|ML-DSA",
    })
    void recognised(String sigAlg, String family, String label) {
        PqSignatureAlgs.Match m = PqSignatureAlgs.of(sigAlg);
        assertNotNull(m);
        assertEquals(family, m.family());
        assertEquals(label, m.label());
        assertEquals(family, PqSignatureAlgs.family(sigAlg));
        assertTrue(PqSignatureAlgs.FAMILIES.contains(m.family()));
    }

    @ParameterizedTest(name = "[{index}] {0} → tanınmaz")
    @DisplayName("tanınmayanlar: klasik imzalar, başka yaylar, ön-standart Dilithium / SPHINCS+, bozuk OID")
    @CsvSource(delimiter = '|', value = {
            "SHA256withRSA", "SHA384withECDSA", "Ed25519",
            "2.16.840.1.101.3.4.3.2",    // id-dsa-with-sha256
            "2.16.840.1.101.3.4.3.16",
            "2.16.840.1.101.3.4.3.47",
            "2.16.840.1.101.3.4.3.1234",
            "2.16.840.1.101.3.4.3.x",
            "2.16.840.1.101.3.4.3.",
            "1.3.6.1.4.1.2.267.12.6.5",  // Dilithium3 ön-standart
            "Dilithium3", "SPHINCSPlus",
    })
    void notRecognised(String sigAlg) {
        assertNull(PqSignatureAlgs.of(sigAlg));
        assertNull(PqSignatureAlgs.verifiable(sigAlg));
    }

    @Test
    @DisplayName("boş / null / fazla uzun ad → null; harita alanı eklenmez")
    void blankAndLong() {
        assertNull(PqSignatureAlgs.of(null));
        assertNull(PqSignatureAlgs.of("  "));
        assertNull(PqSignatureAlgs.of("ML-DSA-" + "x".repeat(60)));
        Map<String, Object> m = new LinkedHashMap<>();
        PqSignatureAlgs.put(m, "SHA256withRSA");
        assertTrue(m.isEmpty());
        assertEquals(List.of("ML-DSA", "SLH-DSA"), PqSignatureAlgs.FAMILIES);
    }

    @Test
    @DisplayName("JDK 25 ML-DSA'yı doğrulayabilir; harita alanları etiket + aile + doğrulanabilir")
    void mapFieldsAndJdkMlDsa() {
        assertEquals(Boolean.TRUE, PqSignatureAlgs.verifiable("ML-DSA-65"));
        Map<String, Object> m = new LinkedHashMap<>();
        PqSignatureAlgs.put(m, "2.16.840.1.101.3.4.3.18");
        assertEquals("ML-DSA-65", m.get("pq_signature"));
        assertEquals("ML-DSA", m.get("pq_signature_family"));
        assertNotNull(m.get("pq_signature_verifiable"));
    }

    private static X509Certificate selfSigned(String alg) throws Exception {
        BouncyCastleProvider bc = new BouncyCastleProvider();
        KeyPair kp = KeyPairGenerator.getInstance(alg, bc).generateKeyPair();
        Instant now = Instant.now();
        X500Name name = new X500Name("CN=PQ Test Root " + alg + ", O=Example Test");
        X509v3CertificateBuilder b = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now.toEpochMilli()),
                Date.from(now.minus(1, ChronoUnit.DAYS)), Date.from(now.plus(365, ChronoUnit.DAYS)), name, kp.getPublic());
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        return new JcaX509CertificateConverter()
                .getCertificate(b.build(new JcaContentSignerBuilder(alg).setProvider(bc).build(kp.getPrivate())));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> rootNode(X509Certificate c) {
        Map<String, Object> view = ManualCertificateHierarchy.view(List.of(c), Instant.now());
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) view.get("nodes");
        return nodes.get(0);
    }

    @Test
    @DisplayName("ML-DSA-65 ile imzalı özel kök: hiyerarşi düğümü 'PQ imza' taşır (yüklenen sertifika yolu)")
    void mlDsaCertificateInHierarchy() throws Exception {
        X509Certificate c = selfSigned("ML-DSA-65");
        Map<String, Object> node = rootNode(c);
        assertEquals("ML-DSA-65", node.get("pq_signature"));
        assertEquals("ML-DSA", node.get("pq_signature_family"));
        assertEquals(Boolean.TRUE, node.get("pq_signature_verifiable"));
    }

    @Test
    @DisplayName("SLH-DSA ile imzalı özel kök: tanınır, görünüm çökmez (JVM doğrulayamasa da)")
    void slhDsaCertificateInHierarchy() throws Exception {
        X509Certificate c = selfSigned("SLH-DSA-SHA2-128F");
        Map<String, Object> node = rootNode(c);
        assertEquals("SLH-DSA", node.get("pq_signature_family"));
        assertEquals("SLH-DSA-SHA2-128f", PqSignatureAlgs.of("2.16.840.1.101.3.4.3.21").label());
        assertNotNull(node.get("pq_signature"));
        assertNotNull(node.get("pq_signature_verifiable"));
    }
}
