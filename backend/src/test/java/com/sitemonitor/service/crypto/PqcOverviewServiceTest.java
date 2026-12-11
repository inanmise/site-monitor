package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Kuantum geçişi analiz sayfası özeti (paket D): sayımlar, sıralar, bilinmeyen ayrımı, tavanlar, bellek. */
class PqcOverviewServiceTest {

    private static CertificateDto row(String domain, String level, List<String> reasons, Long team, String teamName,
                                      Integer tier, Boolean tls13, String group, String chrome, List<String> cas) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain);
        c.setPqcLevel(level);
        c.setPqcReasons(reasons);
        c.setTeamId(team);
        c.setTeamName(teamName);
        c.setTier(tier);
        c.setTls13Supported(tls13);
        c.setPqKexGroup(group);
        c.setChromeP256Ca(chrome);
        c.setChromeP256CaSubjects(cas);
        return c;
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("seviye / neden / TLS 1.3 / grup / zincir / CA sayımları; yüklenen sertifika ağ sayımına girmez")
    void counts() {
        List<CertificateDto> rows = List.of(
                row("a.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L, "Alfa", 1, true, "X25519MLKEM768", "AFFECTED",
                        List.of("CN=Ca One", "CN=Ca One")),
                row("b.com", "RISK", List.of("NO_TLS13", "NO_PQ_KEX"), 1L, "Alfa", 2, false, null, "OK", null),
                row("c.com", "READY", List.of(), 2L, "Beta", 1, true, "X25519MLKEM768", "OK", null),
                row("d.com", null, null, null, null, null, null, null, null, null),
                row("e.com", "NOT_APPLICABLE", List.of(), 2L, "Beta", 3, null, null, "PRIVATE", null),
                row("f.com", "CRITICAL", List.of("CHROME_P256_CA"), 2L, "Beta", 1, true, "x25519", "AFFECTED",
                        List.of("CN=Ca Two", "CN=Ca One")));
        Map<String, Object> o = PqcOverviewService.build(rows, Instant.parse("2026-12-11T10:00:00Z"));

        assertThat(o.get("total")).isEqualTo(6);
        assertThat(o.get("network_total")).isEqualTo(5);
        assertThat(o.get("deadline")).isEqualTo("2027-03-15");
        assertThat(o.get("days_left")).isEqualTo(94L);
        Map<String, Integer> levels = (Map<String, Integer>) o.get("levels");
        assertThat(levels).containsExactly(Map.entry("CRITICAL", 2), Map.entry("RISK", 1), Map.entry("PARTIAL", 0),
                Map.entry("READY", 1), Map.entry("UNKNOWN", 1), Map.entry("NOT_APPLICABLE", 1));
        Map<String, Integer> reasons = (Map<String, Integer>) o.get("reasons");
        assertThat(reasons.get("CHROME_P256_CA")).isEqualTo(2);
        assertThat(reasons.get("NO_TLS13")).isEqualTo(1);
        assertThat(reasons.keySet()).containsExactlyElementsOf(PqcReadiness.REASONS);
        assertThat((Map<String, Integer>) o.get("tls13"))
                .containsExactly(Map.entry("yes", 3), Map.entry("no", 1), Map.entry("unknown", 1));
        assertThat(o.get("kex_unknown")).isEqualTo(2);
        List<Map<String, Object>> groups = (List<Map<String, Object>>) o.get("kex_groups");
        assertThat(groups.get(0)).containsEntry("group", "X25519MLKEM768").containsEntry("count", 2);
        assertThat((Map<String, Integer>) o.get("chain")).containsExactly(Map.entry("affected", 2),
                Map.entry("private", 1), Map.entry("ok", 2), Map.entry("unknown", 1));
        List<Map<String, Object>> cas = (List<Map<String, Object>>) o.get("by_ca");
        assertThat(cas.get(0)).containsEntry("name", "CN=Ca One").containsEntry("count", 2);   // satır başına bir kez
        assertThat(cas.get(1)).containsEntry("name", "CN=Ca Two").containsEntry("count", 1);

        List<Map<String, Object>> teams = (List<Map<String, Object>>) o.get("by_team");
        assertThat(teams).extracting(m -> m.get("team_name")).containsExactly("Alfa", "Beta", null);
        // Alfa ile Beta'nın ikisinde de 1 kritik var → risk sayısı Alfa'yı öne alır; takımsız en sonda
        assertThat(teams.get(1).get("total")).isEqualTo(3);

        List<Map<String, Object>> top = (List<Map<String, Object>>) o.get("top");
        assertThat(top).extracting(m -> m.get("domain")).containsExactly("a.com", "f.com", "b.com");
        assertThat(o.get("top_total")).isEqualTo(3);
        assertThat(o.get("top_truncated")).isEqualTo(false);
        List<Map<String, Object>> tiers = (List<Map<String, Object>>) o.get("by_tier");
        assertThat(tiers).extracting(m -> m.get("tier")).containsExactly(1, 2, 3, null);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("eylem listesi 50'de kesilir ve kesildiğini söyler; boş liste sıfırlarla döner")
    void capsAndEmpty() {
        List<CertificateDto> rows = new ArrayList<>();
        for (int i = 0; i < 60; i++) rows.add(row("d" + i + ".com", "RISK", List.of("NO_TLS13"), 1L, "A", 1, false, null, "OK", null));
        Map<String, Object> o = PqcOverviewService.build(rows, Instant.parse("2026-12-11T10:00:00Z"));
        assertThat((List<?>) o.get("top")).hasSize(PqcOverviewService.TOP_LIMIT);
        assertThat(o.get("top_total")).isEqualTo(60);
        assertThat(o.get("top_truncated")).isEqualTo(true);

        Map<String, Object> e = PqcOverviewService.build(null, Instant.parse("2027-03-20T10:00:00Z"));
        assertThat(e.get("total")).isEqualTo(0);
        assertThat(e.get("days_left")).isEqualTo(-5L);
        assertThat((List<?>) e.get("by_team")).isEmpty();
        assertThat(((Map<String, Integer>) e.get("levels")).values()).allMatch(v -> v == 0);
    }

    @Test
    @DisplayName("İstanbul gün sınırı: 14 Mart 21:30Z = 15 Mart 00:30 İstanbul → 0 gün")
    void istanbulDay() {
        assertThat(PqcOverviewService.build(List.of(), Instant.parse("2027-03-14T21:30:00Z")).get("days_left")).isEqualTo(0L);
        assertThat(PqcOverviewService.build(List.of(), Instant.parse("2027-03-14T20:30:00Z")).get("days_left")).isEqualTo(1L);
    }

    @Test
    @DisplayName("kapsam anahtarı başına bellek; fresh belleği kısaltır, kapsam listeyi sertifika servisine aynen geçer")
    void memoAndScope() {
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatestForTeams(any())).thenReturn(List.of());
        PqcOverviewService s = new PqcOverviewService(cs);
        s.cacheMs = 60_000L;
        s.overview(null, false);
        s.overview(null, false);
        verify(cs, times(1)).getAllLatestForTeams(null);
        s.overview(List.of(3L), false);
        verify(cs, times(1)).getAllLatestForTeams(List.of(3L));
        Map<String, Object> a = s.overview(null, false);
        a.put("total", 999);   // üst düzey kopya: paylaşılan bellek değişmez
        assertThat(s.overview(null, false).get("total")).isEqualTo(0);
    }
}
