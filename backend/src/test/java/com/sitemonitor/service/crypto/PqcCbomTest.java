package com.sitemonitor.service.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitemonitor.dto.CertificateDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kuantum geçişi F3 — CBOM (CycloneDX 1.6). Belge şekli: bomFormat / specVersion / urn:uuid seri numarası, her bileşenin
 * tekil bom-ref'i, her başvurunun (imza, açık anahtar, anahtar değişimi, bağımlılık) var olan bir bileşeni göstermesi;
 * bilinmeyen alan yazılmaz; bileşen tavanı aşılırsa kayıt yarım yazılmaz ve truncated=true.
 */
class PqcCbomTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-12T09:00:00Z");
    private static final UUID SERIAL = UUID.fromString("00000000-0000-4000-8000-000000000001");

    private static CertificateDto row(String domain, Integer port, String level, String sig, String keyAlg, Integer size,
                                      String tls, Boolean tls13, String group) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain);
        c.setPort(port);
        c.setPqcLevel(level);
        c.setPqcReasons(level.equals("CRITICAL") ? List.of("CHROME_P256_CA") : List.of());
        c.setSignatureAlgorithm(sig);
        c.setPublicKeyAlgorithm(keyAlg);
        c.setPublicKeySize(size);
        c.setTlsVersion(tls);
        c.setTls13Supported(tls13);
        c.setPqKexGroup(group);
        c.setSubjectDn("CN=" + domain);
        c.setIssuerDn("CN=Example CA, O=Example");
        c.setIssuerCn("Example CA");
        c.setNotBefore("2026-01-01T00:00:00Z");
        c.setNotAfter("2027-01-01T00:00:00");
        c.setCipherSuite("TLS_AES_128_GCM_SHA256");
        c.setChromeP256Ca(level.equals("CRITICAL") ? "AFFECTED" : "OK");
        return c;
    }

    private static JsonNode json(PqcCbom.Result r) throws Exception {
        return JSON.readTree(JSON.writeValueAsBytes(r.bom()));
    }

    @Test
    @DisplayName("belge şekli: CycloneDX 1.6, urn:uuid, tekil bom-ref, her başvuru var olan bileşeni gösterir")
    void shape() throws Exception {
        List<CertificateDto> rows = List.of(
                row("a.example.com", 443, "CRITICAL", "SHA256withECDSA", "EC", 256, "TLSv1.3", true, "X25519MLKEM768"),
                row("b.example.com", 8443, "READY", "SHA256withRSA", "RSA", 2048, "TLSv1.2", false, "x25519"),
                row("c.example.com", 443, "RISK", "SHA256withRSA", "RSA", 2048, "TLSv1.3", true, null));
        PqcCbom.Result r = PqcCbom.build(rows, NOW, "20.256.0", "mine", SERIAL);
        JsonNode b = json(r);
        assertThat(b.get("bomFormat").asText()).isEqualTo("CycloneDX");
        assertThat(b.get("specVersion").asText()).isEqualTo("1.6");
        assertThat(b.get("serialNumber").asText()).matches("urn:uuid:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
        assertThat(b.get("version").asInt()).isEqualTo(1);
        assertThat(b.at("/metadata/timestamp").asText()).isEqualTo("2026-12-12T09:00:00Z");
        assertThat(b.at("/metadata/tools/components/0/name").asText()).isEqualTo("SiteMonitor");
        assertThat(b.at("/metadata/tools/components/0/version").asText()).isEqualTo("20.256.0");

        Set<String> refs = new HashSet<>();
        for (JsonNode c : b.get("components")) {
            assertThat(c.get("type").asText()).isEqualTo("cryptographic-asset");
            assertThat(refs.add(c.get("bom-ref").asText())).as("tekil bom-ref").isTrue();
            assertThat(c.at("/cryptoProperties/assetType").asText())
                    .isIn("certificate", "protocol", "algorithm", "related-crypto-material");
        }
        List<String> pointers = new ArrayList<>();
        for (JsonNode c : b.get("components")) {
            JsonNode cp = c.at("/cryptoProperties/certificateProperties");
            if (!cp.isMissingNode()) {
                pointers.add(cp.get("signatureAlgorithmRef").asText());
                pointers.add(cp.get("subjectPublicKeyRef").asText());
                assertThat(cp.get("certificateFormat").asText()).isEqualTo("X.509");
                assertThat(cp.get("notValidAfter").asText()).isEqualTo("2027-01-01T00:00:00Z");
            }
            JsonNode rp = c.at("/cryptoProperties/relatedCryptoMaterialProperties");
            if (!rp.isMissingNode()) pointers.add(rp.get("algorithmRef").asText());
            JsonNode pp = c.at("/cryptoProperties/protocolProperties");
            if (!pp.isMissingNode() && pp.has("cryptoRefArray")) pp.get("cryptoRefArray").forEach(n -> pointers.add(n.asText()));
        }
        for (JsonNode d : b.get("dependencies")) {
            pointers.add(d.get("ref").asText());
            d.get("dependsOn").forEach(n -> pointers.add(n.asText()));
        }
        assertThat(pointers).isNotEmpty().allMatch(refs::contains);

        // 3 sertifika + 3 protokol + paylaşılan: 2 imza + 2 anahtar türü + 2 anahtar + 2 KEX grubu
        assertThat(r.certificates()).isEqualTo(3);
        assertThat(r.components()).isEqualTo(b.get("components").size()).isEqualTo(14);
        assertThat(r.truncated()).isFalse();
        assertThat(b.get("dependencies").size()).isEqualTo(3);
        assertThat(b.at("/metadata/properties").toString()).contains("\"sitemonitor:truncated\"").contains("\"false\"");
    }

    @Test
    @DisplayName("protokol: TLS sürümü normalize, ML-KEM grubu 'kem', yüklenen sertifikaya protokol yok, seviye özellik")
    void protocolAndUpload() throws Exception {
        CertificateDto up = row("upload-key", null, "NOT_APPLICABLE", "SHA256withRSA", "RSA", 4096, null, null, null);
        up.setVia("upload");
        PqcCbom.Result r = PqcCbom.build(List.of(
                row("a.example.com", 443, "CRITICAL", "SHA256withECDSA", "EC", 256, "TLSv1.3", true, "X25519MLKEM768"), up),
                NOW, null, "all", SERIAL);
        JsonNode b = json(r);
        String all = b.toString();
        assertThat(all).contains("\"version\":\"1.3\"").contains("\"primitive\":\"kem\"")
                .contains("\"sitemonitor:pqc-level\",\"value\":\"CRITICAL\"")
                .contains("\"sitemonitor:pqc-level\",\"value\":\"NOT_APPLICABLE\"")
                .contains("\"sitemonitor:source\",\"value\":\"upload\"")
                .contains("\"sitemonitor:scope\",\"value\":\"all\"");
        assertThat(b.at("/metadata/tools/components/0/version").asText()).isEqualTo("unknown");
        long protocols = 0;
        for (JsonNode c : b.get("components")) if ("protocol".equals(c.at("/cryptoProperties/assetType").asText())) protocols++;
        assertThat(protocols).isEqualTo(1);
        assertThat(PqcCbom.tlsVersion("TLS 1.2")).isEqualTo("1.2");
        assertThat(PqcCbom.tlsVersion("SSLv3")).isNull();
        assertThat(PqcCbom.kexPrimitive("x25519")).isEqualTo("key-agree");
        assertThat(PqcCbom.keyPrimitive("RSA")).isEqualTo("pke");
        assertThat(PqcCbom.keyPrimitive("EC")).isEqualTo("signature");
    }

    @Test
    @DisplayName("liste satırı (ayrıntı alanları boş, yalnız ham kuantum girdileri dolu): protokol, şifre, grup ve zincir yine yazılır")
    void listRowUsesPqcInputs() throws Exception {
        CertificateDto c = row("list.example.com", 443, "CRITICAL", "SHA256withECDSA", "EC", 256, null, null, null);
        c.setCipherSuite(null);
        c.setChromeP256Ca(null);
        c.setPqcInputs(new CertificateDto.PqcInputs("AFFECTED", List.of("CN=Liste CA"), "INTERMEDIATE", true,
                "X25519MLKEM768", "TLSv1.3", "TLS_AES_256_GCM_SHA384"));
        JsonNode b = json(PqcCbom.build(List.of(c), NOW, null, "all", SERIAL));
        String all = b.toString();
        assertThat(all).contains("\"version\":\"1.3\"").contains("TLS_AES_256_GCM_SHA384").contains("\"primitive\":\"kem\"")
                .contains("\"sitemonitor:chrome-p256-ca\",\"value\":\"AFFECTED\"")
                .contains("\"sitemonitor:chrome-p256-ca-link\",\"value\":\"INTERMEDIATE\"")
                .contains("\"sitemonitor:tls13-supported\",\"value\":\"true\"")
                .contains("\"sitemonitor:pq-key-exchange-group\",\"value\":\"X25519MLKEM768\"");
    }

    @Test
    @DisplayName("bilinmeyen alan yazılmaz: algoritma / anahtar / tarih yoksa başvuru da yok, seviyesiz satır UNKNOWN")
    void unknownFieldsNotInvented() throws Exception {
        CertificateDto c = new CertificateDto();
        c.setDomain("bare.example.com");
        c.setNotAfter("bozuk");
        JsonNode b = json(PqcCbom.build(List.of(c), NOW, "x", "mine", SERIAL));
        JsonNode cp = b.at("/components/0/cryptoProperties/certificateProperties");
        assertThat(cp.has("signatureAlgorithmRef")).isFalse();
        assertThat(cp.has("subjectPublicKeyRef")).isFalse();
        assertThat(cp.has("notValidAfter")).isFalse();
        assertThat(b.toString()).contains("\"sitemonitor:pqc-level\",\"value\":\"UNKNOWN\"");
    }

    @Test
    @DisplayName("tavan: bileşen 10 000'i aşamaz, kayıt yarım yazılmaz, truncated=true; aynı uç iki kez tekil ref alır")
    void capAndUniqueRefs() throws Exception {
        List<CertificateDto> rows = new ArrayList<>();
        for (int i = 0; i < 6000; i++) {
            rows.add(row("h" + i + ".example.com", 443, "READY", "SHA256withRSA", "RSA", 2048, "TLSv1.3", true, "x25519"));
        }
        PqcCbom.Result r = PqcCbom.build(rows, NOW, "x", "mine", SERIAL);
        assertThat(r.components()).isLessThanOrEqualTo(PqcCbom.MAX_COMPONENTS);
        assertThat(r.truncated()).isTrue();
        assertThat(r.rowsTotal()).isEqualTo(6000);
        assertThat(r.certificates()).isLessThan(6000);
        JsonNode b = json(r);
        assertThat(b.get("dependencies").size()).isEqualTo(r.certificates());
        assertThat(b.at("/metadata/properties").toString()).contains("\"sitemonitor:truncated\",\"value\":\"true\"");

        PqcCbom.Result dup = PqcCbom.build(List.of(
                row("d.example.com", 443, "READY", "SHA256withRSA", "RSA", 2048, "TLSv1.3", true, null),
                row("d.example.com", 443, "READY", "SHA256withRSA", "RSA", 2048, "TLSv1.3", true, null)), NOW, "x", "mine", SERIAL);
        Set<String> refs = new HashSet<>();
        for (JsonNode c : json(dup).get("components")) assertThat(refs.add(c.get("bom-ref").asText())).isTrue();
    }

    @Test
    @DisplayName("katalog künyesi: yaş ve 90 günlük tazelik eşiği; tarih yoksa bilinmiyor")
    void catalogStatus() {
        LocalDate retrieved = LocalDate.parse(ChromeRootStore.RETRIEVED);
        var fresh = ChromeRootStore.catalogStatus(retrieved.plusDays(ChromeRootStore.STALE_AFTER_DAYS));
        assertThat(fresh.get("version")).isEqualTo(ChromeRootStore.VERSION);
        assertThat(fresh.get("age_days")).isEqualTo((long) ChromeRootStore.STALE_AFTER_DAYS);
        assertThat(fresh.get("stale")).isEqualTo(false);
        var stale = ChromeRootStore.catalogStatus(retrieved.plusDays(ChromeRootStore.STALE_AFTER_DAYS + 1L));
        assertThat(stale.get("stale")).isEqualTo(true);
        var unknown = ChromeRootStore.catalogStatus(null);
        assertThat(unknown.get("age_days")).isNull();
        assertThat(unknown.get("stale")).isNull();
    }
}
