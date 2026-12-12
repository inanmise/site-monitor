package com.sitemonitor.service.crypto;

import com.sitemonitor.service.CertificateCheckerService;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Kuantum toplu ölçüm sondası: denetleyici haritası → sabit özet; beklenmeyen hata sınıf adı olarak dışarı sızmaz. */
class PqcHostProbeTest {

    @Test
    void checkerExceptionBecomesReasonCodeNotClassName() {
        CertificateCheckerService checker = mock(CertificateCheckerService.class);
        when(checker.check(eq("a.example.com"), anyInt(), anyBoolean(), anyString(), anyInt()))
                .thenThrow(new IllegalStateException("iç ayrıntı"));
        Map<String, Object> m = new PqcHostProbe(checker).probe("a.example.com", 443, false);
        assertThat(m.get("status")).isEqualTo("error");
        assertThat(m.get("reason")).isEqualTo("probe_failed");
        assertThat(m.get("error")).isNull();
        assertThat(m.get("level")).isEqualTo("UNKNOWN");
    }

    @Test
    void measuredMapKeepsLevelAndFields() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("status", "valid");
        raw.put("chrome_p256_ca", "OK");
        raw.put("pq_key_exchange", "SUPPORTED");
        raw.put("pq_kex_group", "X25519MLKEM768");
        raw.put("tls13_supported", true);
        raw.put("public_key_algorithm", "RSA");
        raw.put("public_key_size", 2048);
        Map<String, Object> m = PqcHostProbe.compact("b.example.com", 8443, raw);
        assertThat(m.get("status")).isEqualTo("ok");
        assertThat(m.get("port")).isEqualTo(8443);
        assertThat(m.get("pq_group")).isEqualTo("X25519MLKEM768");
        assertThat(m.get("error")).isNull();
        assertThat(m.get("level")).isNotEqualTo("UNKNOWN");
        assertThat((List<?>) m.get("reasons")).isNotNull();
    }
}
