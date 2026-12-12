package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.crypto.PqcWeeklySummaryService;
import com.sitemonitor.service.oncall.OnCallWeeklyNoticeSlots;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kuantum geçişi haftalık takım özeti ayarları (2026-12-12, paket G1): {@code GET /api/pqc/weekly} ve
 * {@code PUT /api/pqc/weekly/{teamId}}.
 *
 * <p>İzin {@code inventory.list/view}. Okuma = oturumun takım görüş kapsamı (global görüntüleyici: tüm etkin takımlar);
 * yazma = takımın yöneticisi ({@code SessionScope.canManage}) ya da global yönetici — erişim paylaşımı ve 7/24 operatörlüğü
 * genişletmez. Görünmeyen / olmayan takım 404, görünen ama yönetilmeyen 403. Yalnız gönderilen alanlar yazılır; değişmeyen
 * kayıt yazılmaz, denetlenmez. Açık ayarda iki kanal birden kapatılamaz (400 {@code channels}).
 */
@RestController
@RequestMapping("/api/pqc/weekly")
@RequiredArgsConstructor
public class PqcWeeklyController {

    static final int MAX_TEAMS = 500;

    private final PqcWeeklySummaryService weekly;
    private final PermissionService permissionService;
    private final TeamRepository teamRepo;

    @Autowired(required = false)
    private AuditService auditService;

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        List<Team> teams = visibleTeams(session);
        List<Long> ids = teams.stream().map(Team::getId).toList();
        Instant now = Instant.now();
        Map<Long, PqcWeeklySummaryService.View> views = weekly.views(ids);
        Map<Long, List<Map<String, Object>>> notices = weekly.recentNotices(ids, now);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Team t : teams) {
            PqcWeeklySummaryService.View v = views.get(t.getId());
            rows.add(row(t, v, notices.getOrDefault(t.getId(), List.of()), now, SessionScope.canManage(session, t.getId())));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("teams", rows);
        data.put("truncated", teams.size() >= MAX_TEAMS);
        data.put("defaults", Map.of("day", PqcWeeklySummaryService.DEFAULT_DAY, "time", PqcWeeklySummaryService.DEFAULT_TIME));
        data.put("reasons", PqcWeeklySummaryService.REASONS);
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    @PutMapping("/{teamId}")
    public ResponseEntity<Map<String, Object>> save(@PathVariable String teamId, @RequestBody(required = false) Map<String, Object> body,
                                                    HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        Long id = parseId(teamId);
        Team team = id == null ? null : teamRepo.findById(id).orElse(null);
        if (team == null || !SessionScope.canView(session, id)) {
            return ResponseEntity.status(404).body(Map.of("success", false, "code", "TEAM_NOT_FOUND",
                    "error", Msg.t("Takım bulunamadı.", "Team not found.")));
        }
        if (!SessionScope.canManage(session, id)) {
            return ResponseEntity.status(403).body(Map.of("success", false, "code", "FORBIDDEN",
                    "error", Msg.t("Bu takımın haftalık özetini yalnız takım yöneticisi değiştirebilir.",
                            "Only a manager of this team can change its weekly summary.")));
        }
        Map<String, Object> b = body == null ? Map.of() : body;
        PqcWeeklySummaryService.Patch p = parse(b);
        PqcWeeklySummaryService.View cur = weekly.view(id);
        boolean enabled = p.enabled() != null ? p.enabled() : cur.enabled();
        boolean mail = p.mail() != null ? p.mail() : cur.mail();
        boolean push = p.push() != null ? p.push() : cur.push();
        if (enabled && !mail && !push && (p.enabled() != null || p.mail() != null || p.push() != null)) {
            throw new FieldValidationException("channels", Msg.t("Açık özet için en az bir kanal (e-posta ya da push) seçin.",
                    "Choose at least one channel (e-mail or push) for an enabled summary."));
        }
        List<String> changed = weekly.save(id, p, displayName(session), Instant.now());
        if (!changed.isEmpty() && auditService != null) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("team_id", id);
            d.put("fields", changed);
            PqcWeeklySummaryService.View after = weekly.view(id);
            d.put("enabled", after.enabled());
            d.put("mail", after.mail());
            d.put("push", after.push());
            d.put("day", after.day());
            d.put("time", after.time());
            auditService.recordAction("PQC_WEEKLY_SETTINGS_SAVE", session, "TEAM", String.valueOf(id), toJson(d), null);
        }
        Instant now = Instant.now();
        Map<String, Object> row = row(team, weekly.view(id), weekly.recentNotices(List.of(id), now).getOrDefault(id, List.of()),
                now, true);
        row.put("changed", !changed.isEmpty());
        return ResponseEntity.ok(Map.of("success", true, "data", row));
    }

    // ── yardımcılar ──

    private List<Team> visibleTeams(HttpSession session) {
        List<Team> active = teamRepo.findByActiveTrueOrderByNameAsc();
        List<Team> out = new ArrayList<>();
        for (Team t : active) {
            if (t.getId() == null || !SessionScope.canView(session, t.getId())) continue;
            out.add(t);
            if (out.size() >= MAX_TEAMS) break;
        }
        out.sort(Comparator.comparing((Team t) -> !SessionScope.canManage(session, t.getId())));
        return out;
    }

    static Map<String, Object> row(Team t, PqcWeeklySummaryService.View v, List<Map<String, Object>> notices, Instant now,
                                   boolean canEdit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("team_id", t.getId());
        m.put("team_name", t.getName());
        m.put("enabled", v.enabled());
        m.put("mail", v.mail());
        m.put("push", v.push());
        m.put("day", v.day());
        m.put("time", v.time());
        m.put("updated_at", isoZ(v.updatedAt()));
        m.put("updated_by", v.updatedBy());
        Map<String, Map<String, Object>> byWeek = new LinkedHashMap<>();
        for (Map<String, Object> r : notices) byWeek.put(String.valueOf(r.get("week_key")), r);
        Instant next = OnCallWeeklyNoticeSlots.next(v.settings(), now,
                wk -> PqcWeeklySummaryService.weekDone(byWeek.get(wk), now));
        m.put("next_at", next == null ? null : next.toString());
        Map<String, Object> last = null;
        if (!notices.isEmpty()) {
            Map<String, Object> r = notices.get(notices.size() - 1);     // hafta sırasıyla: en yenisi
            last = new LinkedHashMap<>();
            last.put("week", r.get("week_key"));
            last.put("status", r.get("status"));
            last.put("reason", r.get("reason"));
            Object at = r.get("finished_at") != null ? r.get("finished_at") : r.get("claimed_at");
            last.put("at", isoZ(at == null ? null : String.valueOf(at)));
        }
        m.put("last", last);
        m.put("can_edit", canEdit);
        return m;
    }

    static PqcWeeklySummaryService.Patch parse(Map<String, Object> b) {
        Boolean enabled = bool(b, "enabled");
        Boolean mail = bool(b, "mail");
        Boolean push = bool(b, "push");
        Integer day = null;
        if (b.containsKey("day")) {
            Object o = b.get("day");
            if (!(o instanceof Integer i) || !OnCallWeeklyNoticeSlots.validDay(i)) {
                throw new FieldValidationException("day", Msg.t("Gün 1 (Pazartesi) ile 7 (Pazar) arasında olmalı.",
                        "Day must be between 1 (Monday) and 7 (Sunday)."));
            }
            day = i;
        }
        String time = null;
        if (b.containsKey("time")) {
            Object o = b.get("time");
            if (!(o instanceof String s) || !OnCallWeeklyNoticeSlots.validTime(s)) {
                throw new FieldValidationException("time", Msg.t("Saat SS:DD biçiminde olmalı (ör. 09:00).",
                        "Time must be HH:mm (e.g. 09:00)."));
            }
            time = s;
        }
        return new PqcWeeklySummaryService.Patch(enabled, mail, push, day, time);
    }

    private static Boolean bool(Map<String, Object> b, String key) {
        if (!b.containsKey(key)) return null;
        Object o = b.get(key);
        if (!(o instanceof Boolean v)) {
            throw new FieldValidationException(key, Msg.t("Değer evet / hayır olmalı.", "The value must be true or false."));
        }
        return v;
    }

    private static Long parseId(String s) {
        if (s == null || !s.matches("\\d{1,18}")) return null;
        return Long.valueOf(s);
    }

    private static String isoZ(String s) {
        Instant at = OnCallWeeklyNoticeSlots.parseIso(s);
        return at == null ? null : at.toString();
    }

    private static String displayName(HttpSession session) {
        Object dn = session == null ? null : session.getAttribute("displayName");
        Object un = session == null ? null : session.getAttribute("username");
        return dn instanceof String s && !s.isBlank() ? s : (un == null ? null : String.valueOf(un));
    }

    private static String toJson(Map<String, Object> m) {
        try {
            return new tools.jackson.databind.ObjectMapper().writeValueAsString(m);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
