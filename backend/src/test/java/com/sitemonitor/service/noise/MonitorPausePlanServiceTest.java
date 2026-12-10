package com.sitemonitor.service.noise;

import com.sitemonitor.controller.MonitoringController;
import com.sitemonitor.model.HttpMonitor;
import com.sitemonitor.model.MonitorChangeLog;
import com.sitemonitor.model.MonitorPausePlan;
import com.sitemonitor.repository.HttpMonitorRepository;
import com.sitemonitor.repository.MonitorChangeLogRepository;
import com.sitemonitor.repository.MonitorPausePlanRepository;
import com.sitemonitor.service.MonitorHistoryService;
import com.sitemonitor.service.SchedulerService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Süreli duraklatma ve otomatik devam (İ2 §7). Gerçek SQL (H2): plan satırı, koşullu sahiplenme, değişiklik geçmişi
 * kontrolü; devam ucunun kendisi taklit (TEKİL güncelleme ucunun davranışı kendi testlerinde). İki örnek = iki pod.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class MonitorPausePlanServiceTest {

    @Autowired MonitorPausePlanRepository plans;
    @Autowired MonitorChangeLogRepository changeLog;
    @Autowired HttpMonitorRepository httpRepo;
    @Autowired com.sitemonitor.repository.PortMonitorRepository portRepo;
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;

    private static final Instant T0 = Instant.parse("2026-12-03T08:00:00Z");
    private final MonitoringController mc = mock(MonitoringController.class);
    private final AtomicInteger resumes = new AtomicInteger();
    private int status = 200;

    /** Paylaşılan test bağlamı (aynı @DataJpaTest yapılandırması): sonraki sınıflara satır bırakılmaz. */
    @AfterEach
    void cleanUp() {
        plans.deleteAll();
        changeLog.deleteAll();
        httpRepo.deleteAll();
        portRepo.deleteAll();
    }

    @BeforeEach
    void setUp() {
        plans.deleteAll();
        changeLog.deleteAll();
        httpRepo.deleteAll();
        portRepo.deleteAll();
        resumes.set(0);
        status = 200;
        when(mc.updateHttp(anyLong(), any(), any())).thenAnswer(i -> {
            resumes.incrementAndGet();
            if (status >= 200 && status < 300) {
                Long id = i.getArgument(0);
                HttpMonitor m = httpRepo.findById(id).orElseThrow();
                m.setActive(Boolean.TRUE.equals(((Map<?, ?>) i.getArgument(1)).get("active")));
                httpRepo.save(m);
            }
            return ResponseEntity.status(status).body(Map.<String, Object>of("success", status < 300, "error", "red"));
        });
    }

    private MonitorPausePlanService service() {
        @SuppressWarnings("unchecked")
        ObjectProvider<SchedulerService> sp = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<MonitoringController> mp = mock(ObjectProvider.class);
        when(mp.getIfAvailable()).thenReturn(mc);
        MonitorPausePlanService s = new MonitorPausePlanService(plans, changeLog, sp, mp, dataSource);
        s.httpRepo = httpRepo;
        s.clock = () -> T0;
        return s;
    }

    private HttpMonitor monitor(boolean active) {
        HttpMonitor m = new HttpMonitor();
        m.setName("Ödeme Ağ Geçidi Sağlık Kontrolü");
        m.setUrl("https://odeme.example.com/saglik");
        m.setActive(active);
        m.setTeamId(7L);
        return httpRepo.save(m);
    }

    private void manualResume(Long id, Instant at) {
        MonitorChangeLog c = new MonitorChangeLog();
        c.setResourceKind(MonitorHistoryService.HTTP);
        c.setResourceId(id);
        c.setSeq(1);
        c.setEventType("UPDATE");
        c.setChanges("{\"active\":{\"from\":false,\"to\":true}}");
        c.setCreatedAt(MonitorPausePlanService.iso(at));
        changeLog.save(c);
    }

    @Test
    @DisplayName("vade gelince izleme TEKİL uçtan {active:true} ile açılır ve plan silinir; vadesi gelmeyen dokunulmaz")
    void resumesWhenDue() {
        HttpMonitor m = monitor(false);
        HttpMonitor later = monitor(false);
        MonitorPausePlanService s = service();
        s.upsert("http", m.getId(), T0.plusSeconds(3600), "sürüm geçişi", "Ayşe", "ayse");
        s.upsert("http", later.getId(), T0.plusSeconds(7200), null, "Ayşe", "ayse");

        assertThat(s.runOnce(T0.plusSeconds(1800)).resumed()).isZero();
        MonitorPausePlanService.Result r = s.runOnce(T0.plusSeconds(3601));
        assertThat(r.resumed()).isEqualTo(1);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<HttpSession> session = ArgumentCaptor.forClass(HttpSession.class);
        verify(mc).updateHttp(eq(m.getId()), body.capture(), session.capture());
        assertThat(body.getValue()).containsExactly(Map.entry("active", Boolean.TRUE));
        assertThat(session.getValue().getAttribute("systemRole")).isEqualTo("ADMIN");
        assertThat(session.getValue().getAttribute("displayName")).isEqualTo(MonitorPausePlanService.RESUME_ACTOR);
        assertThat(httpRepo.findById(m.getId()).orElseThrow().getActive()).isTrue();
        assertThat(plans.findByMonitorTypeAndMonitorId("http", m.getId())).isEmpty();
        assertThat(plans.findByMonitorTypeAndMonitorId("http", later.getId())).isPresent();
    }

    @Test
    @DisplayName("pod'lar kapalıyken kaçırılan devam sonraki turda yapılır (vade geçmiş satır PLANNED kalır)")
    void missedResumeDoneLater() {
        HttpMonitor m = monitor(false);
        service().upsert("http", m.getId(), T0.plusSeconds(60), null, "Ayşe", "ayse");
        assertThat(service().runOnce(T0.plusSeconds(3 * 86_400)).resumed()).isEqualTo(1);
    }

    @Test
    @DisplayName("iki pod aynı anda: koşullu sahiplenme — izleme BİR kez açılır")
    void twoPodsOnce() {
        HttpMonitor m = monitor(false);
        service().upsert("http", m.getId(), T0.plusSeconds(60), null, "Ayşe", "ayse");
        MonitorPausePlan p = plans.findByMonitorTypeAndMonitorId("http", m.getId()).orElseThrow();
        String claim = MonitorPausePlanService.iso(T0.plusSeconds(120));
        assertThat(jdbc.update(MonitorPausePlanService.SQL_CLAIM, claim, "pod-a", p.getId(), "PLANNED", "")).isEqualTo(1);
        assertThat(jdbc.update(MonitorPausePlanService.SQL_CLAIM, claim, "pod-b", p.getId(), "PLANNED", "")).isZero();
        // pod-a'nın sahiplendiği satırı başka tur 10 dk dolmadan almaz
        assertThat(service().runOnce(T0.plusSeconds(180)).resumed()).isZero();
        verify(mc, never()).updateHttp(anyLong(), any(), any());
    }

    @Test
    @DisplayName("yarıda kalan RESUMING (10 dk) yeniden sahiplenilir; izleme zaten açıksa plan sessizce silinir")
    void staleResumingIdempotent() {
        HttpMonitor m = monitor(false);
        service().upsert("http", m.getId(), T0.plusSeconds(60), null, "Ayşe", "ayse");
        MonitorPausePlan p = plans.findByMonitorTypeAndMonitorId("http", m.getId()).orElseThrow();
        jdbc.update(MonitorPausePlanService.SQL_CLAIM, MonitorPausePlanService.iso(T0.plusSeconds(120)), "olen-pod",
                p.getId(), "PLANNED", "");
        m.setActive(true);                                   // ölen pod açmıştı, satırı silemeden durdu
        httpRepo.save(m);
        MonitorPausePlanService.Result r = service().runOnce(T0.plusSeconds(120 + 11 * 60));
        assertThat(r.voided()).isEqualTo(1);
        assertThat(plans.findAll()).isEmpty();
        verify(mc, never()).updateHttp(anyLong(), any(), any());
    }

    @Test
    @DisplayName("plan kurulduktan SONRA elle sürdürülüp yeniden süresiz duraklatılan izleme kendiliğinden AÇILMAZ")
    void manualResumeAfterPlanVoids() {
        HttpMonitor m = monitor(false);
        service().upsert("http", m.getId(), T0.plusSeconds(3600), null, "Ayşe", "ayse");
        manualResume(m.getId(), T0.plusSeconds(600));       // elle açıldı, sonra yeniden kapatıldı (izleme kapalı)
        MonitorPausePlanService.Result r = service().runOnce(T0.plusSeconds(3700));
        assertThat(r.voided()).isEqualTo(1);
        assertThat(r.resumed()).isZero();
        assertThat(httpRepo.findById(m.getId()).orElseThrow().getActive()).isFalse();
        verify(mc, never()).updateHttp(anyLong(), any(), any());
    }

    @Test
    @DisplayName("plandan ÖNCEKİ elle devam satırı planı geçersiz kılmaz")
    void olderManualResumeIgnored() {
        HttpMonitor m = monitor(false);
        manualResume(m.getId(), T0.minusSeconds(600));
        service().upsert("http", m.getId(), T0.plusSeconds(60), null, "Ayşe", "ayse");
        assertThat(service().runOnce(T0.plusSeconds(120)).resumed()).isEqualTo(1);
    }

    @Test
    @DisplayName("silinmiş izlemenin planı vadesinde silinir (devam yok)")
    void deletedMonitorVoids() {
        HttpMonitor m = monitor(false);
        service().upsert("http", m.getId(), T0.plusSeconds(60), null, "Ayşe", "ayse");
        httpRepo.deleteById(m.getId());
        assertThat(service().runOnce(T0.plusSeconds(120)).voided()).isEqualTo(1);
        assertThat(plans.findAll()).isEmpty();
    }

    @Test
    @DisplayName("devam ucu reddederse plan PLANNED'a döner (hata yazılır); 10 denemeden sonra FAILED")
    void failureRetriedThenFailed() {
        HttpMonitor m = monitor(false);
        status = 500;
        MonitorPausePlanService s = service();
        s.upsert("http", m.getId(), T0.plusSeconds(60), null, "Ayşe", "ayse");
        MonitorPausePlanService.Result r = s.runOnce(T0.plusSeconds(120));
        assertThat(r.retried()).isEqualTo(1);
        MonitorPausePlan p = plans.findByMonitorTypeAndMonitorId("http", m.getId()).orElseThrow();
        assertThat(p.getState()).isEqualTo(MonitorPausePlanService.STATE_PLANNED);
        assertThat(p.getAttempts()).isEqualTo(1);
        assertThat(p.getLastError()).isEqualTo(MonitorPausePlanService.ERR_INTERNAL);   // yalnız neden kodu, ham metin yok
        for (int i = 2; i <= MonitorPausePlanService.MAX_ATTEMPTS; i++) s.runOnce(T0.plusSeconds(120L + i));
        p = plans.findByMonitorTypeAndMonitorId("http", m.getId()).orElseThrow();
        assertThat(p.getState()).isEqualTo(MonitorPausePlanService.STATE_FAILED);
        s.runOnce(T0.plusSeconds(10_000));
        verify(mc, times(MonitorPausePlanService.MAX_ATTEMPTS)).updateHttp(anyLong(), any(), any());
    }

    @Test
    @DisplayName("başarısız devam yalnız neden KODU saklar: 403 → PERMISSION, istisna → INTERNAL; sınıf adı / uç metni sütunda yok")
    void failureStoresReasonCodeOnly() {
        HttpMonitor m = monitor(false);
        status = 403;
        MonitorPausePlanService s = service();
        s.upsert("http", m.getId(), T0.plusSeconds(60), null, "Ayşe", "ayse");
        s.runOnce(T0.plusSeconds(120));
        MonitorPausePlan p = plans.findByMonitorTypeAndMonitorId("http", m.getId()).orElseThrow();
        assertThat(p.getLastError()).isEqualTo(MonitorPausePlanService.ERR_PERMISSION);

        org.mockito.Mockito.doThrow(new IllegalStateException("iç ayrıntı: jdbc:postgresql://db"))
                .when(mc).updateHttp(anyLong(), any(), any());
        s.runOnce(T0.plusSeconds(240));
        p = plans.findByMonitorTypeAndMonitorId("http", m.getId()).orElseThrow();
        assertThat(p.getLastError()).isEqualTo(MonitorPausePlanService.ERR_INTERNAL)
                .doesNotContain("IllegalStateException").doesNotContain("jdbc");
    }

    @Test
    @DisplayName("neden kodu kuralı: durum → kod; istemciye yalnız tanınan kod gider (eski serbest metin INTERNAL)")
    void errorCodeRules() {
        assertThat(MonitorPausePlanService.errorCodeOf(401)).isEqualTo("PERMISSION");
        assertThat(MonitorPausePlanService.errorCodeOf(403)).isEqualTo("PERMISSION");
        assertThat(MonitorPausePlanService.errorCodeOf(400)).isEqualTo("VALIDATION");
        assertThat(MonitorPausePlanService.errorCodeOf(422)).isEqualTo("VALIDATION");
        assertThat(MonitorPausePlanService.errorCodeOf(409)).isEqualTo("CONFLICT");
        assertThat(MonitorPausePlanService.errorCodeOf(503)).isEqualTo("UNAVAILABLE");
        assertThat(MonitorPausePlanService.errorCodeOf(429)).isEqualTo("UNAVAILABLE");
        assertThat(MonitorPausePlanService.errorCodeOf(500)).isEqualTo("INTERNAL");
        assertThat(MonitorPausePlanService.errorCodeForClient("CONFLICT")).isEqualTo("CONFLICT");
        assertThat(MonitorPausePlanService.errorCodeForClient("HTTP 500 — NullPointerException")).isEqualTo("INTERNAL");
        assertThat(MonitorPausePlanService.errorCodeForClient(null)).isNull();
        assertThat(MonitorPausePlanService.errorCodeForClient(" ")).isNull();
    }

    @Test
    @DisplayName("yeniden planlama mevcut planın YERİNE geçer (tek satır, deneme sıfır); iptal satırı siler")
    void upsertReplacesAndCancel() {
        HttpMonitor m = monitor(false);
        MonitorPausePlanService s = service();
        s.upsert("http", m.getId(), T0.plusSeconds(60), "a", "Ayşe", "ayse");
        s.upsert("http", m.getId(), T0.plusSeconds(7200), "b", "Mehmet", "mehmet");
        assertThat(plans.findAll()).hasSize(1);
        MonitorPausePlan p = plans.findAll().get(0);
        assertThat(p.getReason()).isEqualTo("b");
        assertThat(p.getPausedBy()).isEqualTo("Mehmet");
        assertThat(p.getResumeAt()).isEqualTo(MonitorPausePlanService.iso(T0.plusSeconds(7200)));
        assertThat(s.cancel("http", m.getId())).isTrue();
        assertThat(s.cancel("http", m.getId())).isFalse();
    }

    @Test
    @DisplayName("readAll: tek findAllById; tür dışı / boş liste boş harita")
    void readAll() {
        HttpMonitor a = monitor(false);
        HttpMonitor b = monitor(true);
        Map<Long, MonitorPausePlanService.Target> t = service().readAll("http", java.util.List.of(a.getId(), b.getId(), 999L));
        assertThat(t).containsOnlyKeys(a.getId(), b.getId());
        assertThat(t.get(a.getId()).active()).isFalse();
        assertThat(t.get(b.getId()).teamId()).isEqualTo(7L);
        assertThat(service().readAll("cert", java.util.List.of(1L))).isEmpty();
        assertThat(MonitorPausePlanService.supported("heartbeat")).isTrue();
        assertThat(MonitorPausePlanService.supported("uptime")).isFalse();
    }


    // ── inceleme 2026-12-03 düzeltmeleri ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("DÜŞÜK-1: o an işlenen (taze RESUMING) planın üzerine yazılmaz; ölü (10 dk) RESUMING yenilenebilir")
    void upsertNeverOverwritesFreshResuming() {
        HttpMonitor m = monitor(false);
        MonitorPausePlanService s = service();
        s.upsert("http", m.getId(), T0.plusSeconds(600), "a", "Ayşe", "ayse");
        MonitorPausePlan p = plans.findByMonitorTypeAndMonitorId("http", m.getId()).orElseThrow();
        jdbc.update(MonitorPausePlanService.SQL_CLAIM, MonitorPausePlanService.iso(T0.minusSeconds(60)), "pod-a",
                p.getId(), "PLANNED", "");
        assertThat(s.resumingNow("http", m.getId())).isTrue();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> s.upsert("http", m.getId(), T0.plusSeconds(7200), "b", "M", "m"))
                .isInstanceOf(MonitorPausePlanService.PlanBusyException.class);
        MonitorPausePlan still = plans.findByMonitorTypeAndMonitorId("http", m.getId()).orElseThrow();
        assertThat(still.getState()).isEqualTo(MonitorPausePlanService.STATE_RESUMING);
        assertThat(still.getReason()).isEqualTo("a");
        // aynı satır 11 dk sonra: sahibi ölmüş sayılır, yenileme kazanır
        MonitorPausePlanService late = service();
        late.clock = () -> T0.plusSeconds(11 * 60);
        assertThat(late.resumingNow("http", m.getId())).isFalse();
        MonitorPausePlan renewed = late.upsert("http", m.getId(), T0.plusSeconds(7200), "b", "M", "m");
        assertThat(renewed.getState()).isEqualTo(MonitorPausePlanService.STATE_PLANNED);
        MonitorPausePlan stored = plans.findByMonitorTypeAndMonitorId("http", m.getId()).orElseThrow();
        assertThat(stored.getState()).isEqualTo(MonitorPausePlanService.STATE_PLANNED);
        assertThat(stored.getReason()).isEqualTo("b");
        assertThat(stored.getClaimedAt()).isNull();
        assertThat(stored.getAttempts()).isZero();
    }

    @Test
    @DisplayName("ORTA-7: saatlik temizlik silinmiş ve yeniden açılmış izlemenin PLANNED / FAILED planını siler; duraklatılmışa dokunmaz")
    void prunesOrphanAndReopenedPlans() {
        HttpMonitor gone = monitor(false);
        HttpMonitor reopened = monitor(false);
        HttpMonitor paused = monitor(false);
        MonitorPausePlanService s = service();
        s.upsert("http", gone.getId(), T0.plusSeconds(86_400), null, "A", "a");
        s.upsert("http", reopened.getId(), T0.plusSeconds(86_400), null, "A", "a");
        s.upsert("http", paused.getId(), T0.plusSeconds(86_400), null, "A", "a");
        jdbc.update("UPDATE monitor_pause_plans SET state = 'FAILED' WHERE monitor_id = ?", gone.getId());
        httpRepo.deleteById(gone.getId());
        reopened.setActive(true);
        httpRepo.save(reopened);
        MonitorPausePlanService.Result r = s.runOnce(T0);
        assertThat(r.pruned()).isEqualTo(2);
        assertThat(plans.findAll()).extracting(MonitorPausePlan::getMonitorId).containsExactly(paused.getId());
        // bir saat dolmadan yeniden temizlik yok
        assertThat(s.runOnce(T0.plusSeconds(60)).pruned()).isZero();
    }

    @Test
    @DisplayName("ORTA-7: liste kuralı — plan kurulduktan sonra elle sürdürülmüş izleme geçersiz planlı sayılır (toplu tek sorgu)")
    void resumedSincePlan() {
        HttpMonitor a = monitor(false);
        HttpMonitor b = monitor(false);
        MonitorPausePlanService s = service();
        s.upsert("http", a.getId(), T0.plusSeconds(3600), null, "A", "a");
        s.upsert("http", b.getId(), T0.plusSeconds(3600), null, "A", "a");
        manualResume(a.getId(), T0.plusSeconds(60));       // plandan SONRA
        manualResume(b.getId(), T0.minusSeconds(60));      // plandan ÖNCE
        assertThat(s.resumedSincePlan("http", plans.findAll())).containsExactly(a.getId());
        assertThat(s.resumedSincePlan("http", java.util.List.of())).isEmpty();
    }

    @Test
    @DisplayName("ORTA-7: izleme herhangi bir yoldan açılınca değişiklik geçmişi kancası planı HEMEN siler")
    void historyHookDropsPlanOnResume() {
        HttpMonitor m = monitor(false);
        service().upsert("http", m.getId(), T0.plusSeconds(3600), null, "A", "a");
        MonitorHistoryService history = new MonitorHistoryService(changeLog, mock(com.sitemonitor.service.ClientIpResolver.class));
        org.springframework.test.util.ReflectionTestUtils.setField(history, "pausePlans", plans);
        // başka bir alan değişikliği planı silmez
        history.record(MonitorHistoryService.HTTP, m.getId(), "x", 7L, MonitorHistoryService.UPDATE,
                Map.of("name", "a"), Map.of("name", "b"), null, null);
        assertThat(plans.findByMonitorTypeAndMonitorId("http", m.getId())).isPresent();
        history.record(MonitorHistoryService.HTTP, m.getId(), "x", 7L, MonitorHistoryService.UPDATE,
                Map.of("active", false), Map.of("active", true), null, null);
        assertThat(plans.findByMonitorTypeAndMonitorId("http", m.getId())).isEmpty();
        assertThat(MonitorPausePlanService.typeOfHistoryKind(MonitorHistoryService.PAGESPEED)).isEqualTo("pagespeed");
        assertThat(MonitorPausePlanService.typeOfHistoryKind(MonitorHistoryService.INVENTORY)).isNull();
    }

    @Test
    @DisplayName("DÜŞÜK-4: ucuz ön kapı — plan yoksa tur yok; vadesi gelen plan ya da saatlik temizlik zamanı varsa tur")
    void cheapGate() {
        MonitorPausePlanService s = service();
        assertThat(s.hasWork(T0)).isFalse();
        HttpMonitor m = monitor(false);
        s.upsert("http", m.getId(), T0.plusSeconds(3600), null, "A", "a");
        assertThat(s.hasWork(T0)).isTrue();                  // ilk temizlik henüz yapılmadı
        s.runOnce(T0);
        assertThat(s.hasWork(T0.plusSeconds(60))).isFalse(); // vade gelmedi, temizlik bir saat sonra
        assertThat(s.hasWork(T0.plusSeconds(3601))).isTrue();
    }

    @Test
    @DisplayName("DÜŞÜK-3: Port / DNS toplu okuma envanter takımlarını TEK sorguyla okur (satır başına sorgu yok)")
    void readAllBatchesInventory() {
        com.sitemonitor.repository.CertificateInventoryRepository inv = mock(com.sitemonitor.repository.CertificateInventoryRepository.class);
        com.sitemonitor.model.CertificateInventory row = new com.sitemonitor.model.CertificateInventory();
        row.setDomain("db.example.com");
        row.setTeamId(42L);
        when(inv.findByDomainIn(any())).thenReturn(java.util.List.of(row));
        MonitorPausePlanService s = service();
        s.portRepo = portRepo;
        s.inventoryRepo = inv;
        com.sitemonitor.model.PortMonitor derived = port("db.example.com", false, 7L);
        com.sitemonitor.model.PortMonitor derived2 = port("db.example.com", false, 7L);
        com.sitemonitor.model.PortMonitor standalone = port("db.example.com", true, 9L);
        Map<Long, MonitorPausePlanService.Target> t = s.readAll("port",
                java.util.List.of(derived.getId(), derived2.getId(), standalone.getId()));
        assertThat(t.get(derived.getId()).teamId()).isEqualTo(42L);
        assertThat(t.get(derived2.getId()).teamId()).isEqualTo(42L);
        assertThat(t.get(standalone.getId()).teamId()).isEqualTo(9L);
        verify(inv, times(1)).findByDomainIn(any());
        verify(inv, never()).findByDomain(any());
    }

    private com.sitemonitor.model.PortMonitor port(String host, boolean standalone, Long team) {
        com.sitemonitor.model.PortMonitor p = new com.sitemonitor.model.PortMonitor();
        p.setName("DB " + host + " " + System.nanoTime());
        p.setHost(host);
        p.setPort(5432);
        p.setActive(false);
        p.setStandalone(standalone);
        p.setTeamId(team);
        return portRepo.save(p);
    }
}
