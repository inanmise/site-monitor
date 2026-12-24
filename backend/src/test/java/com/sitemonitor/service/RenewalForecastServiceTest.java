package com.sitemonitor.service;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.AlertThreshold;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.repository.AlertThresholdRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.sql.ResultSet;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Vade takvimi gövdesi (2026-09-12): eşik/lead ayarları, renew_by, kapsam yüklemi, plan durumu, yenileme geçmişi. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RenewalForecastServiceTest {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    @Mock CertificateService certificateService;
    @Mock CertificateInventoryRepository inventoryRepo;
    @Mock AlertThresholdRepository thresholdRepo;
    @Mock AppSettingsService appSettings;
    @Mock JdbcTemplate jdbc;
    @InjectMocks RenewalForecastService service;

    private static CertificateDto dto(String domain, String notAfter, Integer days, Long team, Integer tier) {
        CertificateDto d = new CertificateDto();
        d.setDomain(domain); d.setNotAfter(notAfter); d.setDaysRemaining(days); d.setTeamId(team); d.setTier(tier);
        d.setStatus("valid"); d.setCheckedAt("2026-09-12T10:00:00"); d.setFingerprint("AA");
        return d;
    }

    @BeforeEach
    void setUp() {
        when(appSettings.getInt(anyString(), anyInt())).thenAnswer(inv -> inv.getArgument(1));
        when(appSettings.getInt(RenewalForecastService.KEY_LEAD_DEFAULT, 14)).thenReturn(14);
        when(appSettings.getInt(RenewalForecastService.KEY_LEAD_T1, 0)).thenReturn(30);
        AlertThreshold t = new AlertThreshold(); t.setWarningDays(45); t.setHighDays(20); t.setCriticalDays(10); t.setActive(true);
        when(thresholdRepo.findAll()).thenReturn(List.of(t));
        when(inventoryRepo.findByDeletedAtIsNullOrderByDomainAsc()).thenReturn(List.of());
    }

    @Test
    @DisplayName("eşikler etkin alarm eşiğinden; lead tier başına (T1=30, diğerleri genel 14); renew_by = bitiş − lead")
    void thresholdsAndLead() {
        assertThat(service.thresholds()).containsEntry("warning", 45).containsEntry("high", 20).containsEntry("critical", 10);
        Map<String, Integer> lead = service.leadDays();
        assertThat(lead).containsEntry("default", 14).containsEntry("t1", 30).containsEntry("t2", 14);
        assertThat(service.leadFor(1, lead)).isEqualTo(30);
        assertThat(service.leadFor(null, lead)).isEqualTo(14);
        // Regression: ISSUE-007 — renew_by UTC günüyle üretiliyordu; ekran bitişi yerel gün (24.10) gösterirken
        // "en geç 23.09" çıkıyordu. Found by /qa on 2026-09-12 · Report: .gstack/qa-reports/qa-report-localhost-2026-09-12-r2.md
        assertThat(RenewalForecastService.renewBy("2026-10-23T23:59:59", 30, ZoneOffset.UTC)).isEqualTo("2026-09-23");
        assertThat(RenewalForecastService.renewBy("2026-10-23T23:59:59", 30, ZoneId.of("Europe/Istanbul"))).isEqualTo("2026-09-24");
        assertThat(RenewalForecastService.renewBy("2026-10-23", 14, ZoneOffset.UTC)).isEqualTo("2026-10-09");
        assertThat(RenewalForecastService.renewBy(null, 14)).isNull();
        assertThat(RenewalForecastService.localDay("2026-10-23T23:59:59", ZoneId.of("Europe/Istanbul"))).isEqualTo("2026-10-24");
        assertThat(RenewalForecastService.localDay("garbage", ZoneOffset.UTC)).isEqualTo("garbage");
    }

    @Test
    @DisplayName("N4: takvim günü KURUM gününe göre — JVM varsayılan dilimi (prod'da UTC) sonucu değiştirmez")
    void renewBy_usesOrgDay_notJvmDefault() {
        // Test JVM'i UTC koşar (pom: -Duser.timezone=UTC) — prod konteyneriyle aynı. 2026-10-10T22:30Z =
        // 11 Ekim 01:30 İstanbul; lead 30 gün → kurum günü 2026-09-11 (UTC günüyle 2026-09-10 çıkardı).
        assertThat(RenewalForecastService.ZONE).isEqualTo(ZoneId.of("Europe/Istanbul"));
        assertThat(RenewalForecastService.renewBy("2026-10-10T22:30:00", 30)).isEqualTo("2026-09-11");
    }

    @Test
    @DisplayName("build: kapsam dışı takım satırı düşer; süresi dolmuş satır KALIR (sayfa artık overdue gösterir); plan durumu none/planned/done")
    void buildScopeAndPlan() {
        CertificateInventory planned = new CertificateInventory(); planned.setDomain("p.example.com"); planned.setTeamId(5L); planned.setRenewalPlannedAt("2026-09-20");
        CertificateInventory done = new CertificateInventory(); done.setDomain("d.example.com"); done.setTeamId(5L); done.setRenewalPlannedAt("2026-09-01");
        when(inventoryRepo.findByDeletedAtIsNullOrderByDomainAsc()).thenReturn(List.of(planned, done));
        CertificateDto dd = dto("d.example.com", "2027-09-01T00:00:00", 354, 5L, 2); dd.setNotBefore("2026-09-05T00:00:00");
        when(certificateService.getAllLatestForTeams(any())).thenReturn(List.of(
                dto("a.example.com", "2026-10-23T23:59:59", 41, 5L, 1),
                dto("expired.example.com", "2026-09-01T00:00:00", -11, 5L, null),
                dto("foreign.example.com", "2026-10-01T00:00:00", 19, 9L, 1),
                dto("p.example.com", "2026-10-05T00:00:00", 23, 5L, null),
                dd));
        Map<String, Object> out = service.build(List.of(5L), t -> t != null && t == 5L);
        @SuppressWarnings("unchecked") List<Map<String, Object>> certs = (List<Map<String, Object>>) out.get("certs");
        assertThat(certs).extracting(c -> c.get("domain")).containsExactly("a.example.com", "expired.example.com", "p.example.com", "d.example.com");
        Map<String, Object> a = certs.get(0);
        assertThat(a.get("lead_days")).isEqualTo(30);
        // Kurum günü (prod kapısı 2026-09-25, N4): JVM dilimi ne olursa olsun Europe/Istanbul → 24.09. Eski beklenti
        // JVM varsayılanını kopyalıyordu (CI UTC → 23.09) ve prod'daki UTC-gün kusurunu tam olarak pinliyordu.
        String expectedRenewBy = Instant.parse("2026-10-23T23:59:59Z").minus(30, ChronoUnit.DAYS).atZone(ZoneId.of("Europe/Istanbul")).toLocalDate().toString();
        assertThat(a.get("renew_by")).isEqualTo(expectedRenewBy);
        assertThat(a.get("renewal_plan_state")).isEqualTo("none");
        assertThat(certs.get(2).get("renewal_plan_state")).isEqualTo("planned");
        assertThat(certs.get(3).get("renewal_plan_state")).isEqualTo("done");
        assertThat(out.get("data_as_of")).isEqualTo("2026-09-12T10:00:00");
        assertThat(((Map<?, ?>) out.get("thresholds")).get("critical")).isEqualTo(10);
    }

    @Test
    @DisplayName("renewals: parmak izi grupları → geçiş = yenileme; önceki bitiş − lead öncesiyse zamanında; aylık kırılım; pencere dışı sayılmaz")
    void renewalsFromFingerprintGroups() {
        String recent = ISO.format(Instant.now().minus(10, ChronoUnit.DAYS));
        String old = ISO.format(Instant.now().minus(200, ChronoUnit.DAYS));
        String oldPrev = ISO.format(Instant.now().minus(300, ChronoUnit.DAYS));
        doAnswer(inv -> {
            RowCallbackHandler h = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            // a: eski sertifika bitişi 40 gün sonra, yeni sertifika 10 gün önce görüldü, lead 14 → zamanında (10 gün önce ≤ bitiş−14)
            String prevNotAfterA = ISO.format(Instant.now().plus(40, ChronoUnit.DAYS));
            // b: eski sertifika bitişi 3 gün sonra, yenileme 10 gün önce, lead 14 → geç (renew_by 11 gün önceydi)
            String prevNotAfterB = ISO.format(Instant.now().plus(3, ChronoUnit.DAYS));
            String[][] rows = {
                {"a.example.com", "F1", oldPrev, prevNotAfterA}, {"a.example.com", "F2", recent, "2027-01-01T00:00:00"},
                {"b.example.com", "G1", oldPrev, prevNotAfterB}, {"b.example.com", "G2", recent, "2027-01-01T00:00:00"},
                {"c.example.com", "H1", oldPrev, "2026-01-01T00:00:00"}, {"c.example.com", "H2", old, "2027-01-01T00:00:00"},   // pencere dışı
                {"zz.example.com", "Z1", recent, "2027-01-01T00:00:00"},   // istenen listede değil
            };
            for (String[] r : rows) {
                when(rs.getString("domain")).thenReturn(r[0]); when(rs.getString("fingerprint")).thenReturn(r[1]);
                when(rs.getString("first_seen")).thenReturn(r[2]); when(rs.getString("not_after")).thenReturn(r[3]);
                h.processRow(rs);
            }
            return null;
        }).when(jdbc).query(anyString(), any(RowCallbackHandler.class), any(Object[].class));

        Map<String, Object> r = service.renewals(List.of("a.example.com", "b.example.com", "c.example.com"), Map.of(), Map.of("default", 14));
        assertThat(r.get("on_time")).isEqualTo(1);
        assertThat(r.get("late")).isEqualTo(1);
        @SuppressWarnings("unchecked") List<Map<String, Object>> ev = (List<Map<String, Object>>) r.get("events");
        assertThat(ev).extracting(e -> e.get("domain")).containsExactlyInAnyOrder("a.example.com", "b.example.com");
        @SuppressWarnings("unchecked") List<Map<String, Object>> months = (List<Map<String, Object>>) r.get("months");
        assertThat(months).hasSize(1);
        assertThat(months.get(0).get("on_time")).isEqualTo(1);
        assertThat(months.get(0).get("late")).isEqualTo(1);
    }

    @Test
    @DisplayName("Performans 2026-11-06 (PF1 #4): yenileme grupları KURUM GENELİ belleklenir — farklı alan kümeleri aynı okumadan "
            + "süzülür; sertifika önbellekleri boşaltılınca yeniden okunur; kapalıyken her çağrı okur")
    void renewalGroupsAreCachedAndEvicted() {
        String recent = ISO.format(Instant.now().minus(10, ChronoUnit.DAYS));
        String oldPrev = ISO.format(Instant.now().minus(300, ChronoUnit.DAYS));
        String prevNotAfter = ISO.format(Instant.now().plus(40, ChronoUnit.DAYS));
        doAnswer(inv -> {
            RowCallbackHandler h = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            String[][] rows = {
                {"a.example.com", "F2", recent, "2027-01-01T00:00:00"}, {"a.example.com", "F1", oldPrev, prevNotAfter},   // sırasız gelir
                {"b.example.com", "G1", oldPrev, prevNotAfter}, {"b.example.com", "G2", recent, "2027-01-01T00:00:00"},
            };
            for (String[] r : rows) {
                when(rs.getString("domain")).thenReturn(r[0]); when(rs.getString("fingerprint")).thenReturn(r[1]);
                when(rs.getString("first_seen")).thenReturn(r[2]); when(rs.getString("not_after")).thenReturn(r[3]);
                h.processRow(rs);
            }
            return null;
        }).when(jdbc).query(anyString(), any(RowCallbackHandler.class), any(Object[].class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "renewalsCacheMs", 900_000L);

        Map<String, Object> a = service.renewals(List.of("a.example.com"), Map.of(), Map.of("default", 14));
        Map<String, Object> b = service.renewals(List.of("b.example.com"), Map.of(), Map.of("default", 14));
        Map<String, Object> ab = service.renewals(List.of("a.example.com", "b.example.com"), Map.of(), Map.of("default", 14));
        org.mockito.Mockito.verify(jdbc, org.mockito.Mockito.times(1)).query(anyString(), any(RowCallbackHandler.class), any(Object[].class));
        @SuppressWarnings("unchecked") List<Map<String, Object>> evA = (List<Map<String, Object>>) a.get("events");
        @SuppressWarnings("unchecked") List<Map<String, Object>> evB = (List<Map<String, Object>>) b.get("events");
        assertThat(evA).extracting(e -> e.get("domain")).containsExactly("a.example.com");   // b'nin geçişi a'ya sızmaz
        assertThat(evB).extracting(e -> e.get("domain")).containsExactly("b.example.com");
        assertThat(evA.get(0).get("prev_not_after")).isEqualTo(prevNotAfter);                // first_seen'e göre sıralandı
        assertThat(ab.get("on_time")).isEqualTo(2);

        service.onCertificateCachesEvicted(new CertificateService.CachesEvictedEvent());
        service.renewals(List.of("a.example.com"), Map.of(), Map.of("default", 14));
        org.mockito.Mockito.verify(jdbc, org.mockito.Mockito.times(2)).query(anyString(), any(RowCallbackHandler.class), any(Object[].class));

        org.springframework.test.util.ReflectionTestUtils.setField(service, "renewalsCacheMs", 0L);
        service.renewals(List.of("a.example.com"), Map.of(), Map.of("default", 14));
        service.renewals(List.of("a.example.com"), Map.of(), Map.of("default", 14));
        org.mockito.Mockito.verify(jdbc, org.mockito.Mockito.times(4)).query(anyString(), any(RowCallbackHandler.class), any(Object[].class));
    }

    /** Tek satırlık grup okuması saplaması; {@code calls} her sorguda artar, {@code beforeRows} sorgunun içinde çalışır. */
    private void stubGroups(java.util.concurrent.atomic.AtomicInteger calls, Runnable beforeRows) {
        doAnswer(inv -> {
            calls.incrementAndGet();
            if (beforeRows != null) beforeRows.run();
            RowCallbackHandler h = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString("domain")).thenReturn("a.example.com");
            when(rs.getString("fingerprint")).thenReturn("F1");
            when(rs.getString("first_seen")).thenReturn("2026-12-01T00:00:00");
            when(rs.getString("not_after")).thenReturn("2027-03-01T00:00:00");
            h.processRow(rs);
            return null;
        }).when(jdbc).query(anyString(), any(RowCallbackHandler.class), any(Object[].class));
    }

    @Test
    @DisplayName("K-C inceleme 2026-12-24: aynı anda gelen N çağrı TEK grup sorgusu paylaşır (bellek kapalıyken de)")
    void renewalGroupsSingleFlight() throws Exception {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "renewalsCacheMs", 0L);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        stubGroups(calls, () -> {
            started.countDown();
            try {
                if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("bırakılmadı");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });
        int n = 8;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(n);
        try {
            List<Thread> threads = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<java.util.concurrent.Future<Map<String, List<Object[]>>>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    threads.add(Thread.currentThread());
                    return service.sharedRenewalGroups();
                }));
            }
            assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            // tüm çağıranlar bekleyene dek (sahip mandalda, ötekiler paylaşılan sonuçta) — en çok 5 sn
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline) {
                boolean allWaiting = threads.size() == n && threads.stream().allMatch(t ->
                        t.getState() == Thread.State.WAITING || t.getState() == Thread.State.TIMED_WAITING);
                if (allWaiting) break;
                Thread.sleep(10);
            }
            release.countDown();
            Map<String, List<Object[]>> first = futures.get(0).get(10, java.util.concurrent.TimeUnit.SECONDS);
            for (java.util.concurrent.Future<Map<String, List<Object[]>>> f : futures) {
                assertThat(f.get(10, java.util.concurrent.TimeUnit.SECONDS)).isSameAs(first);
            }
            assertThat(calls.get()).isEqualTo(1);
            assertThat(first.get("a.example.com")).hasSize(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("K-C inceleme 2026-12-24: okuma hatası ~10 sn hatırlanır (yeni sorgu yok), sonra yeniden denenir")
    void renewalGroupsFailureIsRemembered() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "renewalsCacheMs", 900_000L);
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        service.groupsClock = clock::get;
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        stubGroups(calls, () -> {
            if (fail.get()) throw new org.springframework.dao.QueryTimeoutException("yavaş");
        });

        org.assertj.core.api.Assertions.assertThatThrownBy(service::sharedRenewalGroups)
                .isInstanceOf(org.springframework.dao.QueryTimeoutException.class);
        clock.addAndGet(5_000L);
        org.assertj.core.api.Assertions.assertThatThrownBy(service::sharedRenewalGroups)
                .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
        assertThat(calls.get()).isEqualTo(1);

        fail.set(false);
        clock.addAndGet(RenewalForecastService.GROUPS_FAILURE_MEMO_MS);
        assertThat(service.sharedRenewalGroups().get("a.example.com")).hasSize(1);
        assertThat(calls.get()).isEqualTo(2);
        service.sharedRenewalGroups();   // başarı hatırlanır, hata izi silindi
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("K-C inceleme 2026-12-24: okuma sürerken önbellek boşaltılırsa sonuç çağırana döner ama saklanmaz")
    void evictionDuringReadIsNotStored() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "renewalsCacheMs", 900_000L);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        stubGroups(calls, () -> {
            if (calls.get() == 1) service.onCertificateCachesEvicted(new CertificateService.CachesEvictedEvent());
        });
        assertThat(service.sharedRenewalGroups().get("a.example.com")).hasSize(1);
        assertThat(service.sharedRenewalGroups().get("a.example.com")).hasSize(1);
        assertThat(calls.get()).isEqualTo(2);   // ilk sonuç saklanmadı; ikincisi saklandı
        service.sharedRenewalGroups();
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("K-C inceleme 2026-12-24: tek alan grupları — kurum belleği tazeyse sorgusuz, değilse yalnız o alanın dar sorgusu")
    void renewalGroupsForDomain() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "renewalsCacheMs", 900_000L);
        List<String> sqls = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<Object> firstParams = new java.util.concurrent.CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            String sql = inv.getArgument(0);
            sqls.add(sql);
            firstParams.add(inv.getArguments().length > 2 ? inv.getArguments()[2] : null);
            RowCallbackHandler h = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString("domain")).thenReturn("a.example.com");
            when(rs.getString("fingerprint")).thenReturn("F2", "F1");
            when(rs.getString("first_seen")).thenReturn("2026-12-01T00:00:00", "2026-09-01T00:00:00");
            when(rs.getString("not_after")).thenReturn("2027-03-01T00:00:00", "2026-12-05T00:00:00");
            h.processRow(rs);
            h.processRow(rs);
            return null;
        }).when(jdbc).query(anyString(), any(RowCallbackHandler.class), any(Object[].class));

        List<Object[]> narrow = service.renewalGroupsForDomain("a.example.com");
        assertThat(sqls).hasSize(1);
        assertThat(sqls.get(0)).contains("domain = ?").contains("GROUP BY fingerprint");
        assertThat(firstParams.get(0)).isEqualTo("a.example.com");
        assertThat(narrow).extracting(g -> g[0]).containsExactly("F1", "F2");   // ilk görülmeye göre sıralı

        service.sharedRenewalGroups();   // kurum belleği doldu
        assertThat(sqls).hasSize(2);
        service.renewalGroupsForDomain("a.example.com");
        assertThat(service.renewalGroupsForDomain("yok.example.com")).isEmpty();
        assertThat(service.renewalGroupsForDomain(" ")).isEmpty();
        assertThat(sqls).hasSize(2);     // taze bellekten, sorgu yok
    }

    @Test
    @DisplayName("P-B incelemesi (2026-12-25): alan adı bölümü okunamazsa liste boş + domains_error=true (\"plan yok\" değil); okunursa anahtar yok")
    void domainSectionReadFailureIsFlagged() {
        com.sitemonitor.repository.DomainMonitorRepository monitors = mock(com.sitemonitor.repository.DomainMonitorRepository.class);
        com.sitemonitor.repository.DomainCheckRepository checks = mock(com.sitemonitor.repository.DomainCheckRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "domainMonitorRepo", monitors);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "domainCheckRepo", checks);
        when(certificateService.getAllLatestForTeams(any())).thenReturn(List.of());
        when(checks.findLatestPerMonitor()).thenReturn(List.of());

        com.sitemonitor.model.DomainMonitor m = new com.sitemonitor.model.DomainMonitor();
        m.setId(1L); m.setDomain("ornek.com.tr"); m.setTeamId(5L); m.setActive(true);
        when(monitors.findByActiveTrue()).thenReturn(List.of(m));
        Map<String, Object> ok = service.build(List.of(5L), t -> true);
        assertThat(ok).doesNotContainKey("domains_error");
        assertThat((List<?>) ok.get("domains")).hasSize(1);

        when(monitors.findByActiveTrue()).thenThrow(new RuntimeException("db down"));
        Map<String, Object> failed = service.build(List.of(5L), t -> true);
        assertThat(failed).containsEntry("domains_error", true);
        assertThat((List<?>) failed.get("domains")).isEmpty();
    }
}
