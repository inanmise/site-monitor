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
    @DisplayName("paket H: eylem satırı yüklenen (elle) sertifikayı `uploaded` ile söyler — ağ satırı false")
    void topRowCarriesUploaded() {
        CertificateDto up = row("yuklenen.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L, "Alfa", 1, null, null,
                "AFFECTED", List.of("CN=Ca One"));
        up.setVia(com.sitemonitor.service.CertificateHealthRules.VIA_UPLOAD);
        CertificateDto manualInv = row("envanter.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L, "Alfa", 1, null, null,
                "AFFECTED", null);
        manualInv.setCertSource("MANUAL");
        CertificateDto net = row("ag.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L, "Alfa", 1, true, "x25519",
                "AFFECTED", null);
        Map<String, Object> o = PqcOverviewService.build(List.of(up, manualInv, net), Instant.parse("2026-12-11T10:00:00Z"));
        Map<String, Boolean> byDomain = new java.util.HashMap<>();
        for (Map<String, Object> m : (List<Map<String, Object>>) o.get("top")) {
            byDomain.put((String) m.get("domain"), (Boolean) m.get("uploaded"));
        }
        assertThat(byDomain).containsEntry("yuklenen.com", true).containsEntry("envanter.com", true)
                .containsEntry("ag.com", false);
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

        // paket H: neden etkisi aynı satırlardan — kuralın asla üretmediği neden bileşimi (NO_TLS13 + NO_PQ_KEX) simüle edilmez
        Map<String, Object> impact = (Map<String, Object>) o.get("reason_impact");
        assertThat(impact).containsEntry("considered", 3).containsEntry("unsimulated", 1);
        Map<String, Object> first = ((List<Map<String, Object>>) impact.get("items")).get(0);
        assertThat(first).containsEntry("reason", "CHROME_P256_CA").containsEntry("affected", 2)
                .containsEntry("improved", 2).containsEntry("resolved", 2);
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
        when(cs.renewalPlansOrNull()).thenReturn(Map.of());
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

    @Test
    @DisplayName("K-D inceleme: kabul edilmiş risk satırı sorumlunun atanıp atanmadığını açıkça söyler")
    void acceptedItemsCarryOwnerAssigned() {
        CertificateDto a = row("a.com", "CRITICAL", List.of(), 1L, "A", 1, true, null, "AFFECTED", null);
        CertificateDto b = row("b.com", "RISK", List.of(), 1L, "A", 1, true, null, "OK", null);
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[]{a, new PqcExceptionService.Info(1L, "2027-06-30", false, "Sahip", Boolean.TRUE)});
        rows.add(new Object[]{b, new PqcExceptionService.Info(2L, "2027-05-31", false, null, null)});
        Map<String, Object> out = PqcOverviewService.acceptedSummary(new java.util.LinkedHashMap<>(), rows, 0, 0,
                java.time.LocalDate.of(2026, 12, 31));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) out.get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0)).containsEntry("domain", "b.com").containsEntry("owner_assigned", false)
                .containsEntry("owner_name", null);
        assertThat(items.get(1)).containsEntry("domain", "a.com").containsEntry("owner_assigned", true)
                .containsEntry("owner_active", true);
    }

    @Test
    @DisplayName("K-D inceleme: invalidate yerel belleği boşaltır, veri yolunda yayınlar; boşaltmayla yarışan hesap bir daha sunulmaz")
    void invalidateBumpsAndRacingBuildIsNotServed() {
        CertificateService cs = mock(CertificateService.class);
        when(cs.renewalPlansOrNull()).thenReturn(Map.of());
        PqcOverviewService s = new PqcOverviewService(cs);
        s.cacheMs = 60_000L;
        com.sitemonitor.service.cache.CacheBus bus = mock(com.sitemonitor.service.cache.CacheBus.class);
        s.setCacheBus(bus);
        verify(bus).register(eq(com.sitemonitor.service.cache.CacheBusNames.PQC_OVERVIEW), any(Runnable.class));
        // Hesap sürerken (eski liste okunmuşken) başka iş parçacığı kaydı değiştirip boşaltıyor
        when(cs.getAllLatestForTeams(any())).thenAnswer(inv -> {
            s.invalidate();
            return List.of();
        }).thenReturn(List.of());
        s.overview(null, false);
        verify(bus, times(1)).bump(com.sitemonitor.service.cache.CacheBusNames.PQC_OVERVIEW);
        // Yarışan hesap eski kuşağa yazıldı: sonraki okuma yeniden hesaplar (eski sonucu sunmaz)
        s.overview(null, false);
        verify(cs, times(2)).getAllLatestForTeams(null);
        s.overview(null, false);
        verify(cs, times(2)).getAllLatestForTeams(null);
        // Uzak boşaltma (veri yolunun yerel boşaltıcısı) yayın yapmaz
        s.invalidateLocal();
        s.overview(null, false);
        verify(cs, times(3)).getAllLatestForTeams(null);
        verify(bus, times(1)).bump(com.sitemonitor.service.cache.CacheBusNames.PQC_OVERVIEW);
    }

    @Test
    @DisplayName("yenileme planları okunamayan yanıt belleğe alınmaz: sonraki çağrı yeniden hesaplar, plan okununca bellek işler")
    void unreadablePlansNotMemoised() {
        CertificateService cs = mock(CertificateService.class);
        when(cs.getAllLatestForTeams(any())).thenReturn(List.of());
        when(cs.renewalPlansOrNull()).thenReturn(null);
        PqcOverviewService s = new PqcOverviewService(cs);
        s.cacheMs = 60_000L;
        assertThat(s.overview(null, false).get("renewal_plans")).isEqualTo("unavailable");
        s.overview(null, false);
        verify(cs, times(2)).getAllLatestForTeams(null);
        when(cs.renewalPlansOrNull()).thenReturn(Map.of());
        assertThat(s.overview(null, false).get("renewal_plans")).isEqualTo("ok");
        s.overview(null, false);
        verify(cs, times(3)).getAllLatestForTeams(null);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("yenileme takvimi: kritikler İstanbul ayına göre, kural tarihinden önce / sonra, bitişi bilinmeyen ayrı")
    void criticalExpiry() {
        CertificateDto a = row("a.com", "CRITICAL", List.of(), 1L, "A", 1, true, null, "AFFECTED", null);
        a.setNotAfter("2027-01-31T22:30:00");          // İstanbul'da 1 Şubat 01:30 → 2027-02
        CertificateDto b = row("b.com", "CRITICAL", List.of(), 1L, "A", 1, true, null, "AFFECTED", null);
        b.setNotAfter("2027-03-14T21:00:00Z");         // İstanbul 15 Mart 00:00 = kural anı → SONRA sayılır
        CertificateDto c = row("c.com", "CRITICAL", List.of(), 1L, "A", 1, true, null, "AFFECTED", null);
        c.setNotAfter("bozuk");
        CertificateDto d = row("d.com", "RISK", List.of(), 1L, "A", 1, true, null, "OK", null);
        d.setNotAfter("2027-01-01T00:00:00");          // kritik değil → sayılmaz
        Map<String, Object> o = PqcOverviewService.build(List.of(a, b, c, d), Instant.parse("2026-12-11T10:00:00Z"));
        Map<String, Object> e = (Map<String, Object>) o.get("critical_expiry");
        assertThat(e.get("before_deadline")).isEqualTo(1);
        assertThat(e.get("after_deadline")).isEqualTo(1);
        assertThat(e.get("unknown")).isEqualTo(1);
        List<Map<String, Object>> months = (List<Map<String, Object>>) e.get("months");
        assertThat(months).extracting(m -> m.get("month")).containsExactly("2027-02", "2027-03");
        assertThat(e.get("months_truncated")).isEqualTo(false);
        assertThat(((List<Map<String, Object>>) o.get("top")).get(0)).containsKey("not_after");
        assertThat(e.get("expired")).isEqualTo(0);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("yenileme takvimi: kural ayı ayın 15'inden önce / sonra bitenlere bölünür (ay başına before)")
    void criticalExpiryMonthSplit() {
        CertificateDto a = row("a.com", "CRITICAL", List.of(), 1L, "A", 1, true, null, "AFFECTED", null);
        a.setNotAfter("2027-03-05T10:00:00Z");         // kural ayı, öncesi
        CertificateDto b = row("b.com", "CRITICAL", List.of(), 1L, "A", 1, true, null, "AFFECTED", null);
        b.setNotAfter("2027-03-20T10:00:00Z");         // kural ayı, sonrası
        CertificateDto c = row("c.com", "CRITICAL", List.of(), 1L, "A", 1, true, null, "AFFECTED", null);
        c.setNotAfter("2027-02-10T10:00:00Z");
        Map<String, Object> o = PqcOverviewService.build(List.of(a, b, c), Instant.parse("2026-12-11T10:00:00Z"));
        List<Map<String, Object>> months = (List<Map<String, Object>>) ((Map<String, Object>) o.get("critical_expiry")).get("months");
        assertThat(months).extracting(m -> m.get("month"), m -> m.get("count"), m -> m.get("before"))
                .containsExactly(org.assertj.core.groups.Tuple.tuple("2027-02", 1, 1), org.assertj.core.groups.Tuple.tuple("2027-03", 2, 1));
    }

    @Test
    @DisplayName("takvim: süresi dolmuş kritikler bu aya katılır, ayrıca sayılır; eski aylar yaklaşan ayları dışarı itmez")
    @SuppressWarnings("unchecked")
    void criticalExpiryPastMonthsFolded() {
        java.util.List<CertificateDto> rows = new java.util.ArrayList<>();
        java.time.YearMonth start = java.time.YearMonth.of(2020, 1);
        for (int i = 0; i < 60; i++) {   // 60 GEÇMİŞ ay
            CertificateDto r = row("old" + i + ".com", "CRITICAL", List.of(), 1L, "A", 1, true, null, "AFFECTED", null);
            r.setNotAfter(start.plusMonths(i).atDay(10) + "T00:00:00Z");
            rows.add(r);
        }
        CertificateDto next = row("next.com", "CRITICAL", List.of(), 1L, "A", 1, true, null, "AFFECTED", null);
        next.setNotAfter("2027-02-10T00:00:00Z");
        rows.add(next);
        Map<String, Object> o = PqcOverviewService.build(rows, Instant.parse("2026-12-11T10:00:00Z"));
        Map<String, Object> e = (Map<String, Object>) o.get("critical_expiry");
        assertThat(e.get("expired")).isEqualTo(60);
        List<Map<String, Object>> months = (List<Map<String, Object>>) e.get("months");
        assertThat(months).extracting(m -> m.get("month")).containsExactly("2026-12", "2027-02");
        assertThat(months.get(0).get("count")).isEqualTo(60);
        assertThat(e.get("months_truncated")).isEqualTo(false);
    }

    @Test
    @DisplayName("bitiş anı okuma: bölgeli, bölgesiz (UTC), yalnız gün; bozuk → null")
    void parseInstant() {
        assertThat(PqcOverviewService.parseInstant("2027-01-01T00:00:00Z")).isEqualTo(Instant.parse("2027-01-01T00:00:00Z"));
        assertThat(PqcOverviewService.parseInstant("2027-01-01T00:00:00")).isEqualTo(Instant.parse("2027-01-01T00:00:00Z"));
        assertThat(PqcOverviewService.parseInstant("2027-01-01T03:00:00+03:00")).isEqualTo(Instant.parse("2027-01-01T00:00:00Z"));
        assertThat(PqcOverviewService.parseInstant("2027-01-01")).isEqualTo(Instant.parse("2027-01-01T00:00:00Z"));
        assertThat(PqcOverviewService.parseInstant("x")).isNull();
        assertThat(PqcOverviewService.parseInstant(null)).isNull();
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("paket F4: özel PKI envanteri veren CA'ya göre gruplanır; takımlar, örnek alanlar, tavanlar")
    void privatePki() {
        List<CertificateDto> rows = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            CertificateDto c = row("int" + i + ".corp", "READY", List.of("PRIVATE_PKI"), i % 2 == 0 ? 1L : null,
                    i % 2 == 0 ? "Altyapı" : null, 2, true, "X25519MLKEM768", "PRIVATE", null);
            c.setIssuerCn("Corp Issuing CA 01");
            rows.add(c);
        }
        CertificateDto dnOnly = row("ldap.corp", "RISK", List.of("NO_PQ_KEX", "PRIVATE_PKI"), 2L, "Kimlik", 1, true,
                null, null, null);              // liste satırında zincir alanı yok → neden listesinden
        dnOnly.setIssuerDn("OU=PKI\\, Ops,CN=Corp Root G2,O=Corp");
        rows.add(dnOnly);
        CertificateDto unknownCa = row("x.corp", "READY", List.of("PRIVATE_PKI"), 3L, "Ağ", 1, true, null, "PRIVATE", null);
        rows.add(unknownCa);
        rows.add(row("public.example", "READY", List.of(), 1L, "Altyapı", 1, true, "X25519MLKEM768", "OK", null));

        Map<String, Object> pk = (Map<String, Object>) PqcOverviewService.build(rows, Instant.parse("2026-12-11T10:00:00Z"))
                .get("private_pki");
        assertThat(pk.get("total")).isEqualTo(9);
        assertThat(pk.get("groups_total")).isEqualTo(3);
        assertThat(pk.get("truncated")).isEqualTo(false);
        List<Map<String, Object>> groups = (List<Map<String, Object>>) pk.get("groups");
        Map<String, Object> first = groups.get(0);
        assertThat(first.get("issuer")).isEqualTo("Corp Issuing CA 01");
        assertThat(first.get("count")).isEqualTo(7);
        assertThat((List<String>) first.get("domains")).hasSize(PqcOverviewService.PRIVATE_SAMPLE_LIMIT);
        assertThat(first.get("domains_more")).isEqualTo(2);
        assertThat(first.get("teams")).isEqualTo(List.of("Altyapı"));
        assertThat(first.get("teamless")).isEqualTo(3);
        assertThat(groups.get(1).get("issuer")).isEqualTo("Corp Root G2");
        assertThat(groups.get(1).get("issuer_dn")).isEqualTo("OU=PKI\\, Ops,CN=Corp Root G2,O=Corp");
        assertThat(groups.get(2).get("issuer")).isNull();   // bilinmeyen CA en sonda

        List<CertificateDto> many = new ArrayList<>();
        for (int i = 0; i < PqcOverviewService.PRIVATE_GROUP_LIMIT + 4; i++) {
            CertificateDto c = row("h" + i + ".corp", "READY", List.of("PRIVATE_PKI"), 1L, "T", 1, true, null, "PRIVATE", null);
            c.setIssuerCn("CA " + i);
            many.add(c);
        }
        Map<String, Object> capped = (Map<String, Object>) PqcOverviewService.build(many, Instant.parse("2026-12-11T10:00:00Z"))
                .get("private_pki");
        assertThat((List<?>) capped.get("groups")).hasSize(PqcOverviewService.PRIVATE_GROUP_LIMIT);
        assertThat(capped.get("groups_total")).isEqualTo(PqcOverviewService.PRIVATE_GROUP_LIMIT + 4);
        assertThat(capped.get("truncated")).isEqualTo(true);

        Map<String, Object> none = (Map<String, Object>) PqcOverviewService.build(List.of(), Instant.parse("2026-12-11T10:00:00Z"))
                .get("private_pki");
        assertThat(none.get("total")).isEqualTo(0);
        assertThat((List<?>) none.get("groups")).isEmpty();
    }

    @Test
    @DisplayName("paket F4: veren CA adı CN → DN içindeki CN (kaçışlı virgül) → ham veren")
    void issuingCaName() {
        CertificateDto c = new CertificateDto();
        assertThat(PqcOverviewService.issuingCaName(c)).isNull();
        c.setIssuer("Raw Issuer");
        assertThat(PqcOverviewService.issuingCaName(c)).isEqualTo("Raw Issuer");
        c.setIssuerDn("O=A\\,B,CN=My CA");
        assertThat(PqcOverviewService.issuingCaName(c)).isEqualTo("My CA");
        c.setIssuerDn("O=Only Org");
        assertThat(PqcOverviewService.issuingCaName(c)).isEqualTo("O=Only Org");
        c.setIssuerCn(" Named CA ");
        assertThat(PqcOverviewService.issuingCaName(c)).isEqualTo("Named CA");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("büyük ClientHello özeti (G2): ok / failed / not_asked sayımı, yüklenen sertifika yok, düşen yollar alan adı sırasıyla ve tavanlı")
    void helloCompatSummary() {
        List<CertificateDto> rows = new ArrayList<>();
        for (int i = 0; i < PqcOverviewService.HELLO_FAILED_LIMIT + 3; i++) {
            CertificateDto c = row(String.format("f%02d.example.com", 30 - i), "RISK", List.of(), 1L, "Alfa", 1, true, null, "OK", null);
            c.setPqHelloCompat("failed");
            rows.add(c);
        }
        CertificateDto ok = row("ok.example.com", "READY", List.of(), 1L, "Alfa", 1, true, "X25519MLKEM768", "OK", null);
        ok.setPqHelloCompat("ok");
        rows.add(ok);
        rows.add(row("eski.example.com", "RISK", List.of(), 1L, "Alfa", 1, true, null, "OK", null));
        CertificateDto upload = row("yuklenen", "NOT_APPLICABLE", List.of(), 1L, "Alfa", 1, null, null, null, null);
        upload.setPqHelloCompat("failed");
        rows.add(upload);
        Map<String, Object> h = (Map<String, Object>) PqcOverviewService.build(rows, Instant.parse("2026-12-11T10:00:00Z"))
                .get("hello_compat");
        assertThat(h).containsEntry("ok", 1).containsEntry("failed", PqcOverviewService.HELLO_FAILED_LIMIT + 3)
                .containsEntry("unknown", 0).containsEntry("not_asked", 1)
                .containsEntry("failed_more", 3);
        List<Map<String, Object>> failed = (List<Map<String, Object>>) h.get("failed_domains");
        assertThat(failed).hasSize(PqcOverviewService.HELLO_FAILED_LIMIT);
        assertThat(failed.get(0)).containsEntry("domain", "f08.example.com").containsEntry("team_name", "Alfa");
        assertThat(failed).extracting(m -> m.get("domain")).doesNotContain("yuklenen");
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("paket K-C: geçmiş yoksa tuzak / ömür blokları yazılmaz, satır biçimi aynen; geçmişle TRAP satırı işaretlenir")
    void renewalTrapAndLifetimeBlocks() {
        CertificateDto trap = row("tuzak.com", "CRITICAL", List.of("CHROME_P256_CA"), 1L, "Alfa", 1, true, "x25519",
                "AFFECTED", List.of("CN=WE1"));
        trap.setFingerprint("BB");
        trap.setIssuerCn("WE1");
        trap.setSslPinning(true);
        trap.setNotBefore("2026-11-01T00:00:00Z");
        trap.setNotAfter("2027-01-29T23:59:59Z");
        CertificateDto up = row("yuklenen.com", "NOT_APPLICABLE", List.of(), 1L, "Alfa", 1, null, null, null, null);
        up.setVia(com.sitemonitor.service.CertificateHealthRules.VIA_UPLOAD);
        Instant now = Instant.parse("2026-12-24T09:00:00Z");

        Map<String, Object> none = PqcOverviewService.build(List.of(trap, up), now, null, false, null);
        assertThat(none).doesNotContainKeys("renewal_trap", "lifetime");
        assertThat((Map<String, Object>) none.get("pinned_affected")).containsEntry("count", 1);
        Map<String, Object> row0 = ((List<Map<String, Object>>) none.get("top")).get(0);
        assertThat(row0).doesNotContainKey("renewal_trap").containsEntry("ssl_pinned_affected", true);
        assertThat((Map<String, Object>) row0.get("issuer_guidance")).containsEntry("code", PqcIssuerGuidance.GTS_WE_P256);

        Map<String, List<Object[]>> groups = new java.util.HashMap<>();
        groups.put("tuzak.com", List.of(new Object[]{"AA", "2026-08-01T00:00:00Z", "2026-11-29T23:59:59Z"},
                new Object[]{"BB", "2026-11-02T08:00:00Z", "2027-01-29T23:59:59Z"}));
        Map<String, Object> o = PqcOverviewService.build(List.of(trap, up), now, null, false,
                new PqcRenewalInsights.History(groups, true, 180));
        Map<String, Object> rt = (Map<String, Object>) o.get("renewal_trap");
        assertThat(rt).containsEntry("status", "ok").containsEntry("count", 1).containsEntry("history_days", 180);
        Map<String, Object> topRow = ((List<Map<String, Object>>) o.get("top")).get(0);
        assertThat(topRow).containsEntry("renewal_trap", true).containsEntry("renewed_at", "2026-11-02T08:00:00Z");
        Map<String, Object> life = (Map<String, Object>) o.get("lifetime");
        assertThat(life).containsEntry("considered", 1).containsEntry("excluded_uploaded", 1);

        Map<String, Object> unread = PqcOverviewService.build(List.of(trap), now, null, false,
                PqcRenewalInsights.History.unavailable(180));
        assertThat((Map<String, Object>) unread.get("renewal_trap")).containsEntry("status", "unavailable")
                .containsEntry("count", null);
        assertThat(((List<Map<String, Object>>) unread.get("top")).get(0)).doesNotContainKey("renewal_trap");
        assertThat(PqcOverviewService.historyUnavailable(unread)).isTrue();
        assertThat(PqcOverviewService.historyUnavailable(o)).isFalse();
    }
}
