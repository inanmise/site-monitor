package com.sitemonitor.controller;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.adsync.AdAccountSyncService;
import com.sitemonitor.service.userlife.PrivilegedAccessService;
import com.sitemonitor.service.userlife.UserImpactService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Kişi yaşam döngüsü uçlarının kapıları (Y2). */
class UserLifecycleControllerTest {

    AppUserRepository users;
    PermissionService perms;
    AuditService audit;
    UserImpactService impact;
    PrivilegedAccessService privileged;
    AdAccountSyncService adSync;
    UserLifecycleController c;

    static MockHttpSession globalAdmin() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "ADMIN");
        s.setAttribute("username", "admin");
        return s;
    }

    static MockHttpSession audit() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "AUDIT");
        s.setAttribute("username", "denetci");
        return s;
    }

    static MockHttpSession scopedManager(List<Long> teams) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "ADMIN");
        s.setAttribute("username", "mudur");
        s.setAttribute("viewTeamIds", teams);
        s.setAttribute("manageTeamIds", teams);
        return s;
    }

    static MockHttpSession plainUser() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "USER");
        s.setAttribute("username", "kisi");
        s.setAttribute("viewTeamIds", List.of(1L));
        s.setAttribute("manageTeamIds", List.of());
        return s;
    }

    static AppUser user(long id, String role, Long team) {
        AppUser u = new AppUser();
        u.setId(id);
        u.setUsername("N" + id);
        u.setSystemRole(role);
        u.setTeamId(team);
        return u;
    }

    @BeforeEach
    void setUp() {
        users = mock(AppUserRepository.class);
        perms = mock(PermissionService.class);
        audit = mock(AuditService.class);
        impact = mock(UserImpactService.class);
        privileged = mock(PrivilegedAccessService.class);
        adSync = mock(AdAccountSyncService.class);
        c = new UserLifecycleController(users, perms, audit, impact, privileged);
        c.setAdSync(adSync);
        when(users.findById(5L)).thenReturn(Optional.of(user(5, "USER", 1L)));
        when(users.findById(6L)).thenReturn(Optional.of(user(6, "AUDIT", 1L)));
        when(users.findById(7L)).thenReturn(Optional.of(user(7, "USER", 2L)));
        when(privileged.snapshot(anyBoolean())).thenReturn(Map.of("sections", Map.of()));
    }

    @Test
    void impact_managerOfTheTeamOnly_adminTargetsGlobalOnly() {
        // 7 başka takımda (2): görülemeyen kullanıcı artık 404 (2026-12-24 prod kapısı — önce 403 varlığı sızdırıyordu)
        assertThatThrownBy(() -> c.impact("7", scopedManager(List.of(1L)))).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> c.impact("6", scopedManager(List.of(1L)))).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> c.impact("5", plainUser())).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> c.impact("999", globalAdmin())).isInstanceOf(NoSuchElementException.class);
        verify(impact, never()).analyze(any());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("prod kapısı 2026-12-24: görülemeyen takımın kullanıcısının etki analizi 404 — 403'ten ÖNCE, varlık sızmaz")
    void impact_invisibleTarget_404() {
        // Görmediği takımın (2) kullanıcısı: USER, TEAM_ADMIN ve kapsamlı müdür için 404
        assertThatThrownBy(() -> c.impact("7", plainUser())).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> c.impact("7", teamAdmin(List.of(1L), List.of(1L)))).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> c.impact("7", scopedManager(List.of(1L)))).isInstanceOf(NoSuchElementException.class);
        // Gördüğü ama yönetmediği takımın kullanıcısı: 403 kalır
        assertThatThrownBy(() -> c.impact("5", plainUser())).isInstanceOf(SecurityException.class);
        // Global görüntüleyici (AUDIT) her kullanıcıyı görür → yönetemediği için 403 (404 değil)
        assertThatThrownBy(() -> c.impact("7", audit())).isInstanceOf(SecurityException.class);
        verify(impact, never()).analyze(any());
    }

    static MockHttpSession teamAdmin(List<Long> view, List<Long> manage) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "TEAM_ADMIN");
        s.setAttribute("username", "lider");
        s.setAttribute("viewTeamIds", view);
        s.setAttribute("manageTeamIds", manage);
        return s;
    }

    @Test
    void effectiveAccess_globalViewersOrTeamManagersOnly() {
        when(privileged.effectiveAccess(anyLong())).thenReturn(Map.of("user", Map.of()));
        // 2026-12-24 güvenlik: hedefin takımını GÖREN ama yönetmeyen USER / TEAM_ADMIN reddedilir (403)
        assertThatThrownBy(() -> c.effectiveAccess("5", plainUser())).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> c.effectiveAccess("5", teamAdmin(List.of(1L, 3L), List.of(3L))))
                .isInstanceOf(SecurityException.class);
        // görmediği takımın kullanıcısı: varlık sızmasın (404)
        assertThatThrownBy(() -> c.effectiveAccess("7", plainUser())).isInstanceOf(NoSuchElementException.class);
        // yöneten ama ADMIN / AUDIT hedefi: yalnız global
        assertThatThrownBy(() -> c.effectiveAccess("6", scopedManager(List.of(1L)))).isInstanceOf(SecurityException.class);
        verify(privileged, never()).effectiveAccess(anyLong());

        // yöneten müdür ve yöneten TEAM_ADMIN geçer — users.crud/edit sorulur
        assertThat(c.effectiveAccess("5", scopedManager(List.of(1L))).getStatusCode().value()).isEqualTo(200);
        assertThat(c.effectiveAccess("5", teamAdmin(List.of(1L), List.of(1L))).getStatusCode().value()).isEqualTo(200);
        // (3: ADMIN hedefi reddinden önce de izin soruldu)
        verify(perms, times(3)).require(any(jakarta.servlet.http.HttpSession.class), eq("users.crud"), eq("edit"));

        // global yönetici ve AUDIT her kullanıcıyı (ADMIN / AUDIT hedefi dâhil) görür — users.list/view sorulur
        assertThat(c.effectiveAccess("6", globalAdmin()).getStatusCode().value()).isEqualTo(200);
        assertThat(c.effectiveAccess("7", audit()).getStatusCode().value()).isEqualTo(200);
        verify(perms, times(2)).require(any(jakarta.servlet.http.HttpSession.class), eq("users.list"), eq("view"));
        verify(privileged, times(4)).effectiveAccess(anyLong());
    }

    @Test
    void effectiveAccess_managerWithoutUserWritePermission_refused() {
        org.mockito.Mockito.doThrow(new SecurityException("izin yok")).when(perms)
                .require(any(jakarta.servlet.http.HttpSession.class), eq("users.crud"), eq("edit"));
        assertThatThrownBy(() -> c.effectiveAccess("5", teamAdmin(List.of(1L), List.of(1L))))
                .isInstanceOf(SecurityException.class);
        verify(privileged, never()).effectiveAccess(anyLong());
    }

    @Test
    void privilegedPanel_globalViewersOnly_exportAuditedAndLimited() {
        assertThat(c.privileged(null, globalAdmin()).getStatusCode().value()).isEqualTo(200);
        assertThat(c.privileged("1", audit()).getStatusCode().value()).isEqualTo(200);
        verify(privileged).snapshot(true);
        assertThatThrownBy(() -> c.privileged(null, scopedManager(List.of(1L)))).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> c.export("csv", plainUser(), new MockHttpServletRequest())).isInstanceOf(SecurityException.class);

        MockHttpSession a = audit();
        for (int i = 0; i < UserLifecycleController.EXPORTS_PER_MINUTE; i++) {
            ResponseEntity<?> r = c.export(i % 2 == 0 ? "csv" : "json", a, new MockHttpServletRequest());
            assertThat(r.getStatusCode().value()).isEqualTo(200);
            assertThat(r.getHeaders().getCacheControl()).isEqualTo("no-store");
        }
        ResponseEntity<?> limited = c.export("csv", a, new MockHttpServletRequest());
        assertThat(limited.getStatusCode().value()).isEqualTo(429);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isEqualTo("60");
        verify(audit, times(UserLifecycleController.EXPORTS_PER_MINUTE))
                .recordAction(eq("PRIVILEGED_ACCESS_EXPORT"), any(jakarta.servlet.http.HttpSession.class),
                        any(jakarta.servlet.http.HttpServletRequest.class), eq("PRIVILEGED_ACCESS"), anyString(), anyString());
    }

    @Test
    void csvExport_hasBomAndFormulaGuard() {
        when(privileged.snapshot(false)).thenReturn(Map.of());
        ResponseEntity<?> r = c.export(null, globalAdmin(), new MockHttpServletRequest());
        String body = new String((byte[]) r.getBody(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(body).startsWith("﻿bolum,kullanici_adi");
        assertThat(r.getHeaders().getFirst("Content-Disposition")).contains("ayricalikli-erisim-");
    }

    @Test
    void adSyncRun_globalAdminOnly_conflicts() {
        assertThatThrownBy(() -> c.adSyncRun(Map.of("dry_run", true), audit(), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> c.adSyncRun(null, scopedManager(List.of(1L)), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);

        when(adSync.ldapConfigured()).thenReturn(false);
        ResponseEntity<Map<String, Object>> nc = c.adSyncRun(null, globalAdmin(), new MockHttpServletRequest());
        assertThat(nc.getStatusCode().value()).isEqualTo(409);
        assertThat(nc.getBody()).containsEntry("code", "AD_SYNC_NOT_CONFIGURED");

        when(adSync.ldapConfigured()).thenReturn(true);
        when(adSync.startManual("admin", true)).thenReturn(false);
        assertThat(c.adSyncRun(Map.of("dry_run", true), globalAdmin(), new MockHttpServletRequest()).getBody())
                .containsEntry("code", "AD_SYNC_RUNNING");

        when(adSync.startManual("admin", false)).thenReturn(true);
        ResponseEntity<Map<String, Object>> ok = c.adSyncRun(Map.of(), globalAdmin(), new MockHttpServletRequest());
        assertThat(ok.getStatusCode().value()).isEqualTo(202);
        verify(audit).recordAction(eq("USER_AD_SYNC_RUN"), any(jakarta.servlet.http.HttpSession.class),
                any(jakarta.servlet.http.HttpServletRequest.class), eq("AD_SYNC"), anyString(), anyString());
    }

    @Test
    void adSyncStatus_globalViewers_canRunOnlyGlobalAdmin() {
        when(adSync.liveCron()).thenReturn("0 30 2 * * *");
        assertThat(c.adSyncStatus(audit()).getBody().get("data")).asInstanceOf(
                org.assertj.core.api.InstanceOfAssertFactories.MAP).containsEntry("can_run", false);
        assertThat(c.adSyncStatus(globalAdmin()).getBody().get("data")).asInstanceOf(
                org.assertj.core.api.InstanceOfAssertFactories.MAP).containsEntry("can_run", true);
        assertThatThrownBy(() -> c.adSyncStatus(scopedManager(List.of(1L)))).isInstanceOf(SecurityException.class);
    }

    @Test
    void adSyncDrift_scopedToVisibleTeams() {
        com.sitemonitor.model.AdAccountSyncRun run = new com.sitemonitor.model.AdAccountSyncRun();
        run.setId(3L);
        run.setDriftJson("x");
        run.setDriftCount(3);
        when(adSync.latestWithDrift()).thenReturn(run);
        when(adSync.parseList("x")).thenReturn(List.of(
                Map.of("id", 5, "username", "N5", "name", "A", "team_id", 1, "fields", List.of("email")),
                Map.of("id", 7, "username", "N7", "name", "B", "team_id", 2, "fields", List.of("title")),
                Map.of("id", 8, "username", "N8", "name", "C", "fields", List.of("phone"))));
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) c.adSyncDrift(scopedManager(List.of(1L))).getBody().get("data");
        assertThat((List<?>) d.get("rows")).hasSize(1);
        assertThat(d.get("truncated")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        Map<String, Object> all = (Map<String, Object>) c.adSyncDrift(globalAdmin()).getBody().get("data");
        assertThat((List<?>) all.get("rows")).hasSize(3);
        verify(perms, times(2)).require(any(jakarta.servlet.http.HttpSession.class), eq("users.list"), eq("view"));
    }
}
