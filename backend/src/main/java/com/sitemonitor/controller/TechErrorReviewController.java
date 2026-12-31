package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.TechErrorChannel;
import com.sitemonitor.model.TechErrorReport;
import com.sitemonitor.model.TechErrorReviewNote;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.techerror.TechErrorApprovalService;
import com.sitemonitor.service.techerror.TechErrorHistoryService;
import com.sitemonitor.service.techerror.TechErrorReportService;
import com.sitemonitor.service.techerror.TechErrorReviewNoteService;
import com.sitemonitor.service.techerror.TechErrorTemplate;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/**
 * Kanal teknik hata raporu — karşılaştırma ve gözden geçirme (UX paket B, 2026-12-25).
 * <ul>
 *   <li>{@code GET /reports/{id}/field-authors}: alan başına "son değiştiren" (geçmiş olaylarından, tek sorgu).</li>
 *   <li>PO bölüm notları: onay BEKLERKEN (eskimemiş) takımın PO'su bölüme / alana not düşer (taslak), "Değişiklik iste"
 *       = mevcut ret yolu + taslakların gönderimi. Takım (içerik yazanlar) gönderilmiş notu "çözüldü" işaretler.</li>
 * </ul>
 * Kapılar: okuma = raporun okuma kapısı ({@link TechErrorReportController#canRead}); not ekleme / silme / değişiklik iste
 * = {@code tech_error_reports.approve/execute} + takımın PO'su + onay akışı; çözüldü = içerik yazma kapısı
 * ({@link TechErrorReportController#canWrite}, EDIT paylaşımı dahil). Taslak notlar yalnız onaylayıcılara görünür.
 */
@RestController
@RequestMapping("/api/tech-error-reports")
public class TechErrorReviewController {

    static final String READ = "tech_error_reports.read";
    static final String CRUD = "tech_error_reports.crud";
    static final String APPROVE = "tech_error_reports.approve";

    /** Otomatik ret notunda adı geçen bölüm sayısı üst sınırı. */
    static final int SUMMARY_SECTIONS = 5;

    private final TechErrorReportService service;
    private final TechErrorReviewNoteService notes;
    private final TeamRepository teams;
    private final PermissionService permissions;
    private final AuditService auditService;

    /** Onay servisi (yoksa — dilim testleri — not ekleme / değişiklik iste 409 {@code APPROVAL_UNAVAILABLE}). */
    @Autowired(required = false)
    TechErrorApprovalService approvals;

    public TechErrorReviewController(TechErrorReportService service, TechErrorReviewNoteService notes, TeamRepository teams,
                                     PermissionService permissions, AuditService auditService) {
        this.service = service;
        this.notes = notes;
        this.teams = teams;
        this.permissions = permissions;
        this.auditService = auditService;
    }

    // ── Son değiştiren ───────────────────────────────────────────────────────────────────────────────

    @GetMapping("/reports/{id}/field-authors")
    public ResponseEntity<Map<String, Object>> fieldAuthors(@PathVariable Long id, HttpSession session) {
        requireRead(session);
        TechErrorReport r = readableReport(id, session);
        TechErrorHistoryService h = service.history();
        Map<String, Object> data = new LinkedHashMap<>();
        if (h == null) {
            data.put("keys", Map.of());
            data.put("capped", false);
            data.put("recorded_since", null);
            data.put("unavailable", true);
            return ok(data);
        }
        TechErrorHistoryService.FieldAuthors fa = h.fieldAuthors(r.getId());
        Map<String, Object> keys = new LinkedHashMap<>();
        for (Map.Entry<String, TechErrorHistoryService.FieldAuthor> e : fa.keys().entrySet()) {
            TechErrorHistoryService.FieldAuthor a = e.getValue();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("by_name", a.system() ? null : a.byName());
            row.put("at", iso(a.at()));
            row.put("system", a.system());
            keys.put(e.getKey(), row);
        }
        data.put("keys", keys);
        data.put("capped", fa.capped());
        data.put("recorded_since", iso(fa.recordedSince()));
        // Bir olayın ayrıntısı eksikti: daha eski olaylardan gelen yazarlar bilinçli olarak gösterilmez (inceleme 2026-12-25)
        data.put("incomplete", fa.incomplete());
        return ok(data);
    }

    // ── Bölüm notları ────────────────────────────────────────────────────────────────────────────────

    @GetMapping("/reports/{id}/review-notes")
    public ResponseEntity<Map<String, Object>> list(@PathVariable Long id, HttpSession session) {
        requireRead(session);
        TechErrorReport r = readableReport(id, session);
        return ok(listing(r, session));
    }

    @PostMapping("/reports/{id}/review-notes")
    public ResponseEntity<Map<String, Object>> add(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                   HttpSession session, HttpServletRequest request) {
        requireRead(session);
        requireApprovePermission(session);
        TechErrorReport r = readableReport(id, session);
        Gate g = approverGate(r, session);
        Map<String, Object> b = body == null ? Map.of() : body;
        String sectionId = str(b.get("section_id"));
        String fieldId = str(b.get("field_id"));
        String note = b.get("note") == null ? null : String.valueOf(b.get("note"));
        if (sectionId == null) {
            throw new FieldValidationException("section_id", Msg.t("Notun ait olduğu bölümü seçin.", "Choose the section the note belongs to."));
        }
        TechErrorReviewNote n = notes.add(r.getId(), sectionId, fieldId, note, g.userId(), displayName(session));
        auditService.recordAction("TECH_ERROR_REVIEW_NOTE_ADD", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                AuditDetail.of("section_id", sectionId, "field_id", fieldId, "channel", g.channel().getName(), "length", n.getNote().length()));
        Map<String, Object> data = listing(service.report(id), session);
        data.put("note", row(n, g.userId()));
        return ok(data);
    }

    @DeleteMapping("/reports/{id}/review-notes/{noteId}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long id, @PathVariable Long noteId, HttpSession session,
                                                      HttpServletRequest request) {
        requireRead(session);
        requireApprovePermission(session);
        TechErrorReport r = readableReport(id, session);
        Long uid = userId(session);
        if (!notes.deleteOwnDraft(r.getId(), noteId, uid)) {
            throw notFoundNote();
        }
        auditService.recordAction("TECH_ERROR_REVIEW_NOTE_DELETE", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                AuditDetail.of("note_id", noteId));
        return ok(listing(service.report(id), session));
    }

    @PostMapping("/reports/{id}/review-notes/{noteId}/resolve")
    public ResponseEntity<Map<String, Object>> resolve(@PathVariable Long id, @PathVariable Long noteId, HttpSession session,
                                                       HttpServletRequest request) {
        requireRead(session);
        if (!permissions.allows(session, CRUD, "edit")) throw new SecurityException(CRUD + " yetkisi gerekli");
        TechErrorReport r = readableReport(id, session);
        if (!TechErrorReportController.canWrite(session, r.getTeamId())) {
            throw new SecurityException(Msg.t(
                    "Notu yalnız raporu düzenleyebilenler (takımın üyeleri, yöneticileri ya da düzenleme paylaşımı olanlar) çözüldü işaretleyebilir.",
                    "Only people who can edit the report (team members, managers or people with an edit share) can mark the note resolved."));
        }
        TechErrorReviewNote n = notes.find(r.getId(), noteId);
        if (n == null || n.getSubmittedAt() == null) throw notFoundNote();
        boolean changed = notes.resolve(r.getId(), noteId, userId(session), displayName(session));
        if (changed) {
            auditService.recordAction("TECH_ERROR_REVIEW_NOTE_RESOLVE", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                    AuditDetail.of("note_id", noteId, "section_id", n.getSectionId()));
        }
        Map<String, Object> data = listing(service.report(id), session);
        data.put("changed", changed);
        return ok(data);
    }

    /**
     * "Değişiklik iste": mevcut ret yolu ({@link TechErrorApprovalService#decide}) — taslak notlar ret kazandıktan sonra
     * gönderilir, karar e-postası onları bölüm bölüm listeler. Not boşsa bölümleri sayan kısa bir ret notu üretilir.
     */
    @PostMapping("/reports/{id}/approval/request-changes")
    public ResponseEntity<Map<String, Object>> requestChanges(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
                                                              HttpSession session, HttpServletRequest request) {
        requireRead(session);
        requireApprovePermission(session);
        TechErrorApprovalService a = requireApprovals();
        TechErrorReport r = readableReport(id, session);
        TechErrorChannel ch = service.channel(r.getChannelId());
        Team team = teams.findById(r.getTeamId()).orElseThrow(TechErrorReviewController::notFoundReport);
        Map<String, Object> b = body == null ? Map.of() : body;
        String raw = b.get("note") == null ? null : String.valueOf(b.get("note"));
        List<TechErrorReviewNote> drafts = notes.drafts(r.getId());
        String note = raw == null || raw.isBlank() ? autoNote(r, ch, drafts) : raw;
        if (note == null) {
            throw new FieldValidationException("note", Msg.t(
                    "Değişiklik istemek için bir bölüme not düşün ya da ret notunu yazın.",
                    "To request changes, add a note to a section or write a rejection note."));
        }
        TechErrorApprovalService.Decision d;
        try {
            d = a.decide(r, ch, team, userId(session), false, note, "app");
        } catch (RuntimeException e) {
            auditService.recordAction("TECH_ERROR_REPORT_REJECT", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                    AuditDetail.of("outcome", "FAILED", "request_changes", true,
                            "reason", e instanceof CodedConflictException c ? c.getCode() : e.getClass().getSimpleName()));
            throw e;
        }
        auditService.recordAction("TECH_ERROR_REPORT_REJECT", session, request, "TECH_ERROR_REPORT", String.valueOf(id),
                AuditDetail.of("via", "app", "channel", ch.getName(), "request_changes", true, "review_notes", d.reviewNotes()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", d.state().toLowerCase(Locale.ROOT));
        data.put("review_notes", d.reviewNotes());
        TechErrorReport fresh = service.report(id);
        data.put("approval", TechErrorReportController.approvalDto(TechErrorReportController.rowOf(fresh)));
        data.put("review", listing(fresh, session));
        return ok(data);
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────────────────────────────

    /** Notlar + bu oturumun yapabilecekleri. Taslaklar yalnız onaylayıcıya; okuyan herkes gönderilmiş notları görür. */
    private Map<String, Object> listing(TechErrorReport r, HttpSession session) {
        Map<String, Object> m = new LinkedHashMap<>();
        TechErrorChannel ch = service.channel(r.getChannelId());
        Long uid = userId(session);
        boolean required = TechErrorApprovalService.approvalRequired(ch);
        boolean approver = required && approvals != null && uid != null && permissions.allows(session, APPROVE, "execute")
                && approvals.isApprover(uid, r.getTeamId());
        boolean pending = "PENDING".equals(r.getApprovalState());
        boolean stale = TechErrorReviewNoteService.isStale(r);
        TechErrorReviewNoteService.Listing l = notes.list(r.getId());
        List<Map<String, Object>> rows = new ArrayList<>();
        int open = 0;
        int draft = 0;
        Set<String> openSections = new LinkedHashSet<>();
        for (TechErrorReviewNote n : l.notes()) {
            boolean isDraft = n.getSubmittedAt() == null;
            if (isDraft) {
                draft++;
                if (!approver) continue;
            } else if (n.getResolvedAt() == null) {
                open++;
                openSections.add(n.getSectionId());
            }
            rows.add(row(n, uid));
        }
        m.put("notes", rows);
        m.put("open_count", open);
        m.put("open_sections", openSections.size());
        m.put("draft_count", approver ? draft : 0);
        m.put("capped", l.capped());
        m.put("is_approver", approver);
        m.put("can_add", approver && pending && !stale);
        m.put("can_request_changes", approver && pending);
        m.put("can_resolve", permissions.allows(session, CRUD, "edit") && TechErrorReportController.canWrite(session, r.getTeamId()));
        m.put("max_note", TechErrorReviewNoteService.MAX_NOTE);
        m.put("max_drafts", TechErrorReviewNoteService.MAX_DRAFTS);
        return m;
    }

    private static Map<String, Object> row(TechErrorReviewNote n, Long uid) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", n.getId());
        m.put("section_id", n.getSectionId());
        m.put("field_id", n.getFieldId());
        m.put("note", n.getNote());
        m.put("author_name", n.getAuthorName());
        m.put("created_at", iso(n.getCreatedAt()));
        m.put("submitted_at", iso(n.getSubmittedAt()));
        m.put("resolved_at", iso(n.getResolvedAt()));
        m.put("resolved_by_name", n.getResolvedByName());
        m.put("draft", n.getSubmittedAt() == null);
        m.put("own", uid != null && uid.equals(n.getAuthorId()));
        return m;
    }

    /** Ret notu boşsa taslakların bölümlerinden kısa özet; taslak da yoksa null (alan hatası). */
    private String autoNote(TechErrorReport r, TechErrorChannel ch, List<TechErrorReviewNote> drafts) {
        if (drafts == null || drafts.isEmpty()) return null;
        TechErrorTemplate.Template t = TechErrorTemplate.fromStored(r.getTemplateJson());
        boolean en = t != null && t.en();
        LinkedHashSet<String> titles = new LinkedHashSet<>();
        if (t != null) {
            for (TechErrorTemplate.Section s : t.sections()) {
                for (TechErrorReviewNote n : drafts) {
                    if (s.id().equals(n.getSectionId())) {
                        titles.add(TechErrorTemplate.resolve(s.title() == null ? "" : s.title(), ch == null ? "" : ch.getName(),
                                r.getReportYear() == null ? 0 : r.getReportYear(), r.getReportMonth() == null ? 0 : r.getReportMonth(), t.lang()));
                        break;
                    }
                }
            }
        }
        int sections = new LinkedHashSet<>(drafts.stream().map(TechErrorReviewNote::getSectionId).toList()).size();
        List<String> shown = titles.stream().filter(s -> s != null && !s.isBlank()).limit(SUMMARY_SECTIONS).toList();
        String list = String.join(", ", shown);
        if (titles.size() > shown.size()) list = list + " …";
        String text = en
                ? "Changes requested — notes in " + sections + (sections == 1 ? " section" : " sections") + (list.isEmpty() ? "." : ": " + list + ".")
                : "Değişiklik istendi — " + sections + " bölümde not" + (list.isEmpty() ? "." : ": " + list + ".");
        return TechErrorReviewNoteService.fit(text, TechErrorReviewNoteService.MAX_NOTE);
    }

    private record Gate(Long userId, TechErrorChannel channel) {}

    /** Not ekleme kapısı: akış var + onay servisi var + takımın PO'su. Durum (bekleyen / eskimemiş) servis kontrol eder. */
    private Gate approverGate(TechErrorReport r, HttpSession session) {
        TechErrorApprovalService a = requireApprovals();
        TechErrorChannel ch = service.channel(r.getChannelId());
        if (!TechErrorApprovalService.approvalRequired(ch)) {
            throw new CodedConflictException("APPROVAL_FLOW_REMOVED", Msg.t(
                    "Bu kanalda onay akışı yok (yönetici alıcısı tanımlı değil); bölüm notu düşülemez.",
                    "This channel has no approval flow (no executive recipients); section notes can't be added."));
        }
        Long uid = userId(session);
        if (!a.isApprover(uid, r.getTeamId())) {
            throw new SecurityException(Msg.t(
                    "Bölüm notunu yalnız takımın PO (ürün sahibi) rolündeki aktif üyeleri düşebilir.",
                    "Only the team's active members with the PO (product owner) role can add section notes."));
        }
        return new Gate(uid, ch);
    }

    private TechErrorApprovalService requireApprovals() {
        if (approvals == null) {
            throw new CodedConflictException("APPROVAL_UNAVAILABLE", Msg.t("Onay akışı bu sunucuda kullanılamıyor.",
                    "The approval flow is not available on this server."));
        }
        return approvals;
    }

    private void requireRead(HttpSession session) {
        if (!permissions.allows(session, READ, "view")) throw new SecurityException(READ + " yetkisi gerekli");
        TechErrorReportController.requireModuleVisible(session);
    }

    private void requireApprovePermission(HttpSession session) {
        if (!permissions.allows(session, APPROVE, "execute")) throw new SecurityException(APPROVE + " yetkisi gerekli");
    }

    private TechErrorReport readableReport(Long id, HttpSession session) {
        TechErrorReport r = service.report(id);
        if (!TechErrorReportController.canRead(session, r.getTeamId())) throw notFoundReport();
        return r;
    }

    private static NoSuchElementException notFoundReport() {
        return new NoSuchElementException(Msg.t(
                "Rapor bulunamadı; silinmiş olabilir ya da görme yetkiniz yok. Listeyi yenileyin.",
                "The report wasn't found; it may have been deleted or you can't see it. Refresh the list."));
    }

    private static NoSuchElementException notFoundNote() {
        return new NoSuchElementException(Msg.t(
                "Not bulunamadı; silinmiş, gönderilmiş ya da size ait olmayabilir. Sayfayı yenileyin.",
                "The note wasn't found; it may have been deleted, submitted or not be yours. Refresh the page."));
    }

    private static String str(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static String iso(Instant t) {
        return t == null ? null : t.toString();
    }

    private static Long userId(HttpSession session) {
        Object v = session.getAttribute("userId");
        if (v instanceof Number n) return Long.valueOf(n.longValue());
        try { return v == null ? null : Long.valueOf(String.valueOf(v)); } catch (NumberFormatException e) { return null; }
    }

    private static String displayName(HttpSession session) {
        Object d = session.getAttribute("displayName");
        if (d instanceof String s && !s.isBlank()) return s;
        Object u = session.getAttribute("username");
        return u instanceof String s && !s.isBlank() ? s : null;
    }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        return ResponseEntity.ok(body);
    }
}
