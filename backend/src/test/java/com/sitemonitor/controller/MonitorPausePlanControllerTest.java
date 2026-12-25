package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.MonitorPausePlan;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.noise.MonitorPausePlanService;
import com.sitemonitor.service.noise.MonitorPausePlanService.Target;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Süreli duraklatma ucu (İ2 §7): doğrulama, kapsam, tekil uçtan duraklatma, plan, denetim. */
class MonitorPausePlanControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-03T08:00:00Z");
    private final PermissionService perms = mock(PermissionService.class);
    private final AuditService audit = mock(AuditService.class);
    private final MonitorPausePlanService svc = mock(MonitorPausePlanService.class);
    private final MonitoringController mc = mock(MonitoringController.class);
    private MonitorPausePlanController ctl;

    @BeforeEach
    void setUp() {
        ctl = new MonitorPausePlanController(perms, audit, svc);
        ctl.monitoring = mc;
        ctl.clock = () -> NOW;
        when(mc.updatePing(anyLong(), any(), any())).thenReturn(ResponseEntity.ok(Map.of("success", true)));
        when(mc.updateScripted(anyLong(), any(), any())).thenReturn(ResponseEntity.ok(Map.of("success", true)));
        when(svc.upsert(anyString(), anyLong(), any(), any(), any(), any())).thenAnswer(i -> {
            MonitorPausePlan p = new MonitorPausePlan();
            p.setMonitorType(i.getArgument(0));
            p.setMonitorId(i.getArgument(1));
            p.setResumeAt(MonitorPausePlanService.iso(i.getArgument(2)));
            p.setReason(i.getArgument(3));
            p.setPausedBy(i.getArgument(4));
            p.setState("PLANNED");
            p.setAttempts(0);
            return p;
        });
    }

    private static MockHttpSession admin() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "ADMIN");
        s.setAttribute("username", "admin");
        s.setAttribute("displayName", "Genel Yönetici");
        return s;
    }

    private static MockHttpSession member(long team) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "USER");
        s.setAttribute("username", "uye");
        s.setAttribute("teamId", team);
        s.setAttribute("viewTeamIds", List.of(team));
        s.setAttribute("memberTeamIds", List.of(team));
        return s;
    }

    @Test
    @DisplayName("açık izleme: tekil uçtan {active:false} ile duraklatılır, plan yazılır, denetim MONITOR_PAUSE_SCHEDULE")
    void schedulePausesThenPlans() {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "Çekirdek ağ", 3L, true)));
        ResponseEntity<Map<String, Object>> r = ctl.schedule("ping", 5L, Map.of("minutes", 60, "reason", "bakım"), admin(),
                new MockHttpServletRequest());
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        verify(mc).updatePing(eq(5L), eq(Map.of("active", Boolean.FALSE)), any());
        verify(svc).upsert(eq("ping"), eq(5L), eq(NOW.plusSeconds(3600)), eq("bakım"), eq("Genel Yönetici"), eq("admin"));
        verify(audit).recordAction(eq("MONITOR_PAUSE_SCHEDULE"), any(jakarta.servlet.http.HttpSession.class),
                any(jakarta.servlet.http.HttpServletRequest.class), eq("MONITOR"), eq("ping:5"), anyString());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getBody().get("data");
        assertThat(data.get("paused_now")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> plan = (Map<String, Object>) data.get("plan");
        assertThat(plan.get("resume_at")).isEqualTo("2026-12-03T09:00:00Z");
    }

    @Test
    @DisplayName("zaten duraklatılmış izlemeye yalnız plan eklenir (tekil uç çağrılmaz)")
    void alreadyPausedOnlyPlans() {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "x", 3L, false)));
        ctl.schedule("ping", 5L, Map.of("resume_at", "2026-12-04T08:00:00Z"), admin(), new MockHttpServletRequest());
        verify(mc, never()).updatePing(anyLong(), any(), any());
        verify(svc).upsert(eq("ping"), eq(5L), eq(Instant.parse("2026-12-04T08:00:00Z")), any(), any(), any());
    }

    @Test
    @DisplayName("süresiz: duraklatır ve planı kaldırır")
    void indefiniteCancelsPlan() {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "x", 3L, true)));
        ctl.schedule("ping", 5L, Map.of("indefinite", true), admin(), new MockHttpServletRequest());
        verify(svc).cancel("ping", 5L);
        verify(svc, never()).upsert(anyString(), anyLong(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("tekil uç reddederse yanıt olduğu gibi döner, plan YAZILMAZ")
    void pauseRejectedPassesThrough() {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "x", 3L, true)));
        when(mc.updatePing(anyLong(), any(), any())).thenReturn(ResponseEntity.status(400).body(Map.of("success", false)));
        ResponseEntity<Map<String, Object>> r = ctl.schedule("ping", 5L, Map.of("minutes", 60), admin(),
                new MockHttpServletRequest());
        assertThat(r.getStatusCode().value()).isEqualTo(400);
        verify(svc, never()).upsert(anyString(), anyLong(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("kapsam: görünmeyen izleme 404, görünür ama işletilemeyen 403 — ikisinde de duraklatma / plan yok")
    void scope() {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "x", 3L, true)));
        assertThat(ctl.schedule("ping", 5L, Map.of("minutes", 60), member(9L), new MockHttpServletRequest())
                .getStatusCode().value()).isEqualTo(404);
        when(svc.read("ping", 6L)).thenReturn(Optional.empty());
        assertThat(ctl.schedule("ping", 6L, Map.of("minutes", 60), admin(), new MockHttpServletRequest())
                .getStatusCode().value()).isEqualTo(404);
        verify(mc, never()).updatePing(anyLong(), any(), any());
        verify(svc, never()).upsert(anyString(), anyLong(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("kapsam (2026-12-25): yalnız GÖRME paylaşımı olan okur planlayamaz / iptal edemez → 403; görmeyen iptal → 404; "
            + "EDIT paylaşımı planlar")
    void scopeVisibleButNotOperable() {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "x", 3L, true)));
        MockHttpSession viewer = member(9L);
        viewer.setAttribute(SessionScope.ATTR_GRANT_VIEW, List.of(3L));       // takım 3'ü yalnız görür
        assertThat(ctl.schedule("ping", 5L, Map.of("minutes", 60), viewer, new MockHttpServletRequest())
                .getStatusCode().value()).isEqualTo(403);
        assertThat(ctl.cancel("ping", 5L, viewer, new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(403);
        assertThat(ctl.cancel("ping", 5L, member(9L), new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(404);
        verify(mc, never()).updatePing(anyLong(), any(), any());
        verify(svc, never()).upsert(anyString(), anyLong(), any(), any(), any(), any());
        verify(svc, never()).cancel(anyString(), anyLong());
        verify(audit, never()).recordAction(anyString(), any(jakarta.servlet.http.HttpSession.class),
                any(jakarta.servlet.http.HttpServletRequest.class), anyString(), anyString(), anyString());

        MockHttpSession editor = member(9L);
        editor.setAttribute(SessionScope.ATTR_GRANT_VIEW, List.of(3L));
        editor.setAttribute(SessionScope.ATTR_GRANT_EXECUTE, List.of(3L));
        editor.setAttribute(SessionScope.ATTR_GRANT_EDIT, List.of(3L));
        assertThat(ctl.schedule("ping", 5L, Map.of("minutes", 60), editor, new MockHttpServletRequest())
                .getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("sentetik izleme monitoring.scripted/edit ister; izin yoksa hiçbir şey yazılmaz")
    void scriptedPermission() {
        doThrow(new SecurityException("yok")).when(perms).require(any(jakarta.servlet.http.HttpSession.class), eq("monitoring.scripted"), eq("edit"));
        assertThatThrownBy(() -> ctl.schedule("scripted", 5L, Map.of("minutes", 60), admin(), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
        verify(svc, never()).read(anyString(), anyLong());
    }

    @Test
    @DisplayName("doğrulama: tür, süre (1 dk – 90 gün), tarih biçimi, neden ≤ 500 — alan hatası")
    void validation() {
        assertThatThrownBy(() -> ctl.schedule("uptime", 5L, Map.of("minutes", 60), admin(), new MockHttpServletRequest()))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("type"));
        assertField(Map.of(), "resume_at");
        assertField(Map.of("minutes", 0), "minutes");
        assertField(Map.of("minutes", 1.5), "minutes");
        assertField(Map.of("minutes", 90 * 24 * 60 + 1), "minutes");
        assertField(Map.of("resume_at", "yarın"), "resume_at");
        assertField(Map.of("resume_at", "2026-12-03T08:00:30Z"), "resume_at");
        assertField(Map.of("minutes", 60, "reason", "x".repeat(501)), "reason");
        assertThat(MonitorPausePlanController.resumeAtOf(Map.of("resume_at", "2026-12-03T12:00:00+03:00"), NOW))
                .isEqualTo(Instant.parse("2026-12-03T09:00:00Z"));
        assertThat(MonitorPausePlanController.resumeAtOf(Map.of("resume_at", "2026-12-03T09:00:00"), NOW))
                .isEqualTo(Instant.parse("2026-12-03T09:00:00Z"));
        assertThat(MonitorPausePlanController.resumeAtOf(Map.of("minutes", "120"), NOW)).isEqualTo(NOW.plusSeconds(7200));
        verify(svc, never()).upsert(anyString(), anyLong(), any(), any(), any(), any());
    }

    private void assertField(Map<String, Object> body, String field) {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "x", 3L, true)));
        assertThatThrownBy(() -> ctl.schedule("ping", 5L, body, admin(), new MockHttpServletRequest()))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey(field));
    }

    @Test
    @DisplayName("liste: açık / silinmiş izlemenin planı rozet olarak dönmez; görünmeyen takımınki dönmez")
    void listFilters() {
        MonitorPausePlan a = plan(1L), b = plan(2L), c = plan(3L), d = plan(4L);
        when(svc.forType("ping")).thenReturn(List.of(a, b, c, d));
        when(svc.readAll(eq("ping"), any())).thenReturn(Map.of(
                1L, new Target("ping", 1L, "a", 9L, false),
                2L, new Target("ping", 2L, "b", 9L, true),
                4L, new Target("ping", 4L, "d", 8L, false)));
        ResponseEntity<Map<String, Object>> r = ctl.list("ping", member(9L));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) ((Map<String, Object>) r.getBody().get("data")).get("items");
        assertThat(items).extracting(m -> m.get("monitor_id")).containsExactly(1L);
        assertThat(items.get(0).get("resume_at")).isEqualTo("2026-12-04T08:00:00Z");
        assertThat(Set.of(items.get(0).keySet().toArray())).doesNotContain("last_error");
    }

    @Test
    @DisplayName("iptal: plan kaldırılır, izleme duraklatılmış kalır; değişiklik yoksa denetim yok")
    void cancel() {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "x", 3L, false)));
        when(svc.cancel("ping", 5L)).thenReturn(true, false);
        ctl.cancel("ping", 5L, admin(), new MockHttpServletRequest());
        ctl.cancel("ping", 5L, admin(), new MockHttpServletRequest());
        verify(audit, org.mockito.Mockito.times(1)).recordAction(eq("MONITOR_PAUSE_SCHEDULE"),
                any(jakarta.servlet.http.HttpSession.class), any(jakarta.servlet.http.HttpServletRequest.class), anyString(),
                anyString(), anyString());
        verify(mc, never()).updatePing(anyLong(), any(), any());
    }

    @Test
    @DisplayName("DÜŞÜK-1: otomatik devam planı ŞU AN işliyorsa 409 PAUSE_PLAN_BUSY — duraklatma da plan da yazılmaz")
    void busyWhileResuming() {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "x", 3L, true)));
        when(svc.resumingNow("ping", 5L)).thenReturn(true);
        ResponseEntity<Map<String, Object>> r = ctl.schedule("ping", 5L, Map.of("minutes", 60), admin(),
                new MockHttpServletRequest());
        assertThat(r.getStatusCode().value()).isEqualTo(409);
        assertThat(r.getBody().get("code")).isEqualTo("PAUSE_PLAN_BUSY");
        verify(mc, never()).updatePing(anyLong(), any(), any());
        verify(svc, never()).upsert(anyString(), anyLong(), any(), any(), any(), any());
        verify(audit, never()).recordAction(anyString(), any(jakarta.servlet.http.HttpSession.class),
                any(jakarta.servlet.http.HttpServletRequest.class), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("DÜŞÜK-1: koşullu yazım devam işine yenilirse (PlanBusyException) 409, denetim yazılmaz")
    void upsertLostToResume() {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "x", 3L, false)));
        doThrow(new MonitorPausePlanService.PlanBusyException())
                .when(svc).upsert(anyString(), anyLong(), any(), any(), any(), any());
        ResponseEntity<Map<String, Object>> r = ctl.schedule("ping", 5L, Map.of("minutes", 60), admin(),
                new MockHttpServletRequest());
        assertThat(r.getStatusCode().value()).isEqualTo(409);
        assertThat(r.getBody().get("code")).isEqualTo("PAUSE_PLAN_BUSY");
        verify(audit, never()).recordAction(anyString(), any(jakarta.servlet.http.HttpSession.class),
                any(jakarta.servlet.http.HttpServletRequest.class), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("ORTA-7: plan kurulduktan sonra elle sürdürülüp yeniden duraklatılan izlemenin planı rozet olarak dönmez")
    void listHidesPlanResumedSince() {
        MonitorPausePlan a = plan(1L), b = plan(2L);
        when(svc.forType("ping")).thenReturn(List.of(a, b));
        when(svc.readAll(eq("ping"), any())).thenReturn(Map.of(
                1L, new Target("ping", 1L, "a", 9L, false),
                2L, new Target("ping", 2L, "b", 9L, false)));
        when(svc.resumedSincePlan(eq("ping"), any())).thenReturn(Set.of(2L));
        ResponseEntity<Map<String, Object>> r = ctl.list("ping", member(9L));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) ((Map<String, Object>) r.getBody().get("data")).get("items");
        assertThat(items).extracting(m -> m.get("monitor_id")).containsExactly(1L);
    }

    @Test
    @DisplayName("ŞÜPHELİ-4: başarısız planın nedeni kartta görünür (last_error yalnız FAILED'de)")
    void failedPlanCarriesReason() {
        MonitorPausePlan f = plan(1L);
        f.setState(MonitorPausePlanService.STATE_FAILED);
        f.setLastError("PERMISSION");
        when(svc.forType("ping")).thenReturn(List.of(f));
        when(svc.readAll(eq("ping"), any())).thenReturn(Map.of(1L, new Target("ping", 1L, "a", 9L, false)));
        ResponseEntity<Map<String, Object>> r = ctl.list("ping", member(9L));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) ((Map<String, Object>) r.getBody().get("data")).get("items");
        assertThat(items.get(0).get("last_error")).isEqualTo("PERMISSION");
        // eski / tanınmayan serbest metin istemciye gitmez — INTERNAL
        f.setLastError("HTTP 500 — NullPointerException");
        ResponseEntity<Map<String, Object>> r2 = ctl.list("ping", member(9L));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items2 = (List<Map<String, Object>>) ((Map<String, Object>) r2.getBody().get("data")).get("items");
        assertThat(items2.get(0).get("last_error")).isEqualTo("INTERNAL");
    }

    @Test
    @DisplayName("duraklatma başarılı ama plan yarışı kaybedildi → 409 PAUSE_PLAN_NOT_SET: izleme duraklatıldı, plan kurulamadı")
    void pausedButPlanLost() {
        when(svc.read("ping", 5L)).thenReturn(Optional.of(new Target("ping", 5L, "x", 3L, true)));
        doThrow(new MonitorPausePlanService.PlanBusyException())
                .when(svc).upsert(anyString(), anyLong(), any(), any(), any(), any());
        ResponseEntity<Map<String, Object>> r = ctl.schedule("ping", 5L, Map.of("minutes", 60), admin(),
                new MockHttpServletRequest());
        verify(mc).updatePing(eq(5L), eq(Map.of("active", Boolean.FALSE)), any());
        assertThat(r.getStatusCode().value()).isEqualTo(409);
        assertThat(r.getBody().get("code")).isEqualTo("PAUSE_PLAN_NOT_SET");
        assertThat(r.getBody().get("paused_now")).isEqualTo(true);
        assertThat(r.getBody().get("active")).isEqualTo(false);
        assertThat((String) r.getBody().get("error")).contains("duraklatıldı").contains("plan");
    }

    private static MonitorPausePlan plan(long id) {
        MonitorPausePlan p = new MonitorPausePlan();
        p.setMonitorType("ping");
        p.setMonitorId(id);
        p.setResumeAt("2026-12-04T08:00:00");
        p.setState("PLANNED");
        p.setAttempts(0);
        return p;
    }
}
