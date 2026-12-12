package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kuantum geçişi paket G3 — özetin öncelik alanları: satırlar veri hassasiyeti + öncelik + HNDL taşır, öncelik sıralı liste,
 * hassasiyet dağılımı (belirtilmemiş ayrı), HNDL sayaçları (takım satırında da).
 */
class PqcOverviewG3Test {

    private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");

    private static CertificateDto row(String domain, String level, List<String> reasons, String sens, Integer tier, Long team) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain);
        c.setPqcLevel(level);
        c.setPqcReasons(reasons);
        c.setDataSensitivity(sens);
        c.setTier(tier);
        c.setTeamId(team);
        c.setTeamName(team == null ? null : "T" + team);
        return c;
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("öncelik sırası: RİSK + Çok gizli (HNDL) KRİTİK + Genel'in önünde; seviye sırası değişmez")
    void priorityOrderAndFields() {
        List<CertificateDto> rows = List.of(
                row("crit.example", "CRITICAL", List.of("CHROME_P256_CA"), "PUBLIC", 1, 1L),
                row("hndl.example", "RISK", List.of("NO_PQ_KEX"), "SECRET", 1, 1L),
                row("unk.example", "RISK", List.of("NO_PQ_KEX"), null, 2, 2L),
                row("ready.example", "READY", List.of(), "SECRET", 1, 2L));
        Map<String, Object> o = PqcOverviewService.build(rows, NOW);

        List<Map<String, Object>> top = (List<Map<String, Object>>) o.get("top");
        assertThat(top).extracting(m -> m.get("domain")).containsExactly("crit.example", "hndl.example", "unk.example");
        List<Map<String, Object>> prio = (List<Map<String, Object>>) o.get("top_by_priority");
        assertThat(prio).extracting(m -> m.get("domain")).containsExactly("hndl.example", "crit.example", "unk.example");
        assertThat(prio.get(0)).containsEntry("data_sensitivity", "SECRET").containsEntry("priority", 95)
                .containsEntry("priority_band", "P1").containsEntry("hndl", true);
        assertThat(prio.get(2)).containsEntry("data_sensitivity", null).containsEntry("hndl", null);

        Map<String, Integer> sens = (Map<String, Integer>) o.get("sensitivity");
        assertThat(sens).containsEntry("PUBLIC", 1).containsEntry("SECRET", 1).containsEntry("UNKNOWN", 1)
                .containsEntry("INTERNAL", 0).containsEntry("CONFIDENTIAL", 0);
        Map<String, Object> hndl = (Map<String, Object>) o.get("hndl");
        assertThat(hndl).containsEntry("at_risk", 1).containsEntry("unknown_sensitivity", 1).containsEntry("exposed", 2);

        List<Map<String, Object>> teams = (List<Map<String, Object>>) o.get("by_team");
        Map<String, Object> t1 = teams.stream().filter(t -> Long.valueOf(1L).equals(t.get("team_id"))).findFirst().orElseThrow();
        Map<String, Object> t2 = teams.stream().filter(t -> Long.valueOf(2L).equals(t.get("team_id"))).findFirst().orElseThrow();
        assertThat(t1).containsEntry("hndl_at_risk", 1);
        assertThat(t2).containsEntry("hndl_at_risk", 0);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("boş liste: sayaçlar sıfır, listeler boş")
    void empty() {
        Map<String, Object> o = PqcOverviewService.build(List.of(), NOW);
        assertThat((List<?>) o.get("top_by_priority")).isEmpty();
        assertThat((Map<String, Object>) o.get("hndl")).containsEntry("at_risk", 0).containsEntry("exposed", 0);
    }
}
