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

    /** paket F4: büyük ClientHello uyumu. chrome | kex | tls13 | manual | compat | seviye | nedenler */
    @ParameterizedTest(name = "{0} {1} tls13={2} manual={3} compat={4} → {5}")
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "OK|UNKNOWN|true|false|failed|RISK|LARGE_HELLO_DROPPED",
            "OK|-|-|false|failed|RISK|LARGE_HELLO_DROPPED",
            "OK|UNKNOWN|false|false|failed|RISK|NO_TLS13;LARGE_HELLO_DROPPED",
            "AFFECTED|UNKNOWN|true|false|failed|CRITICAL|CHROME_P256_CA;LARGE_HELLO_DROPPED",
            "-|UNKNOWN|true|false|failed|RISK|CHAIN_UNKNOWN;LARGE_HELLO_DROPPED",
            "OK|SUPPORTED|true|false|ok|READY|",
            "OK|UNKNOWN|-|false|unknown|UNKNOWN|KEX_UNMEASURED",
            "OK|UNKNOWN|-|false|-|UNKNOWN|KEX_UNMEASURED",
            "OK|NOT_SUPPORTED|true|false|ok|RISK|NO_PQ_KEX",
            "OK|-|-|true|failed|NOT_APPLICABLE|",
            "OK|SUPPORTED|true|false|bogus|READY|",
    })
    void helloCompat(String chrome, String kex, Boolean tls13, boolean manual, String compat, String level,
                     String reasons) {
        PqcReadiness.Result r = PqcReadiness.evaluate(chrome, kex, tls13, "RSA", 2048, manual, compat);
        assertEquals(level, r.level());
        List<String> want = reasons == null || reasons.isBlank() ? List.of() : Arrays.asList(reasons.split(";"));
        assertEquals(want, r.reasons());
    }

    @Test
    @DisplayName("Yeni neden listenin SONUNA eklendi (sıra kalıcı)")
    void largeHelloReasonAppended() {
        // Paket K-A (2026-12-24) üç nedeni LARGE_HELLO_DROPPED'in ARKASINA ekledi; sıra kalıcı.
        assertEquals(List.of("LARGE_HELLO_DROPPED", "PQ_DRAFT_GROUP", "PQ_NODE_NOT_READY", "PQ_NODE_UNMEASURED"),
                PqcReadiness.REASONS.subList(PqcReadiness.REASONS.size() - 4, PqcReadiness.REASONS.size()));
        assertEquals(PqcReadiness.evaluate("OK", "SUPPORTED", true, "RSA", 2048, false),
                PqcReadiness.evaluate("OK", "SUPPORTED", true, "RSA", 2048, false, null));
    }

    @Test
    @DisplayName("Paket K-A: derin ölçüm yok / NONE → sonuç bayt bayt aynı")
    void deepNoneIsByteIdentical() {
        for (String kex : new String[] {"SUPPORTED", "NOT_SUPPORTED", "UNKNOWN", null}) {
            PqcReadiness.Result plain = PqcReadiness.evaluate("OK", kex, true, "RSA", 2048, false, null);
            assertEquals(plain, PqcReadiness.evaluate("OK", kex, true, "RSA", 2048, false, null, null));
            assertEquals(plain, PqcReadiness.evaluate("OK", kex, true, "RSA", 2048, false, null,
                    PqcReadiness.Deep.NONE));
        }
    }

    @ParameterizedTest(name = "[{index}] kex={0} draftOnly={1} total={2} bad={3} unknown={4} manual={5} → {6}")
    @DisplayName("Paket K-A: taslak grup ve düğüm doğruluk tablosu")
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            // taslak: varsayılan sonda PQ görmediyse RISK; PQ görüldüyse taslak sayılmaz
            "NOT_SUPPORTED|true|0|0|0|false|RISK|NO_PQ_KEX;PQ_DRAFT_GROUP",
            "UNKNOWN|true|0|0|0|false|RISK|KEX_UNMEASURED;PQ_DRAFT_GROUP",
            "SUPPORTED|true|0|0|0|false|READY|",
            // düğümler: en kötü düğüm satırı belirler; ulaşılamayan düğüm asla hazır değil
            "SUPPORTED|false|3|0|0|false|READY|",
            "SUPPORTED|false|3|1|0|false|RISK|PQ_NODE_NOT_READY",
            "SUPPORTED|false|3|0|1|false|UNKNOWN|PQ_NODE_UNMEASURED",
            "SUPPORTED|false|3|1|1|false|RISK|PQ_NODE_NOT_READY;PQ_NODE_UNMEASURED",
            // tek düğüm satır hükmüne girmez
            "SUPPORTED|false|1|1|0|false|READY|",
            // elle yüklenen sertifikada derin ölçüm uygulanmaz
            "-|true|3|1|1|true|NOT_APPLICABLE|",
    })
    void deepTable(String kex, boolean draftOnly, int total, int bad, int unknown, boolean manual, String level,
                   String reasons) {
        PqcReadiness.Result r = PqcReadiness.evaluate("OK", kex, manual ? null : Boolean.TRUE, "RSA", 2048, manual,
                null, new PqcReadiness.Deep(draftOnly, total, bad, unknown));
        assertEquals(level, r.level());
        List<String> want = reasons == null || reasons.isBlank() ? List.of() : Arrays.asList(reasons.split(";"));
        assertEquals(want, r.reasons());
    }
}
