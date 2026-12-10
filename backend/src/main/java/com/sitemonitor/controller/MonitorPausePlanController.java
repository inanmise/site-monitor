package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.MonitorPausePlan;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.noise.MonitorPausePlanService;
import com.sitemonitor.service.noise.MonitorPausePlanService.Target;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Süreli duraklatma (İ2 §7, 2026-12-03) — {@code /api/monitoring/pause-plans}.
 *
 * <ul>
 *   <li>{@code POST /{type}/{id}} {@code {minutes | resume_at | indefinite, reason}}: izlemeyi TEKİL güncelleme ucundan
 *       duraklatır (açıksa) ve otomatik devam planını yazar; {@code indefinite: true} = planı kaldırıp süresiz duraklatma.
 *       Yetki tekil düzenlemeyle aynı: {@code monitoring.crud/edit} (sentetik: {@code monitoring.scripted/edit}) + izlemenin
 *       etkin takımında {@code canOperateTeam}; görünmeyen izleme 404.</li>
 *   <li>{@code DELETE /{type}/{id}}: planı kaldırır, izleme duraklatılmış kalır.</li>
 *   <li>{@code GET ?type=}: görünen, hâlâ duraklatılmış izlemelerin planları (kart rozeti "… devam edecek").</li>
 * </ul>
 * Denetim {@code MONITOR_PAUSE_SCHEDULE} (plan kur / kaldır); duraklatmanın kendisi tekil uçtan {@code MONITOR_UPDATE} yazar.
 */
@RestController
@RequestMapping("/api/monitoring/pause-plans")
public class MonitorPausePlanController {

    private final PermissionService permissionService;
    private final AuditService auditService;
    private final MonitorPausePlanService plans;

    @Autowired(required = false) MonitoringController monitoring;

    /** Saat (testlerde sabitlenir). */
    Supplier<Instant> clock = Instant::now;

    public MonitorPausePlanController(PermissionService permissionService, AuditService auditService,
                                      MonitorPausePlanService plans) {
        this.permissionService = permissionService;
        this.auditService = auditService;
        this.plans = plans;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@RequestParam("type") String rawType, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        String type = requireType(rawType);
        List<MonitorPausePlan> rows = plans.forType(type);
        Set<Long> ids = new LinkedHashSet<>();
        rows.forEach(p -> ids.add(p.getMonitorId()));
        Map<Long, Target> targets = plans.readAll(type, ids);
        List<MonitorPausePlan> paused = new ArrayList<>();
        for (MonitorPausePlan p : rows) {
            Target t = targets.get(p.getMonitorId());
            if (t != null && !t.active()) paused.add(p);
        }
        // plan kurulduktan sonra elle sürdürülüp yeniden duraklatılan izlemenin planı da geçersizdir (iş vadesinde siler)
        Set<Long> resumed = plans.resumedSincePlan(type, paused);
        List<Map<String, Object>> items = new ArrayList<>();
        for (MonitorPausePlan p : rows) {
            Target t = targets.get(p.getMonitorId());
            // silinmiş / açık izlemenin planı geçersizdir (iş vadesinde siler) — rozet olarak gösterilmez
            if (t == null || t.active() || resumed.contains(p.getMonitorId())
                    || !SessionScope.canViewMonitoring(session, t.teamId())) continue;
            items.add(dto(p, t, session));
        }
        return ok(Map.of("type", type, "items", items));
    }

    @PostMapping("/{type}/{id}")
    public ResponseEntity<Map<String, Object>> schedule(@PathVariable("type") String rawType, @PathVariable Long id,
                                                        @RequestBody(required = false) Map<String, Object> body,
                                                        HttpSession session, HttpServletRequest request) {
        String type = requireType(rawType);
        permissionService.require(session, "scripted".equals(type) ? "monitoring.scripted" : "monitoring.crud", "edit");
        Map<String, Object> b = body == null ? Map.of() : body;
        boolean indefinite = Boolean.TRUE.equals(b.get("indefinite"));
        Instant now = clock.get();
        Instant resumeAt = indefinite ? null : resumeAtOf(b, now);
        String reason = reasonOf(b.get("reason"));

        Optional<Target> found = plans.read(type, id);
        if (found.isEmpty() || !SessionScope.canViewMonitoring(session, found.get().teamId())) return notFound();
        Target target = found.get();
        if (!SessionScope.canOperateTeam(session, target.teamId())) return forbidden();
        if (monitoring == null) return unavailable();

        // otomatik devam işi bu planı ŞU AN işliyorsa hiçbir şey değiştirilmez (inceleme 2026-12-03, DÜŞÜK-1)
        if (plans.resumingNow(type, id)) return busy();
        boolean paused = false;
        if (target.active()) {
            ResponseEntity<Map<String, Object>> res = MonitorPausePlanService.update(monitoring, type, id,
                    Map.of("active", Boolean.FALSE), session);
            int st = res == null ? 500 : res.getStatusCode().value();
            if (st < 200 || st >= 300) return res;   // tekil ucun yanıtı (doğrulama, kapsam …) olduğu gibi
            paused = true;
        }
        MonitorPausePlan plan = null;
        boolean hadPlan;
        if (indefinite) {
            hadPlan = plans.cancel(type, id);
        } else {
            hadPlan = plans.find(type, id).isPresent();
            try {
                plan = plans.upsert(type, id, resumeAt, reason, displayName(session), strAttr(session, "username"));
            } catch (MonitorPausePlanService.PlanBusyException busy) {
                // izleme bu istekte duraklatıldıysa plan kurulamadığını AÇIKÇA söyle (izleme duraklatılmış kalır)
                return paused ? pausedWithoutPlan() : busy();
            }
        }
        auditService.recordAction("MONITOR_PAUSE_SCHEDULE", session, request, "MONITOR", type + ":" + id,
                AuditDetail.of("type", type, "monitor_id", id, "name", target.name(),
                        "action", indefinite ? "indefinite" : "schedule",
                        "resume_at", resumeAt == null ? null : MonitorPausePlanService.iso(resumeAt) + "Z",
                        "paused_now", paused, "replaced_plan", hadPlan, "reason", reason));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", type);
        data.put("monitor_id", id);
        data.put("active", false);
        data.put("paused_now", paused);
        data.put("plan", plan == null ? null : dto(plan, target, session));
        return ok(data);
    }

    @DeleteMapping("/{type}/{id}")
    public ResponseEntity<Map<String, Object>> cancel(@PathVariable("type") String rawType, @PathVariable Long id,
                                                      HttpSession session, HttpServletRequest request) {
        String type = requireType(rawType);
        permissionService.require(session, "scripted".equals(type) ? "monitoring.scripted" : "monitoring.crud", "edit");
        Optional<Target> found = plans.read(type, id);
        if (found.isEmpty() || !SessionScope.canViewMonitoring(session, found.get().teamId())) return notFound();
        if (!SessionScope.canOperateTeam(session, found.get().teamId())) return forbidden();
        boolean changed = plans.cancel(type, id);
        if (changed) {
            auditService.recordAction("MONITOR_PAUSE_SCHEDULE", session, request, "MONITOR", type + ":" + id,
                    AuditDetail.of("type", type, "monitor_id", id, "name", found.get().name(), "action", "cancel"));
        }
        return ok(Map.of("type", type, "monitor_id", id, "changed", changed));
    }

    // ── yardımcılar ───────────────────────────────────────────────────────────────────────────────────────────────

    private static String requireType(String raw) {
        String t = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (!MonitorPausePlanService.supported(t))
            throw new FieldValidationException("type", Msg.t(
                    "Bu izleme türü süreli duraklatmayı desteklemiyor — izleme sayfasından yeniden deneyin.",
                    "This monitor type does not support a timed pause — try again from the monitor page."));
        return t;
    }

    /** {@code minutes} (tam sayı) ya da {@code resume_at} (ISO an; saat dilimsiz = UTC) — biri zorunlu, sınırlar içinde. */
    static Instant resumeAtOf(Map<String, Object> b, Instant now) {
        Object minutes = b.get("minutes");
        Object at = b.get("resume_at");
        Instant resume;
        String field;
        if (minutes != null) {
            field = "minutes";
            long m;
            if (minutes instanceof Number n && n.doubleValue() == Math.floor(n.doubleValue())) m = n.longValue();
            else if (minutes instanceof String s && s.trim().matches("\\d{1,7}")) m = Long.parseLong(s.trim());
            else throw new FieldValidationException("minutes", Msg.t(
                    "Duraklatma süresi dakika olarak bir tam sayı olmalı.", "The pause length must be a whole number of minutes."));
            resume = now.plus(Duration.ofMinutes(Math.max(0, Math.min(m, 10_000_000L))));
        } else if (at != null && !at.toString().isBlank()) {
            field = "resume_at";
            resume = parseInstant(at.toString().trim());
            if (resume == null) throw new FieldValidationException("resume_at", Msg.t(
                    "Devam zamanı okunamadı — takvimden bir tarih ve saat seçin.",
                    "The resume time could not be read — pick a date and time from the calendar."));
        } else {
            throw new FieldValidationException("resume_at", Msg.t(
                    "Ne zaman devam edeceğini seçin: bir süre, bir tarih ya da süresiz.",
                    "Choose when monitoring resumes: a length, a date or indefinitely."));
        }
        if (resume.isBefore(now.plusSeconds(MonitorPausePlanService.MIN_AHEAD_SECONDS)))
            throw new FieldValidationException(field, Msg.t(
                    "Devam zamanı en az 1 dakika sonrası olmalı.", "The resume time must be at least 1 minute from now."));
        if (resume.isAfter(now.plus(Duration.ofDays(MonitorPausePlanService.MAX_AHEAD_DAYS))))
            throw new FieldValidationException(field, Msg.t(
                    "Devam zamanı en çok 90 gün sonrası olabilir — daha uzun süre için süresiz duraklatın.",
                    "The resume time can be at most 90 days from now — pause indefinitely for longer."));
        return resume;
    }

    static Instant parseInstant(String s) {
        if (s.length() > 40) return null;
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (DateTimeParseException ignored) { }
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException ignored) { }
        try {
            return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) { }
        return null;
    }

    private static String reasonOf(Object raw) {
        if (raw == null) return null;
        String r = raw.toString().trim();
        if (r.isEmpty()) return null;
        if (r.length() > MonitorPausePlanService.REASON_MAX)
            throw new FieldValidationException("reason", Msg.t(
                    "Duraklatma nedeni en çok 500 karakter olabilir.", "The pause reason can be at most 500 characters."));
        return r;
    }

    private static Map<String, Object> dto(MonitorPausePlan p, Target t, HttpSession session) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("monitor_id", p.getMonitorId());
        m.put("name", t == null ? null : t.name());
        m.put("resume_at", zoned(p.getResumeAt()));
        m.put("reason", p.getReason());
        m.put("paused_by", p.getPausedBy());
        m.put("created_at", zoned(p.getCreatedAt()));
        m.put("state", p.getState());
        m.put("attempts", p.getAttempts() == null ? 0 : p.getAttempts());
        // yalnız neden KODU (MonitorPausePlanService.ERROR_CODES) — kart çevirir; ham teknik metin istemciye gitmez
        if (MonitorPausePlanService.STATE_FAILED.equals(p.getState()))
            m.put("last_error", MonitorPausePlanService.errorCodeForClient(p.getLastError()));
        m.put("can_cancel", t != null && SessionScope.canOperateTeam(session, t.teamId()));
        return m;
    }

    private static String zoned(String iso) {
        return iso == null || iso.isBlank() || iso.endsWith("Z") ? iso : iso + "Z";
    }

    private static String displayName(HttpSession session) {
        String d = strAttr(session, "displayName");
        return d == null || d.isBlank() ? strAttr(session, "username") : d;
    }

    private static String strAttr(HttpSession session, String name) {
        Object v = session == null ? null : session.getAttribute(name);
        return v == null ? null : v.toString();
    }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        return ResponseEntity.ok(out);
    }

    private static ResponseEntity<Map<String, Object>> notFound() {
        return error(404, "MONITOR_NOT_FOUND", Msg.t("İzleme bulunamadı ya da görme yetkiniz yok — listeyi yenileyin.",
                "Monitor not found or you cannot see it — refresh the list."));
    }

    private static ResponseEntity<Map<String, Object>> forbidden() {
        return error(403, "FORBIDDEN", Msg.t("Bu takımın izlemesini duraklatamazsınız — takım yöneticinize başvurun.",
                "You cannot pause this team's monitor — ask your team administrator."));
    }

    private static ResponseEntity<Map<String, Object>> busy() {
        return error(409, "PAUSE_PLAN_BUSY", Msg.t(
                "Bu izlemenin süreli duraklatması şu an otomatik olarak sona eriyor — birkaç saniye sonra sayfayı yenileyip yeniden deneyin.",
                "This monitor's timed pause is ending automatically right now — refresh the page in a few seconds and try again."));
    }

    /**
     * Duraklatma başarılı oldu ama otomatik devam planı yazılamadı (devam işi aynı anda eski planı işliyordu). 409 +
     * {@code PAUSE_PLAN_NOT_SET}; gövde {@code paused_now: true}, {@code active: false} taşır — arayüz kartı duraklatılmış
     * gösterir ve kullanıcı planı yeniden kurabilir.
     */
    private static ResponseEntity<Map<String, Object>> pausedWithoutPlan() {
        ResponseEntity<Map<String, Object>> r = error(409, "PAUSE_PLAN_NOT_SET", Msg.t(
                "İzleme duraklatıldı ama otomatik devam planı kurulamadı (önceki planın devamı o an işleniyordu). İzlemeyi elle "
                        + "devam ettirin ya da birkaç saniye sonra planı yeniden kurun.",
                "The monitor was paused, but the automatic resume plan could not be set (the previous plan's resume was running "
                        + "at that moment). Resume the monitor by hand, or set the plan again in a few seconds."));
        r.getBody().put("paused_now", true);
        r.getBody().put("active", false);
        return r;
    }

    private static ResponseEntity<Map<String, Object>> unavailable() {
        return error(503, "UNAVAILABLE", Msg.t("Süreli duraklatma şu an kullanılamıyor — birazdan yeniden deneyin.",
                "Timed pause is unavailable right now — try again in a moment."));
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", false);
        out.put("code", code);
        out.put("error", message);
        return ResponseEntity.status(status).body(out);
    }
}
