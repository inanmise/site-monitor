package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.TechErrorChannel;
import com.sitemonitor.model.TechErrorReport;
import com.sitemonitor.model.TechErrorReviewNote;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.techerror.TechErrorApprovalService;
import com.sitemonitor.service.techerror.TechErrorHistoryService;
import com.sitemonitor.service.techerror.TechErrorReportService;
import com.sitemonitor.service.techerror.TechErrorReviewNoteService;
import com.sitemonitor.service.techerror.TechErrorTemplate;
import com.sitemonitor.service.techerror.TechErrorValues;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Teknik hata raporu gözden geçirme uçları (UX paket B, 2026-12-25): "son değiştiren", PO bölüm notları, "değişiklik iste".
 * Kapılar gerçek, servisler sahte. Rol / kapsam matrisi: üye, başka takım (404), AUDIT (okur, çözemez), paylaşım VIEW
 * (okur, çözemez) / EDIT (çözer), PO / PO olmayan, onay izni yok, onay akışı yok, bekleyen / eskimiş.
 */
@WebMvcTest(TechErrorReviewController.class)
class TechErrorReviewControllerTest {

    private static final long A = 1L, B = 2L;
    private static final String BASE = "/api/tech-error-reports/reports/";

    @Autowired MockMvc mvc;
    @Autowired TechErrorReviewController controller;

    @MockitoBean RememberMeService rememberMeService;
    @MockitoBean UserService userService;
    @MockitoBean AuthController authController;
    @MockitoBean com.sitemonitor.service.HttpMetricsService httpMetricsService;

    @MockitoBean TechErrorReportService service;
    @MockitoBean TechErrorReviewNoteService notes;
    @MockitoBean TechErrorHistoryService history;
    @MockitoBean TeamRepository teams;
    @MockitoBean PermissionService permissions;
    @MockitoBean AuditService auditService;
    @MockitoBean TechErrorApprovalService approvals;

    private final List<TechErrorChannel> channels = new ArrayList<>();
    private final List<TechErrorReport> reports = new ArrayList<>();
    private final List<TechErrorReviewNote> stored = new ArrayList<>();

    private static Team team(long id) {
        Team t = new Team();
        t.setId(id);
        t.setName("Takım " + id);
        t.setActive(true);
        return t;
    }

    private TechErrorChannel channel(long id, long team, String executives) {
        TechErrorChannel c = new TechErrorChannel();
        c.setId(id);
        c.setTeamId(team);
        c.setName("Kanal " + id);
        c.setActive(true);
        c.setExecutiveEmails(executives);
        c.setTemplateJson(TechErrorTemplate.toJson(TechErrorTemplate.defaults("tr")));
        channels.add(c);
        return c;
    }

    private TechErrorReport report(long id, long channel, long team, String approvalState, long approvalRev, long contentRev) {
        TechErrorReport r = new TechErrorReport();
        r.setId(id);
        r.setChannelId(channel);
        r.setTeamId(team);
        r.setReportYear(2026);
        r.setReportMonth(9);
        r.setTemplateJson(TechErrorTemplate.toJson(TechErrorTemplate.defaults("tr")));
        r.setValuesJson(TechErrorValues.toJson(TechErrorValues.Values.empty()));
        r.setApprovalState(approvalState);
        r.setApprovalRev(approvalState == null ? null : approvalRev);
        r.setContentRev(contentRev);
        r.setVersion(4L);
        reports.add(r);
        return r;
    }

    private TechErrorReviewNote note(long id, String section, Long author, boolean submitted) {
        TechErrorReviewNote n = new TechErrorReviewNote();
        n.setId(id);
        n.setReportId(100L);
        n.setSectionId(section);
        n.setNote("Not " + id);
        n.setAuthorId(author);
        n.setAuthorName("PO " + author);
        n.setCreatedAt(Instant.parse("2026-10-13T09:00:00Z"));
        if (submitted) n.setSubmittedAt(Instant.parse("2026-10-13T10:00:00Z"));
        stored.add(n);
        return n;
    }

    @BeforeEach
    void setUp() {
        when(permissions.allows(any(HttpSession.class), eq("tech_error_reports.read"), eq("view"))).thenReturn(true);
        when(permissions.allows(any(HttpSession.class), eq("tech_error_reports.crud"), eq("edit"))).thenAnswer(inv -> {
            HttpSession s = inv.getArgument(0);
            return !"AUDIT".equals(s.getAttribute("systemRole"));
        });
        when(permissions.allows(any(HttpSession.class), eq("tech_error_reports.approve"), eq("execute"))).thenAnswer(inv -> {
            HttpSession s = inv.getArgument(0);
            return !"AUDIT".equals(s.getAttribute("systemRole")) && s.getAttribute("noApprove") == null;
        });
        when(teams.findById(any())).thenAnswer(inv -> Optional.of(team((Long) inv.getArgument(0))));
        when(service.channel(anyLong())).thenAnswer(inv -> channels.stream().filter(c -> c.getId().equals(inv.getArgument(0)))
                .findFirst().orElseThrow(NoSuchElementException::new));
        when(service.report(anyLong())).thenAnswer(inv -> reports.stream().filter(r -> r.getId().equals(inv.getArgument(0)))
                .findFirst().orElseThrow(NoSuchElementException::new));
        when(service.history()).thenReturn(history);
        when(notes.list(anyLong())).thenAnswer(inv -> new TechErrorReviewNoteService.Listing(new ArrayList<>(stored), false));
        when(notes.drafts(anyLong())).thenAnswer(inv -> stored.stream().filter(n -> n.getSubmittedAt() == null).toList());
        when(notes.find(anyLong(), anyLong())).thenAnswer(inv -> stored.stream()
                .filter(n -> n.getId().equals(inv.getArgument(1))).findFirst().orElse(null));
        when(approvals.isApprover(50L, A)).thenReturn(true);          // kullanıcı 50 = A takımının PO'su
        channel(10, A, "ceo@example.com");                             // onay akışlı
        channel(11, A, null);                                          // akışsız
        channel(20, B, "ceo@example.com");
        report(100, 10, A, "PENDING", 1, 1);
        report(200, 20, B, "PENDING", 1, 1);
    }

    private static MockHttpSession user(long userId, String role, long team, List<Long> manage) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "u" + userId);
        s.setAttribute("displayName", "Kişi " + userId);
        s.setAttribute("userId", userId);
        s.setAttribute("systemRole", role);
        s.setAttribute("teamId", team);
        s.setAttribute("viewTeamIds", List.of(team));
        s.setAttribute("memberTeamIds", List.of(team));
        s.setAttribute("manageTeamIds", manage);
        return s;
    }

    /** A takımının PO'su (onaylayıcı). */
    private static MockHttpSession po() {
        return user(50L, "USER", A, List.of());
    }

    /** A takımının PO olmayan üyesi. */
    private static MockHttpSession member() {
        return user(51L, "USER", A, List.of());
    }

    private static MockHttpSession audit() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "denetci");
        s.setAttribute("userId", 60L);
        s.setAttribute("systemRole", "AUDIT");
        return s;
    }

    private static MockHttpSession grantee(boolean edit) {
        MockHttpSession s = user(70L, "USER", B, List.of());
        s.setAttribute(SessionScope.ATTR_GRANT_VIEW, new ArrayList<>(List.of(A)));
        if (edit) s.setAttribute(SessionScope.ATTR_GRANT_EDIT, new ArrayList<>(List.of(A)));
        return s;
    }

    // ── Son değiştiren ───────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("son değiştiren: üye / AUDIT / paylaşım VIEW okur; başka takım 404; sistem yazarının adı verilmez")
    void fieldAuthorsScope() throws Exception {
        Map<String, TechErrorHistoryService.FieldAuthor> keys = new LinkedHashMap<>();
        keys.put("f:total-tx", new TechErrorHistoryService.FieldAuthor("Ayşe Yılmaz", Instant.parse("2026-10-13T09:00:00Z"), false));
        keys.put("x:notes", new TechErrorHistoryService.FieldAuthor("SiteMonitor", Instant.parse("2026-10-13T08:00:00Z"), true));
        when(history.fieldAuthors(100L)).thenReturn(new TechErrorHistoryService.FieldAuthors(keys, true,
                Instant.parse("2026-10-01T00:00:00Z"), true));
        for (MockHttpSession s : List.of(member(), audit(), grantee(false))) {
            mvc.perform(get(BASE + "100/field-authors").session(s))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.keys['f:total-tx'].by_name").value("Ayşe Yılmaz"))
                    .andExpect(jsonPath("$.data.keys['f:total-tx'].at").value("2026-10-13T09:00:00Z"))
                    .andExpect(jsonPath("$.data.keys['x:notes'].system").value(true))
                    .andExpect(jsonPath("$.data.keys['x:notes'].by_name").doesNotExist())
                    .andExpect(jsonPath("$.data.capped").value(true))
                    .andExpect(jsonPath("$.data.recorded_since").value("2026-10-01T00:00:00Z"))
                    .andExpect(jsonPath("$.data.incomplete").value(true));
        }
        mvc.perform(get(BASE + "200/field-authors").session(member())).andExpect(status().isNotFound());
        verify(history, never()).fieldAuthors(200L);
        mvc.perform(get(BASE + "999/field-authors").session(member())).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("son değiştiren: geçmiş servisi yoksa 'unavailable' (boş anahtar, sıfır değil); okuma izni yoksa 403")
    void fieldAuthorsUnavailableAndPermission() throws Exception {
        when(service.history()).thenReturn(null);
        mvc.perform(get(BASE + "100/field-authors").session(member()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unavailable").value(true))
                .andExpect(jsonPath("$.data.keys").isEmpty());
        when(permissions.allows(any(HttpSession.class), eq("tech_error_reports.read"), eq("view"))).thenReturn(false);
        mvc.perform(get(BASE + "100/field-authors").session(member())).andExpect(status().isForbidden());
    }

    // ── Liste ve bayraklar ───────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("liste: PO taslakları görür, can_add / can_request_changes; PO olmayan taslak görmez, çözebilir")
    void listingFlags() throws Exception {
        note(1, "summary", 50L, true);
        note(2, "rates", 50L, false);                        // taslak
        mvc.perform(get(BASE + "100/review-notes").session(po()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.is_approver").value(true))
                .andExpect(jsonPath("$.data.can_add").value(true))
                .andExpect(jsonPath("$.data.can_request_changes").value(true))
                .andExpect(jsonPath("$.data.notes.length()").value(2))
                .andExpect(jsonPath("$.data.draft_count").value(1))
                .andExpect(jsonPath("$.data.open_count").value(1))
                .andExpect(jsonPath("$.data.open_sections").value(1))
                .andExpect(jsonPath("$.data.notes[1].draft").value(true))
                .andExpect(jsonPath("$.data.notes[1].own").value(true))
                .andExpect(jsonPath("$.data.notes[0].author_name").value("PO 50"))
                .andExpect(jsonPath("$.data.notes[0].author_id").doesNotExist())
                .andExpect(jsonPath("$.data.max_note").value(TechErrorReviewNoteService.MAX_NOTE));
        mvc.perform(get(BASE + "100/review-notes").session(member()))
                .andExpect(jsonPath("$.data.is_approver").value(false))
                .andExpect(jsonPath("$.data.can_add").value(false))
                .andExpect(jsonPath("$.data.can_request_changes").value(false))
                .andExpect(jsonPath("$.data.can_resolve").value(true))
                .andExpect(jsonPath("$.data.notes.length()").value(1))
                .andExpect(jsonPath("$.data.draft_count").value(0));
        mvc.perform(get(BASE + "100/review-notes").session(audit()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.can_resolve").value(false))
                .andExpect(jsonPath("$.data.notes.length()").value(1));
        mvc.perform(get(BASE + "100/review-notes").session(grantee(false)))
                .andExpect(jsonPath("$.data.can_resolve").value(false));
        mvc.perform(get(BASE + "100/review-notes").session(grantee(true)))
                .andExpect(jsonPath("$.data.can_resolve").value(true));
        mvc.perform(get(BASE + "200/review-notes").session(po())).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("liste: eskimiş istekte not eklenmez ama değişiklik istenebilir; bekleyen değilse ikisi de yok; akışsız kanalda PO değil")
    void listingStalePendingAndNoFlow() throws Exception {
        reports.get(0).setContentRev(2L);                    // onaydan sonra içerik değişti
        mvc.perform(get(BASE + "100/review-notes").session(po()))
                .andExpect(jsonPath("$.data.can_add").value(false))
                .andExpect(jsonPath("$.data.can_request_changes").value(true));
        reports.get(0).setContentRev(1L);
        reports.get(0).setApprovalState("APPROVED");
        mvc.perform(get(BASE + "100/review-notes").session(po()))
                .andExpect(jsonPath("$.data.can_add").value(false))
                .andExpect(jsonPath("$.data.can_request_changes").value(false));
        report(101, 11, A, "PENDING", 1, 1);                 // akışsız kanal
        mvc.perform(get(BASE + "101/review-notes").session(po()))
                .andExpect(jsonPath("$.data.is_approver").value(false))
                .andExpect(jsonPath("$.data.can_add").value(false));
        MockHttpSession noApprove = po();
        noApprove.setAttribute("noApprove", Boolean.TRUE);
        mvc.perform(get(BASE + "100/review-notes").session(noApprove))
                .andExpect(jsonPath("$.data.is_approver").value(false));
    }

    // ── Not ekle / sil ───────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("not ekleme: PO ekler (denetim kaydı, metin yok); PO olmayan / onay izni olmayan 403; başka takım 404")
    void addGates() throws Exception {
        TechErrorReviewNote created = note(5, "summary", 50L, false);
        created.setFieldId("total-tx");
        when(notes.add(eq(100L), eq("summary"), eq("total-tx"), eq("Toplamı kontrol edin"), eq(50L), eq("Kişi 50"))).thenReturn(created);
        mvc.perform(post(BASE + "100/review-notes").session(po()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"section_id\":\"summary\",\"field_id\":\"total-tx\",\"note\":\"Toplamı kontrol edin\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.note.id").value(5))
                .andExpect(jsonPath("$.data.note.field_id").value("total-tx"))
                .andExpect(jsonPath("$.data.draft_count").value(1));
        verify(auditService).recordAction(eq("TECH_ERROR_REVIEW_NOTE_ADD"), any(HttpSession.class), any(HttpServletRequest.class), eq("TECH_ERROR_REPORT"),
                eq("100"), argThat(d -> d != null && !String.valueOf(d).contains("Toplamı kontrol")));

        mvc.perform(post(BASE + "100/review-notes").session(member()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"section_id\":\"summary\",\"note\":\"x\"}"))
                .andExpect(status().isForbidden());
        MockHttpSession noApprove = po();
        noApprove.setAttribute("noApprove", Boolean.TRUE);
        mvc.perform(post(BASE + "100/review-notes").session(noApprove).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"section_id\":\"summary\",\"note\":\"x\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(BASE + "100/review-notes").session(audit()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"section_id\":\"summary\",\"note\":\"x\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(BASE + "200/review-notes").session(po()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"section_id\":\"summary\",\"note\":\"x\"}"))
                .andExpect(status().isNotFound());
        verify(notes, never()).add(anyLong(), anyString(), any(), eq("x"), anyLong(), any());
    }

    @Test
    @DisplayName("not ekleme: bölüm yoksa 400; akışsız kanal 409; servis 409 (bekleyen değil / eskimiş) aynen döner; onay servisi yoksa 409")
    void addValidationAndConflicts() throws Exception {
        mvc.perform(post(BASE + "100/review-notes").session(po()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("section_id"));
        report(101, 11, A, "PENDING", 1, 1);
        mvc.perform(post(BASE + "101/review-notes").session(po()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"section_id\":\"summary\",\"note\":\"x\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("APPROVAL_FLOW_REMOVED"));
        when(notes.add(anyLong(), anyString(), any(), anyString(), anyLong(), any()))
                .thenThrow(new CodedConflictException("APPROVAL_STALE", "Eskidi"));
        mvc.perform(post(BASE + "100/review-notes").session(po()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"section_id\":\"summary\",\"note\":\"x\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("APPROVAL_STALE"));
        verify(auditService, never()).recordAction(eq("TECH_ERROR_REVIEW_NOTE_ADD"), any(HttpSession.class), any(HttpServletRequest.class), any(), any(), any());

        TechErrorApprovalService saved = controller.approvals;
        controller.approvals = null;
        try {
            mvc.perform(post(BASE + "100/review-notes").session(po()).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"section_id\":\"summary\",\"note\":\"x\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("APPROVAL_UNAVAILABLE"));
            mvc.perform(get(BASE + "100/review-notes").session(po()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.is_approver").value(false));
        } finally {
            controller.approvals = saved;
        }
    }

    @Test
    @DisplayName("taslak silme: yalnız kendi taslağı (servis false → 404, denetim yok); onay izni gerekir")
    void deleteOwnDraft() throws Exception {
        when(notes.deleteOwnDraft(100L, 7L, 50L)).thenReturn(true);
        mvc.perform(delete(BASE + "100/review-notes/7").session(po())).andExpect(status().isOk());
        verify(auditService).recordAction(eq("TECH_ERROR_REVIEW_NOTE_DELETE"), any(HttpSession.class), any(HttpServletRequest.class), eq("TECH_ERROR_REPORT"),
                eq("100"), any());
        mvc.perform(delete(BASE + "100/review-notes/8").session(po())).andExpect(status().isNotFound());
        mvc.perform(delete(BASE + "100/review-notes/7").session(audit())).andExpect(status().isForbidden());
        mvc.perform(delete(BASE + "200/review-notes/7").session(po())).andExpect(status().isNotFound());
        verify(notes, never()).deleteOwnDraft(eq(200L), anyLong(), anyLong());
        // Okuma izni yoksa raporun varlığı bile söylenmez, silme hiç denenmez (inceleme 2026-12-25)
        when(permissions.allows(any(HttpSession.class), eq("tech_error_reports.read"), eq("view"))).thenReturn(false);
        mvc.perform(delete(BASE + "100/review-notes/9").session(po())).andExpect(status().isForbidden());
        verify(notes, never()).deleteOwnDraft(eq(100L), eq(9L), anyLong());
    }

    // ── Çözüldü ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("çözüldü: üye ve paylaşım EDIT işaretler; AUDIT ve paylaşım VIEW 403; taslak / yok 404; değişmezse denetim yok")
    void resolveGates() throws Exception {
        note(3, "summary", 50L, true);
        note(4, "rates", 50L, false);
        when(notes.resolve(eq(100L), eq(3L), anyLong(), any())).thenReturn(true);
        mvc.perform(post(BASE + "100/review-notes/3/resolve").session(member()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changed").value(true));
        verify(notes).resolve(100L, 3L, 51L, "Kişi 51");
        mvc.perform(post(BASE + "100/review-notes/3/resolve").session(grantee(true)))
                .andExpect(status().isOk());
        mvc.perform(post(BASE + "100/review-notes/3/resolve").session(audit())).andExpect(status().isForbidden());
        mvc.perform(post(BASE + "100/review-notes/3/resolve").session(grantee(false))).andExpect(status().isForbidden());
        mvc.perform(post(BASE + "100/review-notes/4/resolve").session(member())).andExpect(status().isNotFound());
        mvc.perform(post(BASE + "100/review-notes/99/resolve").session(member())).andExpect(status().isNotFound());
        mvc.perform(post(BASE + "200/review-notes/3/resolve").session(member())).andExpect(status().isNotFound());
        verify(auditService, org.mockito.Mockito.times(2)).recordAction(eq("TECH_ERROR_REVIEW_NOTE_RESOLVE"), any(HttpSession.class),
                any(HttpServletRequest.class), eq("TECH_ERROR_REPORT"), eq("100"), any());

        when(notes.resolve(eq(100L), eq(3L), anyLong(), any())).thenReturn(false);
        mvc.perform(post(BASE + "100/review-notes/3/resolve").session(member()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changed").value(false));
        verify(auditService, org.mockito.Mockito.times(2)).recordAction(eq("TECH_ERROR_REVIEW_NOTE_RESOLVE"), any(HttpSession.class),
                any(HttpServletRequest.class), eq("TECH_ERROR_REPORT"), eq("100"), any());
    }

    // ── Değişiklik iste ──────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("değişiklik iste: not boşsa taslak bölümlerinden ret notu üretilir; mevcut ret yolu (decide, reddet) çağrılır")
    void requestChangesAutoNote() throws Exception {
        note(1, "summary", 50L, false);
        note(2, "summary", 50L, false);
        note(3, "rates", 50L, false);
        when(approvals.decide(any(), any(), any(), eq(50L), eq(false), anyString(), eq("app")))
                .thenReturn(new TechErrorApprovalService.Decision("REJECTED", null, null, Instant.parse("2026-10-13T11:00:00Z"), 3));
        mvc.perform(post(BASE + "100/approval/request-changes").session(po()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("rejected"))
                .andExpect(jsonPath("$.data.review_notes").value(3))
                .andExpect(jsonPath("$.data.approval.raw_state").value("PENDING"))
                .andExpect(jsonPath("$.data.review").exists());
        verify(approvals).decide(any(), any(), any(), eq(50L), eq(false),
                argThat(n -> n.startsWith("Değişiklik istendi — 2 bölümde not")), eq("app"));
        verify(auditService).recordAction(eq("TECH_ERROR_REPORT_REJECT"), any(HttpSession.class), any(HttpServletRequest.class), eq("TECH_ERROR_REPORT"),
                eq("100"), any());
    }

    @Test
    @DisplayName("değişiklik iste: yazılan not aynen gider; taslak da not da yoksa 400; onay izni yoksa 403; başka takım 404")
    void requestChangesValidation() throws Exception {
        when(approvals.decide(any(), any(), any(), anyLong(), eq(false), anyString(), anyString()))
                .thenReturn(new TechErrorApprovalService.Decision("REJECTED", null, null, Instant.parse("2026-10-13T11:00:00Z"), 0));
        mvc.perform(post(BASE + "100/approval/request-changes").session(po()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"Rakamları düzeltin\"}"))
                .andExpect(status().isOk());
        verify(approvals).decide(any(), any(), any(), eq(50L), eq(false), eq("Rakamları düzeltin"), eq("app"));

        mvc.perform(post(BASE + "100/approval/request-changes").session(po()).contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("note"));
        MockHttpSession noApprove = po();
        noApprove.setAttribute("noApprove", Boolean.TRUE);
        mvc.perform(post(BASE + "100/approval/request-changes").session(noApprove).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"x\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(BASE + "200/approval/request-changes").session(po()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"x\"}"))
                .andExpect(status().isNotFound());
        verify(approvals, never()).decide(any(), any(), any(), anyLong(), eq(false), eq("x"), anyString());
    }

    @Test
    @DisplayName("değişiklik iste: karar kaybedilirse (onaylandı / PO değil) kod aynen döner ve BAŞARISIZ denetim kaydı yazılır")
    void requestChangesLostRace() throws Exception {
        note(1, "summary", 50L, false);
        when(approvals.decide(any(), any(), any(), anyLong(), eq(false), anyString(), anyString()))
                .thenThrow(new CodedConflictException("APPROVAL_NOT_PENDING", "Karar verildi"));
        mvc.perform(post(BASE + "100/approval/request-changes").session(po()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("APPROVAL_NOT_PENDING"));
        verify(auditService).recordAction(eq("TECH_ERROR_REPORT_REJECT"), any(HttpSession.class), any(HttpServletRequest.class), eq("TECH_ERROR_REPORT"),
                eq("100"), argThat(d -> String.valueOf(d).contains("FAILED") && String.valueOf(d).contains("APPROVAL_NOT_PENDING")));

        doThrow(new SecurityException("Yalnız PO"))
                .when(approvals).decide(any(), any(), any(), anyLong(), eq(false), anyString(), anyString());
        mvc.perform(post(BASE + "100/approval/request-changes").session(member()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"y\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("değişiklik iste ve not uçları okuma izni olmadan 403; kimlik doğrulanmamış istek reddedilir")
    void readPermissionGates() throws Exception {
        when(permissions.allows(any(HttpSession.class), eq("tech_error_reports.read"), eq("view"))).thenReturn(false);
        mvc.perform(get(BASE + "100/review-notes").session(po())).andExpect(status().isForbidden());
        mvc.perform(post(BASE + "100/approval/request-changes").session(po()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":\"x\"}")).andExpect(status().isForbidden());
        verify(approvals, never()).decide(any(), any(), any(), anyLong(), eq(false), anyString(), anyString());
        verify(notes, never()).list(isNull());
    }
}
