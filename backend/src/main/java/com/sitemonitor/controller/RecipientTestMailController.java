package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.NotificationGroup;
import com.sitemonitor.model.RecipientTestStamp;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.NotificationGroupRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.userlife.RecipientTestMailService;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Bildirim grubu / takım adresi test postası uçları (Y2, 2026-12-03) — bildirim grubu denetleyicisinden AYRI tutuldu.
 * <ul>
 *   <li>{@code POST /api/notification-groups/{id}/test-mail} — grubun yazma kapısı ({@code notification.groups/edit} + global
 *       yönetici, takımı yöneten ya da takım üyesi);</li>
 *   <li>{@code POST /api/admin/teams/{id}/test-mail} — takım güncelleme kapısı ({@code teams.update/edit} + global yönetici ya da
 *       takımı yöneten);</li>
 *   <li>{@code GET /api/notification-groups/test-stamps?team=} — son test sonuçları (grubun okuma kapısı).</li>
 * </ul>
 * Kişi başı dakikada 3 test (küme geneli, 429 {@code RATE_LIMITED}); sonuç adres başına SINIF (ham SMTP metni değil).
 * Denetim: {@code NOTIFICATION_GROUP_TEST} / {@code TEAM_EMAIL_TEST} (yalnız sayılar).
 */
@RestController
public class RecipientTestMailController {

    private static final String GROUP_PERM = "notification.groups";
    /** {@code test-stamps?ids=} en çok kaç grup. */
    static final int MAX_STAMP_IDS = 500;

    private final RecipientTestMailService service;
    private final NotificationGroupRepository groups;
    private final TeamRepository teams;
    private final PermissionService permissionService;
    private final AuditService auditService;

    public RecipientTestMailController(RecipientTestMailService service, NotificationGroupRepository groups, TeamRepository teams,
                                       PermissionService permissionService, AuditService auditService) {
        this.service = service;
        this.groups = groups;
        this.teams = teams;
        this.permissionService = permissionService;
        this.auditService = auditService;
    }

    @PostMapping("/api/notification-groups/{id}/test-mail")
    public ResponseEntity<Map<String, Object>> testGroup(@PathVariable Long id, HttpSession session, HttpServletRequest request) {
        permissionService.require(session, GROUP_PERM, "edit");
        NotificationGroup g = groups.findById(id).filter(x -> !Boolean.FALSE.equals(x.getActive()))
                .orElseThrow(() -> new NoSuchElementException(Msg.t("Bildirim grubu bulunamadı.", "Notification group not found.")));
        if (!canWriteGroupTeam(session, g.getTeamId())) {
            if (!SessionScope.isGlobalViewer(session) && !SessionScope.canView(session, g.getTeamId())) {
                throw new NoSuchElementException(Msg.t("Bildirim grubu bulunamadı.", "Notification group not found."));
            }
            throw new SecurityException(Msg.t("Bu takımın bildirim gruplarını deneme yetkiniz yok.",
                    "You are not allowed to test this team's notification groups."));
        }
        ResponseEntity<Map<String, Object>> limited = limit(session);
        if (limited != null) return limited;
        String teamName = g.getTeamId() == null ? null : teams.findById(g.getTeamId()).map(Team::getName).orElse(null);
        Map<String, Object> r = service.test(RecipientTestStamp.KIND_GROUP, g.getId(), g.getName(), teamName, g.getEmails(),
                displayName(session));
        auditService.recordAction("NOTIFICATION_GROUP_TEST", session, request, "NOTIFICATION_GROUP", String.valueOf(g.getId()),
                AuditDetail.of("team_id", g.getTeamId(), "counts", r.get("counts"), "untested", r.get("untested")));
        return ok(r);
    }

    @PostMapping("/api/admin/teams/{id}/test-mail")
    public ResponseEntity<Map<String, Object>> testTeam(@PathVariable Long id, HttpSession session, HttpServletRequest request) {
        Team t = teams.findById(id)
                .orElseThrow(() -> new NoSuchElementException(Msg.t("Takım bulunamadı.", "Team not found.")));
        if (!SessionScope.isGlobalAdmin(session) && !SessionScope.canManage(session, id)) {
            throw new SecurityException(Msg.t("Bu takımın adresini deneme yetkiniz yok.", "You are not allowed to test this team's address."));
        }
        permissionService.require(session, "teams.update", "edit");
        if (t.getEmail() == null || t.getEmail().isBlank()) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("code", "TEAM_EMAIL_MISSING");
            err.put("error", Msg.t("Takımın e-posta adresi yok — önce takım formunda adres girin.",
                    "The team has no e-mail address — enter one in the team form first."));
            return ResponseEntity.status(409).body(err);
        }
        ResponseEntity<Map<String, Object>> limited = limit(session);
        if (limited != null) return limited;
        Map<String, Object> r = service.test(RecipientTestStamp.KIND_TEAM, t.getId(), t.getName(), t.getName(), t.getEmail(),
                displayName(session));
        auditService.recordAction("TEAM_EMAIL_TEST", session, request, "TEAM", String.valueOf(t.getId()),
                AuditDetail.of("counts", r.get("counts"), "untested", r.get("untested")));
        return ok(r);
    }

    /**
     * Son test damgaları. {@code team} → o takımın grupları + takım adresi; {@code ids} (virgüllü grup kimlikleri, en çok
     * {@value #MAX_STAMP_IDS}) → yalnız o gruplar (liste ekranı tek istekte okur). Okuma kapsamı dışındaki grup / takım SESSİZCE
     * atlanır (varlığı sızmaz).
     */
    @GetMapping("/api/notification-groups/test-stamps")
    public ResponseEntity<Map<String, Object>> stamps(@RequestParam(value = "team", required = false) Long teamId,
                                                      @RequestParam(value = "ids", required = false) String ids,
                                                      HttpSession session) {
        permissionService.require(session, GROUP_PERM, "view");
        List<Long> groupIds = new ArrayList<>();
        if (teamId != null) {
            if (!canReadTeam(session, teamId)) throw new NoSuchElementException(Msg.t("Takım bulunamadı.", "Team not found."));
            for (NotificationGroup g : groups.findByTeamIdInOrderByTeamIdAscNameAsc(List.of(teamId))) groupIds.add(g.getId());
        }
        if (ids != null && !ids.isBlank()) {
            if (ids.length() > MAX_STAMP_IDS * 21) {
                throw new GlobalExceptionHandler.FieldValidationException("ids",
                        Msg.t("En çok " + MAX_STAMP_IDS + " grup sorulabilir.", "At most " + MAX_STAMP_IDS + " groups can be asked."));
            }
            List<Long> asked = new ArrayList<>();
            for (String part : ids.split(",")) {
                String p = part.trim();
                if (p.isEmpty()) continue;
                try { asked.add(Long.parseLong(p)); } catch (NumberFormatException e) {
                    throw new GlobalExceptionHandler.FieldValidationException("ids", Msg.t("Geçersiz grup kimliği.", "Invalid group id."));
                }
                if (asked.size() > MAX_STAMP_IDS) {
                    throw new GlobalExceptionHandler.FieldValidationException("ids",
                            Msg.t("En çok " + MAX_STAMP_IDS + " grup sorulabilir.", "At most " + MAX_STAMP_IDS + " groups can be asked."));
                }
            }
            for (NotificationGroup g : groups.findAllById(asked)) {
                if (g.getTeamId() != null && canReadTeam(session, g.getTeamId()) && !groupIds.contains(g.getId())) groupIds.add(g.getId());
            }
        }
        Map<String, Object> d = new LinkedHashMap<>();
        Map<String, Object> byGroup = new LinkedHashMap<>();
        service.stamps(RecipientTestStamp.KIND_GROUP, groupIds).forEach((k, v) -> byGroup.put(String.valueOf(k), v));
        d.put("groups", byGroup);
        d.put("team", teamId == null ? null : service.stamps(RecipientTestStamp.KIND_TEAM, List.of(teamId)).get(teamId));
        return ok(d);
    }

    // ── Yardımcılar ─────────────────────────────────────────────────────────────────

    /** Grup listesinin okuma kuralı: global görücü, görüş kapsamı ya da takım üyesi. */
    static boolean canReadTeam(HttpSession session, Long teamId) {
        return SessionScope.isGlobalViewer(session) || SessionScope.canView(session, teamId) || SessionScope.isMemberOf(session, teamId);
    }

    /** Grup yazma kuralı — {@code NotificationGroupController.canWriteTeam} ile aynı (global yönetici, yöneten, üye). */
    static boolean canWriteGroupTeam(HttpSession session, Long teamId) {
        if (teamId == null) return false;
        return SessionScope.isGlobalAdmin(session) || SessionScope.canManage(session, teamId) || SessionScope.isMemberOf(session, teamId);
    }

    private ResponseEntity<Map<String, Object>> limit(HttpSession session) {
        try {
            service.consume(String.valueOf(session.getAttribute("username")));
            return null;
        } catch (RecipientTestMailService.LimitedException e) {
            long s = Math.max(1, e.retryAfterSeconds);
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("code", "RATE_LIMITED");
            err.put("error", Msg.t("Dakikada en çok " + RecipientTestMailService.PER_MINUTE + " test postası gönderebilirsiniz — "
                    + s + " sn sonra yeniden deneyin.", "You can send at most " + RecipientTestMailService.PER_MINUTE
                    + " test mails per minute — try again in " + s + " s."));
            err.put("retry_after_seconds", s);
            return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, String.valueOf(s)).body(err);
        }
    }

    private static String displayName(HttpSession session) {
        Object n = session.getAttribute("displayName");
        if (n != null && !n.toString().isBlank()) return n.toString();
        Object u = session.getAttribute("username");
        return u == null ? null : u.toString();
    }

    private static ResponseEntity<Map<String, Object>> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
    }
}
