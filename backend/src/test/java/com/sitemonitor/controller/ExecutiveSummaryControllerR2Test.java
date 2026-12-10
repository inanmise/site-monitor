package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.report.executive.ExecutiveSummaryDeliveryService;
import com.sitemonitor.service.report.executive.ExecutiveSummaryNoteService;
import com.sitemonitor.service.report.executive.ExecutiveSummarySamples;
import com.sitemonitor.service.report.executive.ExecutiveSummaryService;
import com.sitemonitor.service.report.executive.ExecutiveSummarySettings;
import com.sitemonitor.service.report.executive.ExecutiveTrendService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpSession;

import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * R2 (2026-12-10) uçları: ay notu ve "Onayla ve gönder" yalnız kapsamın yapılandırıcısı (kurum = global yönetici);
 * değişmeyen not denetim yazmaz; bekleyen olmayan ay 409; 12 aylık eğilim özetle aynı erişimde.
 */
class ExecutiveSummaryControllerR2Test {

    private final ExecutiveSummaryService service = mock(ExecutiveSummaryService.class);
    private final ExecutiveSummaryDeliveryService delivery = mock(ExecutiveSummaryDeliveryService.class);
    private final ExecutiveSummarySettings settings = mock(ExecutiveSummarySettings.class);
    private final PermissionService perms = mock(PermissionService.class);
    private final AuditService audit = mock(AuditService.class);
    private final ExecutiveSummaryNoteService notes = mock(ExecutiveSummaryNoteService.class);
    private final ExecutiveTrendService trend = mock(ExecutiveTrendService.class);
    private ExecutiveSummaryController c;

    @BeforeEach
    void setUp() {
        c = new ExecutiveSummaryController(service, delivery, settings, perms, audit);
        c.setNoteService(notes);
        c.setTrendService(trend);
        when(service.parseMonth(any())).thenReturn(YearMonth.of(2026, 9));
        when(service.defaultMonth()).thenReturn(YearMonth.of(2026, 9));
        when(service.currentMonth()).thenReturn(YearMonth.of(2026, 10));
        when(service.get(any(), anyBoolean(), anyBoolean())).thenReturn(ExecutiveSummarySamples.quiet());
        when(service.months()).thenReturn(List.of());
        when(notes.view(any(), any())).thenAnswer(i -> new LinkedHashMap<>(Map.of("text", "", "version", 0)));
        when(trend.trend(any(), any())).thenReturn(Map.of("months", List.of()));
    }

    private static MockHttpSession session(String role, List<Long> viewTeamIds) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", true);
        s.setAttribute("username", "kullanici");
        s.setAttribute("displayName", "Ayşe Yılmaz");
        s.setAttribute("systemRole", role);
        if (viewTeamIds != null) s.setAttribute("viewTeamIds", viewTeamIds);
        return s;
    }

    @Test
    @DisplayName("not: AUDIT / USER okuyamaz ve yazamaz; global yönetici okur")
    void noteGate() {
        for (MockHttpSession s : List.of(session("AUDIT", null), session("USER", List.of(1L)))) {
            assertThatThrownBy(() -> c.note(null, null, s)).isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> c.saveNote(Map.of("text", "x"), s)).isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> c.approveReview(Map.of(), s)).isInstanceOf(SecurityException.class);
        }
        verify(notes, never()).save(any(), any(), any(), any(), any());
        ResponseEntity<Map<String, Object>> r = c.note("2026-09", null, session("ADMIN", null));
        assertThat(r.getBody()).containsEntry("success", true);
    }

    @Test
    @DisplayName("not yazımı: değişirse denetim (yalnız uzunluk); değişmezse denetim yok; metin dışı / sayı dışı sürüm 400")
    void saveNote() {
        MockHttpSession s = session("ADMIN", null);
        when(notes.save(isNull(), eq(YearMonth.of(2026, 9)), eq("Bu ay iyi geçti."), eq(3L), anyString())).thenReturn(true);
        ResponseEntity<Map<String, Object>> r = c.saveNote(Map.of("month", "2026-09", "text", "Bu ay iyi geçti.", "version", 3), s);
        assertThat(r.getBody()).containsEntry("success", true);
        verify(audit).recordAction(eq("EXECUTIVE_SUMMARY_NOTE_SAVE"), any(HttpSession.class), eq("REPORT"),
                eq("executive-summary"), argThat(d -> d.contains("\"chars\"") && !d.contains("iyi geçti")), isNull());

        reset(audit);
        when(notes.save(any(), any(), any(), any(), any())).thenReturn(false);
        c.saveNote(Map.of("month", "2026-09", "text", "Bu ay iyi geçti.", "version", 4), s);
        verifyNoInteractions(audit);

        assertThatThrownBy(() -> c.saveNote(Map.of("text", 42), s))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class);
        assertThatThrownBy(() -> c.saveNote(Map.of("text", "a", "version", "eski"), s))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class);
    }

    @Test
    @DisplayName("onay: beklemeyen ay 409 EXECUTIVE_REVIEW_NOT_PENDING (denetim yok); bekleyen ay gönderilir + denetim")
    void approve() {
        MockHttpSession s = session("ADMIN", null);
        when(delivery.approve(isNull(), any(), anyString())).thenReturn(new ExecutiveSummaryDeliveryService.Result(
                ExecutiveSummaryDeliveryService.NOT_AWAITING, "2026-09", 0, 0, null));
        assertThatThrownBy(() -> c.approveReview(Map.of("month", "2026-09"), s))
                .isInstanceOf(GlobalExceptionHandler.CodedConflictException.class)
                .hasFieldOrPropertyWithValue("code", "EXECUTIVE_REVIEW_NOT_PENDING");
        verifyNoInteractions(audit);

        when(delivery.approve(isNull(), any(), anyString())).thenReturn(new ExecutiveSummaryDeliveryService.Result(
                "SENT", "2026-09", 3, 1, null));
        ResponseEntity<Map<String, Object>> r = c.approveReview(Map.of("month", "2026-09"), s);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        verify(audit).recordAction(eq("EXECUTIVE_SUMMARY_REVIEW_APPROVE"), any(HttpSession.class), eq("REPORT"),
                eq("executive-summary"), anyString(), isNull());
    }

    @Test
    @DisplayName("eğilim: AUDIT okur; kapsamlı müdür kurum eğilimini okuyamaz; servis yoksa 404")
    void trendGate() {
        ResponseEntity<Map<String, Object>> r = c.trend("2026-09", null, session("AUDIT", null));
        assertThat(r.getBody()).containsEntry("success", true);
        verify(trend).trend(null, YearMonth.of(2026, 9));
        assertThatThrownBy(() -> c.trend(null, null, session("USER", List.of(1L)))).isInstanceOf(SecurityException.class);
        c.setTrendService(null);
        assertThatThrownBy(() -> c.trend(null, null, session("ADMIN", null))).isInstanceOf(NoSuchElementException.class);
    }

    @Test
    @DisplayName("özet: yapılandırıcıya gözden geçirme durumu + not düzenleme; AUDIT'e yok; not özete eklenir")
    void summaryCarriesReviewForConfigurer() {
        when(delivery.reviewInfo(isNull(), any())).thenReturn(Map.of("enabled", true, "awaiting", false));
        ResponseEntity<Map<String, Object>> admin = c.summary("2026-09", null, null, session("ADMIN", null));
        assertThat(admin.getBody()).containsKey("review").containsEntry("can_edit_note", true);
        verify(notes).noteFor(isNull(), eq(YearMonth.of(2026, 9)));
        ResponseEntity<Map<String, Object>> auditor = c.summary("2026-09", null, null, session("AUDIT", null));
        assertThat(auditor.getBody()).doesNotContainKey("review").doesNotContainKey("can_edit_note");
    }
}
