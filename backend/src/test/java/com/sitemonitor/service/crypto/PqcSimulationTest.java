package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Ne olursa" simülasyonu (paket F2). Simülasyon Java'nın kendi {@link PqcReadiness} kuralını çalıştırır; kural girdileri
 * satırın seviye + nedenlerinden geri kurulur — bu test geri kurmanın BÜTÜN girdi uzayında kaybsız olduğunu kanıtlar
 * (yeniden değerlendirme seviye ve nedenleri birebir verir), böylece simülasyon sayfanın gösterdiği seviyeden sapmaz.
 */
class PqcSimulationTest {

    private static final List<String> CHAINS = Arrays.asList(null, "AFFECTED", "OK", "PRIVATE", "UNKNOWN");
    private static final List<String> KEXES = Arrays.asList(null, "SUPPORTED", "NOT_SUPPORTED", "ERROR", "UNKNOWN");
    private static final List<Boolean> TLS = Arrays.asList(null, true, false);
    private static final List<String[]> LEAVES = Arrays.asList(new String[]{null, null}, new String[]{"EC", "256"},
            new String[]{"EC", "384"}, new String[]{"RSA", "2048"}, new String[]{"ECDSA", "256"});

    @Test
    @DisplayName("geri kurma kayıpsız: her girdi bileşimi için reconstruct(seviye, nedenler) yeniden aynı seviye + nedenleri verir")
    void reconstructionIsLossless() {
        int n = 0;
        for (String chain : CHAINS) for (String kex : KEXES) for (Boolean t13 : TLS) for (String[] leaf : LEAVES)
            for (boolean manual : new boolean[]{false, true}) {
                Integer size = leaf[1] == null ? null : Integer.valueOf(leaf[1]);
                PqcReadiness.Result orig = PqcReadiness.evaluate(chain, kex, t13, leaf[0], size, manual);
                PqcSimulation.Inputs in = PqcSimulation.reconstruct(orig.level(), orig.reasons(), manual);
                assertThat(in).isNotNull();
                PqcReadiness.Result back = PqcSimulation.evaluate(in);
                assertThat(back).as("%s %s %s %s/%s manual=%s", chain, kex, t13, leaf[0], leaf[1], manual).isEqualTo(orig);
                n++;
            }
        assertThat(n).isEqualTo(5 * 5 * 3 * 5 * 2);
    }

    @Test
    @DisplayName("büyük ClientHello düşürülen (F4) satırlar da kayıpsız geri kurulur ve simüle edilir; düşürme nedeni simülasyonda kalır")
    void largeHelloDroppedRows() {
        int n = 0;
        for (String chain : CHAINS) for (String kex : KEXES) for (Boolean t13 : TLS) for (String[] leaf : LEAVES) {
            Integer size = leaf[1] == null ? null : Integer.valueOf(leaf[1]);
            PqcReadiness.Result orig = PqcReadiness.evaluate(chain, kex, t13, leaf[0], size, false, "failed");
            PqcSimulation.Inputs in = PqcSimulation.reconstruct(orig.level(), orig.reasons(), false);
            assertThat(in).isNotNull();
            assertThat(PqcSimulation.evaluate(in)).as("%s %s %s %s/%s", chain, kex, t13, leaf[0], leaf[1]).isEqualTo(orig);
            n++;
        }
        assertThat(n).isEqualTo(5 * 5 * 3 * 5);
        // kritik + büyük hello düşürülüyor: zincir düzelince RISK kalır (yol sorunu sürer), eskiden simüle edilmiyordu
        assertThat(sim("CRITICAL", List.of("CHROME_P256_CA", "LARGE_HELLO_DROPPED"), false, "chain")).isEqualTo("RISK");
        assertThat(sim("CRITICAL", List.of("CHROME_P256_CA", "LARGE_HELLO_DROPPED"), false, "chain_pq")).isEqualTo("RISK");
    }

    @Test
    @DisplayName("hedef zincir: yalnız etkilenen zincir temizlenir; anahtar değişimi / TLS / yaprak aynen; bilinmeyen zincir bilinmeyen kalır")
    void transformChain() {
        // kritik + PQ var + yaprak RSA → hazır
        assertThat(sim("CRITICAL", List.of("CHROME_P256_CA"), false, "chain")).isEqualTo("READY");
        // kritik + TLS 1.3 yok → risk (anahtar değişimi düzelmedi)
        assertThat(sim("CRITICAL", List.of("CHROME_P256_CA", "NO_TLS13"), false, "chain")).isEqualTo("RISK");
        // kritik + yaprak P-256 → kısmi
        assertThat(sim("CRITICAL", List.of("CHROME_P256_CA", "LEAF_P256"), false, "chain")).isEqualTo("PARTIAL");
        // kritik + anahtar değişimi ölçülmedi → bilinmeyen (asla hazır)
        assertThat(sim("CRITICAL", List.of("CHROME_P256_CA", "KEX_UNMEASURED"), false, "chain")).isEqualTo("UNKNOWN");
        // yüklenen kritik → uygulanmaz
        assertThat(sim("CRITICAL", List.of("CHROME_P256_CA"), true, "chain")).isEqualTo("NOT_APPLICABLE");
        // zinciri bilinmeyen risk satırı → risk kalır
        assertThat(sim("RISK", List.of("NO_PQ_KEX", "CHAIN_UNKNOWN"), false, "chain")).isEqualTo("RISK");
    }

    @Test
    @DisplayName("hedef zincir + PQ: ağ ucu TLS 1.3 + hibrit anahtar değişimi kazanır; bilinmeyen zincir yine bilinmeyen")
    void transformChainPq() {
        assertThat(sim("CRITICAL", List.of("CHROME_P256_CA", "NO_TLS13"), false, "chain_pq")).isEqualTo("READY");
        assertThat(sim("RISK", List.of("NO_PQ_KEX"), false, "chain_pq")).isEqualTo("READY");
        assertThat(sim("UNKNOWN", List.of("KEX_UNMEASURED"), false, "chain_pq")).isEqualTo("READY");
        assertThat(sim("RISK", List.of("NO_PQ_KEX", "CHAIN_UNKNOWN"), false, "chain_pq")).isEqualTo("UNKNOWN");
        assertThat(sim("RISK", List.of("NO_TLS13", "LEAF_P256"), false, "chain_pq")).isEqualTo("PARTIAL");
        assertThat(sim("NOT_APPLICABLE", List.of(), true, "chain_pq")).isEqualTo("NOT_APPLICABLE");
    }

    @Test
    @DisplayName("seviyesiz ya da tutarsız (seviye nedenlerle uyuşmayan) satır simüle edilmez")
    void inconsistentRowsUntouched() {
        assertThat(PqcSimulation.simulatedLevel(row("a.com", null, null, null, null), "chain_pq")).isNull();
        assertThat(PqcSimulation.simulatedLevel(row("a.com", "BOGUS", null, null, null), "chain_pq")).isNull();
        // READY diyor ama nedeninde etkilenen zincir var → geri kurulamaz
        assertThat(PqcSimulation.simulatedLevel(row("a.com", "READY", List.of("CHROME_P256_CA"), null, null), "chain")).isNull();
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("simülasyon: CA / takım / alan adı seçimi, önce → sonra sayıları, kapsam puanı, kritiklerin bitiş dağılımı")
    void simulate() {
        List<CertificateDto> rows = new ArrayList<>();
        rows.add(row("a.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L, List.of("CN=Ca One")));
        rows.get(0).setNotAfter("2027-01-10T00:00:00Z");
        rows.add(row("b.com", "CRITICAL", List.of("CHROME_P256_CA", "NO_TLS13"), 1L, List.of("CN=Ca One", "CN=Ca Two")));
        rows.get(1).setNotAfter("2027-06-01T00:00:00Z");
        rows.add(row("c.com", "CRITICAL", List.of("CHROME_P256_CA"), 2L, List.of("CN=Ca Two")));
        rows.add(row("d.com", "READY", List.of(), 2L, null));
        rows.add(row("e.com", null, null, null, null));
        rows.add(row("a.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L, List.of("CN=Ca One")));   // tekrar sayılmaz
        Instant now = Instant.parse("2026-12-12T10:00:00Z");

        Map<String, Object> ca = PqcSimulation.simulate(rows,
                new PqcSimulation.Selector("ca", "CN=Ca One", null, null), "chain", now);
        assertThat(ca.get("simulation")).isEqualTo(true);
        assertThat(ca.get("matched")).isEqualTo(2);
        assertThat(ca.get("changed")).isEqualTo(2);
        assertThat((Map<String, Integer>) ca.get("before")).containsEntry("CRITICAL", 2);
        assertThat((Map<String, Integer>) ca.get("after")).containsEntry("READY", 1).containsEntry("RISK", 1)
                .containsEntry("CRITICAL", 0);
        // kapsam: 5 kayıt (tekrar yok), 3 kritik → 1 kritik (c.com seçilmedi)
        assertThat((Map<String, Integer>) ca.get("scope_before")).containsEntry("CRITICAL", 3).containsEntry("UNKNOWN", 1);
        assertThat((Map<String, Integer>) ca.get("scope_after")).containsEntry("CRITICAL", 1).containsEntry("READY", 2)
                .containsEntry("RISK", 1);
        assertThat(ca.get("score_before")).isEqualTo(25);   // 4/16 → 25
        assertThat(ca.get("score_after")).isEqualTo(56);    // (8+1)/16 = 56,25 → 56
        Map<String, Integer> exp = (Map<String, Integer>) ca.get("critical_expiry");
        assertThat(exp).containsEntry("before_deadline", 1).containsEntry("after_deadline", 1).containsEntry("unknown", 0);
        assertThat(ca.get("days_left")).isEqualTo(93L);

        Map<String, Object> team = PqcSimulation.simulate(rows, new PqcSimulation.Selector("team", null, 2L, null), "chain_pq", now);
        assertThat(team.get("matched")).isEqualTo(2);
        assertThat(team.get("changed")).isEqualTo(1);
        assertThat((Map<String, Integer>) team.get("after")).containsEntry("READY", 2);

        Map<String, Object> none = PqcSimulation.simulate(rows, new PqcSimulation.Selector("team", null, null, null), "chain", now);
        assertThat(none.get("matched")).isEqualTo(1);
        assertThat(none.get("unsimulated")).isEqualTo(1);   // seviyesiz satır
        assertThat((Map<String, Integer>) none.get("after")).containsEntry("UNKNOWN", 1);

        Map<String, Object> doms = PqcSimulation.simulate(rows,
                new PqcSimulation.Selector("domains", null, null, Set.of("c.com", "zzz.com")), "chain", now);
        assertThat(doms.get("matched")).isEqualTo(1);
        assertThat((Map<String, Integer>) doms.get("after")).containsEntry("READY", 1);
    }

    @Test
    @DisplayName("CA seçimi liste DTO'sunun ham girdisinden de eşleşir (ayrıntı alanı boşken)")
    void caMatchUsesListInputs() {
        CertificateDto c = row("a.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L, null);
        c.setPqcInputs(new CertificateDto.PqcInputs("AFFECTED", List.of("CN=List Ca"), "INTERMEDIATE", true, "X25519MLKEM768"));
        assertThat(PqcSimulation.matches(c, new PqcSimulation.Selector("ca", "CN=List Ca", null, null))).isTrue();
        assertThat(PqcSimulation.matches(c, new PqcSimulation.Selector("ca", "CN=Other", null, null))).isFalse();
    }

    /** reasonImpact satırı: [reason, affected, improved, resolved, from_critical]. */
    @SuppressWarnings("unchecked")
    private static Map<String, Integer> impactOf(Map<String, Object> out, String reason) {
        for (Map<String, Object> m : (List<Map<String, Object>>) out.get("items")) {
            if (reason.equals(m.get("reason"))) {
                return Map.of("affected", (Integer) m.get("affected"), "improved", (Integer) m.get("improved"),
                        "resolved", (Integer) m.get("resolved"), "from_critical", (Integer) m.get("from_critical"));
            }
        }
        throw new AssertionError("yok: " + reason);
    }

    @Test
    @DisplayName("neden etkisi (paket H): yalnız o neden giderilseydi iyileşen kritik / riskli sayısı — doğruluk tablosu")
    void reasonImpactTruthTable() {
        List<CertificateDto> rows = new ArrayList<>();
        rows.add(row("a", "CRITICAL", List.of("CHROME_P256_CA"), 1L, null));                      // zincir → HAZIR
        rows.add(row("b", "CRITICAL", List.of("CHROME_P256_CA", "NO_TLS13"), 1L, null));          // zincir → RISK; tls → KRİTİK kalır
        rows.add(row("c", "RISK", List.of("NO_PQ_KEX"), 1L, null));                               // kex → HAZIR
        rows.add(row("d", "RISK", List.of("NO_PQ_KEX", "LEAF_P256"), 1L, null));                  // kex → KISMİ; yaprak → RISK kalır
        rows.add(row("e", "RISK", List.of("LARGE_HELLO_DROPPED"), 1L, null));                     // yol → HAZIR
        rows.add(row("f", "RISK", List.of("NO_TLS13", "CHAIN_UNKNOWN"), 1L, null));               // tls → BİLİNMEYEN (iyileşme değil)
        rows.add(row("g", "CRITICAL", List.of(), 1L, null));                                      // geri kurulamaz → unsimulated
        CertificateDto up = row("h", "CRITICAL", List.of("CHROME_P256_CA"), 1L, null);
        up.setVia("upload");                                                                      // yüklenen: zincir → UYGULANMAZ = sorunsuz
        rows.add(up);
        rows.add(row("i", "READY", List.of(), 1L, null));                                         // sayılmaz
        rows.add(row("j", "PARTIAL", List.of("LEAF_P256"), 1L, null));                            // sayılmaz (yalnız kritik / riskli)
        rows.add(null);
        Map<String, Object> out = PqcSimulation.reasonImpact(rows);
        assertThat(out.get("considered")).isEqualTo(8);
        assertThat(out.get("unsimulated")).isEqualTo(1);
        assertThat(impactOf(out, "CHROME_P256_CA")).isEqualTo(Map.of("affected", 3, "improved", 3, "resolved", 2, "from_critical", 3));
        assertThat(impactOf(out, "NO_TLS13")).isEqualTo(Map.of("affected", 2, "improved", 0, "resolved", 0, "from_critical", 0));
        assertThat(impactOf(out, "NO_PQ_KEX")).isEqualTo(Map.of("affected", 2, "improved", 2, "resolved", 1, "from_critical", 0));
        assertThat(impactOf(out, "LEAF_P256")).isEqualTo(Map.of("affected", 1, "improved", 0, "resolved", 0, "from_critical", 0));
        assertThat(impactOf(out, "LARGE_HELLO_DROPPED")).isEqualTo(Map.of("affected", 1, "improved", 1, "resolved", 1, "from_critical", 0));
        // sıralama: iyileşen ↓, eşitlikte neden sırası; giderilemeyen nedenler (ölçüm / bilgi) listede yok
        @SuppressWarnings("unchecked") List<Map<String, Object>> items = (List<Map<String, Object>>) out.get("items");
        assertThat(items).extracting(m -> m.get("reason")).containsExactly("CHROME_P256_CA", "NO_PQ_KEX",
                "LARGE_HELLO_DROPPED", "NO_TLS13", "LEAF_P256");
        assertThat(PqcSimulation.reasonImpact(null).get("considered")).isEqualTo(0);
    }

    @Test
    @DisplayName("neden etkisi: TLS 1.3 eksikliği giderilince (hibrit grupla) riskli satır hazıra geçer")
    void reasonImpactTls13Fix() {
        Map<String, Object> out = PqcSimulation.reasonImpact(List.of(row("a", "RISK", List.of("NO_TLS13"), 1L, null)));
        assertThat(impactOf(out, "NO_TLS13")).isEqualTo(Map.of("affected", 1, "improved", 1, "resolved", 1, "from_critical", 0));
    }

    private static String sim(String level, List<String> reasons, boolean manual, String target) {
        CertificateDto c = row("x.com", level, reasons, 1L, null);
        if (manual) c.setVia("upload");
        return PqcSimulation.simulatedLevel(c, target);
    }

    private static CertificateDto row(String domain, String level, List<String> reasons, Long team, List<String> cas) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain);
        c.setPqcLevel(level);
        c.setPqcReasons(reasons);
        c.setTeamId(team);
        c.setChromeP256CaSubjects(cas);
        return c;
    }
}
