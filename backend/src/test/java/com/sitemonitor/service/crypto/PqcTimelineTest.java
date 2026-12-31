package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Kuantum geçişi yol haritası (paket K-D): tek tarih tablosu, kilometre taşı sayımları, bilinmeyen / kabul edilmiş. */
class PqcTimelineTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);

    private static CertificateDto row(String domain, String level, String chain, List<String> eku, List<String> reasons,
                                      String group, String keyAlg, Integer keySize, String sigAlg) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain);
        c.setPqcLevel(level);
        c.setChromeP256Ca(chain);
        c.setExtKeyUsage(eku);
        c.setPqcReasons(reasons);
        c.setPqKexGroup(group);
        c.setPublicKeyAlgorithm(keyAlg);
        c.setPublicKeySize(keySize);
        c.setSignatureAlgorithm(sigAlg);
        return c;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> byKey(Map<String, Object> block) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> m : (List<Map<String, Object>>) block.get("milestones")) out.put((String) m.get("key"), m);
        return out;
    }

    @Test
    @DisplayName("tarih tablosu: sıra kalıcı, tarihler kaynaklı ve artan; Chrome günü özetin DEADLINE'ı, ömür tarihleri K-C rejimleri")
    void table() {
        assertThat(PqcTimeline.KEYS).containsExactly("LIFETIME_200", "CHROME_P256_CA", "CRP_SERVER_AUTH_ONLY",
                "LIFETIME_100", "LIFETIME_47", "EU_CRITICAL_2030", "NIST_DEPRECATE", "NIST_DISALLOW");
        LocalDate prev = LocalDate.MIN;
        for (PqcTimeline.Milestone m : PqcTimeline.MILESTONES) {
            assertThat(m.sourceUrl()).as(m.key()).startsWith("https://");
            assertThat(m.date()).as(m.key() + " tarih sırası").isAfterOrEqualTo(prev);
            prev = m.date();
        }
        Map<String, PqcTimeline.Milestone> m = new HashMap<>();
        for (PqcTimeline.Milestone x : PqcTimeline.MILESTONES) m.put(x.key(), x);
        assertThat(m.get("CHROME_P256_CA").date()).isEqualTo(PqcOverviewService.DEADLINE);
        assertThat(m.get("LIFETIME_200").date()).isEqualTo(PqcLifetime.REGIMES.get(0).from());
        assertThat(m.get("LIFETIME_100").date()).isEqualTo(PqcLifetime.REGIMES.get(1).from());
        assertThat(m.get("LIFETIME_47").date()).isEqualTo(PqcLifetime.REGIMES.get(2).from());
        assertThat(m.get("NIST_DISALLOW").date()).isEqualTo(LocalDate.of(2035, 12, 31));
        assertThat(m.get("NIST_DISALLOW").precision()).isEqualTo(PqcTimeline.Precision.YEAR_END);
    }

    @Test
    @DisplayName("hüküm tablosu: her kural sayar / temiz / bilinmiyor / kapsam dışı ayrımını yapar")
    void verdicts() {
        CertificateDto affected = row("a", "CRITICAL", "AFFECTED", List.of("TLS Web Server", "TLS Web Client"),
                List.of("CHROME_P256_CA", "NO_PQ_KEX"), "x25519", "RSA", 2048, "SHA256withRSA");
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.CHROME_P256, affected)).isEqualTo(PqcTimeline.Verdict.COUNT);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.SERVER_AUTH_ONLY, affected)).isEqualTo(PqcTimeline.Verdict.COUNT);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.NO_PQ_KEX, affected)).isEqualTo(PqcTimeline.Verdict.COUNT);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.QV_112, affected)).isEqualTo(PqcTimeline.Verdict.COUNT);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.QV_ALL, affected)).isEqualTo(PqcTimeline.Verdict.COUNT);

        CertificateDto clean = row("b", "PARTIAL", "OK", List.of("TLS Web Server"), List.of("LEAF_P256"),
                "X25519MLKEM768", "EC", 256, "SHA256withECDSA");
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.CHROME_P256, clean)).isEqualTo(PqcTimeline.Verdict.CLEAR);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.SERVER_AUTH_ONLY, clean)).isEqualTo(PqcTimeline.Verdict.CLEAR);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.NO_PQ_KEX, clean)).isEqualTo(PqcTimeline.Verdict.CLEAR);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.QV_112, clean)).as("P-256 112 bit değil")
                .isEqualTo(PqcTimeline.Verdict.CLEAR);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.QV_ALL, clean)).isEqualTo(PqcTimeline.Verdict.COUNT);

        CertificateDto unmeasured = row("c", "UNKNOWN", null, null, List.of("KEX_UNMEASURED", "CHAIN_UNKNOWN"), null,
                null, null, null);
        for (PqcTimeline.Rule r : List.of(PqcTimeline.Rule.CHROME_P256, PqcTimeline.Rule.SERVER_AUTH_ONLY,
                PqcTimeline.Rule.NO_PQ_KEX, PqcTimeline.Rule.QV_112, PqcTimeline.Rule.QV_ALL)) {
            assertThat(PqcTimeline.verdict(r, unmeasured)).as(r.name()).isEqualTo(PqcTimeline.Verdict.UNKNOWN);
        }

        CertificateDto uploaded = row("d", "NOT_APPLICABLE", "PRIVATE", List.of("TLS Web Client"), List.of(), null,
                "RSA", 4096, "SHA256withRSA");
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.CHROME_P256, uploaded)).isEqualTo(PqcTimeline.Verdict.CLEAR);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.SERVER_AUTH_ONLY, uploaded)).isEqualTo(PqcTimeline.Verdict.NA);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.NO_PQ_KEX, uploaded)).isEqualTo(PqcTimeline.Verdict.NA);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.QV_112, uploaded)).as("RSA 4096").isEqualTo(PqcTimeline.Verdict.CLEAR);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.QV_ALL, uploaded)).isEqualTo(PqcTimeline.Verdict.COUNT);

        CertificateDto rsaUnknownSize = row("e", "RISK", "OK", List.of(), List.of("NO_TLS13"), null, "RSA", null, null);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.QV_112, rsaUnknownSize)).as("boy bilinmiyor")
                .isEqualTo(PqcTimeline.Verdict.UNKNOWN);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.QV_ALL, rsaUnknownSize)).isEqualTo(PqcTimeline.Verdict.COUNT);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.SERVER_AUTH_ONLY, rsaUnknownSize)).as("EKU boş = bilinmiyor")
                .isEqualTo(PqcTimeline.Verdict.UNKNOWN);
        assertThat(PqcTimeline.verdict(PqcTimeline.Rule.NO_PQ_KEX, rsaUnknownSize)).isEqualTo(PqcTimeline.Verdict.COUNT);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("sayım: etkilenen / bilinmeyen / kabul edilmiş ayrı; ömür satırları K-C bloğundan; kabul bilinmiyorsa null")
    void tally() {
        PqcTimeline.Tally t = new PqcTimeline.Tally();
        t.add(row("a", "CRITICAL", "AFFECTED", List.of("TLS Web Client"), List.of("CHROME_P256_CA"), "x25519",
                "RSA", 2048, "SHA256withRSA"), false);
        t.add(row("b", "PARTIAL", "OK", List.of("TLS Web Server"), List.of("LEAF_P256"), "X25519MLKEM768",
                "EC", 256, "SHA256withECDSA"), false);
        t.add(row("c", "UNKNOWN", null, null, List.of("KEX_UNMEASURED"), null, null, null, null), false);
        t.add(row("d", "CRITICAL", "AFFECTED", List.of("TLS Web Client"), List.of("CHROME_P256_CA"), "x25519",
                "RSA", 3072, "SHA256withRSA"), true);
        t.add(null, false);

        Map<String, Object> lifetime = new LinkedHashMap<>();
        lifetime.put("unknown", 2);
        lifetime.put("regimes", List.of(Map.of("key", "r200", "over", 3), Map.of("key", "r100", "over", 5),
                Map.of("key", "r47", "over", 7)));
        Map<String, Object> block = t.toMap(TODAY, lifetime, true);
        assertThat(block.get("today")).as("İstanbul bugünü blokta").isEqualTo(TODAY.toString());
        Map<String, Map<String, Object>> m = byKey(block);

        Map<String, Object> chrome = m.get("CHROME_P256_CA");
        assertThat(chrome.get("count")).isEqualTo(1);
        assertThat(chrome.get("unknown")).isEqualTo(1);
        assertThat(chrome.get("accepted")).isEqualTo(1);
        assertThat(chrome.get("considered")).isEqualTo(4);
        assertThat(chrome.get("date")).isEqualTo("2027-03-15");
        assertThat(chrome.get("in_force")).isEqualTo(false);
        assertThat(chrome.get("days_left")).isEqualTo(81L);
        assertThat(chrome.get("source_url")).asString().startsWith("https://");

        Map<String, Object> serverAuth = m.get("CRP_SERVER_AUTH_ONLY");
        assertThat(serverAuth.get("count")).isEqualTo(1);
        assertThat(serverAuth.get("accepted")).isEqualTo(1);
        assertThat(serverAuth.get("unknown")).isEqualTo(1);

        Map<String, Object> qv112 = m.get("NIST_DEPRECATE");
        assertThat(qv112.get("count")).as("RSA 2048 sayılır, RSA 3072 sayılmaz").isEqualTo(1);
        assertThat(qv112.get("accepted")).as("RSA 3072 istisnalı ama 112 bit değil").isEqualTo(0);
        Map<String, Object> qvAll = m.get("NIST_DISALLOW");
        assertThat(qvAll.get("count")).isEqualTo(2);
        assertThat(qvAll.get("accepted")).isEqualTo(1);

        Map<String, Object> l200 = m.get("LIFETIME_200");
        assertThat(l200.get("count")).isEqualTo(3);
        assertThat(l200.get("unknown")).isEqualTo(2);
        assertThat(l200.get("accepted")).isNull();
        assertThat(l200.get("in_force")).isEqualTo(true);
        assertThat((Long) l200.get("days_left")).isNegative();
        assertThat(l200).doesNotContainKey("considered");
        assertThat(m.get("LIFETIME_47").get("count")).isEqualTo(7);

        // ömür bloğu yok → ömür sayıları bilinmiyor (null, asla 0); kabul kaydı okunamadı → accepted null
        Map<String, Map<String, Object>> noLife = byKey(t.toMap(TODAY, null, false));
        assertThat(noLife.get("LIFETIME_100").get("count")).isNull();
        assertThat(noLife.get("LIFETIME_100").get("unknown")).isNull();
        assertThat(noLife.get("CHROME_P256_CA").get("accepted")).isNull();
        assertThat(noLife.get("CHROME_P256_CA").get("count")).isEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("özet: timeline bloğu aynı satırlardan; istisna servisi yoksa accepted bilinmiyor")
    void overviewCarriesTimeline() {
        CertificateDto a = row("a.com", "CRITICAL", "AFFECTED", List.of("TLS Web Server"), List.of("CHROME_P256_CA"),
                "x25519", "EC", 256, "SHA256withECDSA");
        a.setTeamId(1L);
        a.setTeamName("Alfa");
        Map<String, Object> o = PqcOverviewService.build(List.of(a), Instant.parse("2026-12-24T09:00:00Z"));
        Map<String, Map<String, Object>> m = byKey((Map<String, Object>) o.get("timeline"));
        assertThat(m.keySet()).containsExactlyElementsOf(PqcTimeline.KEYS);
        assertThat(((Map<String, Object>) o.get("timeline")).get("today")).as("09:00Z = İstanbul aynı gün")
                .isEqualTo("2026-12-24");
        Map<String, Object> late = PqcOverviewService.build(List.of(a), Instant.parse("2026-12-24T22:30:00Z"));
        assertThat(((Map<String, Object>) late.get("timeline")).get("today")).as("22:30Z = İstanbul ertesi gün")
                .isEqualTo("2026-12-25");
        assertThat(m.get("CHROME_P256_CA").get("count")).isEqualTo(1);
        assertThat(m.get("CHROME_P256_CA").get("accepted")).as("istisna servisi yok = bilinmiyor").isNull();
        assertThat(o).doesNotContainKeys("accepted_risk", "levels_open", "exceptions_unavailable");
    }
}
