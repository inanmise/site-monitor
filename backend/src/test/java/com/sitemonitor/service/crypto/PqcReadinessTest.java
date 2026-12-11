package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PqcReadiness — kuantum geçişi hazırlık seviyesi")
class PqcReadinessTest {

    /** chrome | kex | tls13 | alg | size | manual | beklenen seviye | nedenler (; ile) */
    @ParameterizedTest(name = "{0} {1} tls13={2} {3}/{4} manual={5} → {6}")
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "AFFECTED|SUPPORTED|true|RSA|2048|false|CRITICAL|CHROME_P256_CA",
            "AFFECTED|NOT_SUPPORTED|false|EC|256|false|CRITICAL|CHROME_P256_CA;NO_TLS13;LEAF_P256",
            "OK|NOT_SUPPORTED|true|RSA|2048|false|RISK|NO_PQ_KEX",
            "OK|NOT_SUPPORTED|false|RSA|2048|false|RISK|NO_TLS13",
            "OK|SUPPORTED|true|EC|256|false|PARTIAL|LEAF_P256",
            "OK|SUPPORTED|true|ECDSA|384|false|READY|",
            "OK|SUPPORTED|true|RSA|2048|false|READY|",
            "PRIVATE|SUPPORTED|true|RSA|2048|false|READY|PRIVATE_PKI",
            "OK|UNKNOWN|-|RSA|2048|false|UNKNOWN|KEX_UNMEASURED",
            "OK|-|-|RSA|2048|false|UNKNOWN|KEX_UNMEASURED",
            "-|SUPPORTED|true|RSA|2048|false|UNKNOWN|CHAIN_UNKNOWN",
            "UNKNOWN|NOT_SUPPORTED|true|RSA|2048|false|RISK|NO_PQ_KEX;CHAIN_UNKNOWN",
            "OK|-|-|EC|256|true|NOT_APPLICABLE|LEAF_P256",
            "AFFECTED|-|-|RSA|2048|true|CRITICAL|CHROME_P256_CA",
            "-|-|-|RSA|2048|true|UNKNOWN|CHAIN_UNKNOWN",
            "-|-|-|-|-|false|UNKNOWN|KEX_UNMEASURED;CHAIN_UNKNOWN",
    })
    void table(String chrome, String kex, Boolean tls13, String alg, Integer size, boolean manual,
               String level, String reasons) {
        PqcReadiness.Result r = PqcReadiness.evaluate(chrome, kex, tls13, alg, size, manual);
        assertEquals(level, r.level());
        List<String> want = reasons == null || reasons.isBlank() ? List.of() : Arrays.asList(reasons.split(";"));
        assertEquals(want, r.reasons());
    }

    @Test
    @DisplayName("Nedenler kalıcı sırada; bilinmeyen asla READY değil")
    void order() {
        PqcReadiness.Result r = PqcReadiness.evaluate("AFFECTED", "NOT_SUPPORTED", true, "EC", 256, false);
        assertEquals(List.of("CHROME_P256_CA", "NO_PQ_KEX", "LEAF_P256"), r.reasons());
        for (String chrome : new String[] {null, "UNKNOWN"}) {
            assertTrue(!PqcReadiness.READY.equals(PqcReadiness.evaluate(chrome, "SUPPORTED", true, "RSA", 2048, false).level()));
        }
        assertEquals(6, PqcReadiness.LEVELS.size());
    }
}
