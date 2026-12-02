package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.WeeklyReportFactsService;
import com.sitemonitor.service.WeeklyReportService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Haftalık rapor zenginleştirme uçları (2026-11-26, P1 / P3 / P4 / P6 / P12 / P14 / P15): liste / detay bayrakları,
 * geri çekme, alıcı önizlemesi, sistemden ekle, öneri alanları ve onay bağlantısı sayfası (dil, geri çekilmiş rapor,
 * erişilebilir etiket).
 */
@WebMvcTest(WeeklyReportController.class)
class WeeklyReportControllerEnrichmentTest {

    @Autowired MockMvc mvc;

    // AuthInterceptor bağımlılıkları — @WebMvcTest zorunlu seti
    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;

    @MockitoBean WeeklyReportService service;
    @MockitoBean com.sitemonitor.service.WeeklyReportReminderService reminderService;
    @MockitoBean AuditService auditService;
    @MockitoBean com.sitemonitor.service.WeeklyReportKpiService kpiService;
    @MockitoBean com.sitemonitor.service.MonitoringWeeklyStatsService monitoringStatsService;
    @MockitoBean com.sitemonitor.service.PermissionService permissionService;
    @MockitoBean com.sitemonitor.service.AppSettingsService appSettings;
    @MockitoBean com.sitemonitor.repository.IncidentRecordRepository incidentRepo;
    @MockitoBean com.sitemonitor.repository.TeamRepository teamRepo;
    @MockitoBean com.sitemonitor.service.WeeklyReportTeamInfoService teamInfoService;
    @MockitoBean WeeklyReportFactsService factsService;   // P15 (isteğe bağlı alan)

    private static WeeklyReport report(Long id, Long teamId, String status) {
        WeeklyReport r = new WeeklyReport();
        r.setId(id); r.setTeamId(teamId); r.setReportYear(2026); r.setWeekNo(24);
        r.setWeekLabel("2026-W24 (8–12 Haziran 2026)");
        r.setStatus(status);
        r.setContentJson("{\"version\":1}");
        r.setCreatedAt("2026-06-08T09:00:00");
        return r;
    }

    private MockHttpSession userSession() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "regularuser");
        s.setAttribute("displayName", "Regular User");
        s.setAttribute("userId", 42L);
        s.setAttribute("teamId", 2L);
        s.setAttribute("systemRole", "USER");
        return s;
    }

    /** Bayrak görünümü: verilen ayar + onay yetkisi, oturumdan kurulan GERÇEK aktörle (saf kurallar). */
    private void accessView(int graceDays, boolean ownTeamApprover) {
        when(service.accessView(any())).thenAnswer(inv -> new WeeklyReportService.AccessView(
                inv.getArgument(0), graceDays, Instant.now(), ownTeamApprover));
    }

    // ── Liste / detay bayrakları (P1 / P3 / P4) ──────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("liste: satırda can_approve / can_edit / can_withdraw / can_delete / rejected_at, kökte rejected_edit_days")
    void listCarriesFlags() throws Exception {
        WeeklyReport pending = report(1L, 2L, "PENDING_APPROVAL");
        WeeklyReport rejected = report(2L, 2L, "REJECTED"); rejected.setRejectedAt("2026-06-12T10:00:00");
        when(service.list(any(), any(), any())).thenReturn(List.of(pending, rejected));
        accessView(7, true);
        mvc.perform(get("/api/weekly-reports").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rejected_edit_days").value(7))
                .andExpect(jsonPath("$.data[0].can_approve").value(true))
                .andExpect(jsonPath("$.data[0].can_edit").value(false))
                .andExpect(jsonPath("$.data[0].can_delete").value(false))
                .andExpect(jsonPath("$.data[1].rejected_at").value("2026-06-12T10:00:00"))
                .andExpect(jsonPath("$.data[1].can_withdraw").value(false));
    }

    @Test
    @DisplayName("liste: bayrak görünümü okunamazsa bayrak ve rejected_edit_days YAZILMAZ (istemci bugünkü kural), liste düşmez")
    void listWithoutFlagsWhenUnreadable() throws Exception {
        when(service.list(any(), any(), any())).thenReturn(List.of(report(1L, 2L, "DRAFT")));
        when(service.accessView(any())).thenThrow(new IllegalStateException("db"));
        mvc.perform(get("/api/weekly-reports").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(1))
                .andExpect(jsonPath("$.data[0].can_edit").doesNotExist())
                .andExpect(jsonPath("$.data[0].can_delete").doesNotExist())
                .andExpect(jsonPath("$.rejected_edit_days").doesNotExist());
    }

    @Test
    @DisplayName("detay: bayraklar + edit_until + rejected_edit_days + onaylayıcılar (ad + tür, kimlik / e-posta YOK); kpi_snapshot sızmaz")
    void detailCarriesFlagsAndApprovers() throws Exception {
        WeeklyReport r = report(5L, 2L, "DRAFT");
        Instant rej = Instant.now().minusSeconds(86_400L);
        r.setRejectedAt(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC).format(rej));
        r.setKpiSnapshot("{\"v\":1}");
        when(service.get(eq(5L), any())).thenReturn(r);
        accessView(7, false);
        when(service.approvers(2L)).thenReturn(new WeeklyReportService.Approvers(List.of(
                new WeeklyReportService.Approver("Ayşe Yılmaz", "po"), new WeeklyReportService.Approver("", "po_contact")), 3));
        mvc.perform(get("/api/weekly-reports/5").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.can_edit").value(true))        // iade süresi içinde (hafta penceresi dışında)
                .andExpect(jsonPath("$.data.can_approve").value(false))
                .andExpect(jsonPath("$.data.can_withdraw").value(false))
                .andExpect(jsonPath("$.data.can_delete").value(false))
                .andExpect(jsonPath("$.data.rejected_edit_days").value(7))
                .andExpect(jsonPath("$.data.edit_until").isString())
                .andExpect(jsonPath("$.data.approvers[0].name").value("Ayşe Yılmaz"))
                .andExpect(jsonPath("$.data.approvers[0].kind").value("po"))
                .andExpect(jsonPath("$.data.approvers[1].kind").value("po_contact"))
                .andExpect(jsonPath("$.data.approvers[0].email").doesNotExist())
                .andExpect(jsonPath("$.data.approvers[0].id").doesNotExist())
                .andExpect(jsonPath("$.data.approvers_total").value(3))
                .andExpect(jsonPath("$.data.approvers_unreadable").doesNotExist())
                .andExpect(content().string(not(containsString("kpi_snapshot"))))
                .andExpect(content().string(not(containsString("kpiSnapshot"))));
    }

    @Test
    @DisplayName("detay: onaylayıcılar okunamazsa approvers null + approvers_unreadable (asla 'onaylayan yok'); detay düşmez")
    void detailApproversUnreadable() throws Exception {
        when(service.get(eq(5L), any())).thenReturn(report(5L, 2L, "PENDING_APPROVAL"));
        accessView(7, false);
        when(service.approvers(2L)).thenThrow(new DataAccessResourceFailureException("db"));
        mvc.perform(get("/api/weekly-reports/5").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.report.id").value(5))
                .andExpect(jsonPath("$.data.approvers").value(nullValue()))
                .andExpect(jsonPath("$.data.approvers_unreadable").value(true));
    }

    // ── Geri çekme (P3) ──────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("POST /{id}/withdraw: rapor döner, WEEKLY_REPORT_WITHDRAW denetimi (takım + hafta)")
    void withdrawAudited() throws Exception {
        when(service.withdraw(eq(5L), any())).thenReturn(report(5L, 2L, "DRAFT"));
        mvc.perform(post("/api/weekly-reports/5/withdraw").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DRAFT"));
        verify(auditService).recordAction(eq("WEEKLY_REPORT_WITHDRAW"), any(HttpSession.class), any(HttpServletRequest.class),
                eq("WEEKLY_REPORT"), eq("5"), contains("\"team_id\":2"));
    }

    @Test
    @DisplayName("POST /{id}/withdraw: yarış / durum değişti → 409 WEEKLY_REPORT_STATE_CHANGED + current_status; denetim YOK")
    void withdrawLostRace() throws Exception {
        when(service.withdraw(eq(5L), any())).thenThrow(new WeeklyReportService.StateChangedException(
                WeeklyReportService.lostMessage("withdraw", "APPROVED"), "APPROVED"));
        mvc.perform(post("/api/weekly-reports/5/withdraw").session(userSession()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("WEEKLY_REPORT_STATE_CHANGED"))
                .andExpect(jsonPath("$.current_status").value("APPROVED"));
        verify(auditService, never()).recordAction(eq("WEEKLY_REPORT_WITHDRAW"), any(HttpSession.class),
                any(HttpServletRequest.class), any(), any(), any());
    }

    @Test
    @DisplayName("POST /{id}/withdraw: weekly_reports.crud/edit izni yoksa 403, servis çağrılmaz; oturumsuz 401")
    void withdrawNeedsPermission() throws Exception {
        doThrow(new SecurityException("izin yok")).when(permissionService)
                .require(any(HttpSession.class), eq("weekly_reports.crud"), eq("edit"));
        mvc.perform(post("/api/weekly-reports/5/withdraw").session(userSession()))
                .andExpect(status().isForbidden());
        verify(service, never()).withdraw(any(), any());
        mvc.perform(post("/api/weekly-reports/5/withdraw")).andExpect(status().isUnauthorized());
    }

    // ── Alıcı önizlemesi (P12) ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("GET /{id}/recipients: servis önizlemesi aynen döner (okuma kapısı)")
    void recipientsPassThrough() throws Exception {
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("submit", Map.of("to", List.of(Map.of("name", "PO", "email", "po@x.com")), "cc", List.of(), "passive_hidden", 1));
        preview.put("problems", List.of("MANAGER_CONTACT_MISSING"));
        when(service.recipients(eq(5L), any())).thenReturn(preview);
        mvc.perform(get("/api/weekly-reports/5/recipients").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.submit.to[0].email").value("po@x.com"))
                .andExpect(jsonPath("$.data.submit.passive_hidden").value(1))
                .andExpect(jsonPath("$.data.problems[0]").value("MANAGER_CONTACT_MISSING"));
        verify(permissionService).require(any(HttpSession.class), eq("weekly_reports.read"), eq("view"));
    }

    // ── Sistemden ekle (P15) ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("GET /{id}/facts: tür satırları (null süre korunur); bilinmeyen tür 400 kind; okuma hatası 503 DB_UNAVAILABLE")
    void factsEndpoint() throws Exception {
        WeeklyReport r = report(5L, 2L, "DRAFT");
        when(service.get(eq(5L), any())).thenReturn(r);
        when(permissionService.allows(any(HttpSession.class), anyString(), anyString())).thenReturn(true);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 9L); row.put("title", "Olay"); row.put("duration_minutes", null); row.put("postmortem_status", null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kind", "incidents"); data.put("rows", List.of(row)); data.put("truncated", false);
        when(factsService.facts(r, "incidents")).thenReturn(data);
        mvc.perform(get("/api/weekly-reports/5/facts").param("kind", "incidents").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("incidents"))
                .andExpect(jsonPath("$.data.rows[0].id").value(9))
                .andExpect(jsonPath("$.data.rows[0].duration_minutes").value(nullValue()))
                .andExpect(jsonPath("$.data.rows[0].postmortem_status").value(nullValue()))
                .andExpect(jsonPath("$.data.truncated").value(false));

        mvc.perform(get("/api/weekly-reports/5/facts").param("kind", "nope").session(userSession()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.field").value("kind"));
        verify(factsService, never()).facts(any(), eq("nope"));

        when(factsService.facts(r, "outages")).thenThrow(new DataAccessResourceFailureException("db down"));
        mvc.perform(get("/api/weekly-reports/5/facts").param("kind", "outages").session(userSession()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DB_UNAVAILABLE"))
                .andExpect(content().string(not(containsString("db down"))));
    }

    @Test
    @DisplayName("O3: her tür KENDİ ekranının okuma iznini ister — izin yoksa sorgu koşmaz, {kind, hidden:true, reason:permission} (403 değil)")
    void factsHiddenWithoutKindPermission() throws Exception {
        WeeklyReport r = report(5L, 2L, "DRAFT");
        when(service.get(eq(5L), any())).thenReturn(r);
        when(permissionService.allows(any(HttpSession.class), anyString(), anyString())).thenReturn(true);
        when(permissionService.allows(any(HttpSession.class), eq("alerts.read"), eq("view"))).thenReturn(false);
        when(permissionService.allows(any(HttpSession.class), eq("incidents.view"), eq("view"))).thenReturn(false);
        when(permissionService.allows(any(HttpSession.class), eq("maintenance.view"), eq("view"))).thenReturn(false);
        when(permissionService.allows(any(HttpSession.class), eq("inventory.list"), eq("view"))).thenReturn(false);

        for (String kind : List.of("outages", "incidents", "maintenance", "renewals")) {
            mvc.perform(get("/api/weekly-reports/5/facts").param("kind", kind).session(userSession()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.kind").value(kind))
                    .andExpect(jsonPath("$.data.hidden").value(true))
                    .andExpect(jsonPath("$.data.reason").value("permission"))
                    .andExpect(jsonPath("$.data.rows").doesNotExist());
        }
        verify(factsService, never()).facts(any(), anyString());

        // izin açılınca aynı tür okunur (izin türe göre — rapor okuma izni yetmez)
        when(permissionService.allows(any(HttpSession.class), eq("alerts.read"), eq("view"))).thenReturn(true);
        when(factsService.facts(r, "outages")).thenReturn(Map.of("kind", "outages", "rows", List.of(), "truncated", false));
        mvc.perform(get("/api/weekly-reports/5/facts").param("kind", "outages").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hidden").doesNotExist())
                .andExpect(jsonPath("$.data.rows").isArray());
        // izin eşlemesi tek kaynak (servisteki tablo)
        org.assertj.core.api.Assertions.assertThat(WeeklyReportFactsService.KIND_PERMISSIONS)
                .containsOnlyKeys("incidents", "outages", "maintenance", "renewals");
    }

    @Test
    @DisplayName("GET /{id}/facts: raporu okuyamayan (servis 403 / 404) → sistem verisi hiç okunmaz")
    void factsNeedReportRead() throws Exception {
        when(service.get(eq(5L), any())).thenThrow(new SecurityException("başka takım"));
        mvc.perform(get("/api/weekly-reports/5/facts").param("kind", "incidents").session(userSession()))
                .andExpect(status().isForbidden());
        verify(factsService, never()).facts(any(), anyString());
    }

    // ── Öneriler (P14) ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("GET /{id}/suggestions: SLA ihlali + yayımlanmamış postmortem raporun ISO haftasıyla (İstanbul); okuma hatası incidents_error")
    void suggestionsIncidentCounts() throws Exception {
        when(service.get(eq(5L), any())).thenReturn(report(5L, 2L, "DRAFT"));
        // 2026-W24: Pazartesi 8 Haziran 00:00 İstanbul = 7 Haziran 21:00 UTC; bitiş bir hafta sonra
        when(incidentRepo.countWeeklySlaBreached(2L, "2026-06-07T21:00:00", "2026-06-14T21:00:00")).thenReturn(2L);
        when(incidentRepo.countWeeklyOpenPostmortems(2L, "2026-06-07T21:00:00", "2026-06-14T21:00:00")).thenReturn(1L);
        mvc.perform(get("/api/weekly-reports/5/suggestions").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sla_breached_incidents").value(2))
                .andExpect(jsonPath("$.data.open_postmortems").value(1))
                .andExpect(jsonPath("$.data.incidents_error").doesNotExist());

        when(incidentRepo.countWeeklySlaBreached(any(), anyString(), anyString())).thenThrow(new DataAccessResourceFailureException("db"));
        mvc.perform(get("/api/weekly-reports/5/suggestions").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.incidents_error").value(true))
                .andExpect(jsonPath("$.data.sla_breached_incidents").doesNotExist())
                .andExpect(jsonPath("$.data.open_postmortems").doesNotExist())
                .andExpect(jsonPath("$.data.open_incidents").value(0));
    }

    // ── Onay bağlantısı sayfası (P3 / P6) ────────────────────────────────────────────────────────────────────────────

    private static Map<String, Object> validStatus() {
        return Map.of("valid", true, "report_id", 5L, "team_name", "TakimA", "week_label", "2026-W24");
    }

    @Test
    @DisplayName("P6: sayfa dili Accept-Language ile (en → İngilizce metin + lang='en'); Türkçe varsayılan; iade nedeni gerçek <label for>")
    void linkPageLanguageAndLabel() throws Exception {
        when(service.approvalTokenStatus("T1")).thenReturn(validStatus());
        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "T1").header("Accept-Language", "en-US,en;q=0.9"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<html lang='en'>")))
                .andExpect(content().string(containsString("Approve the Report")))
                .andExpect(content().string(containsString("Reason for returning (optional)")))
                .andExpect(content().string(containsString("<label class='alt' for='wr-reason'>")))
                .andExpect(content().string(containsString("id='wr-reason'")))
                .andExpect(content().string(not(containsString("Raporu Onayla"))));
        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<html lang='tr'>")))
                .andExpect(content().string(containsString("Raporu Onayla")))
                .andExpect(content().string(containsString("İade nedeni (opsiyonel)")));
    }

    @Test
    @DisplayName("P3: geri çekilmiş raporun bağlantısı → nötr sayfa, form YOK, güvenlik olayı YOK (TR + EN)")
    void linkPageWithdrawn() throws Exception {
        when(service.approvalTokenStatus("T1")).thenReturn(Map.of(
                "valid", false, "reason", "withdrawn", "report_id", 5L, "team_name", "TakimA", "week_label", "2026-W24"));
        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("onaydan geri çekildi")))
                .andExpect(content().string(not(containsString("approve-link/confirm"))))
                .andExpect(content().string(not(containsString("approve-link/reject"))));
        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "T1").header("Accept-Language", "en"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("The team withdrew this report from approval")));
        verify(auditService, never()).recordSecurityEvent(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("P6: süresi dolmuş bağlantı çözüm yolunu söyler (geri çekip yeniden gönder ya da uygulamadan karar ver)")
    void linkPageExpiredTellsTheWay() throws Exception {
        when(service.approvalTokenStatus("T1")).thenReturn(Map.of(
                "valid", false, "reason", "expired", "report_id", 5L, "team_name", "TakimA", "week_label", "2026-W24"));
        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("geri çekip yeniden onaya")));
        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "T1").header("Accept-Language", "en"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Ask the team to withdraw the report and submit it again")));
    }

    @Test
    @DisplayName("P3: onay / iade POST'u geri çekmeye kaybederse → nötr 'geri çekildi' sayfası, güvenlik olayı ve karar denetimi YOK")
    void linkDecisionLostToWithdraw() throws Exception {
        when(service.approveViaToken("T1")).thenThrow(new WeeklyReportService.StateChangedException(
                WeeklyReportService.withdrawnLinkMessage(), "DRAFT"));
        mvc.perform(post("/api/weekly-reports/approve-link/confirm").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("onaydan geri çekildi")))
                .andExpect(content().string(not(containsString("Onay Başarısız"))));
        when(service.rejectViaToken(any(), any())).thenThrow(new WeeklyReportService.StateChangedException(
                WeeklyReportService.withdrawnLinkMessage(), "DRAFT"));
        mvc.perform(post("/api/weekly-reports/approve-link/reject").param("token", "T1").param("reason", "x"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("onaydan geri çekildi")))
                .andExpect(content().string(not(containsString("İade Başarısız"))));
        verify(auditService, never()).recordSecurityEvent(any(), any(), any(), any(), any(), any());
        verify(auditService, never()).recordTokenAction(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("P6: başarı sayfaları da istek dilinde (EN)")
    void linkResultPagesEnglish() throws Exception {
        when(service.approveViaToken("T1")).thenReturn(Map.of("data", report(5L, 2L, "APPROVED"), "mail_status", "SENT"));
        mvc.perform(post("/api/weekly-reports/approve-link/confirm").param("token", "T1").header("Accept-Language", "en"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("The report was approved.")))
                .andExpect(content().string(containsString("The report was e-mailed to the manager.")));
        when(service.rejectViaToken(any(), any())).thenReturn(Map.of("data", report(5L, 2L, "REJECTED"), "mail_status", "FAILED: x"));
        mvc.perform(post("/api/weekly-reports/approve-link/reject").param("token", "T1").header("Accept-Language", "en"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("The report was returned.")))
                .andExpect(content().string(not(containsString("FAILED: x"))));
    }

    // ── Sürüme bağlı karar / geri çekme gövdesi (inceleme O1 / D1) ──────────────────────────────────────────────────────

    @Test
    @DisplayName("O1 / D1: {version} gövdesi sürümlü servis çağrısına gider; gövdesiz / boş sürüm bugünkü çağrı")
    void versionBodyRoutesToBoundCall() throws Exception {
        when(service.approve(eq(5L), any(), eq(4))).thenReturn(Map.of("data", report(5L, 2L, "APPROVED"), "mail_status", "SENT"));
        mvc.perform(post("/api/weekly-reports/5/approve").session(userSession())
                        .contentType("application/json").content("{\"version\":4}"))
                .andExpect(status().isOk());
        verify(service).approve(eq(5L), any(), eq(4));

        when(service.approve(eq(6L), any())).thenReturn(Map.of("data", report(6L, 2L, "APPROVED"), "mail_status", "SENT"));
        mvc.perform(post("/api/weekly-reports/6/approve").session(userSession())).andExpect(status().isOk());
        mvc.perform(post("/api/weekly-reports/6/approve").session(userSession())
                        .contentType("application/json").content("{\"version\":\"  \"}"))
                .andExpect(status().isOk());
        verify(service, org.mockito.Mockito.times(2)).approve(eq(6L), any());

        when(service.reject(eq(5L), eq("eksik"), any(), eq(7))).thenReturn(report(5L, 2L, "REJECTED"));
        mvc.perform(post("/api/weekly-reports/5/reject").session(userSession())
                        .contentType("application/json").content("{\"note\":\"eksik\",\"version\":\"7\"}"))
                .andExpect(status().isOk());
        verify(service).reject(eq(5L), eq("eksik"), any(), eq(7));

        when(service.withdraw(eq(5L), any(), eq(3))).thenReturn(report(5L, 2L, "DRAFT"));
        mvc.perform(post("/api/weekly-reports/5/withdraw").session(userSession())
                        .contentType("application/json").content("{\"version\":3}"))
                .andExpect(status().isOk());
        verify(service).withdraw(eq(5L), any(), eq(3));
        verify(service, never()).withdraw(eq(5L), any());
    }

    @Test
    @DisplayName("O1: bozuk sürüm 400 VALIDATION_FAILED alan version — servis çağrılmaz (sessizce yok sayılmaz)")
    void invalidVersion400() throws Exception {
        for (String bad : List.of("{\"version\":-1}", "{\"version\":\"abc\"}", "{\"version\":1.5}", "{\"version\":\"12345678901\"}",
                "{\"version\":\"\u0664\"}", "{\"version\":true}", "{\"version\":[1]}")) {
            mvc.perform(post("/api/weekly-reports/5/approve").session(userSession())
                            .contentType("application/json").content(bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.field").value("version"));
        }
        mvc.perform(post("/api/weekly-reports/5/withdraw").session(userSession())
                        .contentType("application/json").content("{\"version\":-3}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("version"));
        verify(service, never()).approve(any(), any());
        verify(service, never()).approve(any(), any(), any());
        verify(service, never()).withdraw(any(), any(), any());
        // saf ayrıştırıcı
        org.assertj.core.api.Assertions.assertThat(WeeklyReportController.openedVersion(null)).isNull();
        org.assertj.core.api.Assertions.assertThat(WeeklyReportController.openedVersion(Map.of())).isNull();
        org.assertj.core.api.Assertions.assertThat(WeeklyReportController.openedVersion(Map.of("version", 0))).isZero();
        org.assertj.core.api.Assertions.assertThat(WeeklyReportController.openedVersion(Map.of("version", " 12 "))).isEqualTo(12);
        org.assertj.core.api.Assertions.assertThat(WeeklyReportController.openedVersion(Map.of("version", 9L))).isEqualTo(9);
    }

    @Test
    @DisplayName("O1: sürüm değiştiyse 409 WEEKLY_REPORT_STATE_CHANGED + current_status + 'rapor değişti' metni; karar denetimi YOK")
    void staleVersion409() throws Exception {
        when(service.approve(eq(5L), any(), eq(3))).thenThrow(new WeeklyReportService.StateChangedException(
                "Rapor siz açtıktan sonra değişti; karar verilmedi.", "PENDING_APPROVAL"));
        mvc.perform(post("/api/weekly-reports/5/approve").session(userSession())
                        .contentType("application/json").content("{\"version\":3}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("WEEKLY_REPORT_STATE_CHANGED"))
                .andExpect(jsonPath("$.current_status").value("PENDING_APPROVAL"))
                .andExpect(jsonPath("$.error").value(containsString("siz açtıktan sonra değişti")));
        verify(auditService, never()).recordAction(eq("WEEKLY_REPORT_APPROVE"), any(HttpSession.class),
                any(HttpServletRequest.class), any(), any(), any());
    }

    // ── Yerini yenisine bırakmış bağlantı (inceleme D4) ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("D4: yeniden gönderilmiş raporun ESKİ bağlantısı → nötr 'daha yeni sürüm gönderildi' sayfası, form YOK, güvenlik olayı YOK (TR + EN)")
    void linkPageSuperseded() throws Exception {
        when(service.approvalTokenStatus("OLD")).thenReturn(Map.of(
                "valid", false, "reason", "superseded", "status", "PENDING_APPROVAL", "team_name", "TakimA", "week_label", "2026-W24"));
        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "OLD"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("yeniden onaya gönderildi")))
                .andExpect(content().string(containsString("En son gelen onay e-postasındaki")))
                .andExpect(content().string(containsString("#64748b")))
                .andExpect(content().string(not(containsString("approve-link/confirm"))))
                .andExpect(content().string(not(containsString("approve-link/reject"))));
        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "OLD").header("Accept-Language", "en"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("a newer version of the report is waiting for your approval")));
        verify(auditService, never()).recordSecurityEvent(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("D4: eski bağlantının onay / iade POST'u nötr sayfa (karar YOK, güvenlik olayı YOK); bilinmeyen belirteç hâlâ güvenlik olayı")
    void linkDecisionSupersededIsNeutral() throws Exception {
        when(service.approveViaToken("OLD")).thenThrow(new WeeklyReportService.StateChangedException(
                WeeklyReportService.supersededLinkMessage(), "PENDING_APPROVAL"));
        when(service.rejectViaToken(eq("OLD"), any())).thenThrow(new WeeklyReportService.StateChangedException(
                WeeklyReportService.supersededLinkMessage(), "PENDING_APPROVAL"));
        mvc.perform(post("/api/weekly-reports/approve-link/confirm").param("token", "OLD"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("yeniden onaya gönderildi")))
                .andExpect(content().string(not(containsString("Onay Başarısız"))));
        mvc.perform(post("/api/weekly-reports/approve-link/reject").param("token", "OLD").param("reason", "x"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("İade Başarısız"))));
        verify(auditService, never()).recordSecurityEvent(any(), any(), any(), any(), any(), any());
        verify(auditService, never()).recordTokenAction(any(), any(), any(), any(), any(), any(), any());

        when(service.approveViaToken("HIC")).thenThrow(new IllegalArgumentException("Onay bağlantısı geçersiz veya kullanılmış"));
        mvc.perform(post("/api/weekly-reports/approve-link/confirm").param("token", "HIC"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Onay Başarısız")));
        verify(auditService).recordSecurityEvent(eq("WEEKLY_REPORT_APPROVE"), any(), any(), eq("WEEKLY_REPORT"),
                eq("email-token"), contains("geçersiz"));
    }
}
