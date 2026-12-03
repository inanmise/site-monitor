package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.TeamGuide;
import com.sitemonitor.repository.TeamGuideRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.TeamGuides;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Takım × izleme ailesi varsayılan çalışma kılavuzu (İ3 §13, 2026-12-03).
 *
 * <p><b>Okuma</b>: {@code monitoring.read/view} + takımın izlemelerini görebilmek ({@link SessionScope#canViewMonitoring}:
 * üye / yönetici / 7/24 / erişim paylaşımı) — kılavuz, o takımın alarm postasının sonuna eklenen operasyonel metindir.
 * <b>Yazma</b>: {@code monitoring.crud/edit} + takımın KENDİ kapsamı ({@link SessionScope#canOperateTeamOwn}: genel yönetici,
 * takımı yöneten, üye) — erişim paylaşımı ve 7/24 operatörlüğü takımın kılavuzunu yazmaz.
 *
 * <p>Boş metin kaydı siler (takım o ailede kılavuzsuz döner — izleme rehberi yoksa bildirim bugünküyle aynı). Eşzamanlı
 * düzenleme {@code version} ile ayrılır: istemcinin okuduğu sürüm artık güncel değilse 409 {@code CONCURRENT_MODIFICATION}.
 */
@RestController
@RequestMapping("/api/teams")
@RequiredArgsConstructor
public class TeamGuideController {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final TeamGuideRepository guideRepo;
    private final TeamRepository teamRepo;
    private final PermissionService permissionService;
    private final AuditService auditService;

    @GetMapping("/{teamId}/guides")
    public ResponseEntity<Map<String, Object>> list(@PathVariable Long teamId, HttpSession session) {
        requireAuth(session);
        permissionService.require(session, "monitoring.read", "view");
        requireTeam(teamId);
        if (!SessionScope.canViewMonitoring(session, teamId)) throw notVisible();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TeamGuide g : guideRepo.findByTeamIdOrderByFamilyAsc(teamId)) {
            if (!TeamGuides.known(g.getFamily())) continue;
            rows.add(dto(g));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("team_id", teamId);
        data.put("families", TeamGuides.FAMILIES);
        data.put("max_chars", TeamGuides.MAX_CHARS);
        data.put("guides", rows);
        data.put("can_edit", canEdit(session, teamId));
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    @PutMapping("/{teamId}/guides/{family}")
    public ResponseEntity<Map<String, Object>> save(@PathVariable Long teamId, @PathVariable String family,
                                                    @RequestBody Map<String, Object> body,
                                                    HttpSession session, HttpServletRequest request) {
        requireAuth(session);
        permissionService.require(session, "monitoring.crud", "edit");
        requireTeam(teamId);
        if (!SessionScope.canViewMonitoring(session, teamId)) throw notVisible();
        if (!SessionScope.canOperateTeamOwn(session, teamId)) {
            throw new SecurityException(Msg.t("Bu takımın çalışma kılavuzunu düzenleme yetkiniz yok — kılavuzu takımın üyeleri "
                            + "ya da yöneticisi yazar",
                    "You don't have permission to edit this team's runbook guides — the team's members or manager write them"));
        }
        String fam = family == null ? "" : family.trim().toLowerCase(java.util.Locale.ROOT);
        if (!TeamGuides.known(fam)) {
            throw new GlobalExceptionHandler.FieldValidationException("family", Msg.t(
                    "Bilinmeyen izleme ailesi: kılavuz yalnız listelenen izleme türleri için yazılabilir",
                    "Unknown monitor family: guides can only be written for the listed monitor types"));
        }
        Object rawGuide = body == null ? null : body.get("guide");
        if (rawGuide != null && !(rawGuide instanceof String)) {
            throw new GlobalExceptionHandler.FieldValidationException("guide", Msg.t(
                    "Kılavuz metin olmalı", "The guide must be text"));
        }
        String text = rawGuide == null ? "" : ((String) rawGuide).replace("\r\n", "\n").replace('\r', '\n');
        if (text.length() > TeamGuides.MAX_CHARS) {
            throw new GlobalExceptionHandler.FieldValidationException("guide", Msg.t(
                    "Kılavuz çok uzun: en çok " + TeamGuides.MAX_CHARS + " karakter olabilir — metni kısaltın",
                    "The guide is too long: at most " + TeamGuides.MAX_CHARS + " characters — shorten the text"));
        }
        Long expected = versionOf(body == null ? null : body.get("version"));
        TeamGuide current = guideRepo.findByTeamIdAndFamily(teamId, fam).orElse(null);
        Long currentVersion = current == null ? null : current.getVersion();
        if (expected != null && !expected.equals(currentVersion == null ? 0L : currentVersion + 1)) {
            return conflict(current);
        }
        boolean blank = text.isBlank();
        try {
            if (blank) {
                if (current == null) return ResponseEntity.ok(Map.of("success", true, "data", emptyDto(fam), "changed", false));
                guideRepo.delete(current);
                auditService.recordAction("TEAM_GUIDE_SAVE", session, request, "TEAM", String.valueOf(teamId),
                        detail(fam, "deleted", 0));
                return ResponseEntity.ok(Map.of("success", true, "data", emptyDto(fam), "changed", true));
            }
            if (current != null && text.equals(current.getGuide())) {
                return ResponseEntity.ok(Map.of("success", true, "data", dto(current), "changed", false));
            }
            TeamGuide g = current != null ? current : new TeamGuide();
            g.setTeamId(teamId);
            g.setFamily(fam);
            g.setGuide(text);
            g.setUpdatedAt(ISO.format(Instant.now()));
            g.setUpdatedBy(actorName(session));
            TeamGuide saved = guideRepo.saveAndFlush(g);
            auditService.recordAction("TEAM_GUIDE_SAVE", session, request, "TEAM", String.valueOf(teamId),
                    detail(fam, current == null ? "created" : "updated", text.length()));
            return ResponseEntity.ok(Map.of("success", true, "data", dto(saved), "changed", true));
        } catch (OptimisticLockingFailureException | DataIntegrityViolationException e) {
            // başka bir kişi aynı anda kaydetti (sürüm ya da (takım, aile) tekilliği) — güncel hâli göster, üzerine yazma
            return conflict(guideRepo.findByTeamIdAndFamily(teamId, fam).orElse(null));
        }
    }

    /** Takımlar sayfası kapısıyla aynı: oturum bu takımda kılavuz yazabilir mi (yalnız etiket — sunucu her yazmada sınar). */
    private boolean canEdit(HttpSession session, Long teamId) {
        try {
            return permissionService.allows(session, "monitoring.crud", "edit") && SessionScope.canOperateTeamOwn(session, teamId);
        } catch (Exception e) {
            return false;
        }
    }

    private ResponseEntity<Map<String, Object>> conflict(TeamGuide current) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("code", "CONCURRENT_MODIFICATION");
        body.put("error", Msg.t("Bu kılavuzu siz açtıktan sonra başka biri değiştirdi — güncel metni yükleyip değişikliğinizi "
                        + "yeniden uygulayın",
                "Someone else changed this guide after you opened it — load the latest text and apply your change again"));
        body.put("current_version", current == null || current.getVersion() == null ? 0L : current.getVersion() + 1);
        if (current != null) {
            body.put("updated_by", current.getUpdatedBy());
            body.put("updated_at", current.getUpdatedAt() == null ? null : current.getUpdatedAt() + "Z");
        }
        return ResponseEntity.status(409).body(body);
    }

    /**
     * İstemciye giden sürüm: kayıt yoksa 0, varsa {@code @Version + 1} (JPA ilk kayıtta 0 verir; 0 "kayıt yok" anlamında
     * kalsın diye bir kaydırılır).
     */
    private static Map<String, Object> dto(TeamGuide g) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("family", g.getFamily());
        m.put("guide", g.getGuide());
        m.put("version", g.getVersion() == null ? 1L : g.getVersion() + 1);
        m.put("updated_at", g.getUpdatedAt() == null ? null : g.getUpdatedAt() + "Z");
        m.put("updated_by", g.getUpdatedBy());
        return m;
    }

    private static Map<String, Object> emptyDto(String family) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("family", family);
        m.put("guide", null);
        m.put("version", 0L);
        m.put("updated_at", null);
        m.put("updated_by", null);
        return m;
    }

    private static Long versionOf(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n && n.doubleValue() == Math.floor(n.doubleValue()) && n.longValue() >= 0) return n.longValue();
        if (raw instanceof String s && s.trim().matches("\\d{1,18}")) return Long.parseLong(s.trim());
        throw new GlobalExceptionHandler.FieldValidationException("version", Msg.t(
                "Sürüm numarası geçersiz — sayfayı yenileyip yeniden deneyin",
                "The version number is invalid — reload the page and try again"));
    }

    private static String detail(String family, String action, int length) {
        return "{\"family\":\"" + family + "\",\"action\":\"" + action + "\",\"length\":" + length + "}";
    }

    private void requireTeam(Long teamId) {
        if (teamId == null || !teamRepo.existsById(teamId)) {
            throw new NoSuchElementException(Msg.t("Takım bulunamadı", "Team not found"));
        }
    }

    private static SecurityException notVisible() {
        return new SecurityException(Msg.t("Bu takımın çalışma kılavuzlarını görme yetkiniz yok",
                "You don't have permission to see this team's runbook guides"));
    }

    private static void requireAuth(HttpSession session) {
        if (session.getAttribute("username") == null) throw new SecurityException("Authentication required");
    }

    private static String actorName(HttpSession session) {
        Object d = session.getAttribute("displayName");
        if (d != null && !d.toString().isBlank()) return clip(d.toString().trim());
        Object u = session.getAttribute("username");
        return u == null ? "anonymous" : clip(u.toString());
    }

    private static String clip(String s) {
        return s.length() <= 200 ? s : s.substring(0, 200);
    }
}
