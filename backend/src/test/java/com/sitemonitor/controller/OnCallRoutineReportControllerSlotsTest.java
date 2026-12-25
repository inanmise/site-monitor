package com.sitemonitor.controller;

import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineAuditReportService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineManagerService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportCodes;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;

import java.time.LocalDate;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Denetim izi raporu pod geneli eşzamanlılık sınırı (2026-12-11 inceleme #7): her rapor ≤ 20 000 satırı ve PDF'i bellekte
 * tutar; pod başına en çok {@link OnCallRoutineReportCodes#AUDIT_POD_SLOTS} rapor aynı anda hazırlanır. Dolu → 429
 * {@code AUDIT_REPORT_BUSY}, kişinin dakikalık hakkı harcanmaz.
 */
class OnCallRoutineReportControllerSlotsTest {

    @Test
    @DisplayName("pod yuvaları doluyken 429 AUDIT_REPORT_BUSY; build çağrılmaz, dakikalık hak iade edilir")
    void podSlotsBusy() throws Exception {
        OnCallRoutineService svc = mock(OnCallRoutineService.class);
        when(svc.today()).thenReturn(LocalDate.parse("2026-11-26"));
        when(svc.ctx(anyLong())).thenReturn(mock(OnCallRoutineService.TeamCtx.class));
        OnCallRoutineAuditReportService audits = mock(OnCallRoutineAuditReportService.class);
        when(audits.build(any(), any(), any(), any(), any())).thenReturn(new OnCallRoutineAuditReportService.Built(
                "ORA-20261126-ABCDEF12", new byte[] { 37, 80, 68, 70 }, "r.pdf", "ab".repeat(32), "cd".repeat(32), 1, 0));
        PermissionService perms = mock(PermissionService.class);
        when(perms.allows(any(jakarta.servlet.http.HttpSession.class), anyString(), anyString())).thenReturn(true);
        OnCallRoutineReportController c = new OnCallRoutineReportController(svc, mock(OnCallRoutineManagerService.class),
                audits, mock(OnCallRoutineReportStore.class), perms, mock(AuditService.class));
        c.auditSlotWaitMs = 0;
        assertThat(OnCallRoutineReportCodes.AUDIT_POD_SLOTS).isGreaterThanOrEqualTo(1);
        c.auditSlots.acquire(OnCallRoutineReportCodes.AUDIT_POD_SLOTS);

        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "ADMIN");
        s.setAttribute("username", "yonetici");
        for (int i = 0; i < OnCallRoutineReportCodes.AUDIT_PER_MINUTE + 2; i++) {
            ResponseEntity<?> busy = c.auditTrail(7L, "2026-11-20", "2026-11-26", s, new MockHttpServletRequest());
            assertThat(busy.getStatusCode().value()).isEqualTo(429);
            assertThat(((Map<?, ?>) busy.getBody()).get("code")).isEqualTo("AUDIT_REPORT_BUSY");
        }
        verify(audits, never()).build(any(), any(), any(), any(), any());

        // Yuvalar boşalınca rapor üretilir: önceki reddedilenler dakikalık hakkı yememiştir
        c.auditSlots.release(OnCallRoutineReportCodes.AUDIT_POD_SLOTS);
        ResponseEntity<?> ok = c.auditTrail(7L, "2026-11-20", "2026-11-26", s, new MockHttpServletRequest());
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        verify(audits, times(1)).build(any(), any(), any(), any(), any());
        assertThat(c.auditSlots.availablePermits()).isEqualTo(OnCallRoutineReportCodes.AUDIT_POD_SLOTS);
    }

    @Test
    @DisplayName("yönetici panosu hesaplanamadı (görüntü yok) → 503 ROUTINE_MANAGER_UNAVAILABLE + Retry-After, boş pano uydurulmaz")
    void managerBoardUnavailableIs503() {
        OnCallRoutineManagerService manager = mock(OnCallRoutineManagerService.class);
        when(manager.snapshot(anyLong())).thenReturn(null);
        OnCallRoutineReportController c = new OnCallRoutineReportController(mock(OnCallRoutineService.class), manager,
                mock(OnCallRoutineAuditReportService.class), mock(OnCallRoutineReportStore.class),
                mock(PermissionService.class), mock(AuditService.class));
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "ADMIN");
        s.setAttribute("username", "yonetici");
        ResponseEntity<Map<String, Object>> r = c.managerBoard(null, s);
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(r.getBody()).containsEntry("code", "ROUTINE_MANAGER_UNAVAILABLE").containsEntry("success", false);
        assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("5");
        verify(manager, never()).view(any(), any());
        assertThat(OnCallRoutineReportCodes.ERROR_CODES).contains("ROUTINE_MANAGER_UNAVAILABLE");
    }
}
