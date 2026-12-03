package com.sitemonitor.controller;

import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RegistrableCoverageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpSession;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** S1 madde 3 — kayıt alanı kapsaması ucu: izin kapısı, görüş kapsamı, oluşturma takımı kuralı, okuma hatası 503. */
class RegistrableCoverageControllerTest {

    private RegistrableCoverageService service;
    private PermissionService permissions;
    private RegistrableCoverageController controller;

    @BeforeEach
    void setUp() {
        service = mock(RegistrableCoverageService.class);
        permissions = mock(PermissionService.class);
        controller = new RegistrableCoverageController(service, permissions);
        when(service.view(any(), any(), any(), anyBoolean(), any(Instant.class))).thenReturn(Map.of("items", List.of()));
    }

    private static MockHttpSession globalAdmin() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "ADMIN");
        return s;
    }

    private static MockHttpSession scopedUser() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", List.of(3L));
        s.setAttribute("teamId", 3L);
        return s;
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Predicate<Long>>[] captureView(boolean fresh) {
        ArgumentCaptor<Predicate<Long>> see = ArgumentCaptor.forClass(Predicate.class);
        ArgumentCaptor<Predicate<Long>> create = ArgumentCaptor.forClass(Predicate.class);
        ArgumentCaptor<Predicate<Long>> own = ArgumentCaptor.forClass(Predicate.class);
        verify(service).view(see.capture(), create.capture(), own.capture(), eq(fresh), any(Instant.class));
        return new ArgumentCaptor[] {see, create, own};
    }

    @Test
    @DisplayName("izin yoksa servis hiç çağrılmaz (inventory.list/view)")
    void requiresInventoryList() {
        MockHttpSession s = scopedUser();
        doThrow(new SecurityException("no")).when(permissions).require(s, "inventory.list", "view");
        assertThatThrownBy(() -> controller.coverage(false, s)).isInstanceOf(SecurityException.class);
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("org geneli görüntüleyici: görüş süzgeci yok; oluşturma izinle, takımsız satırda asla")
    void globalViewer() {
        MockHttpSession s = globalAdmin();
        when(permissions.allows(s, "monitoring.crud", "edit")).thenReturn(true);
        ResponseEntity<Map<String, Object>> res = controller.coverage(true, s);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).containsEntry("success", true);
        var caps = captureView(true);
        assertThat(caps[0].getValue()).isNull();
        assertThat(caps[1].getValue().test(7L)).isTrue();
        assertThat(caps[1].getValue().test(null)).isFalse();
    }

    @Test
    @DisplayName("kapsamlı kullanıcı: yalnız kendi takımını görür; monitoring.crud yoksa oluşturma önerilmez")
    void scopedUserWithoutCreate() {
        MockHttpSession s = scopedUser();
        when(permissions.allows(s, "monitoring.crud", "edit")).thenReturn(false);
        controller.coverage(false, s);
        var caps = captureView(false);
        assertThat(caps[0].getValue().test(3L)).isTrue();
        assertThat(caps[0].getValue().test(4L)).isFalse();
        assertThat(caps[1].getValue()).isNull();
    }

    @Test
    @DisplayName("kapsamlı kullanıcı + monitoring.crud: yalnız yazabildiği takımda oluşturma")
    void scopedUserCreateOnlyOwnTeam() {
        MockHttpSession s = scopedUser();
        when(permissions.allows(s, "monitoring.crud", "edit")).thenReturn(true);
        controller.coverage(false, s);
        var caps = captureView(false);
        assertThat(caps[1].getValue().test(3L)).isTrue();
        assertThat(caps[1].getValue().test(4L)).isFalse();
    }

    @Test
    @DisplayName("S1 inceleme L8: yalnız erişim paylaşımıyla (EDIT) yazılan takım oluşturulabilir ama 'kendi' değil — 7/24 sorusu sorulmasın")
    void grantOnlyTeamIsNotOwn() {
        MockHttpSession s = scopedUser();
        s.setAttribute("memberTeamIds", List.of(3L));
        s.setAttribute("manageTeamIds", List.of());
        for (String a : List.of(com.sitemonitor.controller.SessionScope.ATTR_GRANT_VIEW, com.sitemonitor.controller.SessionScope.ATTR_GRANT_EXECUTE,
                com.sitemonitor.controller.SessionScope.ATTR_GRANT_EDIT)) {
            s.setAttribute(a, new java.util.ArrayList<>(List.of(5L)));
        }
        when(permissions.allows(s, "monitoring.crud", "edit")).thenReturn(true);
        controller.coverage(false, s);
        var caps = captureView(false);
        assertThat(caps[1].getValue().test(5L)).isTrue();    // paylaşımla oluşturabilir
        assertThat(caps[2].getValue().test(5L)).isFalse();   // ama kendi takımı değil
        assertThat(caps[2].getValue().test(3L)).isTrue();
        assertThat(caps[2].getValue().test(null)).isFalse();
    }

    @Test
    @DisplayName("okuma hatası 503 DB_UNAVAILABLE — asla boş başarı (\"her şey izleniyor\") değil")
    void readFailureIs503() {
        when(service.view(any(), any(), any(), anyBoolean(), any(Instant.class))).thenThrow(new IllegalStateException("db down"));
        ResponseEntity<Map<String, Object>> res = controller.coverage(false, globalAdmin());
        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(res.getBody()).containsEntry("success", false).containsEntry("code", "DB_UNAVAILABLE");
        assertThat((String) res.getBody().get("error")).doesNotContain("db down");
        verify(permissions, never()).require(any(MockHttpSession.class), eq("monitoring.crud"), any());
    }
}
