package com.sitemonitor.controller;

import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.model.WeeklyReportImage;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.MonitoringWeeklyStatsService;
import com.sitemonitor.service.WeeklyReportKpiService;
import com.sitemonitor.service.WeeklyReportReminderService;
import com.sitemonitor.service.WeeklyReportService;
import com.sitemonitor.service.WeeklyReportService.Actor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Haftalık rapor REST API'si. Yetki kontrolleri WeeklyReportService'tedir
 * (USER kendi takımını düzenler; onay/iade PO/TEAM_ADMIN/ADMIN);
 * AuthInterceptor /api/** için oturum zorunluluğunu zaten uygular.
 */
@Slf4j
@RestController
@RequestMapping("/api/weekly-reports")
@RequiredArgsConstructor
public class WeeklyReportController {

    private final WeeklyReportService service;
    private final WeeklyReportReminderService reminderService;
    // Matris izinleri weekly_reports.read / .crud katalogda tanımlıydı ama HİÇBİR uç sormuyordu:
    // Yetki Matrisi'nde kapatmak etkisizdi (yalnız .approve serviste okunuyordu). Rol kapısı burada,
    // takım kapsamı (Actor) serviste — diğer controller'larla aynı iki katman.
    private final com.sitemonitor.service.PermissionService permissionService;
    private final AuditService auditService;
    private final WeeklyReportKpiService kpiService;
    private final MonitoringWeeklyStatsService monitoringStatsService;
    private final com.sitemonitor.service.AppSettingsService appSettings;   // son giriş zamanı (2026-09-12)
    private final com.sitemonitor.repository.IncidentRecordRepository incidentRepo;   // öneri: açık olay sayısı (2026-09-13)
    private final com.sitemonitor.repository.TeamRepository teamRepo;                  // takım kanal şablonu (2026-09-13)
    private final com.sitemonitor.service.WeeklyReportTeamInfoService teamInfo;        // ayar satırı: PO / müdür / son rapor (2026-09-30)
    @org.springframework.beans.factory.annotation.Value("${site.monitor.weekly-report.reminder-enabled:true}")
    private boolean reminderEnabled;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(
            @RequestParam(required = false) Long teamId,
            @RequestParam(required = false) Integer year,
            HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        Actor actor = actor(session);
        List<WeeklyReport> reports = service.list(teamId, year, actor);
        // Liste görünümünde content_json taşınmaz (boyut) — özet alanlar yeter
        Map<Long, String> mailStatuses = service.lastMailStatuses(
                reports.stream().map(WeeklyReport::getId).toList());
        Map<Long, Long> commentCounts = service.commentCounts(reports.stream().map(WeeklyReport::getId).toList());
        // Satır bayrakları (2026-11-26, P1 / P3 / P4) — tek değerlendirme, satır başına sorgu YOK (onay yetkisi bir kez okunur)
        WeeklyReportService.AccessView av = accessViewOrNull(actor);
        List<Map<String, Object>> summaries = reports.stream().map(r -> {
            Map<String, Object> m = summary(r);
            m.put("last_mail_status", mailStatuses.get(r.getId()));
            m.put("comment_count", commentCounts.getOrDefault(r.getId(), 0L));   // yorum rozeti (2026-09-13)
            m.put("rejected_at", r.getRejectedAt());
            if (av != null) {
                m.put("can_approve", av.canApprove(r));
                m.put("can_edit", av.canEdit(r));
                m.put("can_withdraw", av.canWithdraw(r));
                m.put("can_delete", av.canDelete(r));
            }
            return m;
        }).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", summaries);
        if (av != null) body.put("rejected_edit_days", av.graceDays());
        return ok(body);
    }

    /** Bayrak görünümü; okunamazsa null — bayraklar yazılmaz (istemci bugünkü kurala düşer). */
    private WeeklyReportService.AccessView accessViewOrNull(Actor a) {
        try {
            return service.accessView(a);
        } catch (Exception e) {
            log.warn("Haftalık rapor bayrakları hesaplanamadı (user={}): {}", a.userId(), e.toString());
            return null;
        }
    }

    /** Raporun mail gönderim geçmişi — Geçmiş modal'ı. */
    @GetMapping("/{id}/mails")
    public ResponseEntity<Map<String, Object>> mails(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        List<Map<String, Object>> data = service.mails(id, actor(session)).stream().map(m -> {
            Map<String, Object> x = new LinkedHashMap<String, Object>();
            x.put("id", m.getId());
            x.put("mail_type", m.getMailType());
            x.put("from_address", m.getFromAddress());
            x.put("to_addresses", m.getToAddresses());
            x.put("cc_addresses", m.getCcAddresses());
            x.put("subject", m.getSubject());
            x.put("status", m.getStatus());
            x.put("created_by", m.getCreatedBy());
            x.put("created_at", m.getCreatedAt());
            x.put("body_html", m.getBodyHtml());
            return (Map<String, Object>) x;
        }).toList();
        return ok(Map.of("data", data));
    }

    /** Son giriş zamanı (2026-09-12): sayfa başlığındaki "⏰ Son giriş" canlı ayardan. Okuma yetkisi yeter. */
    @GetMapping("/deadline")
    public ResponseEntity<Map<String, Object>> deadline(HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        com.sitemonitor.service.WeeklyReportDeadline d = com.sitemonitor.service.WeeklyReportDeadline.resolve(appSettings);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("day", d.dayCode());
        m.put("time", d.timeText());
        m.put("day_tr", d.dayNameTr());
        m.put("day_en", d.dayNameEn());
        m.put("valid", d.valid());
        return ok(Map.of("data", m));
    }

    /** Yorum dizisi (2026-09-13): raporu görebilen herkes okur. */
    @GetMapping("/{id}/comments")
    public ResponseEntity<Map<String, Object>> comments(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        return ok(Map.of("data", service.comments(id, actor(session))));
    }

    /** Yorum ekle (COMMENT): AUDIT hariç, raporu görebilen herkes; denetim kaydı düşer. */
    @PostMapping("/{id}/comments")
    public ResponseEntity<Map<String, Object>> addComment(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                          HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "weekly_reports.read", "view");
        var c = service.addComment(id, body.get("text") == null ? null : body.get("text").toString(), actor(session));
        auditService.recordAction("WEEKLY_REPORT_COMMENT", session, request, "WEEKLY_REPORT", id.toString(),
                "{\"comment_id\":" + c.getId() + ",\"chars\":" + (c.getText() == null ? 0 : c.getText().length()) + "}");
        return ok(Map.of("data", c));
    }

    /** Hatırlatma görünürlüğü (2026-09-13): sonraki koşu, alıcı özeti (admin/AUDIT). */
    @GetMapping("/reminders/status")
    public ResponseEntity<Map<String, Object>> reminderStatus(HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        Actor a = actor(session);
        if (!a.isAdmin() && !a.isAudit()) throw new SecurityException("Yalnız yönetici");
        return ok(Map.of("data", service.reminderStatus(reminderEnabled)));
    }

    /** "Bu hafta" şeridi (2026-09-13): kapsamdaki takımların bu haftaki rapor durumu + son giriş anı. */
    @GetMapping("/this-week")
    public ResponseEntity<Map<String, Object>> thisWeek(HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        return ok(Map.of("data", service.thisWeek(actor(session))));
    }

    /**
     * Sistemden öneriler (2026-09-13): madde 1–2 sayıları için canlı değerler — açık olay (RESOLVED dışı,
     * takım kapsamı), haftada açılan alarm, kritik sertifika, penceredeki dolacaklar. YALNIZ-OKUMA; elle
     * girilen değerin üzerine yazmaz (istemci "Uygula" ile alır).
     */
    @GetMapping("/{id}/suggestions")
    public ResponseEntity<Map<String, Object>> suggestions(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        WeeklyReport r = service.get(id, actor(session));
        Map<String, Object> m = new LinkedHashMap<>();
        long open = 0;
        for (Object[] row : incidentRepo.countByStatus(null, null, true, List.of(r.getTeamId()))) {
            String st = row[0] == null ? "" : row[0].toString();
            if (!"RESOLVED".equalsIgnoreCase(st) && !"CLOSED".equalsIgnoreCase(st)) open += ((Number) row[1]).longValue();
        }
        m.put("open_incidents", open);
        // SLA'sı aşılan olaylar + yayımlanmamış postmortemler (2026-11-26, P14) — raporun takımı + ISO haftası (İstanbul
        // Pazartesi 00:00 → sonraki Pazartesi). Takım kuralı daha dar: olayın takımı ya da (takımsızsa) oluşturan takım.
        // Okuma hatası iki alanı yazmaz, {@code incidents_error} der (asla 0).
        var week = com.sitemonitor.service.WeeklyReportFactsService.weekBoundsOrNull(r.getReportYear(), r.getWeekNo());
        if (week != null) {
            try {
                long sla = incidentRepo.countWeeklySlaBreached(r.getTeamId(), week.fromIso(), week.toIso());
                long pm = incidentRepo.countWeeklyOpenPostmortems(r.getTeamId(), week.fromIso(), week.toIso());
                m.put("sla_breached_incidents", sla);
                m.put("open_postmortems", pm);
            } catch (Exception e) {
                log.warn("Haftalık rapor önerisi: olay sayıları okunamadı (rapor={}): {}", id, e.toString());
                m.put("incidents_error", true);
            }
        }
        try {
            var k = kpiService.compute(r.getTeamId(), r.getReportYear(), r.getWeekNo());
            if (k != null && k.current() != null) {
                m.put("alarms_opened", k.current().alarmsOpened());
                m.put("critical_certs", k.current().criticalCerts());
                m.put("expiring_in_window", k.current().expiringInWindow());
                m.put("uptime_pct", k.current().uptimePct());
            }
        } catch (Exception e) {
            m.put("kpi_error", true);
        }
        return ok(Map.of("data", m));
    }

    /** Önceki hafta raporu (Δ rozetleri + "geçen haftanın notu"): sayılar + notlar; yoksa data=null. */
    @GetMapping("/{id}/previous")
    public ResponseEntity<Map<String, Object>> previous(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        WeeklyReport r = service.get(id, actor(session));
        WeeklyReport p = service.previous(r);
        Map<String, Object> body = new LinkedHashMap<>();
        if (p == null) { body.put("data", null); return ok(body); }
        Map<String, Object> m = summary(p);
        m.put("content_json", p.getContentJson());
        body.put("data", m);
        return ok(body);
    }

    /** Takım tamamlama panosu (2026-09-12, #21): takım × hafta durum matrisi (global admin / AUDIT). */
    @GetMapping("/completion")
    public ResponseEntity<Map<String, Object>> completion(@RequestParam(required = false) Integer year, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        return ok(Map.of("data", service.completion(year, actor(session))));
    }

    @GetMapping("/years")
    public ResponseEntity<Map<String, Object>> years(
            @RequestParam(required = false) Long teamId, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        return ok(Map.of("data", service.years(teamId, actor(session))));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        Actor a = actor(session);
        WeeklyReport r = service.get(id, a);
        List<Map<String, Object>> images = service.imagesMeta(r.getId()).stream()
                .map(this::imageMeta).toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("report", r);
        data.put("images", images);
        data.put("manager_contact_missing", service.managerContactMissing(r.getTeamId()));
        // Takım kanal şablonu (2026-09-13): editördeki "Kanalları şablondan tamamla" düğmesi
        data.put("team_channels", teamRepo.findById(r.getTeamId())
                .map(tm -> com.sitemonitor.service.WeeklyReportService.channelTemplate(tm.getWeeklyChannels())).orElse(List.of()));
        // Bayatlık SUNUCUDA hesaplanır — istemci saatine güvenilmez
        data.put("lock_holder", service.lockHeldByOther(r, a)
                ? Map.of("name", r.getEditingBy(), "heartbeat_at", r.getEditingHeartbeat())
                : null);
        // Yetki bayrakları + onaylayıcılar (2026-11-26, P1 / P3 / P4). Okunamazsa bayrak yazılmaz (istemci bugünkü kural);
        // onaylayıcılar okunamazsa "okunamadı" — asla "onaylayan yok".
        WeeklyReportService.AccessView av = accessViewOrNull(a);
        if (av != null) {
            data.put("can_approve", av.canApprove(r));
            data.put("can_edit", av.canEdit(r));
            data.put("can_withdraw", av.canWithdraw(r));
            data.put("can_delete", av.canDelete(r));
            data.put("edit_until", av.editUntil(r));
            data.put("rejected_edit_days", av.graceDays());
        }
        try {
            WeeklyReportService.Approvers ap = service.approvers(r.getTeamId());
            if (ap == null) throw new IllegalStateException("approvers null");
            List<Map<String, Object>> rows = new java.util.ArrayList<>();
            for (WeeklyReportService.Approver x : ap.items()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", x.name());
                m.put("kind", x.kind());
                rows.add(m);
            }
            data.put("approvers", rows);
            data.put("approvers_total", ap.total());
        } catch (Exception e) {
            log.warn("Haftalık rapor onaylayıcıları okunamadı (rapor={}): {}", id, e.toString());
            data.put("approvers", null);
            data.put("approvers_unreadable", true);
        }
        return ok(Map.of("data", data));
    }

    /**
     * Onaydan geri çekme (2026-11-26, P3): PENDING_APPROVAL → DRAFT. Kural serviste (takım + zaman kuralı ya da global
     * yönetici); kaybeden / durumu değişmiş istek 409 {@code WEEKLY_REPORT_STATE_CHANGED} + {@code current_status}.
     */
    @PostMapping("/{id}/withdraw")
    public ResponseEntity<Map<String, Object>> withdraw(
            @PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
            HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        // İsteğe bağlı gövde {version} (inceleme D1): açılan sürüm — eski sekme daha yeni bir gönderimi geri çekemez
        Integer version = openedVersion(body);
        WeeklyReport r = version == null ? service.withdraw(id, actor(session)) : service.withdraw(id, actor(session), version);
        auditService.recordAction("WEEKLY_REPORT_WITHDRAW", session, request,
                "WEEKLY_REPORT", id.toString(),
                "{\"team_id\":" + r.getTeamId() + ",\"week\":\"" + jsonText(r.getWeekLabel()) + "\"}");
        return ok(Map.of("data", r));
    }

    /**
     * Alıcı önizlemesi (2026-11-26, P12): onaya gönder / onayla / iade postalarının alıcıları — gönderimle aynı seçim, pasif
     * adresler listelenmez. HİÇBİR ŞEY yazmaz; rapor okuma kapısı dışında hata vermez (blok okunamazsa {@code unreadable}).
     */
    @GetMapping("/{id}/recipients")
    public ResponseEntity<Map<String, Object>> recipients(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        return ok(Map.of("data", service.recipients(id, actor(session))));
    }

    /**
     * Sistemden ekle (2026-11-26, P15): raporun takımı + ISO haftası için olay kayıtları / kesintiler / bakım / sertifika
     * yenilemeleri. Rapor okuma kapısı; bilinmeyen tür 400 ({@code kind}); okuma hatası 503 (asla "kayıt yok").
     * Her tür ayrıca KENDİ ekranının okuma iznini ister (inceleme O3 — {@link
     * com.sitemonitor.service.WeeklyReportFactsService#KIND_PERMISSIONS}): izin yoksa sorgu KOŞMAZ, yanıt
     * {@code {kind, hidden: true, reason: "permission"}} (403 değil — arayüz "yetkiniz yok" der).
     */
    @GetMapping("/{id}/facts")
    public ResponseEntity<Map<String, Object>> facts(@PathVariable Long id,
                                                     @RequestParam(required = false) String kind,
                                                     HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        WeeklyReport r = service.get(id, actor(session));
        String k = com.sitemonitor.service.WeeklyReportFactsService.normalizeKind(kind);   // bilinmeyen → 400 kind
        String[] need = com.sitemonitor.service.WeeklyReportFactsService.KIND_PERMISSIONS.get(k);
        if (need != null && !permissionService.allows(session, need[0], need[1])) {
            return ok(Map.of("data", com.sitemonitor.service.WeeklyReportFactsService.hiddenForPermission(k)));
        }
        if (factsService == null) {
            throw new org.springframework.dao.DataAccessResourceFailureException("haftalık rapor sistem verisi servisi yok");
        }
        return ok(Map.of("data", factsService.facts(r, k)));
    }

    /** P15 servisi — alan enjeksiyonu (WebMvcTest dilimleri onu tanımlamaz; mevcut yapıcı değişmez). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.WeeklyReportFactsService factsService;

    /** Denetim ayrıntısındaki JSON metni için tırnak / ters bölü kaçışı. */
    private static String jsonText(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** Executive KPI şeridi — canlı cert/alarm/uptime (bu hafta + önceki hafta + son 8 hafta trendi).
     *  YALNIZ-OKUMA; durum makinesine/token akışına dokunmaz. Ağır toplama olduğundan {@code get}'e katılmaz,
     *  rapor görünümü tarafından ayrıca lazy çekilir. */
    @GetMapping("/{id}/kpis")
    public ResponseEntity<Map<String, Object>> kpis(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        WeeklyReport r = service.get(id, actor(session));   // yetki + yükleme (get ile aynı)
        return ok(Map.of("data", kpiService.compute(r.getTeamId(), r.getReportYear(), r.getWeekNo())));
    }

    /** İzleme türü bazında haftalık göstergeler — AYRI (lazy) endpoint: ağır 7-tür toplama yalnız akordeon
     *  açılınca çalışsın; eager report-open yolunu (tek pod) hafif tutar. YALNIZ-OKUMA, durum makinesine dokunmaz. */
    @GetMapping("/{id}/monitoring-stats")
    public ResponseEntity<Map<String, Object>> monitoringStats(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        WeeklyReport r = service.get(id, actor(session));
        return ok(Map.of("data", monitoringStatsService.compute(r.getTeamId(), r.getReportYear(), r.getWeekNo())));
    }

    // ── Düzenleme kilidi ──────────────────────────────────────────────────────

    @PostMapping("/{id}/lock")
    public ResponseEntity<Map<String, Object>> lock(
            @PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean force,
            HttpSession session) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        return ok(Map.of("data", service.acquireLock(id, force, actor(session))));
    }

    @PostMapping("/{id}/unlock")
    public ResponseEntity<Map<String, Object>> unlock(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        service.releaseLock(id, actor(session));
        return ok(Map.of("message", "Released"));
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        Actor a = actor(session);
        Long teamId = toLong(body.get("team_id"));
        Integer year = toInt(body.get("year"));
        Integer weekNo = toInt(body.get("week_no"));
        if (year == null || weekNo == null) {
            throw new IllegalArgumentException("year ve week_no zorunludur");
        }
        boolean carry = Boolean.TRUE.equals(body.get("carry_notes"));   // geçen haftadan devam (2026-09-13)
        WeeklyReportService.Created created = service.createWithInfo(teamId, year, weekNo, a, carry);
        WeeklyReport r = created.report();
        auditService.recordAction("WEEKLY_REPORT_CREATE", session, request,
                "WEEKLY_REPORT", r.getId().toString(),
                "{\"team_id\":" + r.getTeamId() + ",\"week\":\"" + r.getWeekLabel() + "\"}");
        // inceleme M2: taşınan notlardaki başka-rapor görselleri "[Görsel kopyalanmadı: …]" metnine çevrildi — kaç tane
        // (arayüz "N görsel kopyalanmadı, yeniden yükleyin" der); taşıma yoksa 0
        return ok(Map.of("data", r, "carry_images_removed", created.carryImagesRemoved()));
    }

    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> save(
            @PathVariable Long id, @RequestBody Map<String, Object> body,
            HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        String contentJson = body.get("content_json") != null ? body.get("content_json").toString() : null;
        WeeklyReport r = service.saveContent(id, contentJson, toLong(body.get("version")), actor(session));
        auditService.recordAction("WEEKLY_REPORT_SAVE", session, request,
                "WEEKLY_REPORT", id.toString(),
                "{\"team_id\":" + r.getTeamId() + ",\"week\":\"" + r.getWeekLabel() + "\"}");
        return ok(Map.of("data", r));
    }

    @PostMapping("/{id}/submit")
    public ResponseEntity<Map<String, Object>> submit(
            @PathVariable Long id, HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        Map<String, Object> result = service.submit(id, actor(session));
        WeeklyReport r = (WeeklyReport) result.get("data");
        auditService.recordAction("WEEKLY_REPORT_SUBMIT", session, request,
                "WEEKLY_REPORT", id.toString(),
                "{\"team_id\":" + r.getTeamId() + ",\"po_mail\":\"" + result.get("po_mail") + "\"}");
        return ok(result);
    }

    @PostMapping("/{id}/approve")
    public ResponseEntity<Map<String, Object>> approve(
            @PathVariable Long id, @RequestBody(required = false) Map<String, Object> body,
            HttpSession session, HttpServletRequest request) {
        // İsteğe bağlı gövde {version} (inceleme O1): PO'nun açtığı sürüm — yoksa (eski istemci) bugünkü davranış
        Integer version = openedVersion(body);
        Map<String, Object> result = version == null ? service.approve(id, actor(session))
                : service.approve(id, actor(session), version);
        WeeklyReport r = (WeeklyReport) result.get("data");
        auditService.recordAction("WEEKLY_REPORT_APPROVE", session, request,
                "WEEKLY_REPORT", id.toString(),
                "{\"team_id\":" + r.getTeamId() + ",\"mail_status\":\"" + result.get("mail_status") + "\"}");
        return ok(result);
    }

    @PostMapping("/{id}/reject")
    public ResponseEntity<Map<String, Object>> reject(
            @PathVariable Long id, @RequestBody Map<String, Object> body,
            HttpSession session, HttpServletRequest request) {
        Object rawNote = body == null ? null : body.get("note");
        String note = rawNote == null ? null : rawNote.toString();
        Integer version = openedVersion(body);   // inceleme O1 — isteğe bağlı
        WeeklyReport r = version == null ? service.reject(id, note, actor(session))
                : service.reject(id, note, actor(session), version);
        auditService.recordAction("WEEKLY_REPORT_REJECT", session, request,
                "WEEKLY_REPORT", id.toString(),
                "{\"team_id\":" + r.getTeamId() + "}");
        return ok(Map.of("data", r));
    }

    /** Onaylı raporu yeniden düzenlenebilir hale getirir (APPROVED → DRAFT). */
    @PostMapping("/{id}/reopen")
    public ResponseEntity<Map<String, Object>> reopen(
            @PathVariable Long id, HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        WeeklyReport r = service.reopen(id, actor(session));
        auditService.recordAction("WEEKLY_REPORT_REOPEN", session, request,
                "WEEKLY_REPORT", id.toString(),
                "{\"team_id\":" + r.getTeamId() + ",\"week\":\"" + r.getWeekLabel() + "\"}");
        return ok(Map.of("data", r));
    }

    /** Onaylı raporu (yeniden onaysız) müdüre tekrar gönderir. */
    @PostMapping("/{id}/resend")
    public ResponseEntity<Map<String, Object>> resend(
            @PathVariable Long id, HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        Map<String, Object> result = service.resend(id, actor(session));
        auditService.recordAction("WEEKLY_REPORT_RESEND", session, request,
                "WEEKLY_REPORT", id.toString(),
                "{\"mail_status\":\"" + result.get("mail_status") + "\"}");
        return ok(result);
    }

    /** Toplu / tekil takım transferi — seçilen raporları başka takıma taşır (yalnız ADMIN).
     *  Body: {"ids":[..], "target_team_id":N}. Yetki kontrolü serviste (actor.isAdmin). */
    @PostMapping("/transfer")
    public ResponseEntity<Map<String, Object>> transfer(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        Long targetTeamId = toLong(body.get("target_team_id"));
        List<Long> ids = toLongList(body.get("ids"));
        Map<String, Object> result = service.transfer(ids, targetTeamId, actor(session));
        auditService.recordAction("WEEKLY_REPORT_TRANSFER", session, request,
                "WEEKLY_REPORT", String.valueOf(ids),
                "{\"target_team_id\":" + targetTeamId + ",\"transferred\":" + result.get("transferred") + "}");
        return ok(result);
    }

    // ── Modül görünürlüğü (2026-09-16): Ayarlar → Haftalık Raporlar ───────────────────────────

    /** Takım × modül durumu (yalnız global admin): ad, aktiflik, açık mı, mevcut rapor sayısı; ayrıca (2026-09-30)
     *  PO'lar ({@code po_users}), Takım Yönetimi ile aynı kuralla müdür ({@code manager_*}) ve son rapor
     *  ({@code last_report}: ISO hafta, durum, gönderim/onay zamanı — yoksa null). */
    @GetMapping("/access/teams")
    public ResponseEntity<Map<String, Object>> accessTeams(HttpSession session) {
        if (!SessionScope.isGlobalAdmin(session)) throw new SecurityException("Admin access required");
        Map<Long, Long> counts = service.reportCountsByTeam();
        List<com.sitemonitor.model.Team> teams = teamRepo.findAll();
        Map<Long, Map<String, Object>> info = teamInfo.infoByTeam(teams);
        List<Map<String, Object>> rows = teams.stream()
                .sorted(java.util.Comparator.comparing(t -> t.getName() == null ? "" : t.getName().toLowerCase(java.util.Locale.ROOT)))
                .map(t -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("team_id", t.getId());
                    m.put("team_name", t.getName());
                    m.put("active", Boolean.TRUE.equals(t.getActive()));
                    m.put("enabled", Boolean.TRUE.equals(t.getWeeklyReportsEnabled()));
                    m.put("reminder", Boolean.TRUE.equals(t.getWeeklyReminderEnabled()));
                    m.put("report_count", counts.getOrDefault(t.getId(), 0L));
                    Map<String, Object> extra = info == null ? null : info.get(t.getId());
                    if (extra != null) m.putAll(extra);
                    return m;
                }).toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("teams", rows);
        data.put("enabled_count", rows.stream().filter(r -> Boolean.TRUE.equals(r.get("enabled"))).count());
        return ok(Map.of("data", data));
    }

    /** Takımda modülü aç/kapat (yalnız global admin). Kapatmak veriyi SİLMEZ — yalnız görünürlük. */
    @PutMapping("/access/teams/{teamId}")
    public ResponseEntity<Map<String, Object>> setAccess(@PathVariable Long teamId,
                                                        @RequestBody Map<String, Object> body,
                                                        HttpSession session, HttpServletRequest request) {
        if (!SessionScope.isGlobalAdmin(session)) throw new SecurityException("Admin access required");
        boolean enabled = Boolean.TRUE.equals(body.get("enabled"))
                || "true".equalsIgnoreCase(String.valueOf(body.get("enabled")));
        com.sitemonitor.model.Team team = service.setFeatureEnabled(teamId, enabled);
        auditService.recordAction("WEEKLY_REPORT_ACCESS", session, request, "TEAM", String.valueOf(teamId),
                "{\"team\":\"" + (team.getName() == null ? "" : team.getName().replace("\"", "'")) + "\",\"enabled\":" + enabled + "}");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("team_id", teamId);
        data.put("enabled", enabled);
        return ok(Map.of("data", data, "message", enabled ? "Açıldı" : "Kapatıldı"));
    }

    /** Cuma hatırlatma maillerini cron beklemeden ANINDA gönderir — yalnız ADMIN.
     *  Test/operasyon kolaylığı; mantık scheduled cron ile aynı (sendFridayReminders). */
    @PostMapping("/reminders/trigger")
    public ResponseEntity<Map<String, Object>> triggerReminders(
            HttpSession session, HttpServletRequest request) {
        if (!SessionScope.isGlobalAdmin(session)) {
            throw new SecurityException("Admin access required");
        }
        WeeklyReportReminderService.ReminderResult r = reminderService.sendFridayReminders();
        auditService.recordAction("WEEKLY_REPORT_REMINDER_TRIGGER", session, request,
                "WEEKLY_REPORT", "-",
                "{\"candidates\":" + r.candidates() + ",\"sent\":" + r.sent() + "}");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("candidates", r.candidates());
        data.put("sent", r.sent());
        data.put("skipped_no_email", r.skippedNoEmail());
        data.put("skipped_done", r.skippedDone());
        return ok(Map.of("data", data));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(
            @PathVariable Long id, HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        WeeklyReport r = service.delete(id, actor(session));
        auditService.recordAction("WEEKLY_REPORT_DELETE", session, request,
                "WEEKLY_REPORT", id.toString(),
                "{\"team_id\":" + r.getTeamId() + ",\"week\":\"" + r.getWeekLabel() + "\"}");
        return ok(Map.of("message", "Deleted"));
    }

    @GetMapping("/{id}/preview")
    public ResponseEntity<Map<String, Object>> preview(@PathVariable Long id, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        return ok(Map.of("html", service.buildPreviewHtml(id, actor(session))));
    }

    // ── Görseller ─────────────────────────────────────────────────────────────

    @PostMapping("/{id}/images")
    public ResponseEntity<Map<String, Object>> uploadImage(
            @PathVariable Long id,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "caption", required = false) String caption,
            HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        WeeklyReportImage img = service.storeImage(id, caption, file, actor(session));
        auditService.recordAction("WEEKLY_REPORT_IMAGE_ADD", session, request,
                "WEEKLY_REPORT", id.toString(),
                "{\"image_id\":" + img.getId() + ",\"size\":" + img.getSizeBytes() + "}");
        return ok(Map.of("data", imageMeta(img)));
    }

    @GetMapping("/images/{imageId}")
    public ResponseEntity<byte[]> serveImage(@PathVariable Long imageId, HttpSession session) {
        permissionService.require(session, "weekly_reports.read", "view");
        WeeklyReportImage img = service.getImage(imageId, actor(session));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(img.getContentType()))
                .header("Cache-Control", "private, max-age=3600")
                .body(img.getData());
    }

    @DeleteMapping("/images/{imageId}")
    public ResponseEntity<Map<String, Object>> deleteImage(
            @PathVariable Long imageId, HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "weekly_reports.crud", "edit");
        Map<String, Object> deleted = service.deleteImage(imageId, actor(session));
        auditService.recordAction("WEEKLY_REPORT_IMAGE_DELETE", session, request,
                "WEEKLY_REPORT", imageId.toString(), AuditDetail.ofMap(deleted));
        return ok(Map.of("message", "Deleted"));
    }

    // ── E-posta ile hızlı onay (login'siz, public — AuthInterceptor PUBLIC) ──

    /** PO maildeki linke tıklayınca: rapor özeti + "Onayla" butonu (GET mutasyon yapmaz). */
    /**
     * Sistem Bakım Modu (2026-10-02) — isteğe bağlı (WebMvcTest dilimlerinde yok → bugünkü davranış). Bakım AKTİFKEN
     * e-posta onay bağlantıları (oturumsuz, PUBLIC) rapor durumunu DEĞİŞTİRMEZ: bakım sayfası döner, deneme denetime
     * {@code WEEKLY_REPORT_LINK_DENIED} (system_maintenance) olarak yazılır; bakım bitince aynı bağlantı yeniden çalışır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.SystemMaintenanceService systemMaintenance;

    /** Test kancası. */
    void setSystemMaintenance(com.sitemonitor.service.SystemMaintenanceService s) { this.systemMaintenance = s; }

    private boolean maintenanceActive() {
        try {
            return systemMaintenance != null && systemMaintenance.isActive();
        } catch (Exception e) {
            return false;
        }
    }

    /** Bakım sayfası (onay bağlantısı) — metin arayüz dilinde (Accept-Language), pencere saatleriyle. */
    private ResponseEntity<String> maintenancePage(HttpServletRequest request, String action) {
        auditService.recordSecurityEvent("WEEKLY_REPORT_LINK_DENIED", request, null, "WEEKLY_REPORT", "email-token",
                "system_maintenance (" + action + ")");
        String msg;
        try {
            msg = systemMaintenance.signalBody().get("error").toString();
        } catch (Exception e) {
            msg = com.sitemonitor.util.Msg.t("Sistem bakımda.", "The system is under maintenance.");
        }
        return htmlPage(com.sitemonitor.util.Msg.t("Sistem Bakımda", "System Maintenance"),
                "<p class='msg'>" + esc(msg) + "</p><p class='msg'>" + esc(com.sitemonitor.util.Msg.t(
                        "Rapor durumu değişmedi. Bakım bittikten sonra aynı bağlantıyı yeniden açabilirsiniz.",
                        "The report has not changed. You can open the same link again once maintenance is over.")) + "</p>",
                "#d97706");
    }

    @GetMapping(value = "/approve-link", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> approveLinkPage(@RequestParam(required = false) String token,
                                                  HttpServletRequest request) {
        if (maintenanceActive()) return maintenancePage(request, "link opened");
        Map<String, Object> st = service.approvalTokenStatus(token);
        String team = esc(String.valueOf(st.getOrDefault("team_name", "—")));
        String week = esc(String.valueOf(st.getOrDefault("week_label", "—")));
        if (!Boolean.TRUE.equals(st.get("valid"))) {
            String reason = String.valueOf(st.get("reason"));
            // Metinler istek dilinde (2026-11-26, P6 — Accept-Language; Türkçe metinler önceki sürümle aynı, yalnız süresi
            // dolmuş bağlantı çözüm yolunu söyler).
            String msg = switch (reason) {
                case "already_approved" -> com.sitemonitor.util.Msg.t("Bu rapor zaten onaylanmış. Ek bir işlem gerekmiyor.",
                        "This report has already been approved. Nothing else is needed.");
                case "expired"          -> com.sitemonitor.util.Msg.t(
                        "Onay bağlantısının süresi dolmuş. Ekipten raporu onaydan geri çekip yeniden onaya göndermesini isteyin — yeni bir bağlantı gelir; dilerseniz raporu Site Monitor'de açıp oradan da karar verebilirsiniz.",
                        "The approval link has expired. Ask the team to withdraw the report and submit it again — you will get a new link; you can also open the report in Site Monitor and decide there.");
                case "not_pending"      -> com.sitemonitor.util.Msg.t("Rapor şu an onay bekleme durumunda değil.",
                        "The report is not pending approval right now.");
                case "withdrawn"        -> WeeklyReportService.withdrawnLinkMessage();
                case "superseded"       -> WeeklyReportService.supersededLinkMessage();   // D4: yeniden gönderilmiş — nötr
                case "approver_inactive" -> WeeklyReportService.approverInactiveMessage();
                case "username_prefix"  -> WeeklyReportService.approverPrefixMessage();
                default                 -> com.sitemonitor.util.Msg.t("Onay bağlantısı geçersiz veya daha önce kullanılmış.",
                        "The approval link is invalid or has already been used.");
            };
            if ("approver_inactive".equals(reason) || "username_prefix".equals(reason)) {
                // Pasif hesabın bağlantısı (2026-10-02) / girişe kapalı hesabın bağlantısı (ön ek kuralı, 2026-10-21 inceleme):
                // açılış da iz bırakır — form hiç gösterilmez.
                Object rid = st.get("report_id");
                auditService.recordSecurityEvent("WEEKLY_REPORT_LINK_DENIED", request, null,
                        "WEEKLY_REPORT", rid == null ? "email-token" : String.valueOf(rid), reason + " (link opened)");
                return htmlPage(com.sitemonitor.util.Msg.t("Onay Verilemez", "Approval Not Possible"),
                    "<div class='wk'>" + team + " · " + week + "</div>"
                    + "<p class='msg'>" + esc(msg) + "</p>", "#dc2626");
            }
            // Geri çekilmiş (P3) / yeniden gönderilmiş (D4) rapor ve diğer nedenler: nötr sayfa, güvenlik olayı YOK.
            return htmlPage(pageTitle(),
                "<div class='wk'>" + team + " · " + week + "</div>"
                + "<p class='msg'>" + esc(msg) + "</p>", "#64748b");
        }
        String body =
            "<div class='wk'>" + team + " · " + week + "</div>"
            + "<p class='msg'>" + esc(com.sitemonitor.util.Msg.t(
                    "Bu haftalık raporu onaylayabilir ya da düzeltme için ekibe iade edebilirsiniz. "
                    + "Onayladığınızda rapor müdüre otomatik iletilir; iade ettiğinizde ekibe (opsiyonel) notunuzla bilgi gider.",
                    "You can approve this weekly report or return it to the team for a fix. "
                    + "When you approve, the report is sent to the manager automatically; when you return it, the team is told, with your note if you write one.")) + "</p>"
            + "<form method='post' action='/api/weekly-reports/approve-link/confirm'>"
            + "<input type='hidden' name='token' value='" + esc(token) + "'>"
            + "<button type='submit' class='btn'>✅ " + esc(com.sitemonitor.util.Msg.t("Raporu Onayla", "Approve the Report")) + "</button>"
            + "</form>"
            + "<div class='sep'>" + esc(com.sitemonitor.util.Msg.t("— veya —", "— or —")) + "</div>"
            + "<form method='post' action='/api/weekly-reports/approve-link/reject'>"
            + "<input type='hidden' name='token' value='" + esc(token) + "'>"
            // Etiket gerçek <label> (2026-11-26, P6) — ekran okuyucu alanı adıyla okur
            + "<label class='alt' for='wr-reason'>" + esc(com.sitemonitor.util.Msg.t("İade nedeni (opsiyonel)", "Reason for returning (optional)")) + "</label>"
            + "<textarea id='wr-reason' name='reason' rows='3' class='ta' maxlength='" + REJECT_NOTE_MAX
            + "' placeholder='" + esc(com.sitemonitor.util.Msg.t("Ekibe iletilecek kısa düzeltme notu…", "A short note for the team on what to fix…")) + "'></textarea>"
            + "<button type='submit' class='btn2'>↩ " + esc(com.sitemonitor.util.Msg.t("İade Et", "Return")) + "</button>"
            + "</form>";
        return htmlPage(pageTitle(), body, "#15803d");
    }

    private static String pageTitle() {
        return com.sitemonitor.util.Msg.t("Haftalık Rapor Onayı", "Weekly Report Approval");
    }

    /**
     * E-posta bağlantısındaki iade notunun tarayıcı sınırı (arka uç inceleme 2026-11-15): uygulama içi yorum sınırıyla aynı
     * ({@link WeeklyReportService#COMMENT_MAX}); 2000 Türkçe karakter URL kodlu ≤ ~24 KB — oturumsuz form gövdesi sınırının
     * (64 KiB, {@code PublicBodyLimitFilter}) altında kalır.
     */
    static final int REJECT_NOTE_MAX = WeeklyReportService.COMMENT_MAX;

    /** Onayla butonu POST eder → token ile onay. (GET değil; e-posta ön-yüklemesi onaylamaz.) */
    @PostMapping(value = "/approve-link/confirm", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> approveLinkConfirm(@RequestParam(required = false) String token,
                                                     HttpServletRequest request) {
        if (maintenanceActive()) return maintenancePage(request, "approve");
        try {
            Map<String, Object> res = service.approveViaToken(token);
            String mail = String.valueOf(res.get("mail_status"));
            auditTokenDecision("WEEKLY_REPORT_APPROVE", request, res, null);
            // Ham posta durumu (ör. "FAILED: smtp.kurum:25 …") oturumsuz ziyaretçiye GÖSTERİLMEZ (2026-10-22, AUTH-14):
            // yalnız gitti / gitmedi.
            String note = mailDelivered(mail)
                ? com.sitemonitor.util.Msg.t("Rapor müdüre e-posta ile iletildi.", "The report was e-mailed to the manager.")
                : com.sitemonitor.util.Msg.t(
                        "Rapor onaylandı; müdür e-postası gönderilemedi ya da atlandı. Uygulamadan tekrar gönderebilirsiniz.",
                        "The report was approved; the e-mail to the manager could not be sent or was skipped. You can send it again from the application.");
            return htmlPage(com.sitemonitor.util.Msg.t("Onaylandı", "Approved"),
                "<p class='msg'><strong>" + esc(com.sitemonitor.util.Msg.t("Rapor onaylandı.", "The report was approved."))
                + "</strong><br>" + esc(note) + "</p>", "#15803d");
        } catch (WeeklyReportService.ApproverInactiveException e) {
            return linkDenied(request, e, "approve");
        } catch (WeeklyReportService.StateChangedException e) {
            return decisionAlreadyTaken(e, "approve");
        } catch (Exception e) {
            String msg = linkFailureText(e, "approve");
            // Başarısız token denemesi de iz bırakır: sızmış/süresi dolmuş bir bağlantının
            // kullanılmaya çalışılması, denetimde görülmesi gereken ilk sinyaldir.
            auditService.recordSecurityEvent("WEEKLY_REPORT_APPROVE", request, null,
                    "WEEKLY_REPORT", "email-token", linkFailureAuditText(e));
            return htmlPage(com.sitemonitor.util.Msg.t("Onay Başarısız", "Approval Failed"), "<p class='msg'>" + esc(msg) + "</p>", "#dc2626");
        }
    }

    /** İade Et butonu POST eder → token ile iade (opsiyonel neden). Rapor DRAFT'a döner, ekibe iade-maili gider. */
    @PostMapping(value = "/approve-link/reject", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> approveLinkReject(@RequestParam(required = false) String token,
                                                    @RequestParam(required = false) String reason,
                                                    HttpServletRequest request) {
        if (maintenanceActive()) return maintenancePage(request, "reject");
        try {
            Map<String, Object> res = service.rejectViaToken(token, reason);
            String mail = String.valueOf(res.get("mail_status"));
            auditTokenDecision("WEEKLY_REPORT_REJECT", request, res, reason);
            String note = mailDelivered(mail)
                ? com.sitemonitor.util.Msg.t("İade bilgisi ve notunuz ekibe e-posta ile iletildi.",
                        "The team was told by e-mail that the report was returned, with your note.")
                : com.sitemonitor.util.Msg.t("Rapor iade edildi; ekip bilgilendirme e-postası gönderilemedi ya da atlandı.",
                        "The report was returned; the e-mail to the team could not be sent or was skipped.");
            return htmlPage(com.sitemonitor.util.Msg.t("İade Edildi", "Returned"),
                "<p class='msg'><strong>" + esc(com.sitemonitor.util.Msg.t("Rapor iade edildi.", "The report was returned."))
                + "</strong><br>" + esc(note) + "</p>", "#d97706");
        } catch (WeeklyReportService.ApproverInactiveException e) {
            return linkDenied(request, e, "reject");
        } catch (WeeklyReportService.StateChangedException e) {
            return decisionAlreadyTaken(e, "reject");
        } catch (Exception e) {
            String msg = linkFailureText(e, "reject");
            auditService.recordSecurityEvent("WEEKLY_REPORT_REJECT", request, null,
                    "WEEKLY_REPORT", "email-token", linkFailureAuditText(e));
            return htmlPage(com.sitemonitor.util.Msg.t("İade Başarısız", "Return Failed"), "<p class='msg'>" + esc(msg) + "</p>", "#dc2626");
        }
    }

    /** Posta gerçekten teslim için verildi mi (SENT…, ya da 421 sonrası kuyrukta yeniden deneniyor). */
    static boolean mailDelivered(String mail) {
        return mail != null && (mail.startsWith("SENT") || mail.startsWith("QUEUED"));
    }

    /**
     * Oturumsuz onay / iade sayfasının hata metni (2026-10-22, AUTH-14). Servisin KENDİ iletileri (geçersiz / kullanılmış /
     * süresi dolmuş bağlantı, rapor onay beklemiyor — {@link IllegalArgumentException} / {@link IllegalStateException},
     * teknik değil) olduğu gibi gösterilir; bunun dışındaki her istisna (veritabanı, posta, beklenmeyen) GENEL metne döner ve
     * ayrıntısı yalnız günlüğe yazılır — SQL / kısıt / sunucu adı bağlantıyı açan ziyaretçiye ulaşmaz.
     */
    static String linkFailureText(Exception e, String action) {
        boolean approve = "approve".equals(action);
        if (e instanceof IllegalArgumentException || e instanceof IllegalStateException) {
            String m = e.getMessage();
            if ("MANAGER_CONTACT_MISSING".equals(m)) {
                return com.sitemonitor.util.Msg.t(
                        "Takımın müdür e-posta adresi tanımlı olmadığı için rapor onaylanmadı; durum değişmedi. Takım yöneticisinden müdür kişisini eklemesini isteyin, sonra bağlantıyı yeniden açın.",
                        "The report was not approved because the team has no manager e-mail address; nothing changed. Ask the team manager to add the manager contact, then open the link again.");
            }
            if (m != null && !m.isBlank() && !com.sitemonitor.util.ErrorTexts.isTechnical(m)
                    && !com.sitemonitor.util.ErrorTexts.isCodeLike(m)) {
                return m;
            }
        }
        log.warn("Haftalık rapor e-posta bağlantısı ({}) beklenmeyen hatayla bitti: {}", action, e.toString());
        return approve
                ? com.sitemonitor.util.Msg.t(
                        "Onay işlemi tamamlanamadı; beklenmeyen bir hata oluştu. Birkaç dakika sonra bağlantıyı yeniden açın ya da raporu uygulamadan onaylayın.",
                        "The approval could not be completed because of an unexpected error. Open the link again in a few minutes or approve the report in the application.")
                : com.sitemonitor.util.Msg.t(
                        "İade işlemi tamamlanamadı; beklenmeyen bir hata oluştu. Birkaç dakika sonra bağlantıyı yeniden açın ya da raporu uygulamadan iade edin.",
                        "The return could not be completed because of an unexpected error. Open the link again in a few minutes or return the report in the application.");
    }

    /** Güvenlik olayı ayrıntısı: servisin kendi iletisi aynen; beklenmeyen istisnada yalnız sınıf adı (SQL metni denetime de yazılmaz). */
    private static String linkFailureAuditText(Exception e) {
        if (e instanceof IllegalArgumentException || e instanceof IllegalStateException) {
            String m = e.getMessage();
            if (m != null && !com.sitemonitor.util.ErrorTexts.isTechnical(m)) return m;
        }
        return "unexpected: " + e.getClass().getSimpleName();
    }

    /**
     * Bağlantıya çift tık / uygulama içi kararla yarış (2026-10-21, çok pod MP-39): kararı eş zamanlı başka bir istek
     * VERDİ; bu istek hiçbir şey değiştirmedi ve posta göndermedi. Sızmış / eski bağlantı denemesi DEĞİL — güvenlik olayı
     * yazılmaz, sayfa nötr renkte güncel durumu söyler (GET sayfasının "zaten onaylanmış" görünümüyle aynı).
     */
    private ResponseEntity<String> decisionAlreadyTaken(WeeklyReportService.StateChangedException e, String action) {
        log.info("Haftalık rapor e-posta bağlantısı ({}) eşzamanlı bir kararın arkasından geldi — işlem yapılmadı, güncel durum={}",
                action, e.currentStatus());
        return htmlPage(pageTitle(), "<p class='msg'>" + esc(e.getMessage()) + "</p>", "#64748b");
    }

    /**
     * Pasif hesabın onay bağlantısı (2026-10-02, kullanıcı kararı): onay/iade REDDEDİLİR, rapor durumu değişmez;
     * ayrı güvenlik olayı {@code WEEKLY_REPORT_LINK_DENIED} (BLOCKED) yazılır — "sızmış/eski bağlantı" denemelerinden
     * ({@code WEEKLY_REPORT_APPROVE} BLOCKED) ayrı süzülebilsin.
     */
    private ResponseEntity<String> linkDenied(HttpServletRequest request,
                                              WeeklyReportService.ApproverInactiveException e, String action) {
        auditService.recordSecurityEvent("WEEKLY_REPORT_LINK_DENIED", request, null, "WEEKLY_REPORT",
                e.reportId() == null ? "email-token" : String.valueOf(e.reportId()), e.reason() + " (" + action + ")");
        return htmlPage(com.sitemonitor.util.Msg.t("Onay Verilemez", "Approval Not Possible"),
                "<p class='msg'>" + esc(e.getMessage()) + "</p>", "#dc2626");
    }

    /**
     * E-posta bağlantısıyla verilen onay/iade kararını denetime yazar.
     *
     * <p>Bu iki uç <b>oturumsuzdur</b> ve raporun durumunu değiştirir; uygulama içinden yapılan
     * aynı geçiş yıllardır denetleniyordu ({@code WEEKLY_REPORT_APPROVE}/{@code _REJECT}), token
     * yolundan yapılınca hiçbir iz kalmıyordu. Yeni bir olay TÜRÜ icat edilmez — aynı türler
     * kullanılıp {@code via} alanıyla ayrılır; aksi halde "bu rapor kim tarafından onaylandı"
     * sorusu iki ayrı filtre gerektirirdi.
     *
     * <p>Çözülen kişi adı {@code approver} alanına yazılır, {@code actor} sütununa DEĞİL: belirteç
     * bir posta kutusuna erişimi kanıtlar, o kişinin kimliğini değil.
     */
    private void auditTokenDecision(String eventType, HttpServletRequest request,
                                    Map<String, Object> res, String reason) {
        try {
            Object data = res == null ? null : res.get("data");
            Long reportId = null;
            Long teamId = null;
            String weekLabel = null;
            if (data instanceof com.sitemonitor.model.WeeklyReport r) {
                reportId = r.getId();
                teamId = r.getTeamId();
                weekLabel = r.getWeekLabel();
            }
            Map<String, Object> detail = new java.util.LinkedHashMap<>();
            detail.put("via", "email_token");
            detail.put("week_label", weekLabel);
            detail.put("mail_status", res == null ? null : res.get("mail_status"));
            if (reason != null || "WEEKLY_REPORT_REJECT".equals(eventType)) {
                // İade gerekçesi bugüne kadar HİÇBİR yerde saklanmıyordu — ekibe giden e-postada
                // görünüp kayboluyordu.
                detail.put("reason", reason);
                detail.put("reason_provided", reason != null && !reason.isBlank());
            }
            auditService.recordTokenAction(eventType, request, "email-approval", teamId,
                    "WEEKLY_REPORT", reportId == null ? null : String.valueOf(reportId),
                    AuditDetail.ofMap(detail));
        } catch (Exception e) {
            // Denetim yazımı kullanıcı akışını ASLA bozmaz: onay zaten gerçekleşti, ekran dönmeli.
            log.warn("Token kararı denetime yazılamadı ({}): {}", eventType, e.toString());
        }
    }

    /** Login'siz onay sayfası — executive tasarım (lacivert bant + ENTERPRISE wordmark + durum şeridi + footer).
     *  {@code accent} = duruma göre renk (yeşil/gri/kırmızı): ince şerit + buton. Rota/mantık/token akışı DEĞİŞMEZ. */
    private ResponseEntity<String> htmlPage(String title, String bodyHtml, String accent) {
        // Sayfa dili istek dilinde (2026-11-26, P6 — Accept-Language); Türkçe çıktı önceki sürümle aynı.
        String lang = "en".equals(com.sitemonitor.util.Msg.lang()) ? "en" : "tr";
        String html = "<!DOCTYPE html><html lang='" + lang + "'><head><meta charset='UTF-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<title>" + esc(title) + " — Site Monitor</title>"
            // Sayfa meta'sı + favicon seti (2026-10-08): e-posta bağlantısıyla açılan girişsiz sayfa da açıklama ve marka
            // ikonunu taşır (BRAND.md §7) — sekmede/yer iminde jenerik dünya ikonu görünmesin.
            + "<meta name='description' content='" + com.sitemonitor.util.Msg.t(
                    "Site Monitor haftalık hizmet raporu onayı: e-postadaki bağlantıyla"
                    + " raporu giriş yapmadan onaylayın ya da gerekçesiyle iade edin.",
                    "Site Monitor weekly service report approval: approve the report from the link in the e-mail without"
                    + " signing in, or return it with a reason.") + "'>"
            + "<link rel='icon' href='/favicon.ico' sizes='32x32'><link rel='icon' href='/favicon.svg' type='image/svg+xml'>"
            + "<style>"
            + "body{margin:0;background:#eef1f4;font-family:'Segoe UI',-apple-system,Arial,sans-serif;color:#1F2937;-webkit-font-smoothing:antialiased}"
            + ".card{max-width:480px;margin:56px auto;background:#fff;border-radius:14px;overflow:hidden;"
            + "box-shadow:0 10px 40px rgba(15,27,45,.14);border:1px solid #E5E8EC}"
            + ".hd{background:#0F1B2D;color:#fff;padding:22px 28px}"
            + ".wm{font-size:16px;font-weight:800;letter-spacing:-.01em}"
            + ".ent{font-size:9px;font-weight:700;letter-spacing:.16em;color:#93a4bd;border:1px solid #33415a;"
            + "border-radius:4px;padding:2px 6px;margin-left:8px;vertical-align:middle}"
            + ".kick{font-size:11px;font-weight:700;letter-spacing:.1em;color:#93a4bd;margin-top:14px;text-transform:uppercase}"
            + ".t{font-size:21px;font-weight:800;margin-top:3px}"
            + ".strip{height:4px;background:" + accent + "}"
            + ".bd{padding:26px 28px}.wk{font-weight:700;font-size:15px;color:#0F1B2D;margin-bottom:8px}"
            + ".msg{font-size:14px;line-height:1.7;color:#475569}"
            + ".btn{display:inline-block;margin-top:20px;background:" + accent + ";color:#fff;border:none;"
            + "border-radius:8px;padding:13px 30px;font-size:15px;font-weight:800;cursor:pointer;box-shadow:0 2px 8px rgba(0,0,0,.12)}"
            + ".sep{margin:22px 0 4px;text-align:center;font-size:12px;font-weight:700;letter-spacing:.06em;color:#94a3b8}"
            + ".alt{display:block;margin-top:12px;font-size:12px;font-weight:700;color:#64748b}"
            + ".ta{display:block;width:100%;box-sizing:border-box;margin-top:6px;border:1px solid #E5E8EC;border-radius:8px;"
            + "padding:10px 12px;font-size:14px;font-family:inherit;color:#1F2937;resize:vertical}"
            + ".ta:focus{outline:none;border-color:#d97706}"
            + ".btn2{display:inline-block;margin-top:12px;background:#fff;color:#b45309;border:1px solid #f59e0b;"
            + "border-radius:8px;padding:11px 26px;font-size:14px;font-weight:800;cursor:pointer}"
            + ".ft{padding:14px 28px;border-top:1px solid #E5E8EC;font-size:11px;color:#94a3b8;text-align:center}"
            + "</style></head><body><div class='card'>"
            + "<div class='hd'><span class='wm'>Site Monitor</span><span class='ent'>ENTERPRISE</span>"
            + "<div class='kick'>" + esc(pageTitle()) + "</div><div class='t'>" + esc(title) + "</div></div>"
            + "<div class='strip'></div>"
            + "<div class='bd'>" + bodyHtml + "</div>"
            + "<div class='ft'>" + com.sitemonitor.util.Msg.t("Site Monitor — Sertifika &amp; İzleme Platformu",
                    "Site Monitor — Certificate &amp; Monitoring Platform") + "</div>"   // kurum adı YOK (kimlik sızıntısı kuralı)
            + "</div></body></html>";
        return ResponseEntity.ok().contentType(MediaType.valueOf("text/html;charset=UTF-8")).body(html);
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Actor actor(HttpSession session) {
        return actorOf(session);
    }

    /** Oturumdan aktör — bildirim kutusu da aynı kuralı kullanır ({@code TodayPanelController}, P5). */
    static Actor actorOf(HttpSession session) {
        Object userId = session.getAttribute("userId");
        Object teamId = session.getAttribute("teamId");
        return new Actor(
                userId instanceof Long l ? l : (userId != null ? Long.valueOf(userId.toString()) : null),
                (String) session.getAttribute("username"),
                (String) session.getAttribute("displayName"),
                teamId instanceof Long l ? l : (teamId != null ? Long.valueOf(teamId.toString()) : null),
                (String) session.getAttribute("systemRole"),
                SessionScope.isGlobalAdmin(session));   // rol dizesi değil, gerçek kapsam
    }

    private Map<String, Object> summary(WeeklyReport r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("team_id", r.getTeamId());
        m.put("report_year", r.getReportYear());
        m.put("week_no", r.getWeekNo());
        m.put("week_label", r.getWeekLabel());
        m.put("status", r.getStatus());
        m.put("created_by", r.getCreatedBy());
        m.put("created_at", r.getCreatedAt());
        m.put("submitted_at", r.getSubmittedAt());
        m.put("approved_by", r.getApprovedBy());
        m.put("approved_at", r.getApprovedAt());
        m.put("sent_at", r.getSentAt());
        m.put("updated_by", r.getUpdatedBy());
        m.put("updated_at", r.getUpdatedAt());
        m.put("editing_by", service.lockFresh(r) ? r.getEditingBy() : null); // listede "düzenliyor" ipucu
        m.put("score", r.getScore());                     // gönderim anı skoru (2026-09-13)
        m.put("submitted_by", r.getSubmittedBy());
        m.put("reject_note", r.getRejectNote() != null && !r.getRejectNote().isBlank());   // iade notu var mı (rozet)
        // Madde 1 durum dağılımı (2026-09-27) — liste CSV'si ve özetler için; içerik taşınmaz, yalnız dört sayı
        m.put("status_counts", service.statusCountsOf(r.getContentJson()));
        return m;
    }

    private Map<String, Object> imageMeta(WeeklyReportImage img) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", img.getId());
        m.put("team_id", img.getTeamId());
        m.put("caption", img.getCaption());
        m.put("content_type", img.getContentType());
        m.put("size_bytes", img.getSizeBytes());
        return m;
    }

    /** Meta projeksiyonundan (byte[] data taşımaz) liste eşlemesi. */
    private Map<String, Object> imageMeta(com.sitemonitor.repository.WeeklyReportImageMetaView img) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", img.getId());
        m.put("team_id", img.getTeamId());
        m.put("caption", img.getCaption());
        m.put("content_type", img.getContentType());
        m.put("size_bytes", img.getSizeBytes());
        return m;
    }

    private ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        Map<String, Object> response = new LinkedHashMap<>(body);
        response.put("success", true);
        response.put("timestamp", ISO.format(Instant.now()));
        return ResponseEntity.ok(response);
    }

    private Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try { return Long.parseLong(v.toString()); } catch (Exception e) { return null; }
    }

    private Integer toInt(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try { return Integer.parseInt(v.toString()); } catch (Exception e) { return null; }
    }

    /**
     * Onay / iade / geri çekme gövdesindeki isteğe bağlı {@code version} (inceleme O1 / D1): yoksa ya da boşsa {@code null}
     * (eski istemci — bugünkü davranış). Tam sayı ≥ 0 değilse 400 alan {@code version} (sessizce yok sayılmaz: sürüm
     * korumasını isteyen istemcinin hatası görünsün).
     */
    static Integer openedVersion(Map<String, Object> body) {
        Object v = body == null ? null : body.get("version");
        if (v == null || (v instanceof String s && s.isBlank())) return null;
        Integer out = null;
        if (v instanceof Integer || v instanceof Long || v instanceof Short) {
            long l = ((Number) v).longValue();
            if (l >= 0 && l <= Integer.MAX_VALUE) out = (int) l;
        } else if (v instanceof String s && s.length() <= 10 && s.trim().chars().allMatch(c -> c >= '0' && c <= '9')) {
            long l = Long.parseLong(s.trim());
            if (l <= Integer.MAX_VALUE) out = (int) l;
        }
        if (out == null) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("version",
                    com.sitemonitor.util.Msg.t("Sürüm (version) 0 ya da daha büyük bir tam sayı olmalı.",
                            "The version must be a whole number of 0 or more."));
        }
        return out;
    }

    private List<Long> toLongList(Object v) {
        if (!(v instanceof List<?> list)) return List.of();
        List<Long> out = new java.util.ArrayList<>();
        for (Object o : list) { Long l = toLong(o); if (l != null) out.add(l); }
        return out;
    }
}
