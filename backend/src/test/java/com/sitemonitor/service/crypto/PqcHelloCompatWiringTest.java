package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.service.CertificateCheckerService;
import com.sitemonitor.service.CertificateHealthRules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Paket F4: büyük ClientHello uyumu ve STARTTLS lehçesi kart satırına, sondaya ve hazırlık kuralına doğru taşınır. */
class PqcHelloCompatWiringTest {

    @Test
    @DisplayName("Yalnız bilinen uyum değeri (ok / failed) dışa verilir; unknown ve bozuk değer yok sayılır")
    void knownHelloCompat() {
        assertThat(CertificateDto.knownHelloCompat(" FAILED ")).isEqualTo("failed");
        assertThat(CertificateDto.knownHelloCompat("ok")).isEqualTo("ok");
        assertThat(CertificateDto.knownHelloCompat("unknown")).isNull();
        assertThat(CertificateDto.knownHelloCompat("x")).isNull();
        assertThat(CertificateDto.knownHelloCompat(null)).isNull();
    }

    @Test
    @DisplayName("Kart satırı: uyum failed → RISK + LARGE_HELLO_DROPPED; yüklenen sertifikada uyum ve lehçe yok")
    void cardRow() {
        LatestCheck lc = new LatestCheck();
        lc.setDomain("mail.example.test");
        lc.setStatus("error");
        lc.setChromeP256Ca("OK");
        lc.setPqKeyExchange("UNKNOWN");
        lc.setTls13Supported(true);
        lc.setPublicKeyAlgorithm("RSA");
        lc.setPublicKeySize(2048);
        lc.setPqHelloCompat("failed");
        lc.setPqStarttls("SMTP");
        CertificateDto d = CertificateDto.from(lc, List.of(), List.of(), List.of());
        assertThat(d.getPqcLevel()).isEqualTo(PqcReadiness.RISK);
        assertThat(d.getPqcReasons()).containsExactly(PqcReadiness.R_LARGE_HELLO_DROPPED);
        assertThat(d.getPqHelloCompat()).isEqualTo("failed");
        assertThat(d.getPqStarttls()).isEqualTo("SMTP");

        lc.setVia(CertificateHealthRules.VIA_UPLOAD);
        CertificateDto up = CertificateDto.from(lc, List.of(), List.of(), List.of());
        assertThat(up.getPqHelloCompat()).isNull();
        assertThat(up.getPqStarttls()).isNull();
        assertThat(up.getPqcReasons() == null ? List.of() : up.getPqcReasons()).doesNotContain(PqcReadiness.R_LARGE_HELLO_DROPPED);
    }

    @Test
    @DisplayName("Kontrol sonucuna yazım: putPqDetail dört alanı birlikte koyar")
    void putPqDetail() {
        Map<String, Object> r = new LinkedHashMap<>();
        CertificateCheckerService.putPqDetail(r, new PqKeyExchangeProbe.Detail(PqKeyExchangeProbe.Result.UNKNOWN, true, null,
                "NO_ANSWER", PqKeyExchangeProbe.COMPAT_FAILED));
        assertThat(r).containsEntry("pq_key_exchange", "UNKNOWN").containsEntry("tls13_supported", true)
                .containsEntry("pq_hello_compat", "failed");
    }

    @Test
    @DisplayName("Uç sondası özeti: uyum + lehçe alanları, hazırlık kuralı uyumu görür")
    void hostProbeCompact() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("status", "error");
        raw.put("chrome_p256_ca", "OK");
        raw.put("pq_key_exchange", "UNKNOWN");
        raw.put("tls13_supported", true);
        raw.put("public_key_algorithm", "RSA");
        raw.put("public_key_size", 2048);
        raw.put("pq_hello_compat", "failed");
        raw.put("pq_starttls", "IMAP");
        Map<String, Object> m = PqcHostProbe.compact("imap.example.test", 143, raw);
        assertThat(m.get("hello_compat")).isEqualTo("failed");
        assertThat(m.get("starttls")).isEqualTo("IMAP");
        assertThat(m.get("level")).isEqualTo(PqcReadiness.RISK);
        assertThat(String.valueOf(m.get("reasons"))).contains(PqcReadiness.R_LARGE_HELLO_DROPPED);
    }
}
