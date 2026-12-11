package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.PingMonitor;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.PingMonitorRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Perms;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.A;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.MON_0900;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.TEAM;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.THU_0930;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Nöbet rutini sorun yönetimi (2026-12-11, paket B) — GERÇEK SQL (H2, PostgreSQL kipi): çözüm süresi bildirimi bir kez,
 * iki katında yöneticiye, iki pod tek gönderim, ayar kapalı → hiçbir şey, bakım susturması → sahiplenme yok, yeniden açılış
 * süreyi baştan başlatır; tekrarlayan sorun eşiği; izleme / alarm bağı görünürlüğü (görmeyene ad / kimlik yok).
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineProblemMgmtH2Test {

    static final LocalDate THU = LocalDate.parse("2026-11-26");

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;
    @Autowired NotificationLogRepository logs;
    @Autowired AlertEventRepository alerts;
    @Autowired PingMonitorRepository pings;
    @Autowired com.sitemonitor.repository.PortMonitorRepository ports;

    OnCallRoutineTestRig rig;
    final EmailNotificationService email = mock(EmailNotificationService.class);
    final UserPushService push = mock(UserPushService.class);
    final SystemMaintenanceService maintenance = mock(SystemMaintenanceService.class);

    @BeforeEach
    void setUp() {
        rig = new OnCallRoutineTestRig(jdbc, txm);
        clean();
        when(email.getEmailFrom()).thenReturn("noreply@example.com");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), eq(false), any())).thenReturn("SENT");
        when(push.messageCharLimit()).thenReturn(200);
        when(push.enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(Map.of("queued", 1));
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    void clean() {
        rig.clean();
        List<NotificationLog> ours = new ArrayList<>();
        for (NotificationLog l : logs.findAll()) {
            if (OnCallRoutineCodes.TRIGGER_SLA.equals(l.getTrigger())) ours.add(l);
        }
        logs.deleteAll(ours);
        alerts.deleteAll();
        pings.deleteAll();
    }

    OnCallRoutineProblemSla sla(Instant now) {
        OnCallRoutineProblemSla s = new OnCallRoutineProblemSla(rig.store, rig.svc, rig.teams, rig.users, logs);
        s.email = email;
        s.push = push;
        s.systemMaintenance = maintenance;
        s.clock = Clock.fixed(now, ZoneOffset.UTC);
        return s;
    }

    /** Şablon + (isteğe bağlı) takım ayarı kaydı; saat Perşembe 09:30'a döner. */
    void setup(Map<String, Object> problemsPatch) {
        rig.at(MON_0900);
        rig.saveTemplate(OnCallRoutineTestRig.template());
        if (problemsPatch != null) {
            OnCallRoutineStore.TeamRow row = rig.store.team(TEAM);
            rig.svc.saveSettings(TEAM, row.settingsVersion(), Map.of("problems", problemsPatch), A);
        }
        rig.at(THU_0930);
    }

    static Map<String, Object> slaOn() {
        return Map.of("sla", Map.of("enabled", true));
    }

    ProblemRow problem(String taskId, String severity, String note) {
        String kind = taskId == null ? null : "DAY";
        String period = taskId == null ? null : "2026-11-26";
        return rig.svc.createProblem(rig.ctx(), THU, taskId, kind, period, severity, note, false, A).problem();
    }

    void assign(ProblemRow pr, long userId, String name) {
        jdbc.update("UPDATE oncall_routine_problems SET assignee_id = ?, assignee_name = ? WHERE id = ?", userId, name, pr.id());
    }

    int notices(String kind) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_notices WHERE team_id = ? AND kind = ?", Integer.class,
                TEAM, kind);
        return n == null ? 0 : n;
    }

    String noticeStatus(String kind) {
        return jdbc.queryForObject("SELECT status FROM oncall_routine_notices WHERE team_id = ? AND kind = ?", String.class, TEAM, kind);
    }

    List<NotificationLog> slaLogs() {
        return logs.findAll().stream().filter(l -> OnCallRoutineCodes.TRIGGER_SLA.equals(l.getTrigger())).toList();
    }

    @Test
    @DisplayName("ayar kapalı (varsayılan): süre çoktan geçse de hiçbir okuma / bildirim / satır yok")
    void offMeansNothing() {
        setup(null);
        ProblemRow pr = problem("d1", "HIGH", "Kuyruk birikti");
        assign(pr, 10L, "Kişi A");
        Instant later = THU_0930.plus(Duration.ofHours(9));
        assertThat(sla(later).run(List.of(rig.ctx()), later, () -> false)).isZero();
        assertThat(notices(OnCallRoutineCodes.NOTICE_SLA)).isZero();
        assertThat(slaLogs()).isEmpty();
        verify(push, never()).enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString());
        // kart alanı da yok
        List<Map<String, Object>> w = rig.svc.problemsWire(rig.ctx(), Perms.readOnly(10L), List.of(rig.svc.problemOrThrow(pr.id())), THU);
        assertThat(w.get(0)).doesNotContainKeys("sla", "recurring", "link");
    }

    @Test
    @DisplayName("süre doldu → atanana tek push; ikinci tur yeniden göndermez; kartta sla=overdue")
    void overdueOnce() {
        setup(slaOn());
        ProblemRow pr = problem("d1", "HIGH", "Kuyruk birikti");
        assign(pr, 10L, "Kişi A");
        Instant t = THU_0930.plus(Duration.ofHours(5));   // yüksek = 4 sa
        assertThat(sla(t).run(List.of(rig.ctx()), t, () -> false)).isEqualTo(1);
        assertThat(sla(t.plusSeconds(60)).run(List.of(rig.ctx()), t.plusSeconds(60), () -> false)).isZero();
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<UserPushService.DirectRecipient>> who = ArgumentCaptor.captor();
        verify(push, times(1)).enqueueDirectLocalized(who.capture(), eq(TEAM), eq(OnCallRoutineCodes.TRIGGER_SLA), eq("HIGH"),
                anyString(), anyString(), any(), key.capture());
        assertThat(who.getValue()).hasSize(1);
        assertThat(who.getValue().get(0).username()).isEqualTo("N10");
        assertThat(key.getValue()).startsWith("or-sla:" + pr.id() + "@").endsWith(":1");
        assertThat(noticeStatus(OnCallRoutineCodes.NOTICE_SLA)).isEqualTo(OnCallRoutineCodes.N_SENT);
        assertThat(notices(OnCallRoutineCodes.NOTICE_SLA_MANAGER)).isZero();
        assertThat(slaLogs()).hasSize(1);
        rig.at(t);
        Map<String, Object> w = rig.svc.problemsWire(rig.ctx(), Perms.readOnly(10L), List.of(rig.svc.problemOrThrow(pr.id())), THU)
                .get(0);
        @SuppressWarnings("unchecked") Map<String, Object> s = (Map<String, Object>) w.get("sla");
        assertThat(s).containsEntry("state", OnCallRoutineProblemRules.SLA_OVERDUE).containsEntry("hours", 4);
    }

    @Test
    @DisplayName("iki katı doldu → yöneticiye (manager_id) e-posta + push; sorumluya push ayrı ve her biri bir kez")
    void escalatedToManagerOnce() {
        setup(slaOn());
        rig.person(20L, "N20", "Yönetici Y", true, false);
        Team team = rig.teamRows.get(TEAM);
        team.setManagerId(20L);
        team.setLeaderId(11L);
        ProblemRow pr = problem("d1", "HIGH", "Kuyruk birikti");
        assign(pr, 10L, "Kişi A");
        Instant t = THU_0930.plus(Duration.ofHours(9));   // 2 × 4 sa geçti
        assertThat(sla(t).run(List.of(rig.ctx()), t, () -> false)).isEqualTo(2);
        sla(t.plusSeconds(60)).run(List.of(rig.ctx()), t.plusSeconds(60), () -> false);
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(email, times(1)).sendHtml(to.capture(), any(), anyString(), anyString(), any(), any(), eq(false), any());
        assertThat(to.getValue()).containsExactly("n20@example.com");
        verify(push, times(2)).enqueueDirectLocalized(anyList(), eq(TEAM), anyString(), anyString(), anyString(), anyString(), any(),
                anyString());
        assertThat(notices(OnCallRoutineCodes.NOTICE_SLA)).isEqualTo(1);
        assertThat(notices(OnCallRoutineCodes.NOTICE_SLA_MANAGER)).isEqualTo(1);
        assertThat(noticeStatus(OnCallRoutineCodes.NOTICE_SLA_MANAGER)).isEqualTo(OnCallRoutineCodes.N_SENT);
    }

    @Test
    @DisplayName("yönetici yoksa takım lideri; ikisi de yoksa tek SKIPPED satırı + tek iz")
    void managerFallbackAndNoManager() {
        setup(slaOn());
        ProblemRow pr = problem("d1", "LOW", "Not");
        assign(pr, 10L, "Kişi A");
        Instant t = THU_0930.plus(Duration.ofHours(150));   // düşük = 72 sa, 2× = 144
        sla(t).run(List.of(rig.ctx()), t, () -> false);
        sla(t).run(List.of(rig.ctx()), t, () -> false);
        assertThat(noticeStatus(OnCallRoutineCodes.NOTICE_SLA_MANAGER)).isEqualTo(OnCallRoutineCodes.N_SKIPPED);
        assertThat(slaLogs().stream().filter(l -> OnCallRoutineProblemSla.SKIP_NO_MANAGER.equals(l.getEmailStatus()))).hasSize(1);
        verify(email, never()).sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), eq(false), any());

        // ikinci sorun: lider yedeği
        clearInvocations(email);
        rig.teamRows.get(TEAM).setLeaderId(11L);
        rig.at(THU_0930);
        ProblemRow pr2 = problem("d2", "LOW", "İkinci");
        assign(pr2, 10L, "Kişi A");
        sla(t).run(List.of(rig.ctx()), t, () -> false);
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(email, times(1)).sendHtml(to.capture(), any(), anyString(), anyString(), any(), any(), eq(false), any());
        assertThat(to.getValue()).containsExactly("n11@example.com");
    }

    @Test
    @DisplayName("sorumlu yok (atanan yok, nöbetçi yok) → SKIPPED NO_RESPONSIBLE bir kez; pasif atanan → RECIPIENT_INACTIVE")
    void noResponsibleAndInactive() {
        setup(slaOn());
        problem("d1", "HIGH", "Sahipsiz");
        Instant t = THU_0930.plus(Duration.ofHours(5));
        sla(t).run(List.of(rig.ctx()), t, () -> false);
        sla(t).run(List.of(rig.ctx()), t, () -> false);
        assertThat(jdbc.queryForObject("SELECT reason FROM oncall_routine_notices WHERE team_id = ? AND kind = ?", String.class,
                TEAM, OnCallRoutineCodes.NOTICE_SLA)).isEqualTo("NO_RESPONSIBLE");
        assertThat(slaLogs()).hasSize(1);

        rig.person(30L, "N30", "Pasif P", false, true);
        rig.at(THU_0930);
        ProblemRow pr2 = problem("d2", "HIGH", "Pasife atanmış");
        assign(pr2, 30L, "Pasif P");
        sla(t).run(List.of(rig.ctx()), t, () -> false);
        // inceleme 2026-12-11 B3: pasif atanan → günün sorumlusuna düşülür; sorumlu da yok → NO_RESPONSIBLE + açıklayıcı iz
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_notices WHERE team_id = ? AND reason = 'NO_RESPONSIBLE'",
                Integer.class, TEAM)).isEqualTo(2);
        assertThat(slaLogs().stream().filter(l -> OnCallRoutineProblemSla.SKIP_ASSIGNEE_GONE.equals(l.getEmailStatus()))).hasSize(1);
        verify(push, never()).enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString());
    }

    @Test
    @DisplayName("iki pod aynı anda → tek sahiplenme, tek push")
    void twoPodsOnePush() throws Exception {
        setup(slaOn());
        ProblemRow pr = problem("d1", "MEDIUM", "Orta");
        assign(pr, 10L, "Kişi A");
        Instant t = THU_0930.plus(Duration.ofHours(25));   // orta = 24 sa
        TeamCtx c = rig.ctx();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier go = new CyclicBarrier(2);
            List<Future<Integer>> fs = new ArrayList<>();
            for (OnCallRoutineProblemSla pod : List.of(sla(t), sla(t))) {
                fs.add(pool.submit(() -> {
                    go.await(10, TimeUnit.SECONDS);
                    return pod.run(List.of(c), t, () -> false);
                }));
            }
            int total = 0;
            for (Future<Integer> f : fs) total += f.get(30, TimeUnit.SECONDS);
            assertThat(total).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        verify(push, times(1)).enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString());
        assertThat(notices(OnCallRoutineCodes.NOTICE_SLA)).isEqualTo(1);
    }

    @Test
    @DisplayName("sistem bakımı susturması → sahiplenme yok; susturma bitince pencere içindeyse gönderilir")
    void mutedThenSent() {
        setup(slaOn());
        ProblemRow pr = problem("d1", "HIGH", "Kuyruk");
        assign(pr, 10L, "Kişi A");
        Instant t = THU_0930.plus(Duration.ofHours(5));
        when(maintenance.notificationsMuted()).thenReturn(true);
        assertThat(sla(t).run(List.of(rig.ctx()), t, () -> false)).isZero();
        assertThat(notices(OnCallRoutineCodes.NOTICE_SLA)).isZero();
        when(maintenance.notificationsMuted()).thenReturn(false);
        assertThat(sla(t.plusSeconds(600)).run(List.of(rig.ctx()), t.plusSeconds(600), () -> false)).isEqualTo(1);
    }

    @Test
    @DisplayName("eşik 24 saatten fazla geçmişse bildirilmez (ayar geç açılınca toplu push yok)")
    void staleBreachIsNotNotified() {
        setup(slaOn());
        ProblemRow pr = problem("d1", "HIGH", "Eski");
        assign(pr, 10L, "Kişi A");
        rig.teamRows.get(TEAM).setManagerId(11L);
        Instant t = THU_0930.plus(Duration.ofHours(40));   // 4 + 24 ve 8 + 24 geçti
        assertThat(sla(t).run(List.of(rig.ctx()), t, () -> false)).isZero();
        assertThat(notices(OnCallRoutineCodes.NOTICE_SLA)).isZero();
        assertThat(notices(OnCallRoutineCodes.NOTICE_SLA_MANAGER)).isZero();
    }

    @Test
    @DisplayName("yeniden açılış süreyi açılış anından başlatır; yeni süre ayrı anahtardır (yeniden bildirilir)")
    void reopenRestartsTheClock() {
        setup(slaOn());
        ProblemRow pr = problem("d1", "HIGH", "Kuyruk");
        assign(pr, 10L, "Kişi A");
        Instant t = THU_0930.plus(Duration.ofHours(5));
        sla(t).run(List.of(rig.ctx()), t, () -> false);
        Perms p = new Perms(true, false, false, true, 10L, (a, b) -> false);
        rig.at(THU_0930.plus(Duration.ofHours(6)));
        ProblemRow cur = rig.svc.problemOrThrow(pr.id());
        ProblemRow resolved = rig.svc.updateProblem(cur, cur.version(), Map.of("status", "RESOLVED", "resolution_note", "Düzeldi"),
                A, rig.ctx(), p);
        Instant reopenAt = THU_0930.plus(Duration.ofHours(7));
        rig.at(reopenAt);
        ProblemRow reopened = rig.svc.updateProblem(resolved, resolved.version(), Map.of("status", "OPEN"), A, rig.ctx(), p);
        OnCallRoutineProblemRules.SlaInfo s = OnCallRoutineProblemRules.sla(rig.ctx().settings().problems().sla(), reopened,
                reopenAt.plusSeconds(60));
        assertThat(s.openedAt()).isEqualTo(reopenAt);
        assertThat(s.state()).isEqualTo(OnCallRoutineProblemRules.SLA_OK);
        Instant t2 = reopenAt.plus(Duration.ofHours(5));
        assertThat(sla(t2).run(List.of(rig.ctx()), t2, () -> false)).isEqualTo(1);
        assertThat(notices(OnCallRoutineCodes.NOTICE_SLA)).isEqualTo(2);
    }

    @Test
    @DisplayName("tekrarlayan: aynı görevde eşik kadar sorun → işaret; altında yok; görevsiz sorunda hiç yok; kapalıyken yok")
    void recurringThreshold() {
        setup(Map.of("recurring", Map.of("enabled", true, "count", 3, "days", 30)));
        ProblemRow a = problem("d1", "LOW", "Bir");
        problem("d1", "LOW", "İki");
        ProblemRow other = problem("d2", "LOW", "Başka görev");
        ProblemRow free = problem(null, "LOW", "Görevsiz");
        Perms p = Perms.readOnly(10L);
        List<Map<String, Object>> w = rig.svc.problemsWire(rig.ctx(), p, List.of(rig.svc.problemOrThrow(a.id())), THU);
        assertThat(w.get(0)).doesNotContainKey("recurring");
        problem("d1", "LOW", "Üç");
        w = rig.svc.problemsWire(rig.ctx(), p, List.of(rig.svc.problemOrThrow(a.id()), rig.svc.problemOrThrow(other.id()),
                rig.svc.problemOrThrow(free.id())), THU);
        @SuppressWarnings("unchecked") Map<String, Object> r = (Map<String, Object>) w.get(0).get("recurring");
        assertThat(r).containsEntry("count", 3).containsEntry("days", 30).containsEntry("threshold", 3);
        assertThat(w.get(1)).doesNotContainKey("recurring");
        assertThat(w.get(2)).doesNotContainKey("recurring");
    }

    @Test
    @DisplayName("bağ: görünen izleme ad + kimlik; görünmeyen → yalnız hidden (ad / kimlik yok); silinmiş → missing; alarm aynı kural")
    void linkVisibility() {
        setup(null);
        rig.svc.problemLinks = new OnCallRoutineProblemLinks(jdbc);
        PingMonitor m = new PingMonitor();
        m.setName("Ödeme ağ geçidi");
        m.setHost("gw.example.com");
        m.setTeamId(TEAM);
        m = pings.save(m);
        AlertEvent ev = new AlertEvent();
        ev.setDomain("api.example.com");
        ev.setAlertType("HTTP_DOWN");
        ev.setAlertLevel("CRITICAL");
        ev.setTeamId(99L);
        ev.setResolved(false);
        ev.setCreatedAt("2026-11-26T05:00:00");
        ev = alerts.save(ev);

        ProblemRow p1 = problem("d1", "HIGH", "İzleme bağlı");
        ProblemRow p2 = problem("d2", "HIGH", "Alarm bağlı");
        Perms writer = new Perms(true, false, false, true, 10L, (a, b) -> false, seeing(Set.of(TEAM)));
        ProblemRow l1 = rig.svc.linkTarget(rig.svc.problemOrThrow(p1.id()), p1.version(), OnCallRoutineCodes.LINK_MONITOR, "PING",
                m.getId(), A, rig.ctx(), writer);
        ProblemRow l2 = rig.svc.linkTarget(rig.svc.problemOrThrow(p2.id()), p2.version(), OnCallRoutineCodes.LINK_ALERT, null,
                ev.getId(), A, rig.ctx(), writer);
        assertThat(l1.linkRefId()).isEqualTo(m.getId());
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_PROBLEM_LINK)).isEqualTo(2);

        List<ProblemRow> list = List.of(rig.svc.problemOrThrow(l1.id()), rig.svc.problemOrThrow(l2.id()));
        Map<String, Object> monSeen = rig.svc.problemsWire(rig.ctx(), writer, list, THU).get(0);
        @SuppressWarnings("unchecked") Map<String, Object> link = (Map<String, Object>) monSeen.get("link");
        assertThat(link).containsEntry("kind", "MONITOR").containsEntry("type", "ping").containsEntry("id", m.getId())
                .containsEntry("name", "Ödeme ağ geçidi");

        // alarm başka takımın → bu okuyan görmez
        @SuppressWarnings("unchecked") Map<String, Object> alertHidden = (Map<String, Object>)
                rig.svc.problemsWire(rig.ctx(), writer, list, THU).get(1).get("link");
        assertThat(alertHidden).containsEntry("hidden", true).doesNotContainKeys("id", "name", "alert_type");

        // hiçbir şey görmeyen
        Perms blind = new Perms(false, false, false, false, 99L, (a, b) -> false, OnCallRoutineProblemLinks.Viewer.NONE);
        @SuppressWarnings("unchecked") Map<String, Object> monHidden = (Map<String, Object>)
                rig.svc.problemsWire(rig.ctx(), blind, list, THU).get(0).get("link");
        assertThat(monHidden).containsEntry("hidden", true).doesNotContainKeys("id", "name", "target");

        // olay geçmişi kaydın adını / kimliğini taşımaz
        String detail = jdbc.queryForObject("SELECT detail_json FROM oncall_routine_events WHERE team_id = ? AND kind = ? ORDER BY id "
                + "FETCH FIRST 1 ROWS ONLY", String.class, TEAM, OnCallRoutineCodes.EV_PROBLEM_LINK);
        assertThat(detail).doesNotContain("Ödeme ağ geçidi").doesNotContain(String.valueOf(m.getId()));

        // silinmiş izleme
        pings.deleteAll();
        @SuppressWarnings("unchecked") Map<String, Object> missing = (Map<String, Object>)
                rig.svc.problemsWire(rig.ctx(), writer, list, THU).get(0).get("link");
        assertThat(missing).containsEntry("missing", true).doesNotContainKey("name");

        // bağı kaldır
        ProblemRow cur = rig.svc.problemOrThrow(l1.id());
        ProblemRow cleared = rig.svc.linkTarget(cur, cur.version(), null, null, null, A, rig.ctx(), writer);
        assertThat(cleared.linkKind()).isNull();
        assertThat(rig.svc.problemsWire(rig.ctx(), writer, List.of(cleared), THU).get(0)).doesNotContainKey("link");
    }

    @Test
    @DisplayName("bağ eşzamanlılığı: eski sürümle yazma CONCURRENT_MODIFICATION")
    void linkVersionConflict() {
        setup(null);
        rig.svc.problemLinks = new OnCallRoutineProblemLinks(jdbc);
        ProblemRow p1 = problem("d1", "HIGH", "Bağ");
        Perms writer = new Perms(true, false, false, true, 10L, (a, b) -> false, seeing(Set.of(TEAM)));
        AlertEvent ev = new AlertEvent();
        ev.setDomain("a.example.com");
        ev.setAlertType("HTTP_DOWN");
        ev.setAlertLevel("HIGH");
        ev.setTeamId(TEAM);
        ev.setCreatedAt("2026-11-26T05:00:00");
        Long evId = alerts.save(ev).getId();
        rig.svc.linkTarget(p1, p1.version(), OnCallRoutineCodes.LINK_ALERT, null, evId, A, rig.ctx(), writer);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> rig.svc.linkTarget(rig.svc.problemOrThrow(p1.id()), p1.version(),
                null, null, null, A, rig.ctx(), writer)).isInstanceOf(RuntimeException.class);
    }

    // ── İnceleme 2026-12-11 (paket B) ─────────────────────────────────────────────────────

    @Test
    @DisplayName("inceleme B1: 1000 eski açık sorun taramayı doldurmaz — yeni YÜKSEK sorunun süre aşımı bildirilir")
    void oldOpenProblemsDoNotStarveTheScan() {
        setup(slaOn());
        String old = OnCallRoutineStore.ts(THU_0930.minus(Duration.ofDays(60)));
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < OnCallRoutineProblemSla.SCAN_MAX; i++) {
            rows.add(new Object[] {TEAM, "2026-09-27", "d1", "LOW", "Eski " + i, old});
        }
        jdbc.batchUpdate("INSERT INTO oncall_routine_problems (team_id, routine_day, task_id, severity, status, note, created_at, "
                + "version) VALUES (?, ?, ?, ?, 'OPEN', ?, ?, 0)", rows);
        ProblemRow fresh = problem("d1", "HIGH", "Yeni");
        assign(fresh, 10L, "Kişi A");
        Instant t = THU_0930.plus(Duration.ofHours(5));
        assertThat(sla(t).run(List.of(rig.ctx()), t, () -> false)).isEqualTo(1);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(push, times(1)).enqueueDirectLocalized(anyList(), eq(TEAM), anyString(), anyString(), anyString(), anyString(), any(),
                key.capture());
        assertThat(key.getValue()).startsWith("or-sla:" + fresh.id() + "@");
        // tarama alt sınırı = şimdi − (2 × en büyük saat + pencere + 1 sa)
        OnCallRoutineSettings.Sla rule = rig.ctx().settings().problems().sla();
        int max = Math.max(rule.highHours(), Math.max(rule.mediumHours(), rule.lowHours()));
        assertThat(OnCallRoutineProblemSla.scanSince(rule, t)).isEqualTo(t.minus(Duration.ofHours(2L * max
                + OnCallRoutineCodes.SLA_NOTICE_WINDOW_HOURS + 1)));
    }

    @Test
    @DisplayName("inceleme B3: pasif ya da takımdan ayrılmış atanan → push günün sorumlusuna (devralan nöbetçi)")
    void goneAssigneeFallsBackToResponsible() {
        setup(slaOn());
        rig.person(21L, "N21", "Zeynep Kaya", true, true);
        rig.person(30L, "N30", "Pasif P", false, true);
        rig.person(31L, "N31", "Ayrılan A", true, false);
        rig.svc.assign(rig.ctx(), "DAY", "2026-11-26", THU, 21L, "Zeynep Kaya", null, A);
        ProblemRow p1 = problem("d1", "HIGH", "Pasife atanmış");
        assign(p1, 30L, "Pasif P");
        ProblemRow p2 = problem("d2", "HIGH", "Ayrılana atanmış");
        assign(p2, 31L, "Ayrılan A");
        Instant t = THU_0930.plus(Duration.ofHours(5));
        assertThat(sla(t).run(List.of(rig.ctx()), t, () -> false)).isEqualTo(2);
        ArgumentCaptor<List<UserPushService.DirectRecipient>> who = ArgumentCaptor.captor();
        verify(push, times(2)).enqueueDirectLocalized(who.capture(), eq(TEAM), anyString(), anyString(), anyString(), anyString(),
                any(), anyString());
        assertThat(who.getAllValues()).allSatisfy(l -> assertThat(l.get(0).username()).isEqualTo("N21"));
    }

    @Test
    @DisplayName("inceleme B3 + B9: pasif yönetici → lidere e-posta; cümle 'lideri olduğunuz' ve 'sorumluya bildirildi'")
    void passiveManagerFallsBackToLeader() {
        setup(slaOn());
        rig.person(20L, "N20", "Yönetici Y", false, true);
        Team team = rig.teamRows.get(TEAM);
        team.setManagerId(20L);
        team.setLeaderId(11L);
        ProblemRow pr = problem("d1", "HIGH", "Kuyruk birikti");
        assign(pr, 10L, "Kişi A");
        Instant t = THU_0930.plus(Duration.ofHours(9));
        assertThat(sla(t).run(List.of(rig.ctx()), t, () -> false)).isEqualTo(2);
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(email, times(1)).sendHtml(to.capture(), any(), anyString(), anyString(), text.capture(), any(), eq(false), any());
        assertThat(to.getValue()).containsExactly("n11@example.com");
        assertThat(text.getValue()).contains("lideri olduğunuz").contains("sorumluya bildirildi").doesNotContain("yöneticisi olduğunuz");
    }

    @Test
    @DisplayName("inceleme B9: sorumluya bildirim gitmediyse yönetici e-postası 'bildirildi' demez")
    void managerMailSaysWhenResponsibleWasNotNotified() {
        setup(slaOn());
        rig.person(20L, "N20", "Yönetici Y", true, false);
        rig.teamRows.get(TEAM).setManagerId(20L);
        problem("d1", "HIGH", "Sahipsiz");   // atanan yok, nöbetçi yok → SLA SKIPPED
        Instant t = THU_0930.plus(Duration.ofHours(9));
        sla(t).run(List.of(rig.ctx()), t, () -> false);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(email, times(1)).sendHtml(any(String[].class), any(), anyString(), anyString(), text.capture(), any(), eq(false), any());
        assertThat(text.getValue()).contains("sorumluya bildirim gidemedi").doesNotContain("sorumluya bildirildi")
                .contains("yöneticisi olduğunuz");
    }

    @Test
    @DisplayName("inceleme B6: push hatası e-posta başarısızlığı sayılmaz (e-posta sütunu SKIPPED, push sonucu mesajda)")
    void pushFailureIsNotAFailedMail() {
        setup(slaOn());
        ProblemRow pr = problem("d1", "HIGH", "Kuyruk");
        assign(pr, 10L, "Kişi A");
        when(push.enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString()))
                .thenThrow(new IllegalStateException("kuyruk"));
        Instant t = THU_0930.plus(Duration.ofHours(5));
        sla(t).run(List.of(rig.ctx()), t, () -> false);
        assertThat(slaLogs()).hasSize(1);
        NotificationLog l = slaLogs().get(0);
        assertThat(l.getEmailStatus()).startsWith("SKIPPED");
        assertThat(l.getMessage()).startsWith("Push: FAILED");
        assertThat(logs.findFailedSince("2000-01-01T00:00:00")).noneMatch(x -> OnCallRoutineCodes.TRIGGER_SLA.equals(x.getTrigger()));
        assertThat(noticeStatus(OnCallRoutineCodes.NOTICE_SLA)).isEqualTo(OnCallRoutineCodes.N_FAILED);
    }

    @Test
    @DisplayName("inceleme B5: yarıda kalan SLA_MGR satırı UNKNOWN + ONCALL_ROUTINE_SLA tetikli TEK iz; iz varsa ikincisi yok")
    void staleManagerNoticeLeavesOneTrace() {
        setup(slaOn());
        ProblemRow pr = problem("d1", "HIGH", "Kuyruk");
        String ref = pr.id() + "@" + OnCallRoutineStore.ts(THU_0930);
        Instant t = THU_0930.plus(Duration.ofHours(9));
        rig.store.claim(TEAM, OnCallRoutineCodes.NOTICE_SLA_MANAGER, ref, OnCallRoutineCodes.N_SENDING, null, 11L,
                OnCallRoutineStore.ts(t), "pod-x");
        Instant later = t.plus(Duration.ofMinutes(16));
        OnCallRoutineNotifier n = new OnCallRoutineNotifier(rig.store, rig.svc, rig.teams, rig.users, logs);
        n.email = email;
        n.clock = Clock.fixed(later, ZoneOffset.UTC);
        assertThat(n.sweepStale(later)).isEqualTo(1);
        assertThat(noticeStatus(OnCallRoutineCodes.NOTICE_SLA_MANAGER)).isEqualTo(OnCallRoutineCodes.N_UNKNOWN);
        assertThat(slaLogs()).hasSize(1);
        assertThat(slaLogs().get(0).getEmailStatus()).isEqualTo(OnCallRoutineNotifier.FAILED_UNKNOWN);
        assertThat(slaLogs().get(0).getSubject()).contains("Kuyruklar");

        // gönderim izi zaten varsa (pod iz yazıp durdu) ikinci "sonuç bilinmiyor" satırı yok
        clean();
        setup(slaOn());
        ProblemRow pr2 = problem("d1", "HIGH", "Kuyruk");
        String ref2 = pr2.id() + "@" + OnCallRoutineStore.ts(THU_0930);
        rig.store.claim(TEAM, OnCallRoutineCodes.NOTICE_SLA_MANAGER, ref2, OnCallRoutineCodes.N_SENDING, null, 11L,
                OnCallRoutineStore.ts(t), "pod-x");
        OnCallRoutineProblemSla s = sla(t.plusSeconds(10));
        s.saveLog("Kişi B", List.of("n11@example.com"), com.sitemonitor.service.mail.OnCallRoutineSlaMail.managerSubject(
                new com.sitemonitor.service.mail.OnCallRoutineSlaMail.Info(rig.ctx().teamName(), TEAM, pr2.id(), "HIGH",
                        pr2.taskTitle(), null, null, 4, t, null, ""), false), "SENT · push 1", null);
        assertThat(n.sweepStale(later)).isEqualTo(1);
        assertThat(slaLogs()).hasSize(1);
    }

    @Test
    @DisplayName("inceleme B10: tekrarlayan işareti yalnız AÇIK soruna konur — çözülmüş sorunda 'olay kaydı açın' önerisi yok")
    void recurringOnlyOnOpenProblems() {
        setup(Map.of("recurring", Map.of("enabled", true, "count", 3, "days", 30)));
        ProblemRow a = problem("d1", "LOW", "Bir");
        ProblemRow b = problem("d1", "LOW", "İki");
        problem("d1", "LOW", "Üç");
        jdbc.update("UPDATE oncall_routine_problems SET status = 'RESOLVED' WHERE id = ?", a.id());
        List<Map<String, Object>> w = rig.svc.problemsWire(rig.ctx(), Perms.readOnly(10L),
                List.of(rig.svc.problemOrThrow(a.id()), rig.svc.problemOrThrow(b.id())), THU);
        assertThat(w.get(0)).as("çözülmüş").doesNotContainKey("recurring");
        assertThat(w.get(1)).as("açık").containsKey("recurring");
    }

    PingMonitor savePing(String name, String host, Long team) {
        PingMonitor m = new PingMonitor();
        m.setName(name);
        m.setHost(host);
        m.setTeamId(team);
        return pings.save(m);
    }

    @Test
    @DisplayName("inceleme B2: izleme tablosu okunamayınca bağ 'unavailable' — 'missing' (silinmiş) DEĞİL")
    void linkUnavailableWhenTypeReadFails() {
        setup(null);
        rig.svc.problemLinks = new OnCallRoutineProblemLinks(jdbc);
        PingMonitor m = savePing("Ağ geçidi", "gw.example.com", TEAM);
        ProblemRow p1 = problem("d1", "HIGH", "Bağ");
        Perms writer = new Perms(true, false, false, true, 10L, (a, b) -> false, seeing(Set.of(TEAM)));
        rig.svc.linkTarget(p1, p1.version(), OnCallRoutineCodes.LINK_MONITOR, "PING", m.getId(), A, rig.ctx(), writer);
        JdbcTemplate failing = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public void query(String sql, org.springframework.jdbc.core.RowCallbackHandler rch, Object... args) {
                if (sql.contains("FROM ping_monitors")) throw new org.springframework.dao.QueryTimeoutException("zaman aşımı");
                super.query(sql, rch, args);
            }
        };
        rig.svc.problemLinks = new OnCallRoutineProblemLinks(failing);
        @SuppressWarnings("unchecked") Map<String, Object> link = (Map<String, Object>)
                rig.svc.problemsWire(rig.ctx(), writer, List.of(rig.svc.problemOrThrow(p1.id())), THU).get(0).get("link");
        assertThat(link).containsEntry("unavailable", true).doesNotContainKeys("missing", "hidden", "name");
    }

    @Test
    @DisplayName("inceleme B7: görünmeyen kayıt tür ve silinme bilgisi sızdırmaz; 'silinmiş' yalnız o türü okuma izni olana")
    void hiddenLinkLeaksNoTypeOrDeletion() {
        setup(null);
        rig.svc.problemLinks = new OnCallRoutineProblemLinks(jdbc);
        PingMonitor m = savePing("Ağ geçidi", "gw.example.com", TEAM);
        ProblemRow p1 = problem("d1", "HIGH", "Bağ");
        Perms writer = new Perms(true, false, false, true, 10L, (a, b) -> false, seeing(Set.of(TEAM)));
        rig.svc.linkTarget(p1, p1.version(), OnCallRoutineCodes.LINK_MONITOR, "PING", m.getId(), A, rig.ctx(), writer);
        OnCallRoutineProblemLinks.Viewer otherTeam = seeing(Set.of(99L));
        OnCallRoutineProblemLinks.Viewer noPermission = new OnCallRoutineProblemLinks.Viewer() {
            @Override public boolean monitor(Long t, Long u) { return false; }
            @Override public boolean alert(Set<Long> o) { return false; }
            @Override public boolean canReadKind(String kind, com.sitemonitor.service.noc.NocType type) { return false; }
        };
        java.util.function.Function<OnCallRoutineProblemLinks.Viewer, Map<String, Object>> linkFor = v -> {
            @SuppressWarnings("unchecked") Map<String, Object> l = (Map<String, Object>) rig.svc.problemsWire(rig.ctx(),
                    new Perms(true, false, false, true, 11L, (a, b) -> false, v), List.of(rig.svc.problemOrThrow(p1.id())), THU)
                    .get(0).get("link");
            return l;
        };
        assertThat(linkFor.apply(otherTeam)).containsEntry("hidden", true).containsEntry("type", null);
        assertThat(linkFor.apply(noPermission)).containsEntry("hidden", true).containsEntry("type", null);
        pings.deleteAll();
        assertThat(linkFor.apply(noPermission)).as("izinsiz okuyan silinmeyi öğrenmez").containsEntry("hidden", true)
                .containsEntry("type", null).doesNotContainKey("missing");
        assertThat(linkFor.apply(seeing(Set.of(TEAM)))).containsEntry("missing", true).containsEntry("type", "ping");
    }

    @Test
    @DisplayName("inceleme B4: türler sonuç yerlerini sırayla paylaşır; sınır dolunca truncated (ekran 'eşleşen yok' demez)")
    void searchSharesSlotsAndSaysTruncated() {
        setup(null);
        OnCallRoutineProblemLinks links = new OnCallRoutineProblemLinks(jdbc);
        for (int i = 0; i < 30; i++) savePing("Alpha ping " + i, "p" + i + ".example.com", TEAM);
        for (int i = 0; i < 3; i++) {
            com.sitemonitor.model.PortMonitor pm = new com.sitemonitor.model.PortMonitor();
            pm.setName("Alpha port " + i);
            pm.setHost("port" + i + ".example.com");
            pm.setPort(22);
            pm.setTeamId(TEAM);
            pm.setStandalone(true);
            pm.setActive(true);
            ports.save(pm);
        }
        OnCallRoutineProblemLinks.SearchResult r = links.search(OnCallRoutineCodes.LINK_MONITOR, "alpha", seeing(Set.of(TEAM)),
                THU_0930);
        assertThat(r.items()).hasSize(OnCallRoutineCodes.LINK_SEARCH_MAX);
        assertThat(r.items()).filteredOn(m -> "port".equals(m.get("type"))).hasSize(3);
        assertThat(r.truncated()).isTrue();
        OnCallRoutineProblemLinks.SearchResult narrow = links.search(OnCallRoutineCodes.LINK_MONITOR, "alpha port",
                seeing(Set.of(TEAM)), THU_0930);
        assertThat(narrow.items()).hasSize(3);
        assertThat(narrow.truncated()).isFalse();
    }

    @Test
    @DisplayName("inceleme B4: alarm araması kapsamı SQL'e indirir — başka takımın 250 yeni alarmı okuyanın alarmını gizlemez")
    void alertSearchScopeIsPushedIntoSql() {
        setup(null);
        OnCallRoutineProblemLinks links = new OnCallRoutineProblemLinks(jdbc);
        AlertEvent own = new AlertEvent();
        own.setDomain("api-own.example.com");
        own.setAlertType("HTTP_DOWN");
        own.setAlertLevel("HIGH");
        own.setTeamId(TEAM);
        own.setResolved(false);
        own.setCreatedAt("2026-11-26T05:00:00");
        own = alerts.save(own);
        List<AlertEvent> others = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            AlertEvent e = new AlertEvent();
            e.setDomain("api-" + i + ".example.com");
            e.setAlertType("HTTP_DOWN");
            e.setAlertLevel("HIGH");
            e.setTeamId(99L);
            e.setResolved(false);
            e.setCreatedAt("2026-11-26T06:00:00");
            others.add(e);
        }
        alerts.saveAll(others);
        OnCallRoutineProblemLinks.Viewer v = new OnCallRoutineProblemLinks.Viewer() {
            @Override public boolean monitor(Long t, Long u) { return false; }
            @Override public boolean alert(Set<Long> o) { return o.contains(TEAM); }
            @Override public java.util.Collection<Long> alertScope() { return List.of(TEAM); }
        };
        OnCallRoutineProblemLinks.SearchResult r = links.search(OnCallRoutineCodes.LINK_ALERT, "api", v, THU_0930);
        assertThat(r.items()).extracting(m -> m.get("id")).containsExactly(own.getId());
        assertThat(r.truncated()).isFalse();
    }

    @Test
    @DisplayName("inceleme B12: Türkçe büyük harf / noktalı İ ve ı ile arama eşleşir (KeywordFold)")
    void searchFoldsTurkishLetters() {
        setup(null);
        OnCallRoutineProblemLinks links = new OnCallRoutineProblemLinks(jdbc);
        PingMonitor m = savePing("İnternet Şubesi", "ib.example.com", TEAM);
        savePing("Başka", "x.example.com", TEAM);
        for (String q : List.of("internet şubesi", "İNTERNET", "ınternet", "Şube")) {
            assertThat(links.search(OnCallRoutineCodes.LINK_MONITOR, q, seeing(Set.of(TEAM)), THU_0930).items())
                    .as(q).extracting(x -> x.get("id")).containsExactly(m.getId());
        }
        assertThat(OnCallRoutineProblemLinks.likePattern("İnternet 100%")).isEqualTo("%nternet 100!%");
    }

    static OnCallRoutineProblemLinks.Viewer seeing(Set<Long> teams) {
        return new OnCallRoutineProblemLinks.Viewer() {
            @Override public boolean monitor(Long teamId, Long ugTeamId) {
                return (teamId != null && teams.contains(teamId)) || (ugTeamId != null && teams.contains(ugTeamId));
            }

            @Override public boolean alert(Set<Long> owners) {
                for (Long o : owners) if (teams.contains(o)) return true;
                return false;
            }
        };
    }
}
