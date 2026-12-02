package com.sitemonitor.controller;

import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.model.WeeklyReportImage;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.WeeklyReportService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(WeeklyReportController.class)
class WeeklyReportControllerTest {

    @Autowired
    MockMvc mvc;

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
    @MockitoBean com.sitemonitor.service.PermissionService permissionService;   // rol kapısı (mock: izin verir)
    @MockitoBean com.sitemonitor.service.AppSettingsService appSettings;          // son giriş zamanı (2026-09-12)
    @MockitoBean com.sitemonitor.repository.IncidentRecordRepository incidentRepo;   // öneriler (2026-09-13)
    @MockitoBean com.sitemonitor.repository.TeamRepository teamRepo;                   // takım kanal şablonu (2026-09-13)
    @MockitoBean com.sitemonitor.service.WeeklyReportTeamInfoService teamInfoService;   // ayar satırı zenginleştirmesi (2026-09-30)

    private static WeeklyReport report(Long id, Long teamId, String status) {
        WeeklyReport r = new WeeklyReport();
        r.setId(id); r.setTeamId(teamId); r.setReportYear(2026); r.setWeekNo(24);
        r.setWeekLabel("2026-W24 (8–12 Haziran 2026)");
        r.setStatus(status);
        r.setContentJson("{\"version\":1}");
        r.setCreatedBy("Oluşturan Kişi");
        r.setCreatedAt("2026-06-08T09:00:00");
        r.setApprovedBy("Onaylayan PO");
        r.setApprovedAt("2026-06-12T14:30:00");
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

    private MockHttpSession adminSession() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "admin");
        s.setAttribute("displayName", "Admin");
        s.setAttribute("userId", 1L);
        s.setAttribute("systemRole", "ADMIN");
        return s;
    }

    // ── Haftalık Raporlar zenginleştirmesi (2026-09-13): bu hafta / öneriler / önceki / geçen haftadan devam / skor ──

    @Test
    @DisplayName("GET /weekly-reports/this-week → servis şeridi (data.week, teams) — oturumsuz 401")
    void thisWeek_returnsStrip() throws Exception {
        when(service.thisWeek(any())).thenReturn(Map.of("year", 2026, "week", 37, "week_label", "2026-W37",
                "due_at", "2026-09-11T12:00:00", "is_past", true, "teams", List.of(Map.of("team_id", 2L, "status", "MISSING"))));
        mvc.perform(get("/api/weekly-reports/this-week").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.week").value(37))
                .andExpect(jsonPath("$.data.teams[0].status").value("MISSING"));
        mvc.perform(get("/api/weekly-reports/this-week")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("GET /{id}/suggestions: açık olay RESOLVED hariç sayılır (takım kapsamı), KPI alanları eklenir; KPI hatası uç'u düşürmez")
    void suggestions_countsOpenIncidents_andKpis() throws Exception {
        when(service.get(eq(5L), any())).thenReturn(report(5L, 2L, "DRAFT"));
        when(incidentRepo.countByStatus(isNull(), isNull(), eq(true), eq(List.of(2L))))
                .thenReturn(List.of(new Object[]{"OPEN", 2L}, new Object[]{"MITIGATED", 1L}, new Object[]{"RESOLVED", 7L}));
        var cur = new com.sitemonitor.service.WeeklyReportKpiService.KpiSet(10, 3, 1, 4, 2, 2, 99.5, "2026-W37");
        when(kpiService.compute(2L, 2026, 24)).thenReturn(new com.sitemonitor.service.WeeklyReportKpiService.WeeklyReportKpis(cur, null, List.of(), null));
        mvc.perform(get("/api/weekly-reports/5/suggestions").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.open_incidents").value(3))
                .andExpect(jsonPath("$.data.alarms_opened").value(4))
                .andExpect(jsonPath("$.data.critical_certs").value(2))
                .andExpect(jsonPath("$.data.expiring_in_window").value(3));
        when(kpiService.compute(2L, 2026, 24)).thenThrow(new RuntimeException("kpi down"));
        mvc.perform(get("/api/weekly-reports/5/suggestions").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.open_incidents").value(3))
                .andExpect(jsonPath("$.data.kpi_error").value(true));
    }

    @Test
    @DisplayName("GET /{id}/previous: önceki hafta özet + content_json; yoksa data null")
    void previous_returnsSummaryOrNull() throws Exception {
        WeeklyReport cur = report(5L, 2L, "DRAFT");
        WeeklyReport prev = report(4L, 2L, "APPROVED"); prev.setWeekNo(36); prev.setContentJson("{\"item1\":{\"total\":3}}"); prev.setScore(81);
        when(service.get(eq(5L), any())).thenReturn(cur);
        when(service.previous(cur)).thenReturn(prev);
        mvc.perform(get("/api/weekly-reports/5/previous").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(4))
                .andExpect(jsonPath("$.data.score").value(81))
                .andExpect(jsonPath("$.data.content_json", containsString("\"total\":3")));
        when(service.previous(cur)).thenReturn(null);
        mvc.perform(get("/api/weekly-reports/5/previous").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    @DisplayName("POST /weekly-reports carry_notes=true → service.create(..., true); yokken false; yanıt metne çevrilen görsel sayısını taşır (M2)")
    void create_carryNotesFlag() throws Exception {
        when(service.createWithInfo(any(), anyInt(), anyInt(), any(), eq(true)))
                .thenReturn(new com.sitemonitor.service.WeeklyReportService.Created(report(9L, 2L, "DRAFT"), 3));
        when(service.createWithInfo(any(), anyInt(), anyInt(), any(), eq(false)))
                .thenReturn(new com.sitemonitor.service.WeeklyReportService.Created(report(10L, 2L, "DRAFT"), 0));
        mvc.perform(post("/api/weekly-reports").session(userSession())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"team_id\":2,\"year\":2026,\"week_no\":37,\"carry_notes\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(9))
                .andExpect(jsonPath("$.carry_images_removed").value(3));
        org.mockito.Mockito.verify(service).createWithInfo(eq(2L), eq(2026), eq(37), any(), eq(true));
        mvc.perform(post("/api/weekly-reports").session(userSession())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"team_id\":2,\"year\":2026,\"week_no\":38}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.carry_images_removed").value(0));
        org.mockito.Mockito.verify(service).createWithInfo(eq(2L), eq(2026), eq(38), any(), eq(false));
    }

    @Test
    @DisplayName("Liste özeti score / submitted_by / reject_note (boolean) alanlarını taşır")
    void list_carriesScoreAndRejectFlag() throws Exception {
        WeeklyReport r = report(1L, 2L, "REJECTED"); r.setScore(64); r.setRejectNote("eksik"); r.setSubmittedBy("Regular User");
        when(service.list(any(), any(), any())).thenReturn(List.of(r));
        when(service.lastMailStatuses(any())).thenReturn(Map.of());
        mvc.perform(get("/api/weekly-reports").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].score").value(64))
                .andExpect(jsonPath("$.data[0].reject_note").value(true))
                .andExpect(jsonPath("$.data[0].submitted_by").value("Regular User"));
    }

    @Test
    @DisplayName("GET/POST /{id}/comments: liste; ekleme denetim kaydı düşer (WEEKLY_REPORT_COMMENT); boş metin 400")
    void comments_listAndAdd() throws Exception {
        var c = new com.sitemonitor.model.WeeklyReportComment(); c.setId(3L); c.setReportId(5L); c.setKind("COMMENT"); c.setAuthor("Regular User"); c.setText("merhaba"); c.setCreatedAt("2026-09-13T10:00:00");
        when(service.comments(eq(5L), any())).thenReturn(List.of(c));
        when(service.addComment(eq(5L), eq("merhaba"), any())).thenReturn(c);
        when(service.addComment(eq(5L), eq(""), any())).thenThrow(new IllegalArgumentException("Yorum boş olamaz"));
        mvc.perform(get("/api/weekly-reports/5/comments").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].kind").value("COMMENT"))
                .andExpect(jsonPath("$.data[0].text").value("merhaba"));
        mvc.perform(post("/api/weekly-reports/5/comments").session(userSession())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"text\":\"merhaba\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(3));
        org.mockito.Mockito.verify(auditService).recordAction(eq("WEEKLY_REPORT_COMMENT"), any(),
                any(jakarta.servlet.http.HttpServletRequest.class), eq("WEEKLY_REPORT"), eq("5"), contains("\"comment_id\":3"));
        mvc.perform(post("/api/weekly-reports/5/comments").session(userSession())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"text\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /reminders/status: admin görür, USER 403; liste özeti comment_count taşır; GET /{id} team_channels döner")
    void reminderStatus_andCommentCount_andTeamChannels() throws Exception {
        when(service.reminderStatus(anyBoolean())).thenReturn(Map.of("enabled", true, "next_run_at", "2026-09-18T06:00:00", "will_send", 2));
        mvc.perform(get("/api/weekly-reports/reminders/status").session(adminSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.will_send").value(2));
        mvc.perform(get("/api/weekly-reports/reminders/status").session(userSession()))
                .andExpect(status().isForbidden());

        when(service.list(any(), any(), any())).thenReturn(List.of(report(1L, 2L, "DRAFT")));
        when(service.lastMailStatuses(any())).thenReturn(Map.of());
        when(service.commentCounts(any())).thenReturn(Map.of(1L, 4L));
        mvc.perform(get("/api/weekly-reports").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].comment_count").value(4));

        var team = new com.sitemonitor.model.Team(); team.setId(2L); team.setName("Takım A"); team.setWeeklyChannels("[\"Mobil\",\"Şube\"]");
        when(teamRepo.findById(2L)).thenReturn(java.util.Optional.of(team));
        when(service.get(eq(5L), any())).thenReturn(report(5L, 2L, "DRAFT"));
        when(service.imagesMeta(5L)).thenReturn(List.of());
        mvc.perform(get("/api/weekly-reports/5").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.team_channels[0]").value("Mobil"))
                .andExpect(jsonPath("$.data.team_channels[1]").value("Şube"));
    }

    @Test
    @DisplayName("GÜVENLİK (2026-10-08): rapor yanıtı onay token'ını TAŞIMAZ — gönderen üye login'siz onay bağlantısını okuyup kendi raporunu PO yerine onaylayamaz")
    void reportResponse_neverCarriesApprovalToken() throws Exception {
        WeeklyReport pending = report(5L, 2L, "PENDING_APPROVAL");
        pending.setApprovalToken("gizli-onay-anahtari-0123456789abcdef");
        pending.setApprovalTokenExpiresAt("2026-06-20T09:00:00Z");
        var team = new com.sitemonitor.model.Team(); team.setId(2L); team.setName("Takım A");
        when(teamRepo.findById(2L)).thenReturn(java.util.Optional.of(team));
        when(service.get(eq(5L), any())).thenReturn(pending);
        when(service.imagesMeta(5L)).thenReturn(List.of());
        String body = mvc.perform(get("/api/weekly-reports/5").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.report.status").value("PENDING_APPROVAL"))
                .andExpect(jsonPath("$.data.report.approval_token").doesNotExist())
                .andExpect(jsonPath("$.data.report.approval_token_expires_at").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(body).doesNotContain("gizli-onay-anahtari");
    }

    @Test
    @DisplayName("GET /api/weekly-reports without auth returns 401")
    void list_unauthenticated_401() throws Exception {
        mvc.perform(get("/api/weekly-reports"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("GET /api/weekly-reports returns summaries without content_json")
    void list_returnsSummaries() throws Exception {
        when(service.list(any(), any(), any())).thenReturn(List.of(report(1L, 2L, "DRAFT")));
        when(service.lastMailStatuses(any())).thenReturn(Map.of(1L, "FAILED: smtp down"));

        mvc.perform(get("/api/weekly-reports").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data[0].week_label").value("2026-W24 (8–12 Haziran 2026)"))
                .andExpect(jsonPath("$.data[0].status").value("DRAFT"))
                .andExpect(jsonPath("$.data[0].last_mail_status").value("FAILED: smtp down"))
                .andExpect(jsonPath("$.data[0].created_by").value("Oluşturan Kişi"))
                .andExpect(jsonPath("$.data[0].approved_by").value("Onaylayan PO"))
                .andExpect(jsonPath("$.data[0].content_json").doesNotExist());
    }

    @Test
    @DisplayName("GET /{id}/mails returns send history records")
    void mails_returnsHistory() throws Exception {
        com.sitemonitor.model.WeeklyReportMail m = new com.sitemonitor.model.WeeklyReportMail();
        m.setId(9L); m.setReportId(5L); m.setMailType("APPROVE_MANAGER");
        m.setFromAddress("sitemonitor@test"); m.setToAddresses("mudur@test.com");
        m.setCcAddresses("takim@test.com"); m.setSubject("[TakimA] Haftalık Rapor — W24");
        m.setStatus("SENT"); m.setBodyHtml("<html>rapor</html>");
        when(service.mails(eq(5L), any())).thenReturn(List.of(m));

        mvc.perform(get("/api/weekly-reports/5/mails").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].mail_type").value("APPROVE_MANAGER"))
                .andExpect(jsonPath("$.data[0].to_addresses").value("mudur@test.com"))
                .andExpect(jsonPath("$.data[0].cc_addresses").value("takim@test.com"))
                .andExpect(jsonPath("$.data[0].status").value("SENT"))
                .andExpect(jsonPath("$.data[0].body_html").value("<html>rapor</html>"));
    }

    @Test
    @DisplayName("GET /years returns distinct report years")
    void years_returnsList() throws Exception {
        when(service.years(any(), any())).thenReturn(List.of(2026, 2025));

        mvc.perform(get("/api/weekly-reports/years").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0]").value(2026))
                .andExpect(jsonPath("$.data[1]").value(2025));
    }

    @Test
    @DisplayName("GET /{id} returns report + images metadata + manager flag")
    void get_returnsFullReport() throws Exception {
        when(service.get(eq(5L), any())).thenReturn(report(5L, 2L, "DRAFT"));
        com.sitemonitor.repository.WeeklyReportImageMetaView img = new com.sitemonitor.repository.WeeklyReportImageMetaView() {
            public Long getId() { return 9L; }
            public Long getTeamId() { return 2L; }
            public String getCaption() { return "Grafik"; }
            public String getContentType() { return "image/png"; }
            public Long getSizeBytes() { return 123L; }
        };
        when(service.imagesMeta(5L)).thenReturn(List.of(img));
        when(service.managerContactMissing(2L)).thenReturn(true);

        mvc.perform(get("/api/weekly-reports/5").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.report.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.images[0].caption").value("Grafik"))
                .andExpect(jsonPath("$.data.manager_contact_missing").value(true));
    }

    @Test
    @DisplayName("POST create without year/week returns 400")
    void create_missingFields_400() throws Exception {
        mvc.perform(post("/api/weekly-reports").session(userSession())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("POST /{id}/reject service IllegalArgument (blank note) → 400")
    void reject_blankNote_400() throws Exception {
        when(service.reject(eq(5L), any(), any()))
                .thenThrow(new IllegalArgumentException("İade notu zorunludur"));

        mvc.perform(post("/api/weekly-reports/5/reject").session(userSession())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("POST /{id}/approve maps MANAGER_CONTACT_MISSING to 409 and SecurityException to 403")
    void approve_errorMapping() throws Exception {
        when(service.approve(eq(5L), any()))
                .thenThrow(new IllegalStateException("MANAGER_CONTACT_MISSING"));
        mvc.perform(post("/api/weekly-reports/5/approve").session(userSession()))
                .andExpect(status().isConflict());

        when(service.approve(eq(6L), any()))
                .thenThrow(new SecurityException("Onay yetkisi yok"));
        mvc.perform(post("/api/weekly-reports/6/approve").session(userSession()))
                .andExpect(status().isForbidden());

        when(service.approve(eq(7L), any()))
                .thenThrow(new NoSuchElementException("not found"));
        mvc.perform(post("/api/weekly-reports/7/approve").session(userSession()))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("POST /{id}/images multipart upload returns image metadata")
    void uploadImage_multipart() throws Exception {
        WeeklyReportImage img = new WeeklyReportImage();
        img.setId(9L); img.setCaption("Grafik"); img.setContentType("image/png"); img.setSizeBytes(3L);
        when(service.storeImage(eq(5L), eq("Grafik"), any(), any())).thenReturn(img);

        MockMultipartFile file = new MockMultipartFile("file", "g.png", "image/png", new byte[]{1, 2, 3});
        mvc.perform(multipart("/api/weekly-reports/5/images").file(file)
                        .param("caption", "Grafik").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(9))
                .andExpect(jsonPath("$.data.caption").value("Grafik"));
    }

    @Test
    @DisplayName("GET /images/{id} serves binary with content type")
    void serveImage_binary() throws Exception {
        WeeklyReportImage img = new WeeklyReportImage();
        img.setId(9L); img.setContentType("image/png"); img.setData(new byte[]{1, 2, 3});
        when(service.getImage(eq(9L), any())).thenReturn(img);

        mvc.perform(get("/api/weekly-reports/images/9").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "image/png"))
                .andExpect(content().bytes(new byte[]{1, 2, 3}));
    }

    @Test
    @DisplayName("GET /{id}/preview returns html")
    void preview_returnsHtml() throws Exception {
        when(service.buildPreviewHtml(eq(5L), any())).thenReturn("<html>rapor</html>");

        mvc.perform(get("/api/weekly-reports/5/preview").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.html").value("<html>rapor</html>"));
    }

    @Test
    @DisplayName("POST /{id}/lock acquires; PUT /{id} passes version to service as Long")
    void lock_andVersionedSave() throws Exception {
        when(service.acquireLock(eq(5L), eq(false), any())).thenReturn(Map.of("acquired", true));
        mvc.perform(post("/api/weekly-reports/5/lock").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.acquired").value(true));

        when(service.saveContent(eq(5L), anyString(), eq(7L), any())).thenReturn(report(5L, 2L, "DRAFT"));
        mvc.perform(put("/api/weekly-reports/5").session(userSession())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content_json\":\"{}\",\"version\":7}"))
                .andExpect(status().isOk());
        org.mockito.Mockito.verify(service).saveContent(eq(5L), eq("{}"), eq(7L), any());
    }

    @Test
    @DisplayName("POST /{id}/unlock returns 200; version conflict maps to 409")
    void unlock_andConflictMapping() throws Exception {
        mvc.perform(post("/api/weekly-reports/5/unlock").session(userSession()))
                .andExpect(status().isOk());

        when(service.saveContent(eq(6L), anyString(), any(), any()))
                .thenThrow(new IllegalStateException("VERSION_CONFLICT: rapor güncellendi"));
        mvc.perform(put("/api/weekly-reports/6").session(userSession())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content_json\":\"{}\",\"version\":1}"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("DELETE /{id} deletes report and records audit event")
    void delete_recordsAudit() throws Exception {
        when(service.delete(eq(5L), any())).thenReturn(report(5L, 2L, "DRAFT"));

        mvc.perform(delete("/api/weekly-reports/5").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Deleted"));

        org.mockito.Mockito.verify(auditService).recordAction(
                eq("WEEKLY_REPORT_DELETE"), any(), any(jakarta.servlet.http.HttpServletRequest.class),
                eq("WEEKLY_REPORT"), eq("5"), contains("2026-W24"));
    }

    @Test
    @DisplayName("DELETE /{id} maps week-window SecurityException to 403")
    void delete_forbidden_403() throws Exception {
        when(service.delete(eq(6L), any()))
                .thenThrow(new SecurityException("Yalnızca içinde bulunulan ve bir önceki haftanın raporları düzenlenebilir"));

        mvc.perform(delete("/api/weekly-reports/6").session(userSession()))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("POST /{id}/submit returns po_mail status")
    void submit_returnsPoMail() throws Exception {
        when(service.submit(eq(5L), any())).thenReturn(Map.of(
                "data", report(5L, 2L, "PENDING_APPROVAL"),
                "po_mail", "SENT"));

        mvc.perform(post("/api/weekly-reports/5/submit").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.po_mail").value("SENT"));
    }

    @Test
    @DisplayName("POST /{id}/reopen returns draft and records audit event")
    void reopen_recordsAudit() throws Exception {
        when(service.reopen(eq(5L), any())).thenReturn(report(5L, 2L, "DRAFT"));

        mvc.perform(post("/api/weekly-reports/5/reopen").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value("DRAFT"));

        org.mockito.Mockito.verify(auditService).recordAction(
                eq("WEEKLY_REPORT_REOPEN"), any(), any(jakarta.servlet.http.HttpServletRequest.class),
                eq("WEEKLY_REPORT"), eq("5"), contains("2026-W24"));
    }

    @Test
    @DisplayName("POST /{id}/reopen maps out-of-window SecurityException to 403")
    void reopen_forbidden_403() throws Exception {
        when(service.reopen(eq(6L), any()))
                .thenThrow(new SecurityException("Yalnızca içinde bulunulan ve bir önceki haftanın raporları revize edilebilir"));

        mvc.perform(post("/api/weekly-reports/6/reopen").session(userSession()))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("POST /{id}/resend returns mail_status and records audit event")
    void resend_returnsMailStatus() throws Exception {
        when(service.resend(eq(5L), any())).thenReturn(Map.of(
                "data", report(5L, 2L, "APPROVED"),
                "mail_status", "SENT"));

        mvc.perform(post("/api/weekly-reports/5/resend").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mail_status").value("SENT"));

        org.mockito.Mockito.verify(auditService).recordAction(
                eq("WEEKLY_REPORT_RESEND"), any(), any(jakarta.servlet.http.HttpServletRequest.class),
                eq("WEEKLY_REPORT"), eq("5"), contains("SENT"));
    }

    @Test
    @DisplayName("POST /{id}/resend maps MANAGER_CONTACT_MISSING to 409")
    void resend_managerMissing_409() throws Exception {
        when(service.resend(eq(7L), any()))
                .thenThrow(new IllegalStateException("MANAGER_CONTACT_MISSING"));

        mvc.perform(post("/api/weekly-reports/7/resend").session(userSession()))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("POST /reminders/trigger: USER 403 (admin-only)")
    void triggerReminders_forbiddenForUser() throws Exception {
        mvc.perform(post("/api/weekly-reports/reminders/trigger").session(userSession()))
                .andExpect(status().isForbidden());
        org.mockito.Mockito.verify(reminderService, org.mockito.Mockito.never()).sendFridayReminders();
    }

    @Test
    @DisplayName("POST /reminders/trigger: ADMIN 200 — servisi çağırır, sayaçları döner")
    void triggerReminders_adminRunsAndReturnsCounts() throws Exception {
        when(reminderService.sendFridayReminders())
                .thenReturn(new com.sitemonitor.service.WeeklyReportReminderService.ReminderResult(3, 2, 1, 0, 0));

        mvc.perform(post("/api/weekly-reports/reminders/trigger").session(adminSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.candidates").value(3))
                .andExpect(jsonPath("$.data.sent").value(2))
                .andExpect(jsonPath("$.data.skipped_no_email").value(1));

        org.mockito.Mockito.verify(reminderService).sendFridayReminders();
        org.mockito.Mockito.verify(auditService).recordAction(
                eq("WEEKLY_REPORT_REMINDER_TRIGGER"), any(), any(jakarta.servlet.http.HttpServletRequest.class),
                eq("WEEKLY_REPORT"), eq("-"), contains("\"sent\":2"));
    }

    // ── Magic-link onay sayfası: Onayla + İade Et (opsiyonel neden) ───────────

    @Test
    @DisplayName("GET /approve-link geçerli token → sayfada hem Onayla hem İade Et (name='reason' textarea) var")
    void approveLinkPage_valid_hasApproveAndReject() throws Exception {
        when(service.approvalTokenStatus("T1")).thenReturn(Map.of(
                "valid", true, "team_name", "TakimA", "week_label", "2026-W24"));

        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Raporu Onayla")))
                .andExpect(content().string(containsString("İade Et")))
                .andExpect(content().string(containsString("name='reason'")))
                // 2026-11-15 arka uç inceleme: not tarayıcıda 2000 karakterle sınırlı — URL kodlu gövde oturumsuz form
                // sınırının (64 KiB) altında kalır, uzun yapıştırma ham JSON 413 görmez
                .andExpect(content().string(containsString("maxlength='" + WeeklyReportService.COMMENT_MAX + "'")))
                .andExpect(content().string(containsString("approve-link/reject")))
                // Sayfa meta'sı + favicon seti (2026-10-08): girişsiz sayfa da açıklama ve marka ikonunu taşır
                .andExpect(content().string(containsString("<meta name='description' content='Site Monitor haftalık")))
                .andExpect(content().string(containsString("<link rel='icon' href='/favicon.svg' type='image/svg+xml'>")));
    }

    @Test
    @DisplayName("POST /approve-link/reject → service.rejectViaToken çağrılır + İade Edildi HTML")
    void approveLinkReject_success() throws Exception {
        when(service.rejectViaToken(eq("T1"), eq("Madde 4 eksik")))
                .thenReturn(Map.of("data", report(5L, 2L, "REJECTED"), "mail_status", "SENT"));

        mvc.perform(post("/api/weekly-reports/approve-link/reject")
                        .param("token", "T1").param("reason", "Madde 4 eksik"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("iade edildi")));

        org.mockito.Mockito.verify(service).rejectViaToken("T1", "Madde 4 eksik");
    }

    @Test
    @DisplayName("POST /approve-link/reject geçersiz token → İade Başarısız HTML (200 sayfa)")
    void approveLinkReject_invalidToken() throws Exception {
        when(service.rejectViaToken(any(), any()))
                .thenThrow(new IllegalArgumentException("İade bağlantısı geçersiz veya kullanılmış"));

        mvc.perform(post("/api/weekly-reports/approve-link/reject").param("token", "X"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("geçersiz")));
    }

    // ── Pasif hesabın onay bağlantısı (2026-10-02, kullanıcı kararı) ──────────

    @Test
    @DisplayName("GET /approve-link sahibi pasif → ret sayfası (form YOK) + WEEKLY_REPORT_LINK_DENIED denetimi")
    void approveLinkPage_approverInactive_refusedAndAudited() throws Exception {
        when(service.approvalTokenStatus("T1")).thenReturn(Map.of(
                "valid", false, "reason", "approver_inactive", "report_id", 5L, "team_name", "TakimA", "week_label", "2026-W24"));

        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("pasif durumda")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("Raporu Onayla"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("approve-link/confirm"))));

        org.mockito.Mockito.verify(auditService).recordSecurityEvent(eq("WEEKLY_REPORT_LINK_DENIED"), any(), isNull(),
                eq("WEEKLY_REPORT"), eq("5"), contains("approver_inactive"));
    }

    @Test
    @DisplayName("POST /approve-link/confirm sahibi pasif → 'Onay Verilemez' sayfası + WEEKLY_REPORT_LINK_DENIED (onay denetimi YOK)")
    void approveLinkConfirm_approverInactive_refusedAndAudited() throws Exception {
        when(service.approveViaToken("T1")).thenThrow(new WeeklyReportService.ApproverInactiveException(
                "Bu onay bağlantısının sahibi olan hesap pasif durumda; onay verilemez.", 5L, 2L));

        mvc.perform(post("/api/weekly-reports/approve-link/confirm").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Onay Verilemez")))
                .andExpect(content().string(containsString("pasif durumda")));

        org.mockito.Mockito.verify(auditService).recordSecurityEvent(eq("WEEKLY_REPORT_LINK_DENIED"), any(), isNull(),
                eq("WEEKLY_REPORT"), eq("5"), contains("approve"));
        org.mockito.Mockito.verify(auditService, org.mockito.Mockito.never()).recordTokenAction(
                eq("WEEKLY_REPORT_APPROVE"), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("POST /approve-link/reject sahibi pasif → iade de reddedilir + WEEKLY_REPORT_LINK_DENIED")
    void approveLinkReject_approverInactive_refusedAndAudited() throws Exception {
        when(service.rejectViaToken(any(), any())).thenThrow(new WeeklyReportService.ApproverInactiveException(
                "Bu onay bağlantısının sahibi olan hesap pasif durumda; onay verilemez.", 5L, 2L));

        mvc.perform(post("/api/weekly-reports/approve-link/reject").param("token", "T1").param("reason", "x"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("pasif durumda")));

        org.mockito.Mockito.verify(auditService).recordSecurityEvent(eq("WEEKLY_REPORT_LINK_DENIED"), any(), isNull(),
                eq("WEEKLY_REPORT"), eq("5"), contains("reject"));
    }

    @Test
    @DisplayName("2026-10-21 inceleme: sahibi kullanıcı adı ön eki kuralıyla girişe kapalı → kendi metniyle ret sayfası (form YOK) + WEEKLY_REPORT_LINK_DENIED username_prefix; onay / iade de aynı")
    void approveLink_usernamePrefix_refusedAndAudited() throws Exception {
        when(service.approvalTokenStatus("T1")).thenReturn(Map.of(
                "valid", false, "reason", "username_prefix", "report_id", 5L, "team_name", "TakimA", "week_label", "2026-W24"));
        mvc.perform(get("/api/weekly-reports/approve-link").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("yalnız izinli ön ekle başlayan hesaplar girebilir")))
                .andExpect(content().string(containsString("Onay Verilemez")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("approve-link/confirm"))));
        org.mockito.Mockito.verify(auditService).recordSecurityEvent(eq("WEEKLY_REPORT_LINK_DENIED"), any(), isNull(),
                eq("WEEKLY_REPORT"), eq("5"), eq("username_prefix (link opened)"));

        when(service.approveViaToken("T1")).thenThrow(new WeeklyReportService.ApproverUsernamePrefixException(5L, 2L));
        mvc.perform(post("/api/weekly-reports/approve-link/confirm").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("yalnız izinli ön ekle başlayan hesaplar girebilir")));
        org.mockito.Mockito.verify(auditService).recordSecurityEvent(eq("WEEKLY_REPORT_LINK_DENIED"), any(), isNull(),
                eq("WEEKLY_REPORT"), eq("5"), eq("username_prefix (approve)"));
        org.mockito.Mockito.verify(auditService, org.mockito.Mockito.never()).recordTokenAction(
                eq("WEEKLY_REPORT_APPROVE"), any(), any(), any(), any(), any(), any());

        when(service.rejectViaToken(any(), any())).thenThrow(new WeeklyReportService.ApproverUsernamePrefixException(5L, 2L));
        mvc.perform(post("/api/weekly-reports/approve-link/reject").param("token", "T1").param("reason", "x"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("yalnız izinli ön ekle başlayan hesaplar girebilir")));
        org.mockito.Mockito.verify(auditService).recordSecurityEvent(eq("WEEKLY_REPORT_LINK_DENIED"), any(), isNull(),
                eq("WEEKLY_REPORT"), eq("5"), eq("username_prefix (reject)"));
    }
    @Test
    @DisplayName("2026-10-21 (MP-39): bağlantıya çift tık / uygulama içi kararla yarışı KAYBEDEN istek → nötr 'zaten onaylanmış' sayfası,"
            + " güvenlik olayı YOK, onay denetimi YOK (karar diğer istekte verildi)")
    void approveLink_lostRace_neutralPageNoSecurityEvent() throws Exception {
        when(service.approveViaToken("T1")).thenThrow(new WeeklyReportService.StateChangedException(
                WeeklyReportService.lostMessage("approve_link", "APPROVED"), "APPROVED"));
        mvc.perform(post("/api/weekly-reports/approve-link/confirm").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("zaten onaylanmış")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("Onay Başarısız"))));

        when(service.rejectViaToken(any(), any())).thenThrow(new WeeklyReportService.StateChangedException(
                WeeklyReportService.lostMessage("reject_link", "APPROVED"), "APPROVED"));
        mvc.perform(post("/api/weekly-reports/approve-link/reject").param("token", "T1").param("reason", "x"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("onaylandı")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("İade Başarısız"))));

        org.mockito.Mockito.verify(auditService, org.mockito.Mockito.never()).recordSecurityEvent(
                any(), any(), any(), any(), any(), any());
        org.mockito.Mockito.verify(auditService, org.mockito.Mockito.never()).recordTokenAction(
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("2026-10-21 (MP-39): uygulama içi onayı kaybeden istek 409 + code WEEKLY_REPORT_STATE_CHANGED + current_status; denetim YOK")
    void approve_lostRace_409WithCurrentStatus() throws Exception {
        when(service.approve(eq(5L), any())).thenThrow(new WeeklyReportService.StateChangedException(
                WeeklyReportService.lostMessage("approve", "APPROVED"), "APPROVED"));
        mvc.perform(post("/api/weekly-reports/5/approve").session(adminSession()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("WEEKLY_REPORT_STATE_CHANGED"))
                .andExpect(jsonPath("$.current_status").value("APPROVED"))
                .andExpect(jsonPath("$.error", containsString("ikinci bir e-posta gönderilmedi")));
        org.mockito.Mockito.verify(auditService, org.mockito.Mockito.never()).recordAction(
                eq("WEEKLY_REPORT_APPROVE"), any(jakarta.servlet.http.HttpSession.class),
                any(jakarta.servlet.http.HttpServletRequest.class), any(), any(), any());
    }

    @Test
    @DisplayName("2026-09-12: GET /weekly-reports/deadline canlı ayardan gün/saat + TR/EN gün adı döner")
    void deadline_fromLiveSettings() throws Exception {
        org.mockito.Mockito.when(appSettings.getString(org.mockito.ArgumentMatchers.eq("site.monitor.weekly-report.deadline-day"), org.mockito.ArgumentMatchers.any())).thenReturn("THU");
        org.mockito.Mockito.when(appSettings.getString(org.mockito.ArgumentMatchers.eq("site.monitor.weekly-report.deadline-time"), org.mockito.ArgumentMatchers.any())).thenReturn("17:30");
        mvc.perform(get("/api/weekly-reports/deadline").session(userSession()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.day").value("THU"))
                .andExpect(jsonPath("$.data.time").value("17:30"))
                .andExpect(jsonPath("$.data.day_tr").value("Perşembe"))
                .andExpect(jsonPath("$.data.day_en").value("Thursday"))
                .andExpect(jsonPath("$.data.valid").value(true));
    }

    @Test
    @DisplayName("AUTH-14 (2026-10-22): bağlantı sayfası beklenmeyen istisnanın metnini (SQL) GÖSTERMEZ; servisin kendi iletisi gösterilir")
    void approveLink_unexpectedError_genericText() throws Exception {
        when(service.approveViaToken("T1")).thenThrow(new RuntimeException(
                "could not execute statement; SQL [update weekly_reports set status=?] constraint [uk_x]"));
        mvc.perform(post("/api/weekly-reports/approve-link/confirm").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Onay Başarısız")))
                .andExpect(content().string(containsString("beklenmeyen bir hata")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("SQL"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("weekly_reports"))));
        org.mockito.Mockito.verify(auditService).recordSecurityEvent(eq("WEEKLY_REPORT_APPROVE"), any(), isNull(),
                eq("WEEKLY_REPORT"), eq("email-token"), eq("unexpected: RuntimeException"));

        when(service.rejectViaToken(any(), any())).thenThrow(new org.springframework.dao.DataIntegrityViolationException(
                "ERROR: duplicate key value violates unique constraint"));
        mvc.perform(post("/api/weekly-reports/approve-link/reject").param("token", "T1").param("reason", "x"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("İade Başarısız")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("duplicate key"))));

        when(service.approveViaToken("T2")).thenThrow(new IllegalStateException("MANAGER_CONTACT_MISSING"));
        mvc.perform(post("/api/weekly-reports/approve-link/confirm").param("token", "T2"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("müdür e-posta adresi tanımlı olmadığı")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("MANAGER_CONTACT_MISSING"))));
    }

    @Test
    @DisplayName("AUTH-14 (2026-10-22): ham posta durumu (sunucu adı / SMTP metni) oturumsuz sayfada GÖSTERİLMEZ — yalnız gitti / gitmedi")
    void approveLink_mailStatus_notLeaked() throws Exception {
        when(service.approveViaToken("T1")).thenReturn(Map.of("data", report(5L, 2L, "APPROVED"),
                "mail_status", "FAILED: smtp.kurum.local:25 Connection refused"));
        mvc.perform(post("/api/weekly-reports/approve-link/confirm").param("token", "T1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("müdür e-postası gönderilemedi")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("smtp.kurum.local"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("FAILED"))));

        when(service.rejectViaToken(eq("T1"), any())).thenReturn(Map.of("data", report(5L, 2L, "REJECTED"),
                "mail_status", "QUEUED_RETRY: 421 try later"));
        mvc.perform(post("/api/weekly-reports/approve-link/reject").param("token", "T1").param("reason", "x"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("ekibe e-posta ile iletildi")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("421"))));
    }
}
