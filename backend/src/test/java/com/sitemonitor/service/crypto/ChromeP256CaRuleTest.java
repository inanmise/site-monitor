package com.sitemonitor.service.crypto;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.security.auth.x500.X500Principal;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ChromeP256CaRule — Chrome 15 Mart 2027 P-256 CA kuralı")
class ChromeP256CaRuleTest {

    @Test
    @DisplayName("P-256 ara CA → AFFECTED, adı listelenir")
    void p256Intermediate() throws Exception {
        KeyPair root = ec("secp384r1"), inter = ec("secp256r1"), leaf = ec("secp256r1");
        X509Certificate rootC = cert("CN=Root R4", root, "CN=Root R4", root, true, "SHA384withECDSA");
        X509Certificate interC = cert("CN=Issuing P256", inter, "CN=Root R4", root, true, "SHA384withECDSA");
        X509Certificate leafC = cert("CN=example.test", leaf, "CN=Issuing P256", inter, false, "SHA256withECDSA");
        ChromeP256CaRule.Result r = ChromeP256CaRule.evaluate(List.of(leafC, interC), anchors(rootC));
        assertEquals(ChromeP256CaRule.AFFECTED, r.status());
        assertEquals(List.of("CN=Issuing P256"), r.subjects());
    }

    @Test
    @DisplayName("P-384 / RSA CA'lar → OK; P-256 YAPRAK anahtar kurala girmez")
    void nonP256CasAreOk() throws Exception {
        KeyPair root = rsa(), inter = ec("secp384r1"), leaf = ec("secp256r1");
        X509Certificate rootC = cert("CN=RSA Root", root, "CN=RSA Root", root, true, "SHA256withRSA");
        X509Certificate interC = cert("CN=Issuing P384", inter, "CN=RSA Root", root, true, "SHA256withRSA");
        X509Certificate leafC = cert("CN=example.test", leaf, "CN=Issuing P384", inter, false, "SHA384withECDSA");
        ChromeP256CaRule.Result r = ChromeP256CaRule.evaluate(List.of(leafC, interC), anchors(rootC));
        assertEquals(ChromeP256CaRule.OK, r.status());
        assertTrue(r.subjects().isEmpty());
    }

    @Test
    @DisplayName("Sunucunun göndermediği kök güven deposundan bulunur; kök P-256 ise AFFECTED")
    void rootFromTrustStore() throws Exception {
        KeyPair root = ec("secp256r1"), inter = ec("secp384r1"), leaf = rsa();
        X509Certificate rootC = cert("CN=P256 Root", root, "CN=P256 Root", root, true, "SHA256withECDSA");
        X509Certificate interC = cert("CN=Issuing", inter, "CN=P256 Root", root, true, "SHA256withECDSA");
        X509Certificate leafC = cert("CN=example.test", leaf, "CN=Issuing", inter, false, "SHA384withECDSA");
        ChromeP256CaRule.Result r = ChromeP256CaRule.evaluate(List.of(leafC, interC), anchors(rootC));
        assertEquals(List.of("CN=P256 Root"), r.subjects());
    }

    @Test
    @DisplayName("Yalnız yaprak gönderildi, kök bilinmiyor → UNKNOWN (hüküm uydurulmaz)")
    void leafOnlyUnknownIssuer() throws Exception {
        KeyPair ca = ec("secp384r1"), leaf = ec("secp256r1");
        X509Certificate leafC = cert("CN=example.test", leaf, "CN=Unknown CA", ca, false, "SHA384withECDSA");
        assertEquals(ChromeP256CaRule.UNKNOWN, ChromeP256CaRule.evaluate(List.of(leafC), Map.of()).status());
    }

    @Test
    @DisplayName("Aynı adlı ama imzası tutmayan kök eşleşmez")
    void sameNameDifferentKeyNotMatched() throws Exception {
        KeyPair realRoot = ec("secp384r1"), fakeRoot = ec("secp256r1"), leaf = ec("secp384r1");
        X509Certificate fake = cert("CN=Root", fakeRoot, "CN=Root", fakeRoot, true, "SHA256withECDSA");
        X509Certificate leafC = cert("CN=example.test", leaf, "CN=Root", realRoot, false, "SHA384withECDSA");
        assertEquals(ChromeP256CaRule.UNKNOWN, ChromeP256CaRule.evaluate(List.of(leafC), anchors(fake)).status());
    }

    @Test
    @DisplayName("isP256: secp256r1 evet, secp384r1 / RSA hayır")
    void isP256() throws Exception {
        assertTrue(ChromeP256CaRule.isP256(ec("secp256r1").getPublic()));
        assertFalse(ChromeP256CaRule.isP256(ec("secp384r1").getPublic()));
        assertFalse(ChromeP256CaRule.isP256(rsa().getPublic()));
    }

    @Test
    @DisplayName("Bilinen ama Chrome Root Store'da olmayan kök → PRIVATE (özel PKI, kural uygulanmaz), P-256 CA'lar bilgi olarak")
    void privatePki() throws Exception {
        KeyPair root = ec("secp256r1"), inter = ec("secp256r1"), leaf = ec("secp256r1");
        X509Certificate rootC = cert("CN=Corp Root", root, "CN=Corp Root", root, true, "SHA256withECDSA");
        X509Certificate interC = cert("CN=Corp Issuing", inter, "CN=Corp Root", root, true, "SHA256withECDSA");
        X509Certificate leafC = cert("CN=intranet.test", leaf, "CN=Corp Issuing", inter, false, "SHA256withECDSA");
        KeyPair other = rsa();
        ChromeRootStore chrome = new ChromeRootStore(List.of(
                cert("CN=Public Root", other, "CN=Public Root", other, true, "SHA256withRSA")));
        ChromeP256CaRule.Result r = ChromeP256CaRule.evaluate(List.of(leafC, interC), anchors(rootC), chrome);
        assertEquals(ChromeP256CaRule.PRIVATE, r.status());
        assertEquals(List.of("CN=Corp Issuing", "CN=Corp Root"), r.subjects());
        assertEquals(ChromeP256CaRule.LINK_BOTH, r.link());
    }

    @Test
    @DisplayName("Sunucu kökü de gönderdi ama kök Chrome'da değil → PRIVATE; Chrome'daysa AFFECTED + halka ROOT")
    void servedRootDecidesByStore() throws Exception {
        KeyPair root = ec("secp256r1"), inter = ec("secp384r1"), leaf = rsa();
        X509Certificate rootC = cert("CN=Root P256", root, "CN=Root P256", root, true, "SHA256withECDSA");
        X509Certificate interC = cert("CN=Issuing", inter, "CN=Root P256", root, true, "SHA256withECDSA");
        X509Certificate leafC = cert("CN=example.test", leaf, "CN=Issuing", inter, false, "SHA384withECDSA");
        KeyPair other = rsa();
        ChromeRootStore without = new ChromeRootStore(List.of(
                cert("CN=Public Root", other, "CN=Public Root", other, true, "SHA256withRSA")));
        assertEquals(ChromeP256CaRule.PRIVATE,
                ChromeP256CaRule.evaluate(List.of(leafC, interC, rootC), Map.of(), without).status());
        ChromeP256CaRule.Result in = ChromeP256CaRule.evaluate(List.of(leafC, interC, rootC), Map.of(),
                new ChromeRootStore(List.of(rootC)));
        assertEquals(ChromeP256CaRule.AFFECTED, in.status());
        assertEquals(ChromeP256CaRule.LINK_ROOT, in.link());
    }

    @Test
    @DisplayName("P-256 ara CA → halka INTERMEDIATE; temiz zincirde halka yok")
    void linkIntermediate() throws Exception {
        KeyPair root = ec("secp384r1"), inter = ec("secp256r1"), leaf = ec("secp256r1");
        X509Certificate rootC = cert("CN=Root R4", root, "CN=Root R4", root, true, "SHA384withECDSA");
        X509Certificate interC = cert("CN=Issuing P256", inter, "CN=Root R4", root, true, "SHA384withECDSA");
        X509Certificate leafC = cert("CN=example.test", leaf, "CN=Issuing P256", inter, false, "SHA256withECDSA");
        ChromeP256CaRule.Result r = ChromeP256CaRule.evaluate(List.of(leafC, interC), anchors(rootC));
        assertEquals(ChromeP256CaRule.LINK_INTERMEDIATE, r.link());
    }

    @Test
    @DisplayName("Kendinden imzalı tek yaprak → PRIVATE (Chrome kataloğu yüklüyken)")
    void selfSignedLeaf() throws Exception {
        KeyPair leaf = ec("secp256r1"), other = rsa();
        X509Certificate leafC = cert("CN=self.test", leaf, "CN=self.test", leaf, false, "SHA256withECDSA");
        ChromeRootStore chrome = new ChromeRootStore(List.of(
                cert("CN=Public Root", other, "CN=Public Root", other, true, "SHA256withRSA")));
        ChromeP256CaRule.Result r = ChromeP256CaRule.evaluate(List.of(leafC), Map.of(), chrome);
        assertEquals(ChromeP256CaRule.PRIVATE, r.status());
        assertTrue(r.subjects().isEmpty());
    }

    @Test
    @DisplayName("Chrome kataloğu yüklenemediyse ve zincir bağlanamıyorsa → UNKNOWN (PRIVATE uydurulmaz)")
    void storeNotLoadedIsUnknown() throws Exception {
        KeyPair root = ec("secp256r1"), leaf = rsa();
        X509Certificate rootC = cert("CN=Corp Root", root, "CN=Corp Root", root, true, "SHA256withECDSA");
        X509Certificate leafC = cert("CN=intranet.test", leaf, "CN=Corp Root", root, false, "SHA256withECDSA");
        assertEquals(ChromeP256CaRule.UNKNOWN,
                ChromeP256CaRule.evaluate(List.of(leafC), anchors(rootC), new ChromeRootStore(List.of())).status());
    }

    @Test
    @DisplayName("Paketteki Chrome Root Store kataloğu okunur (95 kök, 3'ü P-256)")
    void bundledStoreLoads() {
        ChromeRootStore s = ChromeRootStore.get();
        assertTrue(s.loaded());
        assertEquals(95, s.size());
        long p256 = s.byName().values().stream().flatMap(List::stream)
                .filter(c -> ChromeP256CaRule.isP256(c.getPublicKey())).count();
        assertEquals(3, p256);
    }

    // ── yardımcılar ──────────────────────────────────────────────────

    private static Map<X500Principal, List<X509Certificate>> anchors(X509Certificate root) {
        return Map.of(root.getSubjectX500Principal(), List.of(root));
    }

    private static KeyPair ec(String curve) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec(curve));
        return g.generateKeyPair();
    }

    private static KeyPair rsa() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        return g.generateKeyPair();
    }

    private static X509Certificate cert(String subject, KeyPair subjectKeys, String issuer, KeyPair issuerKeys,
                                        boolean ca, String sigAlg) throws Exception {
        long now = System.currentTimeMillis();
        JcaX509v3CertificateBuilder b = new JcaX509v3CertificateBuilder(new X500Name(issuer),
                BigInteger.valueOf(now), new Date(now - 60_000), new Date(now + 86_400_000L),
                new X500Name(subject), subjectKeys.getPublic());
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca));
        return new JcaX509CertificateConverter().getCertificate(
                b.build(new JcaContentSignerBuilder(sigAlg).build(issuerKeys.getPrivate())));
    }
}
