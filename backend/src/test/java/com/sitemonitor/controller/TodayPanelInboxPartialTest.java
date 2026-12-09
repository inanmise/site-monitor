package com.sitemonitor.controller;

import com.sitemonitor.service.InboxService;
import com.sitemonitor.service.OpenAlertsSummaryService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.TodayPanelService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * "Bilinmeyen ≠ yok" (2026-12-10, D1): {@code /api/me/inbox} bazı görev türlerini okuyamazsa yanıta eklemeli
 * {@code tasks_partial} + {@code tasks_unreadable} girer; her şey okunduysa yanıt BUGÜNKÜYLE birebir ({@code success, data}).
 */
class TodayPanelInboxPartialTest {

    private TodayPanelController controller(InboxService inbox) {
        PermissionService perms = mock(PermissionService.class);
        when(perms.allows(any(jakarta.servlet.http.HttpSession.class), anyString(), anyString())).thenReturn(true);
        return new TodayPanelController(mock(TodayPanelService.class), inbox, perms, mock(OpenAlertsSummaryService.class));
    }

    private static MockHttpSession session() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("username", "u42");
        s.setAttribute("userId", 42L);
        s.setAttribute("systemRole", "USER");
        s.setAttribute("viewTeamIds", List.of(1L));
        return s;
    }

    @Test
    @DisplayName("okunamayan görev türü → tasks_partial + kodlar; hepsi okunduysa yalnız success + data")
    void partialFlagOnlyWhenUnreadable() {
        InboxService inbox = mock(InboxService.class);
        when(inbox.buildWithStatus(any(), any(), anyString(), anyBoolean(), any(), any()))
                .thenReturn(new InboxService.Built(List.of(), List.of("approval_pending", "oncall_upcoming")));
        Map<String, Object> body = controller(inbox).inbox(session(), "current", 0, 25).getBody();
        assertThat(body).containsEntry("success", true).containsEntry("tasks_partial", true)
                .containsEntry("tasks_unreadable", List.of("approval_pending", "oncall_upcoming"));
        assertThat((List<?>) body.get("data")).isEmpty();

        InboxService ok = mock(InboxService.class);
        when(ok.buildWithStatus(any(), any(), anyString(), anyBoolean(), any(), any()))
                .thenReturn(new InboxService.Built(List.of(), List.of()));
        Map<String, Object> clean = controller(ok).inbox(session(), "current", 0, 25).getBody();
        assertThat(clean).containsOnlyKeys("success", "data");
    }
}
