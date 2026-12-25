package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.CodedForbiddenException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineAuditReportService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineErrors;
import com.sitemonitor.service.oncallroutine.OnCallRoutineManagerService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineMonthlyReportJob;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportCodes;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore.SettingRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore;
import com.sitemonitor.service.oncallroutine.OnCallRoutineVisibility;
import com.sitemonitor.service.oncallroutine.OnCallRoutineWire;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Nöbet rutinleri PAKET D uçları (2026-12-11): takımlar arası yönetici panosu, görev etkinlik analizi, aylık uyum raporu
 * ayarı, denetim izi PDF'i ve PDF doğrulama. {@link OnCallRoutineController} kapsam kurallarını kullanır (paylaşım ve 7/24
 * hiçbir şey açmaz; modül görünürlüğü geçerli).
 */
@Slf4j
@RestController
@RequestMapping("/api/oncall-routines")
public class OnCallRoutineReportController {

    static final String R_READ = OnCallRoutineController.R_READ;
    static final String R_MANAGE = OnCallRoutineController.R_MANAGE;
    static final int EFFECTIVENESS_MIN_DAYS = 30;
    static final int EFFECTIVENESS_MAX_DAYS = 180;
    static final int RECENT_AUDITS = 20;
    static final long WINDOW_MS = 60_000L;

    private final OnCallRoutineService svc;
    private final OnCallRoutineManagerService manager;
    private final OnCallRoutineAuditReportService audits;
    private final OnCallRoutineReportStore reports;
    private final PermissionService permissionService;
    private final AuditService auditService;

    @Autowired(required = false)
    private OnCallRoutineMonthlyReportJob monthlyJob;

    LongSupplier clock = System::currentTimeMillis;
    final OnCallRoutineController.SlidingLimiter auditLimiter =
            new OnCallRoutineController.SlidingLimiter(OnCallRoutineReportCodes.AUDIT_PER_MINUTE, WINDOW_MS);
    final OnCallRoutineController.SlidingLimiter verifyLimiter =
            new OnCallRoutineController.SlidingLimiter(OnCallRoutineReportCodes.VERIFY_PER_MINUTE, WINDOW_MS);
    final Set<String> auditsRunning = ConcurrentHashMap.newKeySet();
    /**
     * Pod genelinde aynı anda hazırlanan denetim izi raporu (2026-12-11 inceleme #7): her rapor ≤ 20 000 satırı ve PDF'i
     * bellekte tutar — birçok kişi aynı anda istese de pod belleği sınırlı kalır. Dolu → kısa bekleme, sonra 429.
     */
    final Semaphore auditSlots = new Semaphore(OnCallRoutineReportCodes.AUDIT_POD_SLOTS);
    long auditSlotWaitMs = 5_000L;

    public OnCallRoutineReportController(OnCallRoutineService svc, OnCallRoutineManagerService manager,
                                         OnCallRoutineAuditReportService audits, OnCallRoutineReportStore reports,
                                         PermissionService permissionService, AuditService auditService) {
        this.svc = svc;
        this.manager = manager;
        this.audits = audits;
        this.reports = reports;
        this.permissionService = permissionService;
        this.auditService = auditService;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Kapsam
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * Yönetici panosunun takımları: kurum geneli görüntüleyici (global admin, AUDIT) → {@code null} = hepsi; kapsamlı müdür →
     * kendi {@code viewTeamIds}; diğer herkes → 403 {@code ROUTINE_MANAGER_FORBIDDEN}. Paylaşım ve 7/24 eklenmez.
     */
    public static Set<Long> managerTeams(HttpSession session) {
        if (SessionScope.isGlobalViewer(session)) return null;
        if (SessionScope.isScopedAdmin(session)) {
            List<Long> v = SessionScope.viewTeamIds(session);
            return v == null ? Set.of() : new LinkedHashSet<>(v);
        }
        throw new CodedForbiddenException("ROUTINE_MANAGER_FORBIDDEN", Msg.t(
                "Takımlar arası nöbet rutini panosunu yalnız yöneticiler ve denetçiler görebilir. Kendi takımınızın rutini "
                        + "\"Bugün\" ve \"İstatistik\" görünümlerinde.",
                "Only administrators and auditors can see the cross-team on-call routine board. Your team's routine is on the "
                        + "\"Today\" and \"Statistics\" views."));
    }

    TeamCtx readable(Long teamId, HttpSession session) {
        permissionService.require(session, R_READ, "view");
        if (!OnCallRoutineController.canRead(session, permissionService, teamId)) {
            if (OnCallRoutineController.inScope(session, teamId) && !OnCallRoutineVisibility.visible(teamId)) {
                throw OnCallRoutineErrors.moduleHidden();
            }
            throw OnCallRoutineErrors.teamNotFound();
        }
        return svc.ctx(teamId);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yönetici panosu
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @GetMapping("/manager")
    public ResponseEntity<Map<String, Object>> managerBoard(@RequestParam(value = "fresh", required = false) String fresh,
                                                            HttpSession session) {
        permissionService.require(session, R_READ, "view");
        Set<Long> allowed = managerTeams(session);
        boolean f = "1".equals(fresh) || "true".equalsIgnoreCase(fresh);
        long maxAge = f ? OnCallRoutineReportCodes.MANAGER_FRESH_MIN_MS : OnCallRoutineReportCodes.MANAGER_CACHE_MS;
        OnCallRoutineManagerService.Snapshot snap = manager.snapshot(maxAge);
        if (snap == null) {
            // Hiç görüntü yok ve hesap kilidi sınırlı bekleme içinde alınamadı ya da hesap okunamadı (2026-12-24): 503 —
            // boş pano ("takım yok") uydurulmaz; ön yüz "okunamadı + yeniden dene" gösterir.
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("code", "ROUTINE_MANAGER_UNAVAILABLE");
            body.put("error", Msg.t(
                    "Yönetici panosu şu an hesaplanamadı. Birkaç saniye sonra yeniden deneyin.",
                    "The manager board could not be computed right now. Try again in a few seconds."));
            String rid = org.slf4j.MDC.get("requestId");
            if (rid != null) body.put("request_id", rid);
            body.put("retry_after_seconds", 5);
            return ResponseEntity.status(503).header(HttpHeaders.RETRY_AFTER, "5").body(body);
        }
        Map<String, Object> data = manager.view(snap, allowed);
        data.put("scope", allowed == null ? "all" : "teams");
        return OnCallRoutineController.ok(data);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Görev etkinliği
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @GetMapping("/teams/{teamId}/task-effectiveness")
    public ResponseEntity<Map<String, Object>> effectiveness(@PathVariable Long teamId,
                                                             @RequestParam(value = "days", required = false) String days,
                                                             HttpSession session) {
        TeamCtx c = readable(teamId, session);
        int d = OnCallRoutineReportCodes.EFFECTIVENESS_DAYS;
        if (days != null && !days.isBlank()) {
            try {
                d = Integer.parseInt(days.trim());
            } catch (NumberFormatException e) {
                d = -1;
            }
            if (d < EFFECTIVENESS_MIN_DAYS || d > EFFECTIVENESS_MAX_DAYS) {
                throw new FieldValidationException("days", Msg.t(
                        "Gün sayısı " + EFFECTIVENESS_MIN_DAYS + " ile " + EFFECTIVENESS_MAX_DAYS + " arasında olmalı.",
                        "Days must be between " + EFFECTIVENESS_MIN_DAYS + " and " + EFFECTIVENESS_MAX_DAYS + "."));
            }
        }
        return OnCallRoutineController.ok(manager.effectiveness(c, d));
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Aylık uyum raporu ayarı
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @GetMapping("/teams/{teamId}/report-settings")
    public ResponseEntity<Map<String, Object>> reportSettings(@PathVariable Long teamId, HttpSession session) {
        TeamCtx c = readable(teamId, session);
        return OnCallRoutineController.ok(settingsWire(c.teamId(), session));
    }

    @PutMapping("/teams/{teamId}/report-settings")
    public ResponseEntity<Map<String, Object>> saveReportSettings(@PathVariable Long teamId,
                                                                  @RequestBody(required = false) Map<String, Object> body,
                                                                  HttpSession session, HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        if (!OnCallRoutineController.canDeleteRoutine(session, permissionService, c.teamId())) {
            throw new CodedForbiddenException("FORBIDDEN", Msg.t(
                    "Aylık uyum raporunu yalnız takım yöneticisi ya da global yönetici açıp kapatabilir.",
                    "Only the team manager or a global administrator can turn the monthly compliance report on or off."));
        }
        Object v = body == null ? null : body.get("monthly_report");
        if (!(v instanceof Boolean on)) {
            throw new FieldValidationException("monthly_report", Msg.t("Değer açık ya da kapalı (true / false) olmalı.",
                    "The value must be on or off (true / false)."));
        }
        SettingRow before = reports.setting(c.teamId());
        boolean was = before != null && before.monthlyReport();
        if (was != on) {
            String name = OnCallRoutineController.actor(session).name();
            reports.saveSetting(c.teamId(), on, name, OnCallRoutineStore.ts(svc.now()));
            auditService.recordAction(OnCallRoutineReportCodes.AUDIT_REPORT_SETTINGS_SAVE, session, request, "TEAM",
                    String.valueOf(c.teamId()), AuditDetail.of("team_id", c.teamId(), "monthly_report_from", was,
                            "monthly_report_to", on));
        }
        Map<String, Object> out = settingsWire(c.teamId(), session);
        out.put("changed", was != on);
        return OnCallRoutineController.ok(out);
    }

    Map<String, Object> settingsWire(Long teamId, HttpSession session) {
        Map<String, Object> m = new LinkedHashMap<>();
        SettingRow s = reports.setting(teamId);
        m.put("monthly_report", s != null && s.monthlyReport());
        m.put("updated_by_name", s == null ? null : s.updatedByName());
        m.put("updated_at", s == null ? null : OnCallRoutineWire.z(s.updatedAt()));
        m.put("can_edit", OnCallRoutineController.canDeleteRoutine(session, permissionService, teamId));
        m.put("schedule", "1. gün 09:00 (Europe/Istanbul)");
        if (monthlyJob != null) m.putAll(monthlyJob.status(teamId));
        return m;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Denetim izi raporu
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @GetMapping("/teams/{teamId}/audit-trail.pdf")
    public ResponseEntity<?> auditTrail(@PathVariable Long teamId,
                                        @RequestParam(value = "from", required = false) String from,
                                        @RequestParam(value = "to", required = false) String to,
                                        HttpSession session, HttpServletRequest request) throws IOException {
        TeamCtx c = readable(teamId, session);
        LocalDate today = svc.today();
        LocalDate t = to == null || to.isBlank() ? today : OnCallRoutineService.parseDate(to, "to");
        LocalDate f = from == null || from.isBlank() ? t.minusDays(29) : OnCallRoutineService.parseDate(from, "from");
        OnCallRoutineAuditReportService.validateRange(f, t, today);
        String key = OnCallRoutineController.userKey(session);
        if (!auditsRunning.add(key)) {
            return OnCallRoutineController.tooMany("AUDIT_REPORT_BUSY", Msg.t(
                    "Bir denetim izi raporunuz zaten hazırlanıyor. Bitmesini bekleyip yeniden deneyin.",
                    "One of your audit trail reports is already being prepared. Wait for it to finish and try again."), 5);
        }
        try {
            long now = clock.getAsLong();
            Long retry = auditLimiter.reserve(key, now);
            if (retry != null) {
                return OnCallRoutineController.tooMany("RATE_LIMITED", Msg.t(
                        "Rapor sınırına ulaşıldı: kişi başına dakikada en çok " + OnCallRoutineReportCodes.AUDIT_PER_MINUTE
                                + " rapor. " + retry + " saniye sonra yeniden deneyin.",
                        "Report limit reached: at most " + OnCallRoutineReportCodes.AUDIT_PER_MINUTE
                                + " reports per person per minute. Try again in " + retry + " seconds."), retry);
            }
            boolean slot;
            try {
                slot = auditSlots.tryAcquire(auditSlotWaitMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                slot = false;
            }
            if (!slot) {
                auditLimiter.refund(key, now);
                return OnCallRoutineController.tooMany("AUDIT_REPORT_BUSY", Msg.t(
                        "Şu an çok sayıda denetim izi raporu hazırlanıyor. Birkaç saniye sonra yeniden deneyin.",
                        "Many audit trail reports are being prepared right now. Try again in a few seconds."), 10);
            }
            OnCallRoutineAuditReportService.Built b;
            try {
                b = audits.build(c, f, t, OnCallRoutineController.actor(session),
                        (res, act) -> permissionService.allows(session, res, act));
            } catch (RuntimeException e) {
                auditLimiter.refund(key, now);
                throw e;
            } finally {
                auditSlots.release();
            }
            auditService.recordAction(OnCallRoutineReportCodes.AUDIT_AUDIT_REPORT, session, request, "TEAM",
                    String.valueOf(c.teamId()), AuditDetail.of("team_id", c.teamId(), "from", f.toString(), "to", t.toString(),
                            "report_uid", b.uid(), "items", b.items(), "problems", b.problems(), "file_sha256", b.fileSha256()));
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_PDF)
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename(b.fileName(), StandardCharsets.UTF_8).build().toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("X-Report-Uid", b.uid())
                    .header("X-Report-Data-Sha256", b.dataSha256())
                    .body(b.pdf());
        } finally {
            auditsRunning.remove(key);
        }
    }

    @GetMapping("/teams/{teamId}/audit-reports")
    public ResponseEntity<Map<String, Object>> auditReports(@PathVariable Long teamId, HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", audits.recent(c.teamId(), RECENT_AUDITS));
        m.put("max_range_days", OnCallRoutineReportCodes.AUDIT_MAX_RANGE_DAYS);
        m.put("max_rows", OnCallRoutineReportCodes.AUDIT_MAX_ROWS);
        return OnCallRoutineController.ok(m);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Doğrulama
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @PostMapping(value = "/audit-reports/verify", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> verifyFile(@RequestParam(value = "file", required = false) MultipartFile file,
                                                          HttpSession session, HttpServletRequest request) throws IOException {
        permissionService.require(session, R_READ, "view");
        if (file == null || file.isEmpty()) {
            throw new FieldValidationException("VERIFY_INPUT_INVALID", "file", Msg.t("Doğrulanacak PDF dosyasını seçin.",
                    "Choose the PDF file to verify."));
        }
        long max = OnCallRoutineReportCodes.VERIFY_MAX_BYTES;
        if (file.getSize() > max) throw tooLarge(max);
        ResponseEntity<Map<String, Object>> limited = limit(session);
        if (limited != null) return limited;
        byte[] bytes;
        try (InputStream in = file.getInputStream()) {
            bytes = in.readNBytes((int) max + 1);
        }
        if (bytes.length > max) throw tooLarge(max);
        Map<String, Object> out = audits.verify(bytes, null, t -> OnCallRoutineController.canRead(session, permissionService, t));
        recordVerify(session, request, out);
        return OnCallRoutineController.ok(out);
    }

    @PostMapping(value = "/audit-reports/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> verifyDigest(@RequestBody(required = false) Map<String, Object> body,
                                                            HttpSession session, HttpServletRequest request) {
        permissionService.require(session, R_READ, "view");
        Object d = body == null ? null : body.get("digest");
        if (!(d instanceof String s)) {
            throw new FieldValidationException("VERIFY_INPUT_INVALID", "digest", Msg.t(
                    "Özet 64 karakterlik onaltılık bir SHA-256 değeri olmalı.", "The digest must be a 64-character SHA-256 value."));
        }
        ResponseEntity<Map<String, Object>> limited = limit(session);
        if (limited != null) return limited;
        Map<String, Object> out = audits.verify(null, s, t -> OnCallRoutineController.canRead(session, permissionService, t));
        recordVerify(session, request, out);
        return OnCallRoutineController.ok(out);
    }

    private ResponseEntity<Map<String, Object>> limit(HttpSession session) {
        Long retry = verifyLimiter.reserve(OnCallRoutineController.userKey(session), clock.getAsLong());
        if (retry == null) return null;
        return OnCallRoutineController.tooMany("RATE_LIMITED", Msg.t(
                "Doğrulama sınırına ulaşıldı: kişi başına dakikada en çok " + OnCallRoutineReportCodes.VERIFY_PER_MINUTE
                        + " doğrulama. " + retry + " saniye sonra yeniden deneyin.",
                "Verification limit reached: at most " + OnCallRoutineReportCodes.VERIFY_PER_MINUTE
                        + " checks per person per minute. Try again in " + retry + " seconds."), retry);
    }

    private static FieldValidationException tooLarge(long max) {
        return new FieldValidationException("VERIFY_FILE_TOO_LARGE", "file", Msg.t(
                "Dosya çok büyük: en çok " + (max / (1024 * 1024)) + " MB.", "The file is too large: at most "
                        + (max / (1024 * 1024)) + " MB."));
    }

    @SuppressWarnings("unchecked")
    private void recordVerify(HttpSession session, HttpServletRequest request, Map<String, Object> out) {
        Object rep = out.get("report");
        String uid = rep instanceof Map<?, ?> m ? (String) ((Map<String, Object>) m).get("uid") : null;
        auditService.recordAction(OnCallRoutineReportCodes.AUDIT_REPORT_VERIFY, session, request, "ONCALL_ROUTINE_REPORT",
                uid, AuditDetail.of("result", out.get("result"), "input", out.get("input")));
    }
}
