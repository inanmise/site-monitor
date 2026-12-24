package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.RenewalForecastService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Kuantum paket K-C: {@code /api/pqc/overview} ek blokları — {@code renewal_trap}, {@code lifetime},
 * {@code pinned_affected}; eylem satırı alanları; bean yoksa bloklar yok; geçmiş okunamazsa "okunamadı" ve bellek yok;
 * sertifika penceresi özeti.
 */
class PqcRenewalInsightsTest {

    private static final Instant NOW = Instant.parse("2026-12-24T09:00:00Z");
    private static final List<String> P256 = List.of(PqcReadiness.R_CHROME_P256_CA);

    private static CertificateDto row(String domain, String level, List<String> reasons, String fp, String issuer,
                                      Long team, String teamName, Integer tier, String nb, String na) {
        CertificateDto c = new CertificateDto();
        c.setDomain(domain);
        c.setPort(443);
        c.setPqcLevel(level);
        c.setPqcReasons(reasons);
        c.setFingerprint(fp);
        c.setIssuerCn(issuer);
        c.setTeamId(team);
        c.setTeamName(teamName);
        c.setTier(tier);
        c.setNotBefore(nb);
        c.setNotAfter(na);
        return c;
    }

    private static Object[] g(String fp, String firstSeen, String notAfter) {
        return new Object[]{fp, firstSeen, notAfter};
    }

    /** a.com: WE1, yenilendi (BB), hâlâ etkilenen. b.com: etkilenen ama yenilenmedi. c.com: geçmişi yok (bilinmiyor). */
    private static List<CertificateDto> rows() {
        return List.of(
                row("a.com", "CRITICAL", P256, "BB", "WE1", 1L, "Alfa", 1, "2026-11-01T00:00:00Z", "2027-01-29T23:59:59Z"),
                row("b.com", "CRITICAL", P256, "XX", "WE1", 1L, "Alfa", 2, "2026-01-01T00:00:00Z", "2026-12-31T23:59:59Z"),
                row("c.com", "CRITICAL", P256, "QQ", "Other ECC CA", 2L, "Beta", 1, null, null),
                row("d.com", "READY", List.of(), "DD", "R11", 2L, "Beta", 3, "2026-10-01T00:00:00Z", "2026-12-29T23:59:59Z"));
    }

    private static Map<String, List<Object[]>> groups() {
        Map<String, List<Object[]>> m = new HashMap<>();
        m.put("a.com", List.of(
                g("AA", "2026-08-01T00:00:00", "2026-11-05T00:00:00"),
                g("BB", "2026-11-01T10:00:00", "2027-01-29T23:59:59")));
        m.put("b.com", List.<Object[]>of(g("XX", "2026-07-01T00:00:00", "2026-12-31T23:59:59")));
        m.put("d.com", List.of(
                g("D1", "2026-07-01T00:00:00", "2026-09-29T00:00:00"),
                g("D2", "2026-07-31T00:00:00", "2026-10-29T00:00:00"),
                g("DD", "2026-10-01T00:00:00", "2026-12-29T23:59:59")));
        return m;
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("tuzak bloğu: sayılar, veren CA rehberi (WE1 kesimi), en üst liste yenileme tarihiyle")
    void trapBlock() {
        Map<String, Object> o = PqcOverviewService.build(rows(), NOW, null, false,
                new PqcRenewalInsights.History(groups(), true, 180));
        Map<String, Object> t = (Map<String, Object>) o.get("renewal_trap");
        assertThat(t).containsEntry("status", "ok").containsEntry("history_days", 180)
                .containsEntry("candidates", 3).containsEntry("count", 1)
                .containsEntry("not_renewed", 1).containsEntry("unknown", 1).containsEntry("not_latest", 0);
        List<Map<String, Object>> issuers = (List<Map<String, Object>>) t.get("by_issuer");
        assertThat(issuers.get(0)).containsEntry("issuer", "WE1").containsEntry("candidates", 2).containsEntry("traps", 1);
        assertThat((Map<String, Object>) issuers.get(0).get("guidance")).containsEntry("code", "GTS_WE_P256")
                .containsEntry("cutoff", "2027-01-12").containsEntry("cutoff_days_left", 19L);
        assertThat((Map<String, Object>) issuers.get(1).get("guidance")).containsEntry("code", "GENERIC");
        List<Map<String, Object>> top = (List<Map<String, Object>>) t.get("top");
        assertThat(top).hasSize(1);
        assertThat(top.get(0)).containsEntry("domain", "a.com").containsEntry("issuer_cn", "WE1")
                .containsEntry("renewed_at", "2026-11-01T10:00:00Z")
                .containsEntry("previous_not_after", "2026-11-05T00:00:00Z").containsEntry("ssl_pinned", false);

        // eylem satırı: tuzak rozeti yalnız kanıtla; rehber her aday satırda
        List<Map<String, Object>> actions = (List<Map<String, Object>>) o.get("top");
        Map<String, Object> a = actions.stream().filter(r -> "a.com".equals(r.get("domain"))).findFirst().orElseThrow();
        Map<String, Object> b = actions.stream().filter(r -> "b.com".equals(r.get("domain"))).findFirst().orElseThrow();
        assertThat(a).containsEntry("renewal_trap", true).containsEntry("renewed_at", "2026-11-01T10:00:00Z");
        assertThat(b).doesNotContainKey("renewal_trap");
        assertThat((Map<String, Object>) b.get("issuer_guidance")).containsEntry("code", "GTS_WE_P256");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("geçmiş okunamadı: tuzak sayıları null (asla 0), aday ve rehber yine yazılır; ömür 'kısmi'")
    void historyUnreadable() {
        Map<String, Object> o = PqcOverviewService.build(rows(), NOW, null, false,
                PqcRenewalInsights.History.unavailable(180));
        Map<String, Object> t = (Map<String, Object>) o.get("renewal_trap");
        assertThat(t).containsEntry("status", "unavailable").containsEntry("count", null).containsEntry("top", null)
                .containsEntry("candidates", 3);
        assertThat(((List<Map<String, Object>>) t.get("by_issuer")).get(0)).containsEntry("traps", null);
        Map<String, Object> lt = (Map<String, Object>) o.get("lifetime");
        assertThat(lt).containsEntry("status", "partial").containsEntry("history_readable", false);
        assertThat((Map<String, Object>) lt.get("manual_likely")).containsEntry("irregular", null)
                .containsEntry("no_history", null);
        List<Map<String, Object>> actions = (List<Map<String, Object>>) o.get("top");
        assertThat(actions).allSatisfy(r -> assertThat(r).doesNotContainKey("renewal_trap"));
    }

    @Test
    @DisplayName("geçmiş girdisi yok (bean yok): tuzak / ömür blokları HİÇ yazılmaz — eski yanıt biçimi; sabitleme bloğu yazılır")
    void noHistoryNoBlocks() {
        Map<String, Object> o = PqcOverviewService.build(rows(), NOW);
        assertThat(o).doesNotContainKeys("renewal_trap", "lifetime").containsKey("pinned_affected");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("ömür bloğu: kovalar, kural uyumu, yük (bilinmeyen varken 'en az'), elle tahmini, takım satırları; özel PKI ve yüklenen dışarıda")
    void lifetimeBlock() {
        CertificateDto priv = row("p.com", "READY", List.of(PqcReadiness.R_PRIVATE_PKI), "PP", "Corp CA", 2L, "Beta", 3,
                "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z");
        CertificateDto up = row("u.com", "NOT_APPLICABLE", List.of(), "UU", "X", 2L, "Beta", 3,
                "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z");
        up.setCertSource("MANUAL");
        List<CertificateDto> list = new java.util.ArrayList<>(rows());
        list.add(priv);
        list.add(up);
        Map<String, Object> o = PqcOverviewService.build(list, NOW, null, false,
                new PqcRenewalInsights.History(groups(), true, 180));
        Map<String, Object> lt = (Map<String, Object>) o.get("lifetime");
        assertThat(lt).containsEntry("considered", 4).containsEntry("unknown", 1)
                .containsEntry("excluded_private", 1).containsEntry("excluded_uploaded", 1);
        assertThat((Map<String, Integer>) lt.get("buckets")).containsEntry("le_100", 2).containsEntry("le_398", 1);
        List<Map<String, Object>> regimes = (List<Map<String, Object>>) lt.get("regimes");
        // yürürlükteki 200 gün rejimi: b.com (365 gün) rejimden ÖNCE (2026-01-01) düzenlendi, süresi dolana dek geçerli;
        // yine de "over"da sayılır = sonraki yenilemede 365 günle düzenlenemez (ekran etiketi bunu söyler)
        assertThat(regimes.get(0)).containsEntry("key", "r200").containsEntry("in_force", true)
                .containsEntry("fits", 2).containsEntry("over", 1);
        assertThat(regimes.get(1)).containsEntry("key", "r100").containsEntry("in_force", false).containsEntry("fits", 2);
        assertThat(regimes.get(2)).containsEntry("key", "r47").containsEntry("fits", 0).containsEntry("over", 3);
        Map<String, Object> w = (Map<String, Object>) lt.get("workload");
        assertThat(w).containsEntry("lower_bound", true);
        assertThat(((Number) w.get("r47")).longValue()).isEqualTo(24L);   // 3 bilinen × 8
        Map<String, Object> manual = (Map<String, Object>) lt.get("manual_likely");
        // b.com: 365 gün (uzun); geçmiş penceresi (180 gün) geçerlilikten kısa → "yenileme yok" iddia edilmez.
        // a.com: tek yenileme (aralık yok) → tahmin yok
        assertThat(manual).containsEntry("count", 1).containsEntry("long_validity", 1).containsEntry("no_history", 0);
        List<Map<String, Object>> byTeam = (List<Map<String, Object>>) lt.get("by_team");
        assertThat(byTeam).extracting(m -> m.get("team_name")).containsExactly("Alfa", "Beta");
        assertThat(byTeam.get(1)).containsEntry("total", 2).containsEntry("unknown", 1);
        List<Map<String, Object>> top = (List<Map<String, Object>>) lt.get("top");
        assertThat(top).extracting(m -> m.get("domain")).containsExactly("b.com");
        assertThat(top.get(0)).containsEntry("validity_days", 365).containsEntry("cadence_source", "validity");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("ömür bloğu 'yenileme yok': alan geçerlilik süresi kadar gözlendiyse sayılır, yeni eklenmiş alan sayılmaz")
    void lifetimeNoHistoryNeedsObservation() {
        // e.com: 90 günlük, aynı parmak izi 120 gündür görülüyor (pencere 180) → yenileme yok
        CertificateDto stale = row("e.com", "READY", List.of(), "EE", "R11", 1L, "Alfa", 2,
                "2026-08-26T00:00:00Z", "2026-11-24T23:59:59Z");
        // f.com: 90 günlük, 10 gün önce eklendi → henüz beklenmezdi
        CertificateDto fresh = row("f.com", "READY", List.of(), "FF", "R11", 1L, "Alfa", 2,
                "2026-12-14T00:00:00Z", "2027-03-13T23:59:59Z");
        Map<String, List<Object[]>> gs = new HashMap<>();
        gs.put("e.com", List.<Object[]>of(g("EE", "2026-08-26T00:00:00", "2026-11-24T23:59:59")));
        gs.put("f.com", List.<Object[]>of(g("FF", "2026-12-14T00:00:00", "2027-03-13T23:59:59")));
        Map<String, Object> o = PqcOverviewService.build(List.of(stale, fresh), NOW, null, false,
                new PqcRenewalInsights.History(gs, true, 180));
        Map<String, Object> manual = (Map<String, Object>) ((Map<String, Object>) o.get("lifetime")).get("manual_likely");
        assertThat(manual).containsEntry("count", 1).containsEntry("no_history", 1).containsEntry("long_validity", 0);
        List<Map<String, Object>> top = (List<Map<String, Object>>) ((Map<String, Object>) o.get("lifetime")).get("top");
        assertThat(top).extracting(m -> m.get("domain")).containsExactly("e.com");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("sabitlenmiş ara sertifika: pinning işaretli VE etkilenen zincir listelenir; işaretsiz / etkilenmeyen değil")
    void pinnedAffected() {
        CertificateDto pinnedAff = row("pin.com", "CRITICAL", P256, "P1", "WE1", 1L, "Alfa", 1, null, null);
        pinnedAff.setSslPinning(Boolean.TRUE);
        CertificateDto pinnedOk = row("ok.com", "READY", List.of(), "P2", "R11", 1L, "Alfa", 1, null, null);
        pinnedOk.setSslPinning(Boolean.TRUE);
        CertificateDto chainAff = row("chain.com", "RISK", List.of(), "P3", "WE1", 1L, "Alfa", 1, null, null);
        chainAff.setSslPinning(Boolean.TRUE);
        chainAff.setChromeP256Ca(ChromeP256CaRule.AFFECTED);
        CertificateDto notPinned = row("np.com", "CRITICAL", P256, "P4", "WE1", 1L, "Alfa", 1, null, null);
        Map<String, Object> o = PqcOverviewService.build(List.of(pinnedAff, pinnedOk, chainAff, notPinned), NOW);
        Map<String, Object> p = (Map<String, Object>) o.get("pinned_affected");
        assertThat(p).containsEntry("count", 2).containsEntry("truncated", false);
        assertThat((List<Map<String, Object>>) p.get("top")).extracting(m -> m.get("domain"))
                .containsExactly("chain.com", "pin.com");
        List<Map<String, Object>> actions = (List<Map<String, Object>>) o.get("top");
        assertThat(actions.stream().filter(r -> "pin.com".equals(r.get("domain"))).findFirst().orElseThrow())
                .containsEntry("ssl_pinned_affected", true);
        assertThat(actions.stream().filter(r -> "np.com".equals(r.get("domain"))).findFirst().orElseThrow())
                .doesNotContainKey("ssl_pinned_affected");
    }

    @Test
    @DisplayName("servis: grup bean'i yoksa bloklar yok ve bellek işler; okuma hatası 'okunamadı' ve belleğe alınmaz; tek okuma")
    void serviceMemoAndFailure() {
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatestForTeams(any())).thenReturn(rows());
        when(cs.renewalPlansOrNull()).thenReturn(Map.of());
        PqcOverviewService s = new PqcOverviewService(cs);
        s.cacheMs = 60_000L;
        assertThat(s.overview(null, false)).doesNotContainKeys("renewal_trap", "lifetime");
        s.overview(null, false);
        verify(cs, times(1)).getAllLatestForTeams(null);

        RenewalForecastService rf = mock(RenewalForecastService.class);
        when(rf.sharedRenewalGroups()).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("down"));
        PqcOverviewService s2 = new PqcOverviewService(cs);
        s2.cacheMs = 60_000L;
        s2.renewalForecast = rf;
        assertThat(PqcOverviewService.historyUnavailable(s2.overview(List.of(1L), false))).isTrue();
        s2.overview(List.of(1L), false);
        verify(cs, times(2)).getAllLatestForTeams(List.of(1L));   // belleğe alınmadı

        reset(rf);
        when(rf.sharedRenewalGroups()).thenReturn(groups());
        s2.overview(List.of(2L), false);
        s2.overview(List.of(2L), false);
        verify(cs, times(1)).getAllLatestForTeams(List.of(2L));
        verify(rf, times(1)).sharedRenewalGroups();
    }

    @Test
    @DisplayName("geçmiş günü: grup penceresi ile saklama süresinin küçüğü (varsayılan 180)")
    void historyDays() {
        PqcOverviewService s = new PqcOverviewService(mock(CertificateService.class));
        assertThat(s.historyDays()).isEqualTo(180);
        com.sitemonitor.service.retention.RetentionService rs = mock(com.sitemonitor.service.retention.RetentionService.class);
        when(rs.effectiveDays(any())).thenReturn(900);
        s.retentionService = rs;
        assertThat(s.historyDays()).isEqualTo(RenewalForecastService.GROUP_WINDOW_DAYS);
        when(rs.effectiveDays(any())).thenThrow(new RuntimeException("x"));
        assertThat(s.historyDays()).isEqualTo(180);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("sertifika penceresi özeti: kapsamdaki satır (büyük/küçük harf duyarsız), tuzak + rehber + ömür; bulunamazsa null")
    void certInsight() {
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatest()).thenReturn(rows());
        PqcOverviewService s = new PqcOverviewService(cs);
        RenewalForecastService rf = mock(RenewalForecastService.class);
        when(rf.renewalGroupsForDomain(anyString())).thenAnswer(inv -> groups().get(inv.<String>getArgument(0)));
        s.renewalForecast = rf;
        Map<String, Object> m = s.certInsight(List.of(1L), "A.COM", null);
        Map<String, Object> trap = (Map<String, Object>) m.get("trap");
        assertThat(trap).containsEntry("state", "TRAP").containsEntry("renewed_at", "2026-11-01T10:00:00Z")
                .containsEntry("history_readable", true);
        assertThat((Map<String, Object>) trap.get("guidance")).containsEntry("code", "GTS_WE_P256");
        Map<String, Object> lt = (Map<String, Object>) m.get("lifetime");
        assertThat(lt).containsEntry("validity_days", 90).containsEntry("known", true);
        assertThat(m).containsEntry("history_available", true);
        assertThat(s.certInsight(List.of(1L), "yok.com", null)).isNull();
        assertThat(s.certInsight(List.of(1L), "a.com", 8443)).isNull();
        assertThat(s.certInsight(List.of(1L), " ", null)).isNull();
        // pencere kurum geneli grup sorgusunu tetiklemez — yalnız alanın grupları istenir
        verify(rf, never()).sharedRenewalGroups();
        verify(rf, atLeastOnce()).renewalGroupsForDomain("a.com");

        // geçmiş okunamaz → durum bilinmiyor, asla tuzak değil
        reset(rf);
        when(rf.renewalGroupsForDomain(anyString())).thenThrow(new RuntimeException("down"));
        Map<String, Object> u = s.certInsight(List.of(1L), "a.com", 443);
        assertThat((Map<String, Object>) u.get("trap")).containsEntry("state", "UNKNOWN")
                .containsEntry("history_readable", false);
        // aday olmayan satırda rehber yok; bean yokken de durum hesaplanır (aday değil)
        PqcOverviewService bare = new PqcOverviewService(cs);
        Map<String, Object> d = bare.certInsight(null, "d.com", null);
        assertThat((Map<String, Object>) d.get("trap")).containsEntry("state", "NOT_CANDIDATE").containsEntry("guidance", null);
        assertThat(d).containsEntry("history_available", false);
    }

    @Test
    @DisplayName("sertifika penceresi kapsamı SY ∪ UG: UG takımı görür, kapsam dışı takım ve boş kapsam null (aynı 404)")
    void certInsightScopeUg() {
        List<CertificateDto> list = rows();
        list.get(0).setOwnerTeamIds(List.of(1L, 7L));        // a.com: SY 1, UG 7
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatest()).thenReturn(list);
        PqcOverviewService s = new PqcOverviewService(cs);
        assertThat(s.certInsight(List.of(7L), "a.com", null)).isNotNull();   // UG
        assertThat(s.certInsight(List.of(1L), "a.com", null)).isNotNull();   // SY
        assertThat(s.certInsight(List.of(9L), "a.com", null)).isNull();      // kapsam dışı
        assertThat(s.certInsight(List.of(), "a.com", null)).isNull();        // boş kapsam
        assertThat(s.certInsight(null, "a.com", null)).isNotNull();          // kurum geneli
        // sahip listesi yoksa (eski satır) SY takımı karar verir
        assertThat(s.certInsight(List.of(2L), "c.com", null)).isNotNull();
        assertThat(s.certInsight(List.of(7L), "c.com", null)).isNull();
        verify(cs, never()).getAllLatestForTeams(any());
    }
}
