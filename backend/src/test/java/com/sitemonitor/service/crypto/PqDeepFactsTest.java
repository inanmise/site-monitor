package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Derin PQ ölçümünün saf parçaları (2026-12-24, kuantum geçişi paket K-A): düğüm seviyesi, düğüm listesi biçimi, en kötü
 * düğüm kuralı ve tazelik.
 */
class PqDeepFactsTest {

    private static PqKeyExchangeProbe.Detail detail(String result, Boolean tls13, String compat) {
        return new PqKeyExchangeProbe.Detail(PqKeyExchangeProbe.Result.valueOf(result), tls13, null, null, compat);
    }

    @ParameterizedTest(name = "[{index}] result={0} tls13={1} compat={2} → {3}")
    @DisplayName("düğüm seviyesi: PQ var → READY; TLS 1.3 yok / PQ yok / büyük ClientHello düşüyor → RISK; gerisi UNKNOWN")
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "SUPPORTED|true|ok|READY",
            "SUPPORTED|true|-|READY",
            "NOT_SUPPORTED|true|ok|RISK",
            "NOT_SUPPORTED|false|ok|RISK",
            "UNKNOWN|false|-|RISK",
            "UNKNOWN|true|failed|RISK",
            "SUPPORTED|true|failed|RISK",
            "NOT_SUPPORTED|-|-|UNKNOWN",
            "UNKNOWN|-|unknown|UNKNOWN",
            "UNKNOWN|true|ok|UNKNOWN",
    })
    void nodeLevelTable(String result, Boolean tls13, String compat, String level) {
        assertEquals(level, PqDeepFacts.nodeLevel(detail(result, tls13, compat)));
    }

    @Test
    @DisplayName("ölçülemeyen düğüm (detay yok) asla hazır değil")
    void missingDetailIsUnknown() {
        assertEquals(PqcReadiness.UNKNOWN, PqDeepFacts.nodeLevel(null));
        PqDeepFacts.Node n = PqDeepFacts.node("10.0.0.1", null);
        assertEquals("10.0.0.1", n.ip());
        assertEquals("UNKNOWN", n.kex());
        assertEquals(PqcReadiness.UNKNOWN, n.level());
        assertNull(n.tls13());
    }

    @Test
    @DisplayName("düğüm: sondanın grubu ve uyumu taşınır")
    void nodeCarriesProbeFacts() {
        PqKeyExchangeProbe.Detail d = new PqKeyExchangeProbe.Detail(PqKeyExchangeProbe.Result.SUPPORTED, true,
                "X25519MLKEM768", null, "ok");
        PqDeepFacts.Node n = PqDeepFacts.node("2001:db8::1", d);
        assertEquals(new PqDeepFacts.Node("2001:db8::1", true, "SUPPORTED", "X25519MLKEM768", "ok",
                PqcReadiness.READY), n);
    }

    @Test
    @DisplayName("düğüm listesi: bilinmeyen durum çözülemedi sayılır, en çok 8 düğüm, toplam 0–8")
    void nodesNormalised() {
        assertEquals(PqDeepFacts.N_UNRESOLVED, new PqDeepFacts.Nodes("weird", 0, null).status());
        List<PqDeepFacts.Node> many = new ArrayList<>();
        for (int i = 0; i < 12; i++) many.add(new PqDeepFacts.Node("10.0.0." + i, true, "SUPPORTED", null, "ok", "READY"));
        PqDeepFacts.Nodes n = new PqDeepFacts.Nodes(PqDeepFacts.N_OK, 12, many);
        assertEquals(PqDeepFacts.MAX_NODES, n.nodes().size());
        assertEquals(PqDeepFacts.MAX_NODES, n.total());
        assertEquals(0, new PqDeepFacts.Nodes(PqDeepFacts.N_OK, -3, List.of()).total());
        assertEquals(List.of("ok", "partial", "proxy", "single", "unresolved", "blocked"), PqDeepFacts.NODE_STATUSES);
    }

    @Test
    @DisplayName("satır hükmü: yalnız ok / partial ve en az iki düğüm")
    void countsRule() {
        PqDeepFacts.Node a = PqDeepFacts.node("10.0.0.1", null);
        PqDeepFacts.Node b = PqDeepFacts.node("10.0.0.2", null);
        assertTrue(new PqDeepFacts.Nodes(PqDeepFacts.N_OK, 2, List.of(a, b)).counts());
        assertTrue(new PqDeepFacts.Nodes(PqDeepFacts.N_PARTIAL, 2, List.of(a, b)).counts());
        assertFalse(new PqDeepFacts.Nodes(PqDeepFacts.N_SINGLE, 1, List.of(a)).counts());
        assertFalse(new PqDeepFacts.Nodes(PqDeepFacts.N_OK, 1, List.of(a)).counts());
        assertFalse(PqDeepFacts.Nodes.of(PqDeepFacts.N_PROXY).counts());
        assertFalse(PqDeepFacts.Nodes.of(PqDeepFacts.N_BLOCKED).counts());
    }

    @Test
    @DisplayName("JSON gidiş dönüş: düğümler, seviyeler, sayılar; bozuk girdi null")
    void jsonRoundTrip() {
        PqDeepFacts.Nodes n = new PqDeepFacts.Nodes(PqDeepFacts.N_PARTIAL, 3, List.of(
                new PqDeepFacts.Node("10.0.0.1", true, "SUPPORTED", "X25519MLKEM768", "ok", "READY"),
                new PqDeepFacts.Node("10.0.0.2", false, "NOT_SUPPORTED", null, "ok", "RISK")));
        PqDeepFacts.Nodes back = PqDeepFacts.Nodes.parse(n.json());
        assertNotNull(back);
        assertEquals(n, back);
        Map<String, Object> m = n.asMap();
        assertEquals(PqDeepFacts.N_PARTIAL, m.get("status"));
        assertEquals(3, m.get("total"));
        assertEquals(1L, m.get("ready"));
        assertEquals(1L, m.get("risk"));
        assertEquals(0L, m.get("unknown"));

        assertNull(PqDeepFacts.Nodes.parse(null));
        assertNull(PqDeepFacts.Nodes.parse(" "));
        assertNull(PqDeepFacts.Nodes.parse("{"));
        assertNull(PqDeepFacts.Nodes.parse("[]"));
        assertNull(PqDeepFacts.Nodes.parse("{\"v\":2,\"st\":\"ok\",\"nodes\":[]}"));
        assertNull(PqDeepFacts.Nodes.parse("{\"v\":1,\"st\":\"weird\",\"nodes\":[]}"));
        assertNull(PqDeepFacts.Nodes.parse("x".repeat(8001)));
        // bilinmeyen seviye UNKNOWN okunur, uzun metin 100 karakterde kesilir
        PqDeepFacts.Nodes odd = PqDeepFacts.Nodes.parse("{\"v\":1,\"st\":\"ok\",\"total\":2,\"nodes\":["
                + "{\"ip\":\"" + "a".repeat(150) + "\",\"tls13\":\"yes\",\"level\":\"GREEN\"},"
                + "{\"ip\":\"10.0.0.2\",\"tls13\":true,\"level\":\"READY\"}]}");
        assertNotNull(odd);
        assertEquals(PqcReadiness.UNKNOWN, odd.nodes().get(0).level());
        assertEquals(100, odd.nodes().get(0).ip().length());
        assertNull(odd.nodes().get(0).tls13());
        assertEquals(PqcReadiness.READY, odd.nodes().get(1).level());
    }

    @Test
    @DisplayName("en kötü düğüm: riskli ve ölçülemeyen düğümler sayılır, ölçülmeyen adres de bilinmiyor")
    void deepOfWorstNode() {
        PqDeepFacts.Node ready = new PqDeepFacts.Node("10.0.0.1", true, "SUPPORTED", null, "ok", "READY");
        PqDeepFacts.Node risk = new PqDeepFacts.Node("10.0.0.2", false, "NOT_SUPPORTED", null, "ok", "RISK");
        PqDeepFacts.Node unk = PqDeepFacts.node("10.0.0.3", null);
        PqcReadiness.Deep d = PqDeepFacts.deepOf(null,
                new PqDeepFacts.Nodes(PqDeepFacts.N_OK, 3, List.of(ready, risk, unk)));
        assertEquals(new PqcReadiness.Deep(false, 3, 1, 1), d);

        // toplam 4 ama 2 düğüm listede → eksik 2 adres bilinmiyor
        PqcReadiness.Deep gap = PqDeepFacts.deepOf(null,
                new PqDeepFacts.Nodes(PqDeepFacts.N_PARTIAL, 4, List.of(ready, ready)));
        assertEquals(new PqcReadiness.Deep(false, 4, 0, 2), gap);

        // tek düğüm / vekil → düğüm hükmü yok
        assertEquals(new PqcReadiness.Deep(false, 0, 0, 0),
                PqDeepFacts.deepOf(null, new PqDeepFacts.Nodes(PqDeepFacts.N_SINGLE, 1, List.of(risk))));
        assertEquals(new PqcReadiness.Deep(false, 0, 0, 0),
                PqDeepFacts.deepOf(null, PqDeepFacts.Nodes.of(PqDeepFacts.N_PROXY)));
    }

    @Test
    @DisplayName("taslak: yalnız taslak grup kabul ediliyorsa işaretlenir")
    void deepOfDraft() {
        PqGroupMatrix.Result draftOnly = new PqGroupMatrix.Result(PqGroupMatrix.ST_OK,
                Map.of("X25519MLKEM768", PqGroupMatrix.NO), PqGroupMatrix.YES, null);
        assertTrue(PqDeepFacts.deepOf(draftOnly, null).draftOnly());
        PqGroupMatrix.Result both = new PqGroupMatrix.Result(PqGroupMatrix.ST_OK,
                Map.of("X25519MLKEM768", PqGroupMatrix.YES), PqGroupMatrix.YES, null);
        assertFalse(PqDeepFacts.deepOf(both, null).draftOnly());
    }

    @Test
    @DisplayName("tazelik: 8 günden eski / okunamayan ölçüm hükme girmez; gelecekteki zaman kabul")
    void freshness() {
        Instant now = Instant.parse("2026-12-24T10:00:00Z");
        assertTrue(PqDeepFacts.fresh("2026-12-23T10:00:00Z", now));
        assertTrue(PqDeepFacts.fresh("2026-12-16T10:00:00", now));
        assertFalse(PqDeepFacts.fresh("2026-12-16T09:59:59", now));
        assertTrue(PqDeepFacts.fresh("2026-12-25T10:00:00Z", now));
        assertFalse(PqDeepFacts.fresh(null, now));
        assertFalse(PqDeepFacts.fresh("dün", now));
        assertFalse(PqDeepFacts.fresh("2026-12-23T10:00:00Z", null));

        String nodes = new PqDeepFacts.Nodes(PqDeepFacts.N_OK, 2, List.of(
                new PqDeepFacts.Node("10.0.0.1", true, "SUPPORTED", null, "ok", "READY"),
                new PqDeepFacts.Node("10.0.0.2", false, "NOT_SUPPORTED", null, "ok", "RISK"))).json();
        assertEquals(new PqcReadiness.Deep(false, 2, 1, 0),
                PqDeepFacts.deep(null, nodes, "2026-12-24T09:00:00", now));
        assertEquals(PqcReadiness.Deep.NONE, PqDeepFacts.deep(null, nodes, "2026-12-01T09:00:00", now));
        assertEquals(PqcReadiness.Deep.NONE, PqDeepFacts.deep(null, nodes, null, now));
    }

    @Test
    @DisplayName("zaman okuyucu: Z'li ve bölgesiz UTC; bozuk / uzun → null")
    void parseInstant() {
        assertEquals(Instant.parse("2026-12-24T10:00:00Z"), PqDeepFacts.parseInstant("2026-12-24T10:00:00Z"));
        assertEquals(Instant.parse("2026-12-24T10:00:00Z"), PqDeepFacts.parseInstant("2026-12-24T10:00:00"));
        assertEquals(Instant.parse("2026-12-24T10:00:00Z"), PqDeepFacts.parseInstant(" 2026-12-24t10:00:00z "));
        assertNull(PqDeepFacts.parseInstant("24.12.2026"));
        assertNull(PqDeepFacts.parseInstant("2026-12-24T10:00:00Z" + " ".repeat(30)));
        assertNull(PqDeepFacts.parseInstant(""));
    }
}
