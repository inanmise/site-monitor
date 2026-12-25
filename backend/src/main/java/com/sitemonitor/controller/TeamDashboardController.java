package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.TeamDashboard;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.TeamDashboardService;
import com.sitemonitor.service.UserPreferencesService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineVisibility;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Takım panosu (Kişisel Panom P-A, 2026-12-25).
 *
 * <p><b>Okuma</b> ({@code GET}): {@code mydash.team_publish/view} + takımın KENDİ kapsamı (görüş ∪ yönetim ∪ üyelik —
 * erişim paylaşımı ve 7/24 operatörlüğü genişletmez; {@link OnCallRoutineVisibility#ownTeamIds}). Pasif takımın panosu
 * listelenmez. Her kutu izleyenin kendi yetkileriyle okunur — burada yalnız yerleşim döner.
 *
 * <p><b>Yazma</b> ({@code PUT} / {@code DELETE}): {@code mydash.team_publish/edit} + {@link SessionScope#canManage}
 * (genel yönetici ya da takımı yöneten). Takım yok ya da çağıranın göremediği takım → 404 {@code TEAM_NOT_FOUND};
 * görüyor ama yönetmiyor → 403. Sürüm zorunlu ({@code @Version + 1}, 0 = yayın yok); uyuşmazsa 409
 * {@code CONCURRENT_MODIFICATION} + güncel sürüm / yayınlayan / zaman.
 */
@RestController
@RequestMapping("/api/mydash/team-dashboards")
@RequiredArgsConstructor
public class TeamDashboardController {

    static final String PERMISSION = "mydash.team_publish";

    private final TeamDashboardService service;
    private final TeamRepository teamRepo;
    private final PermissionService permissionService;
    private final AuditService auditService;

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(HttpSession session) {
        requireAuth(session);
        permissionService.require(session, PERMISSION, "view");
        Set<Long> own = OnCallRoutineVisibility.ownTeamIds(session);
        boolean canPublish = allows(session, "edit");
        List<Team> manageTeams = canPublish ? manageableTeams(session) : List.of();

        Set<Long> ids = new LinkedHashSet<>(own);
        for (Team t : manageTeams) ids.add(t.getId());
        Map<Long, TeamDashboard> rows = new HashMap<>();
        for (TeamDashboard d : service.forTeams(ids)) rows.put(d.getTeamId(), d);
        Map<Long, Team> teams = new HashMap<>();
        for (Team t : manageTeams) teams.put(t.getId(), t);
        List<Long> missing = own.stream().filter(id -> !teams.containsKey(id)).toList();
        if (!missing.isEmpty()) for (Team t : teamRepo.findAllById(missing)) teams.put(t.getId(), t);

        List<Map<String, Object>> items = new ArrayList<>();
        for (Long id : own) {
            TeamDashboard d = rows.get(id);
            Team t = teams.get(id);
            if (d == null || t == null || !Boolean.TRUE.equals(activeOf(t))) continue;
            Map<String, Object> m = dto(d, t);
            m.put("layout", TeamDashboardService.layoutOf(d));
            m.put("can_manage", canPublish && SessionScope.canManage(session, id));
            items.add(m);
        }
        items.sort(Comparator.comparing(m -> String.valueOf(m.get("team_name")).toLowerCase(Locale.ROOT)));

        List<Map<String, Object>> manageable = new ArrayList<>();
        for (Team t : manageTeams) {
            TeamDashboard d = rows.get(t.getId());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("team_id", t.getId());
            m.put("team_name", t.getName());
            m.put("published", d != null);
            m.put("name", d == null ? null : d.getName());
            m.put("version", TeamDashboardService.wireVersion(d));
            manageable.add(m);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("manageable", manageable);
        data.put("can_publish", canPublish && !manageTeams.isEmpty());
        data.put("max_name", UserPreferencesService.MAX_DASHBOARD_NAME);
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    @PutMapping("/{teamId}")
    public ResponseEntity<Map<String, Object>> publish(@PathVariable Long teamId, @RequestBody(required = false) Map<String, Object> body,
                                                       HttpSession session, HttpServletRequest request) {
        requireAuth(session);
        Team team = requireWritable(session, teamId);
        if (!Boolean.TRUE.equals(activeOf(team))) {
            throw new GlobalExceptionHandler.CodedConflictException("TEAM_INACTIVE", Msg.t(
                    "Pasif takıma pano yayınlanamaz", "A dashboard can't be published to a passive team"));
        }
        Map<String, Object> b = body == null ? Map.of() : body;
        long expected = versionOf(b.get("version"));
        TeamDashboardService.Outcome out;
        try {
            out = service.publish(teamId, b.get("name"), b.get("layout"), expected, actorName(session));
        } catch (OptimisticLockingFailureException | DataIntegrityViolationException e) {
            return conflict(service.find(teamId).orElse(null));
        }
        if (out.kind() == TeamDashboardService.Kind.CONFLICT) return conflict(out.row());
        boolean changed = out.kind() == TeamDashboardService.Kind.SAVED;
        if (changed) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("team", team.getName());
            detail.put("name", out.row().getName());
            detail.put("action", out.created() ? "created" : "updated");
            Object widgets = TeamDashboardService.layoutOf(out.row()).get("widgets");
            detail.put("widgets", widgets instanceof List<?> l ? l.size() : 0);
            auditService.recordAction("MYDASH_TEAM_PUBLISH", session, request, "TEAM", String.valueOf(teamId),
                    UserPreferencesService.toJson(detail));
        }
        Map<String, Object> data = dto(out.row(), team);
        data.put("layout", TeamDashboardService.layoutOf(out.row()));
        data.put("can_manage", true);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("data", data);
        res.put("changed", changed);
        return ResponseEntity.ok(res);
    }

    @DeleteMapping("/{teamId}")
    public ResponseEntity<Map<String, Object>> unpublish(@PathVariable Long teamId,
                                                         @RequestParam(value = "version", required = false) String version,
                                                         HttpSession session, HttpServletRequest request) {
        requireAuth(session);
        Team team = requireWritable(session, teamId);
        Long expected = version == null || version.isBlank() ? null : versionOf(version);
        TeamDashboardService.Outcome out;
        try {
            out = service.unpublish(teamId, expected);
        } catch (OptimisticLockingFailureException e) {
            return conflict(service.find(teamId).orElse(null));
        }
        switch (out.kind()) {
            case NOT_FOUND -> throw new GlobalExceptionHandler.CodedNotFoundException("TEAM_DASHBOARD_NOT_FOUND", Msg.t(
                    "Bu takımda yayında pano yok", "This team has no published dashboard"));
            case CONFLICT -> {
                return conflict(out.row());
            }
            default -> { }
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("team", team.getName());
        detail.put("name", out.row().getName());
        auditService.recordAction("MYDASH_TEAM_UNPUBLISH", session, request, "TEAM", String.valueOf(teamId),
                UserPreferencesService.toJson(detail));
        return ResponseEntity.ok(Map.of("success", true, "changed", true));
    }

    // ── Kapılar ──────────────────────────────────────────────────────────────────────────────────

    /** Takım var ve görünür (yoksa 404), çağıran yayınlayabilir (yoksa 403). */
    private Team requireWritable(HttpSession session, Long teamId) {
        Team team = teamId == null ? null : teamRepo.findById(teamId).orElse(null);
        if (team == null || !visible(session, teamId)) {
            throw new GlobalExceptionHandler.CodedNotFoundException("TEAM_NOT_FOUND", Msg.t("Takım bulunamadı", "Team not found"));
        }
        if (!allows(session, "edit") || !SessionScope.canManage(session, teamId)) {
            throw new SecurityException(Msg.t(
                    "Bu takıma pano yayınlama yetkiniz yok — takım panosunu takımı yöneten kişi yayınlar",
                    "You don't have permission to publish a dashboard to this team — the team's manager publishes it"));
        }
        return team;
    }

    /** Çağıran bu takımı görüyor mu: kurum geneli görüntüleyici, kendi kapsamı ya da yönetim kapsamı. */
    static boolean visible(HttpSession session, Long teamId) {
        if (teamId == null) return false;
        if (SessionScope.isGlobalViewer(session)) return true;
        if (SessionScope.canManage(session, teamId)) return true;
        return OnCallRoutineVisibility.ownTeamIds(session).contains(teamId);
    }

    /** Yayın yapılabilecek takımlar: genel yönetici tüm etkin takımlar, diğerleri yönetim kapsamındaki etkin takımlar. */
    private List<Team> manageableTeams(HttpSession session) {
        List<Team> all;
        if (SessionScope.isGlobalAdmin(session)) {
            all = teamRepo.findAll();
        } else {
            List<Long> m = SessionScope.manageTeamIds(session);
            if (m == null || m.isEmpty()) return List.of();
            all = teamRepo.findAllById(m);
        }
        List<Team> out = new ArrayList<>();
        for (Team t : all) if (Boolean.TRUE.equals(activeOf(t))) out.add(t);
        out.sort(Comparator.comparing(t -> t.getName() == null ? "" : t.getName().toLowerCase(Locale.ROOT)));
        return out;
    }

    private boolean allows(HttpSession session, String action) {
        try {
            return permissionService.allows(session, PERMISSION, action);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Boolean activeOf(Team t) {
        return t.getActive() == null ? Boolean.TRUE : t.getActive();
    }

    private ResponseEntity<Map<String, Object>> conflict(TeamDashboard current) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("code", "CONCURRENT_MODIFICATION");
        body.put("error", Msg.t("Takım panosunu siz açtıktan sonra başka biri değiştirdi — listeyi yenileyip yeniden deneyin",
                "Someone else changed the team dashboard after you opened it — refresh and try again"));
        body.put("current_version", TeamDashboardService.wireVersion(current));
        if (current != null) {
            body.put("published_by_name", current.getPublishedByName());
            body.put("published_at", current.getPublishedAt() == null ? null : current.getPublishedAt() + "Z");
        }
        return ResponseEntity.status(409).body(body);
    }

    private static Map<String, Object> dto(TeamDashboard d, Team t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("team_id", d.getTeamId());
        m.put("team_name", t == null ? null : t.getName());
        m.put("name", d.getName());
        m.put("version", TeamDashboardService.wireVersion(d));
        m.put("published_by_name", d.getPublishedByName());
        m.put("published_at", d.getPublishedAt() == null ? null : d.getPublishedAt() + "Z");
        return m;
    }

    static long versionOf(Object raw) {
        if (raw instanceof Number n && n.doubleValue() == Math.floor(n.doubleValue()) && n.longValue() >= 0
                && !(raw instanceof Double d && (d.isNaN() || d.isInfinite()))) return n.longValue();
        if (raw instanceof String s && s.trim().matches("\\d{1,18}")) return Long.parseLong(s.trim());
        throw new GlobalExceptionHandler.FieldValidationException("version", Msg.t(
                "Sürüm numarası eksik ya da geçersiz — listeyi yenileyip yeniden deneyin",
                "The version number is missing or invalid — refresh and try again"));
    }

    private static void requireAuth(HttpSession session) {
        if (session.getAttribute("username") == null) throw new SecurityException("Authentication required");
    }

    private static String actorName(HttpSession session) {
        Object d = session.getAttribute("displayName");
        if (d != null && !d.toString().isBlank()) return d.toString().trim();
        Object u = session.getAttribute("username");
        return u == null ? "anonymous" : u.toString();
    }
}
