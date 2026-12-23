package com.sitemonitor.service.crypto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.service.CertificateService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Kuantum geçişi paket F2 — Kuantum Geçişi özetine eklenenler: eylem listesi satırında yenileme planı, kural gününe ya
 * da sonrasına düşen plan uyarısı, plan okunamazsa "bilinmiyor", takım / kurum hazırlık puanı ve LİSTE DTO'sunun ham
 * kuantum girdileri (paket D'de liste satırı zincir / CA / TLS 1.3 / grup taşımıyordu — özet hep "bilinmiyor" sayıyordu).
 */
class PqcOverviewF2Test {

    private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");

    private static CertificateDto row(String domain, String level, List<String> reasons, Long team) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain);
        c.setPqcLevel(level);
        c.setPqcReasons(reasons);
        c.setTeamId(team);
        c.setTeamName(team == null ? null : "T" + team);
        return c;
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("eylem listesi planı: planlı satır gün + not taşır; kritik + kural günü / sonrası işaretlenir; kritik plan sayıları")
    void plansOnTopRows() {
        List<CertificateDto> rows = List.of(
                row("a.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L),
                row("b.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L),
                row("c.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L),
                row("d.com", "RISK", List.of("NO_TLS13"), 1L));
        Map<String, String[]> plans = new HashMap<>();
        plans.put("a.com", new String[]{"2027-01-20", "CA değişecek"});
        plans.put("b.com", new String[]{"2027-03-15", null});        // kural günü = geç
        plans.put("d.com", new String[]{"2027-09-01", null});        // risk satırı: kural günü kuralı uygulanmaz
        Map<String, Object> o = PqcOverviewService.build(rows, NOW, plans, true);

        assertThat(o.get("renewal_plans")).isEqualTo("ok");
        List<Map<String, Object>> top = (List<Map<String, Object>>) o.get("top");
        Map<String, Object> a = top.stream().filter(m -> "a.com".equals(m.get("domain"))).findFirst().orElseThrow();
        assertThat(a).containsEntry("renewal_planned_at", "2027-01-20").containsEntry("renewal_planned_note", "CA değişecek")
                .containsEntry("plan_after_deadline", false);
        Map<String, Object> b = top.stream().filter(m -> "b.com".equals(m.get("domain"))).findFirst().orElseThrow();
        assertThat(b).containsEntry("plan_after_deadline", true).doesNotContainKey("renewal_planned_note");
        Map<String, Object> c = top.stream().filter(m -> "c.com".equals(m.get("domain"))).findFirst().orElseThrow();
        assertThat(c).doesNotContainKeys("renewal_planned_at", "plan_after_deadline");
        Map<String, Object> d = top.stream().filter(m -> "d.com".equals(m.get("domain"))).findFirst().orElseThrow();
        assertThat(d).containsEntry("plan_after_deadline", false);
        assertThat((Map<String, Integer>) o.get("critical_plans"))
                .containsEntry("planned", 2).containsEntry("after_deadline", 1).containsEntry("unplanned", 1);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("plan okunamadı → renewal_plans unavailable, satırda plan alanı yok, kritik plan sayısı yok (asla 'plan yok')")
    void plansUnavailable() {
        Map<String, Object> o = PqcOverviewService.build(List.of(row("a.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L)),
                NOW, null, true);
        assertThat(o.get("renewal_plans")).isEqualTo("unavailable");
        assertThat(o).doesNotContainKey("critical_plans");
        assertThat(((List<Map<String, Object>>) o.get("top")).get(0)).doesNotContainKey("renewal_planned_at");
        // planı hiç bilmeyen eski çağrı (iki parametre) alanı hiç yazmaz
        assertThat(PqcOverviewService.build(List.of(), NOW)).doesNotContainKey("renewal_plans");
    }

    @Test
    @DisplayName("kural günü kuralı: yalnız kritik, gün ≥ 15 Mart 2027, okunamayan tarih uyarı vermez")
    void planAfterDeadline() {
        assertThat(PqcOverviewService.planAfterDeadline("CRITICAL", "2027-03-14")).isFalse();
        assertThat(PqcOverviewService.planAfterDeadline("CRITICAL", "2027-03-15")).isTrue();
        assertThat(PqcOverviewService.planAfterDeadline("CRITICAL", "2027-04-01T00:00:00")).isTrue();
        assertThat(PqcOverviewService.planAfterDeadline("RISK", "2027-05-01")).isFalse();
        assertThat(PqcOverviewService.planAfterDeadline("CRITICAL", "bozuk-tarih")).isFalse();
        assertThat(PqcOverviewService.planAfterDeadline("CRITICAL", null)).isFalse();
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("hazırlık puanı: takım satırında ve kurumda; bilinmeyen paydada değil, yalnız bilinmeyen → null")
    void scores() {
        List<CertificateDto> rows = List.of(
                row("a.com", "READY", List.of(), 1L), row("b.com", "READY", List.of(), 1L),
                row("c.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L), row("d.com", "UNKNOWN", List.of("KEX_UNMEASURED"), 1L),
                row("e.com", "UNKNOWN", List.of("KEX_UNMEASURED"), 2L), row("f.com", "NOT_APPLICABLE", List.of(), 2L));
        Map<String, Object> o = PqcOverviewService.build(rows, NOW);
        List<Map<String, Object>> teams = (List<Map<String, Object>>) o.get("by_team");
        Map<String, Object> t1 = teams.stream().filter(m -> Long.valueOf(1L).equals(m.get("team_id"))).findFirst().orElseThrow();
        assertThat(t1).containsEntry("score", 66).containsEntry("score_decided", 3).containsEntry("score_unknown", 1);
        Map<String, Object> t2 = teams.stream().filter(m -> Long.valueOf(2L).equals(m.get("team_id"))).findFirst().orElseThrow();
        assertThat(t2.get("score")).isNull();
        assertThat(t2).containsEntry("score_decided", 0).containsEntry("score_unknown", 1);
        Map<String, Object> org = (Map<String, Object>) o.get("score");
        assertThat(org).containsEntry("score", 66).containsEntry("decided", 3).containsEntry("unknown", 2);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("liste DTO'su (from(LatestCheck)) ham girdileri taşır: zincir / CA / TLS 1.3 / grup özetlenir, JSON'a yazılmaz")
    void listDtoCarriesRawInputs() throws Exception {
        LatestCheck lc = new LatestCheck();
        lc.setDomain("a.com");
        lc.setStatus("valid");
        lc.setChromeP256Ca("AFFECTED");
        lc.setChromeP256CaSubjects("CN=Ca One\nCN=Ca Root");
        lc.setChromeP256CaLink("INTERMEDIATE");
        lc.setTls13Supported(true);
        lc.setPqKexGroup("X25519MLKEM768");
        lc.setPqKeyExchange("SUPPORTED");
        lc.setPublicKeyAlgorithm("RSA");
        lc.setPublicKeySize(2048);
        CertificateDto dto = CertificateDto.from(lc, List.of(), List.of(), List.of());
        assertThat(dto.getPqcLevel()).isEqualTo("CRITICAL");
        assertThat(dto.getChromeP256Ca()).isNull();   // ayrıntı alanı listede boş kalır
        assertThat(dto.pqcChainValue()).isEqualTo("AFFECTED");
        assertThat(dto.pqcCaSubjectsValue()).containsExactly("CN=Ca One", "CN=Ca Root");
        assertThat(dto.pqcTls13Value()).isTrue();
        assertThat(dto.pqcKexGroupValue()).isEqualTo("X25519MLKEM768");

        String json = new ObjectMapper().writeValueAsString(dto);
        assertThat(json).doesNotContain("pqc_inputs").doesNotContain("pqcInputs").doesNotContain("CN=Ca One")
                .doesNotContain("chrome_p256_ca").doesNotContain("X25519MLKEM768");

        Map<String, Object> o = PqcOverviewService.build(List.of(dto), NOW);
        assertThat((Map<String, Integer>) o.get("chain")).containsEntry("affected", 1).containsEntry("unknown", 0);
        assertThat((Map<String, Integer>) o.get("tls13")).containsEntry("yes", 1);
        assertThat((List<Map<String, Object>>) o.get("by_ca")).extracting(m -> m.get("name"))
                .containsExactly("CN=Ca One", "CN=Ca Root");
        Map<String, Object> top = ((List<Map<String, Object>>) o.get("top")).get(0);
        assertThat(top).containsEntry("chrome_p256_ca_link", "INTERMEDIATE").containsEntry("tls13_supported", true)
                .containsEntry("pq_kex_group", "X25519MLKEM768");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("liste satırında özel PKI hükmü yalnız ham girdide olsa da özel PKI envanterine sayılır (paket F4 + F2)")
    void privatePkiFromListInputs() {
        LatestCheck lc = new LatestCheck();
        lc.setDomain("ic.local");
        lc.setStatus("valid");
        lc.setChromeP256Ca("PRIVATE");
        lc.setIssuerDn("CN=Kurum Ic CA,O=Kurum");
        CertificateDto dto = CertificateDto.from(lc, List.of(), List.of(), List.of());
        dto.setPqcReasons(null);   // neden listesi olmasa da zincir hükmü yeterli
        assertThat(dto.getChromeP256Ca()).isNull();
        assertThat(PqcOverviewService.isPrivatePki(dto)).isTrue();
        Map<String, Object> o = PqcOverviewService.build(List.of(dto), NOW);
        assertThat((Map<String, Integer>) o.get("chain")).containsEntry("private", 1);
        assertThat((Map<String, Object>) o.get("private_pki")).containsEntry("total", 1);
    }

    @Test
    @DisplayName("servis: planlar okunabildiyse belleklenen hesapta bir kez okunur; okunamazsa (null) 'unavailable' ve bellekte tutulmaz")
    void serviceReadsPlans() {
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatestForTeams(any())).thenReturn(List.of(row("a.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L)));
        when(cs.renewalPlansOrNull()).thenReturn(null);
        PqcOverviewService s = new PqcOverviewService(cs);
        s.cacheMs = 60_000L;
        assertThat(s.overview(null, false).get("renewal_plans")).isEqualTo("unavailable");
        s.overview(null, false);
        verify(cs, times(2)).renewalPlansOrNull();   // okunamayan yanıt saklanmaz: ikinci çağrı yeniden okur
        when(cs.renewalPlansOrNull()).thenReturn(Map.of());
        assertThat(s.overview(null, false).get("renewal_plans")).isEqualTo("ok");
        s.overview(null, false);
        verify(cs, times(3)).renewalPlansOrNull();   // okunan yanıt bellekte
    }
}
