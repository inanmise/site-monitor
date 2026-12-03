package com.sitemonitor.controller;

import com.sitemonitor.service.GlobalSearchService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.techerror.TechErrorVisibilityService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Komut paletinin ek kaynak kapıları (2026-12-03, D1): her kaynak KENDİ okuma izniyle; izin yoksa o kaynakta arama yok,
 * izin varsa ilgili listenin kapsamı. İzin servisi yoksa (dilim testi) hiçbiri.
 */
class GlobalSearchExtrasScopeTest {

    private TechErrorVisibilityService previous;

    @org.junit.jupiter.api.BeforeEach
    void clear() { previous = TechErrorVisibilityService.current(); TechErrorVisibilityService.setCurrent(null); }

    @AfterEach
    void reset() { TechErrorVisibilityService.setCurrent(previous); }

    private static MockHttpSession user(Long... teams) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "sre1");
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", new ArrayList<>(List.of(teams)));
        return s;
    }

    private static MockHttpSession admin() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "admin");
        s.setAttribute("systemRole", "ADMIN");
        return s;
    }

    private static GlobalSearchController controller(PermissionService perms) {
        GlobalSearchController c = new GlobalSearchController(mock(GlobalSearchService.class));
        ReflectionTestUtils.setField(c, "permissionService", perms);
        return c;
    }

    private static PermissionService allow(String... keys) {
        PermissionService p = mock(PermissionService.class);
        for (String k : keys) when(p.allows(any(jakarta.servlet.http.HttpSession.class), eq(k), eq("view"))).thenReturn(true);
        return p;
    }

    @Test
    @DisplayName("izin yok → hiçbir ek kaynak aranmaz; izin servisi yok → hiçbiri")
    void noPermissionNoExtras() {
        GlobalSearchService.Extras e = controller(mock(PermissionService.class)).extras(user(1L));
        assertThat(e.alarms()).isFalse();
        assertThat(e.maintenance()).isFalse();
        assertThat(e.channels()).isFalse();
        assertThat(controller(null).extras(user(1L))).isEqualTo(GlobalSearchService.Extras.NONE);
    }

    @Test
    @DisplayName("takım kullanıcısı: alarm ve bakım görüş + paylaşım takımları, kanal kendi + paylaşım takımları; global yönetici tümü (null)")
    void scopesFollowTheirLists() {
        PermissionService p = allow("alerts.read", "maintenance.view", "tech_error_reports.read");
        MockHttpSession u = user(3L);
        u.setAttribute(SessionScope.ATTR_GRANT_VIEW, new ArrayList<>(List.of(9L)));
        GlobalSearchService.Extras e = controller(p).extras(u);
        assertThat(e.alarms()).isTrue();
        assertThat(e.alarmTeams()).containsExactlyInAnyOrder(3L, 9L);
        assertThat(e.maintenance()).isTrue();
        assertThat(e.maintenanceTeams()).containsExactlyInAnyOrder(3L, 9L);
        assertThat(e.channels()).isTrue();
        assertThat(e.channelTeams()).contains(3L, 9L);
        GlobalSearchService.Extras a = controller(p).extras(admin());
        assertThat(a.alarmTeams()).isNull();
        assertThat(a.maintenanceTeams()).isNull();
        assertThat(a.channelTeams()).isNull();
    }

    @Test
    @DisplayName("kanal modülü takıma kapalıysa kanal araması yapılmaz (izin olsa bile)")
    void channelModuleHidden() {
        TechErrorVisibilityService v = mock(TechErrorVisibilityService.class);
        when(v.sessionSees(any())).thenReturn(false);
        TechErrorVisibilityService.setCurrent(v);
        GlobalSearchService.Extras e = controller(allow("tech_error_reports.read")).extras(user(3L));
        assertThat(e.channels()).isFalse();
        assertThat(e.channelTeams()).isNull();
    }
}
