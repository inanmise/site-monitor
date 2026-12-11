package com.sitemonitor.controller;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kuantum geçişi paket D2 (2026-12-11): sertifika penceresinin canlı önizlemesi liste satırıyla AYNI hazırlık
 * kuralını taşır ({@code pqc_level} + {@code pqc_reasons}); yüklenen sertifika her zaman {@code NOT_APPLICABLE}.
 */
class CertificatePreviewPqcTest {

    private static Map<String, Object> network(String chain, String kex, Boolean tls13) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("status", "valid");
        r.put("domain", "a.example.com");
        r.put("san", List.of("a.example.com"));
        r.put("tls_version", "TLSv1.3");
        r.put("public_key_algorithm", "EC");
        r.put("public_key_size", 384);
        if (chain != null) r.put("chrome_p256_ca", chain);
        if (kex != null) r.put("pq_key_exchange", kex);
        if (tls13 != null) r.put("tls13_supported", tls13);
        return r;
    }

    @Test
    void networkPreviewCarriesReadiness() {
        Map<String, Object> critical = network("AFFECTED", "SUPPORTED", true);
        CertificateController.putPreviewAssessment("a.example.com", critical);
        assertThat(critical.get("pqc_level")).isEqualTo("CRITICAL");
        assertThat(String.valueOf(critical.get("pqc_reasons"))).contains("CHROME_P256_CA");

        Map<String, Object> ready = network("OK", "SUPPORTED", true);
        CertificateController.putPreviewAssessment("a.example.com", ready);
        assertThat(ready.get("pqc_level")).isEqualTo("READY");
        assertThat(ready).doesNotContainKey("pqc_reasons");

        // ölçülmemiş anahtar değişimi hazır sayılmaz
        Map<String, Object> unknown = network("OK", null, null);
        CertificateController.putPreviewAssessment("a.example.com", unknown);
        assertThat(unknown.get("pqc_level")).isEqualTo("UNKNOWN");
    }

    @Test
    void uploadedPreviewIsNotApplicable() {
        Map<String, Object> r = network("OK", null, null);
        r.put("via", "upload");
        CertificateController.putManualPreviewAssessment(r);
        assertThat(r.get("pqc_level")).isEqualTo("NOT_APPLICABLE");
    }
}
