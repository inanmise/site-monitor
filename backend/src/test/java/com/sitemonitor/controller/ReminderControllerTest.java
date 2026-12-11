package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.reminder.ReminderService;
import com.sitemonitor.service.reminder.ReminderService.ImageHead;
import com.sitemonitor.service.reminder.ReminderService.Viewer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Hatırlatma ucu: izin kapısı, görüntüleyici kapsamı (paylaşım / 7/24 açmaz), görsel kotası iadesi, ETag, denetim. */
class ReminderControllerTest {

    ReminderService svc = mock(ReminderService.class);
    PermissionService perms = mock(PermissionService.class);
    AuditService audit = mock(AuditService.class);
    ReminderController ctl;
    MockHttpSession session;

    @BeforeEach
    void setUp() {
        ctl = new ReminderController(svc, perms, audit);
        session = new MockHttpSession();
        session.setAttribute("userId", 7L);
        session.setAttribute("username", "alice");
        session.setAttribute("systemRole", "USER");
        session.setAttribute("viewTeamIds", List.of(1L));
        session.setAttribute("memberTeamIds", List.of(1L));
        session.setAttribute("grantViewTeamIds", List.of(9L));     // paylaşım: genişletmez
        session.setAttribute("nocOperator", true);                  // 7/24: genişletmez
        when(perms.allows(any(jakarta.servlet.http.HttpSession.class), eq("reminders.read"), eq("view"))).thenReturn(true);
        when(perms.allows(any(jakarta.servlet.http.HttpSession.class), eq("reminders.manage"), eq("edit"))).thenReturn(true);
    }

    @Test
    @DisplayName("okuma izni yoksa 403 (SecurityException), servis çağrılmaz")
    void noPermission() {
        when(perms.allows(any(jakarta.servlet.http.HttpSession.class), eq("reminders.read"), eq("view"))).thenReturn(false);
        assertThatThrownBy(() -> ctl.list(session)).isInstanceOf(SecurityException.class);
        verify(svc, never()).list(any());
    }

    @Test
    @DisplayName("görüntüleyici: kendi takımları; paylaşım ve 7/24 takımı yok; global yönetici sınırsız")
    void viewerScope() {
        when(svc.list(any())).thenReturn(Map.of());
        ctl.list(session);
        ArgumentCaptor<Viewer> v = ArgumentCaptor.forClass(Viewer.class);
        verify(svc).list(v.capture());
        assertThat(v.getValue().readTeams()).containsExactly(1L);
        assertThat(v.getValue().writeTeams()).containsExactly(1L);
        assertThat(v.getValue().canManage()).isTrue();

        MockHttpSession admin = new MockHttpSession();
        admin.setAttribute("userId", 1L);
        admin.setAttribute("systemRole", "ADMIN");
        Viewer gv = ReminderController.buildViewer(admin, true, null);
        assertThat(gv.readTeams()).isNull();
        assertThat(gv.writeTeams()).isNull();

        MockHttpSession auditor = new MockHttpSession();
        auditor.setAttribute("userId", 2L);
        auditor.setAttribute("systemRole", "AUDIT");
        Viewer av = ReminderController.buildViewer(auditor, false, null);
        assertThat(av.readTeams()).isNull();
        assertThat(av.writeTeams()).isEmpty();
        assertThat(av.canManage()).isFalse();
    }

    @Test
    @DisplayName("yazma uçları denetim kaydı yazar")
    void writesAreAudited() {
        when(svc.create(any(), any())).thenReturn(Map.of("id", 5L, "title", "x"));
        ctl.create(Map.of("owner_type", "USER", "title", "x"), session);
        verify(audit).recordAction(eq("REMINDER_CREATE"), eq(session), eq("REMINDER"), eq("5"), anyString(), any());
        ctl.delete(5L, session);
        verify(audit).recordAction(eq("REMINDER_DELETE"), eq(session), eq("REMINDER"), eq("5"), anyString(), any());
        when(svc.deleteList(any(), eq(3L))).thenReturn(2);
        ResponseEntity<Map<String, Object>> r = ctl.deleteList(3L, session);
        assertThat(((Map<?, ?>) r.getBody().get("data")).get("moved")).isEqualTo(2);
        verify(audit).recordAction(eq("REMINDER_LIST_DELETE"), eq(session), eq("REMINDER_LIST"), eq("3"), anyString(), any());
    }

    @Test
    @DisplayName("reddedilen görsel yüklemesi dakika hakkını geri verir; sınır 429")
    void uploadRefundAndLimit() throws Exception {
        MockMultipartFile f = new MockMultipartFile("file", "a.png", "image/png", new byte[]{1, 2, 3});
        when(svc.uploadImage(any(), anyLong(), any(), any()))
                .thenThrow(new CodedConflictException("REMINDER_IMAGE_LIMIT", "dolu"));
        for (int i = 0; i < 40; i++) {
            assertThatThrownBy(() -> ctl.uploadImage(1L, f, session)).isInstanceOf(CodedConflictException.class);
        }
        // 40 reddedilen deneme hakkı tüketmedi: şimdi başarılı yükleme geçer
        org.mockito.Mockito.reset(svc);
        when(svc.uploadImage(any(), anyLong(), any(), any())).thenReturn(Map.of("id", 1L, "size_bytes", 3));
        for (int i = 0; i < ReminderController.UPLOADS_PER_MINUTE; i++) {
            assertThat(ctl.uploadImage(1L, f, session).getStatusCode().value()).isEqualTo(200);
        }
        assertThat(ctl.uploadImage(1L, f, session).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    @DisplayName("görsel ETag: kimlik + boyut + oluşturma anı; eşleşince 304 ve bayt okunmaz")
    void imageEtag() {
        when(svc.imageHead(any(), eq(4L))).thenReturn(new ImageHead(1L, "image/png", 10, "2027-03-01T10:00:00Z"));
        String etag = ReminderController.imageEtag(4L, 10, "2027-03-01T10:00:00Z");
        assertThat(etag).isEqualTo("\"rm-img-4-10-" + java.time.Instant.parse("2027-03-01T10:00:00Z").toEpochMilli() + "\"");
        ResponseEntity<byte[]> r = ctl.image(4L, etag, session);
        assertThat(r.getStatusCode().value()).isEqualTo(304);
        verify(svc, never()).imageData(anyLong());
        when(svc.imageData(4L)).thenReturn(new byte[10]);
        ResponseEntity<byte[]> full = ctl.image(4L, null, session);
        assertThat(full.getStatusCode().value()).isEqualTo(200);
        assertThat(full.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        // yeniden kullanılan kimlik (başka an) eski önbelleği vermez
        assertThat(ReminderController.imageEtag(4L, 10, "2027-03-02T10:00:00Z")).isNotEqualTo(etag);
    }
}
