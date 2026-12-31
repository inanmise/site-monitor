package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.MydashMailSend;
import com.sitemonitor.model.MydashMailSubscription;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.MydashMailSubscriptionRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.UserPreferencesService;
import com.sitemonitor.service.mydash.MydashMailRules;
import com.sitemonitor.service.mydash.MydashMailService;
import com.sitemonitor.service.mydash.MydashSummaryBuilder;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Kişisel Panom sabah özeti aboneliği (P-D, 2026-12-25) — yalnız oturum sahibinin KENDİ aboneliği. Varsayılan KAPALI; PUT
 * yalnız gönderilen alanları değiştirir, {@code version} zorunlu (eşzamanlı düzenleme 409 {@code CONCURRENT_MODIFICATION}),
 * değişmeyen değer yeniden doğrulanmaz, değişiklik yoksa yazmaz / denetlemez.
 */
@Slf4j
@RestController
@RequestMapping("/api/me/mydash-mail")
public class MydashMailController {

    static final int MAX_VIEW_OPTIONS = 200;
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter ISO_Z =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final MydashMailSubscriptionRepository subs;
    private final MydashMailService mailService;
    private final UserPreferencesService preferences;
    private final AppUserRepository users;
    private final AuditService auditService;
    Clock clock = Clock.systemUTC();

    public MydashMailController(MydashMailSubscriptionRepository subs, MydashMailService mailService,
                                UserPreferencesService preferences, AppUserRepository users, AuditService auditService) {
        this.subs = subs;
        this.mailService = mailService;
        this.preferences = preferences;
        this.users = users;
        this.auditService = auditService;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> get(HttpSession session) {
        Long userId = requireUser(session);
        MydashMailSubscription sub = subs.findById(userId).orElse(null);
        return ResponseEntity.ok(Map.of("success", true, "data", dto(userId, sub)));
    }

    @PutMapping
    public ResponseEntity<Map<String, Object>> save(@RequestBody(required = false) Map<String, Object> body,
                                                    HttpSession session, HttpServletRequest request) {
        Long userId = requireUser(session);
        if (body == null) body = Map.of();
        long expected = version(body.get("version"));
        MydashMailSubscription cur = subs.findById(userId).orElse(null);
        if (expected != wireVersion(cur)) return conflict(cur);

        MydashMailSubscription next = new MydashMailSubscription();
        next.setUserId(userId);
        next.setEnabled(cur != null && Boolean.TRUE.equals(cur.getEnabled()));
        next.setSendTime(cur == null || cur.getSendTime() == null ? MydashMailRules.DEFAULT_TIME : cur.getSendTime());
        next.setWeekdaysOnly(cur == null || !Boolean.FALSE.equals(cur.getWeekdaysOnly()));
        next.setDashboardId(cur == null || cur.getDashboardId() == null
                ? UserPreferencesService.MAIN_DASHBOARD_ID : cur.getDashboardId());
        next.setSavedViews(cur == null ? null : cur.getSavedViews());
        next.setVersion(cur == null ? null : cur.getVersion());

        Map<String, Object> prefs = null;
        boolean prefsRead = false;
        List<String> changed = new ArrayList<>();
        if (body.containsKey("enabled")) {
            boolean v = bool(body.get("enabled"), "enabled");
            if (v != Boolean.TRUE.equals(next.getEnabled())) { next.setEnabled(v); changed.add("enabled"); }
        }
        if (body.containsKey("weekdays_only")) {
            boolean v = bool(body.get("weekdays_only"), "weekdays_only");
            if (v != Boolean.TRUE.equals(next.getWeekdaysOnly())) { next.setWeekdaysOnly(v); changed.add("weekdays_only"); }
        }
        if (body.containsKey("time")) {
            Object raw = body.get("time");
            String t = raw instanceof String s ? s.trim() : null;
            if (!Objects.equals(t, next.getSendTime())) {
                if (!MydashMailRules.validTime(t)) {
                    throw new GlobalExceptionHandler.FieldValidationException("time", Msg.t(
                            "Gönderim saati SS:DD biçiminde olmalı (ör. 08:00)",
                            "The send time must be in HH:MM format (e.g. 08:00)"));
                }
                next.setSendTime(t);
                changed.add("time");
            }
        }
        if (body.containsKey("dashboard_id")) {
            Object raw = body.get("dashboard_id");
            String id = raw instanceof String s ? s.trim() : null;
            if (!Objects.equals(id, next.getDashboardId())) {
                if (id == null || !MydashMailRules.DASHBOARD_ID.matcher(id).matches()
                        || id.startsWith(UserPreferencesService.TEAM_DASHBOARD_PREFIX)) {
                    throw badDashboard();
                }
                prefs = readPrefs(userId);
                prefsRead = true;
                if (prefs != null && MydashSummaryBuilder.boards(prefs).stream().noneMatch(b -> b.id().equals(id))) {
                    throw badDashboard();
                }
                next.setDashboardId(id);
                changed.add("dashboard_id");
            }
        }
        if (body.containsKey("saved_views")) {
            List<MydashMailRules.ViewRef> refs = views(body.get("saved_views"));
            String json = MydashMailRules.viewsJson(refs);
            List<MydashMailRules.ViewRef> stored = MydashMailRules.parseViews(next.getSavedViews());
            if (!refs.equals(stored)) {
                if (!prefsRead) { prefs = readPrefs(userId); prefsRead = true; }
                if (prefs != null) {
                    Map<?, ?> saved = prefs.get(UserPreferencesService.SAVED_VIEWS) instanceof Map<?, ?> m ? m : null;
                    for (MydashMailRules.ViewRef r : refs) {
                        if (!stored.contains(r) && !hasView(saved, r)) {
                            throw new GlobalExceptionHandler.FieldValidationException("saved_views", Msg.t(
                                    "Seçilen kayıtlı görünüm artık yok: " + r.name() + " — listeyi yenileyip yeniden seçin",
                                    "The chosen saved view no longer exists: " + r.name() + " — refresh the list and choose again"));
                        }
                    }
                }
                next.setSavedViews(json);
                changed.add("saved_views");
            }
        }
        if (changed.isEmpty()) {
            return ResponseEntity.ok(Map.of("success", true, "changed", false, "data", dto(userId, cur)));
        }
        next.setUpdatedAt(ISO.format(Instant.now(clock)));
        MydashMailSubscription saved;
        try {
            saved = subs.saveAndFlush(next);
        } catch (OptimisticLockingFailureException | DataIntegrityViolationException e) {
            return conflict(subs.findById(userId).orElse(null));
        }
        auditService.recordAction("USER_MYDASH_MAIL_SAVE", session, request, "USER", String.valueOf(userId),
                "{\"enabled\":" + saved.getEnabled() + ",\"time\":\"" + saved.getSendTime() + "\",\"weekdays_only\":"
                        + saved.getWeekdaysOnly() + ",\"views\":" + MydashMailRules.parseViews(saved.getSavedViews()).size()
                        + ",\"changed\":\"" + String.join(",", changed) + "\"}");
        return ResponseEntity.ok(Map.of("success", true, "changed", true, "data", dto(userId, saved)));
    }

    // ── Yardımcılar ─────────────────────────────────────────────────────────────────────────────────────────────────

    static long wireVersion(MydashMailSubscription s) {
        if (s == null) return 0L;
        return s.getVersion() == null ? 1L : s.getVersion() + 1;
    }

    private ResponseEntity<Map<String, Object>> conflict(MydashMailSubscription current) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("code", "CONCURRENT_MODIFICATION");
        body.put("error", Msg.t("Sabah özeti ayarını siz açtıktan sonra başka bir sekmede değiştirdiniz — pencereyi yenileyip yeniden deneyin",
                "The morning summary setting was changed in another tab after you opened it — refresh the window and try again"));
        body.put("current_version", wireVersion(current));
        return ResponseEntity.status(409).body(body);
    }

    private Map<String, Object> dto(Long userId, MydashMailSubscription s) {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean enabled = s != null && Boolean.TRUE.equals(s.getEnabled());
        String time = s == null || !MydashMailRules.validTime(s.getSendTime()) ? MydashMailRules.DEFAULT_TIME : s.getSendTime();
        boolean weekdays = s == null || !Boolean.FALSE.equals(s.getWeekdaysOnly());
        String dashboardId = s == null || s.getDashboardId() == null ? UserPreferencesService.MAIN_DASHBOARD_ID : s.getDashboardId();
        List<MydashMailRules.ViewRef> refs = MydashMailRules.parseViews(s == null ? null : s.getSavedViews());
        m.put("enabled", enabled);
        m.put("time", time);
        m.put("weekdays_only", weekdays);
        m.put("dashboard_id", dashboardId);
        List<Map<String, Object>> sv = new ArrayList<>();
        for (MydashMailRules.ViewRef r : refs) sv.add(Map.of("list", r.list(), "name", r.name()));
        m.put("saved_views", sv);
        m.put("version", wireVersion(s));
        m.put("updated_at", s == null || s.getUpdatedAt() == null ? null : s.getUpdatedAt() + "Z");
        m.put("service_enabled", mailService.serviceEnabled());
        m.put("time_zone", MydashMailRules.ZONE.getId());
        m.put("has_email", hasEmail(userId));

        Optional<MydashMailSend> last = mailService.lastSend(userId);
        m.put("last", last.map(MydashMailController::lastDto).orElse(null));
        Instant next = enabled && mailService.serviceEnabled()
                ? MydashMailRules.nextSend(time, weekdays, Instant.now(clock), last.map(MydashMailService::dayOf).orElse(null))
                : null;
        m.put("next_send", next == null ? null : ISO_Z.format(next));

        Map<String, Object> prefs = readPrefs(userId);
        m.put("prefs_unreadable", prefs == null);
        List<Map<String, Object>> boards = new ArrayList<>();
        for (MydashSummaryBuilder.BoardOption b : MydashSummaryBuilder.boards(prefs)) {
            Map<String, Object> bm = new LinkedHashMap<>();
            bm.put("id", b.id());
            bm.put("name", b.name());
            boards.add(bm);
        }
        m.put("dashboards", boards);
        m.put("views", viewOptions(prefs));
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("max_views", MydashMailRules.MAX_VIEWS);
        limits.put("send_window_hours", MydashMailRules.SEND_WINDOW.toHours());
        m.put("limits", limits);
        return m;
    }

    private static Map<String, Object> lastDto(MydashMailSend s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("day", s.getSendDay());
        m.put("status", s.getStatus());
        m.put("reason", reasonOf(s.getMailStatus()));
        String at = s.getFinishedAt() != null ? s.getFinishedAt() : s.getClaimedAt();
        m.put("at", at == null ? null : at + "Z");
        return m;
    }

    /** Kişiye ham SMTP metni gösterilmez — yalnız neden kodu. */
    static String reasonOf(String mailStatus) {
        if (mailStatus == null) return null;
        if (mailStatus.startsWith("QUEUED")) return "queued";
        if (mailStatus.startsWith("SKIPPED: kişinin e-posta")) return "no_email";
        if (mailStatus.startsWith("SKIPPED: sistem bakımı")) return "maintenance";
        if (mailStatus.startsWith("SKIPPED: pasif")) return "inactive";
        if (mailStatus.startsWith("SKIPPED: e-posta kanalı kapalı") || mailStatus.startsWith("SKIPPED: e-posta servisi")) return "mail_off";
        if (mailStatus.startsWith("FAILED")) return "failed";
        if (mailStatus.startsWith("SKIPPED")) return "skipped";
        return null;
    }

    private Boolean hasEmail(Long userId) {
        try {
            List<Object[]> rows = users.findOnCallReminderRows(List.of(userId));
            if (rows.isEmpty()) return null;
            Object e = rows.get(0)[3];
            return e instanceof String s && s.contains("@");
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Map<String, Object> readPrefs(Long userId) {
        try {
            return preferences.get(userId).prefs();
        } catch (RuntimeException e) {
            log.debug("Sabah özeti: tercihler okunamadı (user={}): {}", userId, e.getClass().getSimpleName());
            return null;
        }
    }

    private static List<Map<String, Object>> viewOptions(Map<String, Object> prefs) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (prefs == null || !(prefs.get(UserPreferencesService.SAVED_VIEWS) instanceof Map<?, ?> saved)) return out;
        for (Map.Entry<?, ?> e : saved.entrySet()) {
            if (!(e.getKey() instanceof String list) || !MydashMailRules.VIEW_LISTS.contains(list)) continue;
            if (!(e.getValue() instanceof List<?> views)) continue;
            for (Object o : views) {
                if (out.size() >= MAX_VIEW_OPTIONS) return out;
                if (o instanceof Map<?, ?> v && v.get("name") instanceof String name && !name.isBlank()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("list", list);
                    row.put("name", name);
                    out.add(row);
                }
            }
        }
        return out;
    }

    private static boolean hasView(Map<?, ?> saved, MydashMailRules.ViewRef r) {
        if (saved == null || !(saved.get(r.list()) instanceof List<?> list)) return false;
        for (Object o : list) if (o instanceof Map<?, ?> v && r.name().equals(v.get("name"))) return true;
        return false;
    }

    private static List<MydashMailRules.ViewRef> views(Object raw) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) throw badViews();
        if (list.size() > MydashMailRules.MAX_VIEWS) {
            throw new GlobalExceptionHandler.FieldValidationException("saved_views", Msg.t(
                    "En çok " + MydashMailRules.MAX_VIEWS + " kayıtlı görünüm seçilebilir",
                    "At most " + MydashMailRules.MAX_VIEWS + " saved views can be chosen"));
        }
        Set<String> seen = new LinkedHashSet<>();
        List<MydashMailRules.ViewRef> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("list") instanceof String l) || !(m.get("name") instanceof String n)) {
                throw badViews();
            }
            String name = n.trim();
            if (!MydashMailRules.VIEW_LISTS.contains(l) || name.isEmpty() || name.length() > MydashMailRules.MAX_VIEW_NAME) {
                throw badViews();
            }
            if (seen.add(l + "\u0000" + name)) out.add(new MydashMailRules.ViewRef(l, name));
        }
        return out;
    }

    private static GlobalExceptionHandler.FieldValidationException badViews() {
        return new GlobalExceptionHandler.FieldValidationException("saved_views", Msg.t(
                "Kayıtlı görünüm seçimi okunamadı — yalnız adres tabanlı listelerin görünümleri seçilebilir",
                "The saved view selection could not be read — only views of link-based lists can be chosen"));
    }

    private static GlobalExceptionHandler.FieldValidationException badDashboard() {
        return new GlobalExceptionHandler.FieldValidationException("dashboard_id", Msg.t(
                "Seçilen pano bulunamadı — kendi panolarınızdan birini seçin (takım panoları seçilemez)",
                "The chosen dashboard was not found — choose one of your own dashboards (team dashboards can't be chosen)"));
    }

    private static long version(Object raw) {
        if (raw instanceof Number n && n.doubleValue() == Math.floor(n.doubleValue()) && n.longValue() >= 0) {
            return n.longValue();
        }
        throw new GlobalExceptionHandler.FieldValidationException("version", Msg.t(
                "Sürüm bilgisi eksik — pencereyi yenileyip yeniden deneyin",
                "The version is missing — refresh the window and try again"));
    }

    private static boolean bool(Object raw, String field) {
        if (raw instanceof Boolean b) return b;
        throw new GlobalExceptionHandler.FieldValidationException(field, Msg.t(
                "Bu alan açık / kapalı (true / false) olmalı", "This field must be on / off (true / false)"));
    }

    private static Long requireUser(HttpSession session) {
        if (session.getAttribute("username") == null) throw new SecurityException("Authentication required");
        Object id = session.getAttribute("userId");
        if (id instanceof Number n) return n.longValue();
        if (id != null) {
            try { return Long.parseLong(id.toString()); } catch (NumberFormatException ignored) { /* aşağıda */ }
        }
        throw new SecurityException(Msg.t("Oturum kullanıcısı belirlenemedi; yeniden giriş yapın",
                "The session user could not be determined; sign in again"));
    }
}
