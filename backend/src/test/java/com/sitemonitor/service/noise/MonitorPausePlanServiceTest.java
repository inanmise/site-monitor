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
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;

    private static final Instant T0 = Instant.parse("2026-12-03T08:00:00Z");
    private final MonitoringController mc = mock(MonitoringController.class);
    private final AtomicInteger resumes = new AtomicInteger();
    private int status = 200;

    @BeforeEach
    void setUp() {
        plans.deleteAll();
        changeLog.deleteAll();
        httpRepo.deleteAll();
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
        assertThat(p.getLastError()).contains("HTTP 500");
        for (int i = 2; i <= MonitorPausePlanService.MAX_ATTEMPTS; i++) s.runOnce(T0.plusSeconds(120L + i));
        p = plans.findByMonitorTypeAndMonitorId("http", m.getId()).orElseThrow();
        assertThat(p.getState()).isEqualTo(MonitorPausePlanService.STATE_FAILED);
        s.runOnce(T0.plusSeconds(10_000));
        verify(mc, times(MonitorPausePlanService.MAX_ATTEMPTS)).updateHttp(anyLong(), any(), any());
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
}
