package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.CodedForbiddenException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException;
import com.sitemonitor.controller.OnCallRoutineController;
import com.sitemonitor.controller.OnCallRoutineMonitorChecks;
import com.sitemonitor.model.PingMonitor;
import com.sitemonitor.repository.PingMonitorRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * N-B (2026-12-25) — görevden "Şimdi kontrol et" ucunun kapsam matrisi gerçek servis + H2 ile: üye ve izleme tetik izni olan
 * kişi kontrol eder ve kanıt yazılır; tetik izni olmayan, duraklatılmış izleme ve AUDIT reddedilir (tetik ucu hiç
 * çağrılmaz); başka takımın izlemesi / bağsız görev TASK_MONITOR_MISSING; erişim paylaşımı (EXECUTE dahil) ve 7/24 operatörü
 * takımı hiç görmez (404); tetik ucunun reddi aynen döner ve kanıt yazılmaz; taze sonuç yoksa {@code pending}.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineMonitorCheckControllerTest {

    static final Long TEAM = OnCallRoutineTestRig.TEAM;
    static final String K = "2026-11-26";

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;
    @Autowired PingMonitorRepository pingRepo;

    OnCallRoutineTestRig rig;
    final PermissionService ps = mock(PermissionService.class);
    final OnCallRoutineMonitorChecks checks = mock(OnCallRoutineMonitorChecks.class);
    OnCallRoutineController ctrl;

    /** Rol başına izinler; "+trigger" son ekli rol izleme okuma + elle tetik iznine de sahiptir. */
    static final Map<String, Set<String>> ROLE_GRANTS = Map.of(
            "ADMIN", Set.of("*"),
            "TEAM_ADMIN", Set.of("oncall_routines.read/view", "oncall_routines.work/edit", "oncall_routines.manage/edit",
                    "monitoring.read/view", "monitoring.trigger/execute"),
            "USER", Set.of("oncall_routines.read/view", "oncall_routines.work/edit", "monitoring.read/view",
                    "monitoring.trigger/execute"),
            "VIEWER", Set.of("oncall_routines.read/view", "oncall_routines.work/edit", "monitoring.read/view"),
            "AUDIT", Set.of("oncall_routines.read/view", "monitoring.read/view"));

    static boolean allows(HttpSession s, String r, String a) {
        Set<String> g = ROLE_GRANTS.get(String.valueOf(s.getAttribute("systemRole")));
        return g != null && (g.contains("*") || g.contains(r + "/" + a));
    }

    long pingId;
    long pausedId;
    long foreignId;

    @BeforeEach
    void setUp() {
        OnCallRoutineVisibility.setCurrent(null);
        rig = new OnCallRoutineTestRig(jdbc, txm);
        rig.clean();
        jdbc.update("DELETE FROM ping_monitors");
        when(ps.allows(any(HttpSession.class), anyString(), anyString()))
                .thenAnswer(i -> allows(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        doAnswer(i -> {
            if (!allows(i.getArgument(0), i.getArgument(1), i.getArgument(2))) throw new SecurityException("yetki yok");
            return null;
        }).when(ps).require(any(HttpSession.class), anyString(), anyString());
        ctrl = new OnCallRoutineController(rig.svc, mock(OnCallRoutineStatsService.class), ps, mock(AuditService.class));
        OnCallRoutineProblemLinks links = new OnCallRoutineProblemLinks(jdbc);
        ReflectionTestUtils.setField(ctrl, "problemLinks", links);
        ReflectionTestUtils.setField(ctrl, "monitorChecks", checks);
        pingId = ping("Ağ geçidi", TEAM, true);
        pausedId = ping("Bakımdaki ağ geçidi", TEAM, false);
        foreignId = ping("Başka takımın geçidi", 8L, true);
        // Bağlar kaydedilirken doğrulama (svc.problemLinks) devre dışı: yabancı izleme bağı da saklanabilsin
        rig.saveTemplate(template());
        rig.svc.problemLinks = links;
    }

    @AfterEach
    void tearDown() {
        OnCallRoutineVisibility.setCurrent(null);
        rig.svc.problemLinks = null;
        rig.clean();
        jdbc.update("DELETE FROM ping_monitors");
    }

    long ping(String name, Long team, boolean active) {
        PingMonitor m = new PingMonitor();
        m.setName(name);
        m.setHost(name.replace(' ', '-').toLowerCase(java.util.Locale.ROOT) + ".example.com");
        m.setTeamId(team);
        m.setActive(active);
        return pingRepo.save(m).getId();
    }

    static Map<String, Object> task(String id, String title, Map<String, Object> extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("title", title);
        m.putAll(extra);
        return m;
    }

    Map<String, Object> template() {
        return Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", List.of(
                task("pm", "Ağ geçidi yanıt veriyor mu", Map.of("monitor", Map.of("type", "ping", "id", pingId))),
                task("pz", "Bakımdaki geçit", Map.of("monitor", Map.of("type", "ping", "id", pausedId))),
                task("fx", "Başka takımın geçidi", Map.of("monitor", Map.of("type", "ping", "id", foreignId))),
                task("plain", "Düz görev", Map.of())))));
    }

    static MockHttpSession member(long userId, long team, String role) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", userId);
        s.setAttribute("username", "N" + userId);
        s.setAttribute("displayName", "Kişi " + userId);
        s.setAttribute("systemRole", role);
        s.setAttribute("teamId", team);
        s.setAttribute("memberTeamIds", List.of(team));
        s.setAttribute("viewTeamIds", List.of(team));
        s.setAttribute("manageTeamIds", "TEAM_ADMIN".equals(role) ? List.of(team) : List.of());
        return s;
    }

    static Map<String, Object> body(String task) {
        Map<String, Object> b = new HashMap<>();
        b.put("date", K);
        b.put("task_id", task);
        b.put("period_kind", "DAY");
        b.put("period_key", K);
        return b;
    }

    static Map<String, Object> evidence(long id) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("monitor_type", "ping");
        ev.put("monitor_id", id);
        ev.put("checked_at", "2026-11-26T06:29:00Z");
        ev.put("status", "up");
        ev.put("summary", "Yanıt 12 ms");
        return ev;
    }

    static String codeOf(Throwable e) {
        if (e instanceof CodedNotFoundException n) return n.getCode();
        if (e instanceof CodedForbiddenException f) return f.getCode();
        return e.getClass().getSimpleName();
    }

    String storedEvidence(String task) {
        OnCallRoutinePlan.Row r = rig.store.item(TEAM, "DAY", K, task);
        return r == null || r.ex() == null ? null : r.ex().evidenceJson();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> data(ResponseEntity<Map<String, Object>> r) {
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return (Map<String, Object>) r.getBody().get("data");
    }

    @Test
    @DisplayName("üye + izleme tetik izni: tetik ucu çağrılır, kanıt kilit altında yazılır; yanıt güncel satırı ve changed taşır")
    @SuppressWarnings("unchecked")
    void memberWithTriggerWritesEvidence() {
        MockHttpSession s = member(10, TEAM, "USER");
        when(checks.run(any(), any())).thenReturn(new OnCallRoutineMonitorChecks.Outcome(null, evidence(pingId), null));
        Map<String, Object> d = data(ctrl.checkItemMonitor(TEAM, body("pm"), s));
        assertThat(d).containsEntry("changed", true).doesNotContainKey("pending");
        verify(checks, times(1)).run(any(), any());
        assertThat(storedEvidence("pm")).contains("\"status\":\"up\"").contains("\"monitor_type\":\"ping\"");
        Map<String, Object> item = (Map<String, Object>) d.get("item");
        assertThat(item).isNotNull();
        assertThat((Map<String, Object>) item.get("evidence")).containsEntry("status", "up");
    }

    @Test
    @DisplayName("tetik izni olmayan üye, AUDIT ve duraklatılmış izleme reddedilir; tetik ucu hiç çağrılmaz, kanıt yazılmaz")
    void refusedWithoutTriggerAuditOrPaused() {
        assertThatThrownBy(() -> ctrl.checkItemMonitor(TEAM, body("pm"), member(11, TEAM, "VIEWER")))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("MONITOR_CHECK_NOT_ALLOWED"));
        MockHttpSession audit = new MockHttpSession();
        audit.setAttribute("userId", 2L);
        audit.setAttribute("username", "denetci");
        audit.setAttribute("systemRole", "AUDIT");
        assertThatThrownBy(() -> ctrl.checkItemMonitor(TEAM, body("pm"), audit))
                .isInstanceOf(RuntimeException.class)
                .satisfies(e -> assertThat(codeOf(e)).isNotEqualTo("TEAM_NOT_FOUND"));
        assertThatThrownBy(() -> ctrl.checkItemMonitor(TEAM, body("pz"), member(10, TEAM, "USER")))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("MONITOR_CHECK_NOT_ALLOWED"));
        verify(checks, never()).run(any(), any());
        assertThat(storedEvidence("pm")).isNull();
        assertThat(storedEvidence("pz")).isNull();
    }

    @Test
    @DisplayName("başka takımın izlemesi ve izleme bağı olmayan görev TASK_MONITOR_MISSING; tetik ucu çağrılmaz")
    void foreignMonitorOrNoLinkIsMissing() {
        MockHttpSession s = member(10, TEAM, "USER");
        assertThatThrownBy(() -> ctrl.checkItemMonitor(TEAM, body("fx"), s))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TASK_MONITOR_MISSING"));
        assertThatThrownBy(() -> ctrl.checkItemMonitor(TEAM, body("plain"), s))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TASK_MONITOR_MISSING"));
        assertThatThrownBy(() -> ctrl.checkItemMonitor(TEAM, body("nope"), s))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TASK_MONITOR_MISSING"));
        verify(checks, never()).run(any(), any());
    }

    @Test
    @DisplayName("erişim paylaşımı (EXECUTE dahil) ve 7/24 operatörü takımı görmez: 404, tetik ucu çağrılmaz")
    void grantAndNocOperatorCannotTrigger() {
        MockHttpSession grant = member(41, 8L, "USER");
        grant.setAttribute("grantViewTeamIds", List.of(TEAM));
        grant.setAttribute("grantExecTeamIds", List.of(TEAM));
        grant.setAttribute("grantEditTeamIds", List.of(TEAM));
        assertThatThrownBy(() -> ctrl.checkItemMonitor(TEAM, body("pm"), grant))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TEAM_NOT_FOUND"));
        MockHttpSession noc = member(42, 8L, "USER");
        noc.setAttribute("nocOperator", true);
        noc.setAttribute("nocTeamIds", List.of(8L));
        assertThatThrownBy(() -> ctrl.checkItemMonitor(TEAM, body("pm"), noc))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TEAM_NOT_FOUND"));
        verify(checks, never()).run(any(), any());
        assertThat(storedEvidence("pm")).isNull();
    }

    @Test
    @DisplayName("tetik ucunun reddi (429) aynen döner ve kanıt yazılmaz; taze sonuç yoksa pending döner, changed=false")
    void refusalPassesThroughAndPendingWritesNothing() {
        MockHttpSession s = member(10, TEAM, "USER");
        ResponseEntity<Map<String, Object>> busy = ResponseEntity.status(429)
                .body(Map.of("success", false, "code", "RATE_LIMITED"));
        when(checks.run(any(), any())).thenReturn(new OnCallRoutineMonitorChecks.Outcome(busy, null, null));
        ResponseEntity<Map<String, Object>> r = ctrl.checkItemMonitor(TEAM, body("pm"), s);
        assertThat(r.getStatusCode().value()).isEqualTo(429);
        assertThat(r.getBody()).containsEntry("code", "RATE_LIMITED");
        assertThat(storedEvidence("pm")).isNull();

        reset(checks);
        when(checks.run(any(), any())).thenReturn(new OnCallRoutineMonitorChecks.Outcome(null, null, "no_result"));
        Map<String, Object> d = data(ctrl.checkItemMonitor(TEAM, body("pm"), s));
        assertThat(d).containsEntry("changed", false).containsEntry("pending", "no_result");
        assertThat(storedEvidence("pm")).isNull();
    }

    @Test
    @DisplayName("tamamlanmış günde kanıt yazılmaz: kontrol günü yazılabilir değilse tetik ucu çağrılmadan reddedilir")
    void completedDayIsNotTriggered() {
        MockHttpSession s = member(10, TEAM, "USER");
        when(checks.run(any(), any())).thenReturn(new OnCallRoutineMonitorChecks.Outcome(null, evidence(pingId), null));
        data(ctrl.checkItemMonitor(TEAM, body("pm"), s));
        String first = storedEvidence("pm");
        assertThat(first).isNotNull();
        jdbc.update("UPDATE oncall_routine_days SET status = 'COMPLETED' WHERE team_id = ? AND routine_day = ?", TEAM, K);
        reset(checks);
        assertThatThrownBy(() -> ctrl.checkItemMonitor(TEAM, body("pm"), s)).isInstanceOf(RuntimeException.class);
        verify(checks, never()).run(any(), any());
        assertThat(storedEvidence("pm")).as("tamamlanmış gün kanıtını korur").isEqualTo(first);
    }
}
