package com.sitemonitor.service.noise;

import com.sitemonitor.repository.PermissionGrantRepository;
import com.sitemonitor.service.PermissionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * İ2 §7 otomatik devam (inceleme 2026-12-03, ŞÜPHELİ-4): iç sistem oturumu yetki matrisinden BAĞIMSIZ yalnız tekil güncelleme
 * uçlarının iznini alır; başka hiçbir izin verilmez ve sıradan bir ADMIN oturumu bu ayrıcalığı taklit edemez.
 */
class SystemHttpSessionPermissionTest {

    /** Boş matris: ADMIN satırının hiçbir izni yok (yönetici matristen kapatmış gibi). */
    private final PermissionService permissions = new PermissionService(mock(PermissionGrantRepository.class));

    @Test
    @DisplayName("matris kapalıyken iç oturum yalnız monitoring.crud/edit ve monitoring.scripted/edit alır")
    void systemSessionGetsOnlyResumeGrants() {
        SystemHttpSession sys = new SystemHttpSession("SiteMonitor");
        assertThat(permissions.allows(sys, "monitoring.crud", "edit")).isTrue();
        assertThat(permissions.allows(sys, "monitoring.scripted", "edit")).isTrue();
        assertThat(permissions.allows(sys, "monitoring.crud", "view")).isFalse();
        assertThat(permissions.allows(sys, "monitoring.trigger", "execute")).isFalse();
        assertThat(permissions.allows(sys, "inventory.crud", "edit")).isFalse();
        assertThat(permissions.allows(sys, "sql_playground", "execute")).isFalse();
        assertThat(sys.grants(null, "edit")).isFalse();
        assertThat(sys.grants("monitoring.crud", null)).isFalse();
    }

    @Test
    @DisplayName("sıradan ADMIN oturumu (aynı öznitelikler) matris kapalıyken hiçbir izin almaz")
    void ordinaryAdminSessionIsNotPrivileged() {
        MockHttpSession admin = new MockHttpSession();
        admin.setAttribute("systemRole", "ADMIN");
        admin.setAttribute("username", SystemHttpSession.ACTOR);
        assertThat(permissions.allows(admin, "monitoring.crud", "edit")).isFalse();
        assertThat(permissions.allows(admin, "monitoring.scripted", "edit")).isFalse();
    }
}
