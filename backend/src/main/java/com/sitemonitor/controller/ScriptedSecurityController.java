package com.sitemonitor.controller;

import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.ScriptedFileReadAudit;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sentetik betik güvenliği — dosya okuma raporu (2026-10-01, onaylı öneri 1).
 *
 * <p>{@code GET /api/admin/scripted/file-read-report}: dosya okuyan mevcut betikler ({@code data}), şablonlar
 * ({@code templates}, 2026-10-31) ve geçerli politika. Global yönetici (kapsamlı müdür değil) + {@code system_health.read}.
 * Salt okunur.
 */
@RestController
@RequestMapping("/api/admin/scripted")
@RequiredArgsConstructor
public class ScriptedSecurityController {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    static final String PERMISSION = "system_health.read";

    private final ScriptedFileReadAudit audit;
    private final PermissionService permissionService;

    @GetMapping("/file-read-report")
    public ResponseEntity<Map<String, Object>> fileReadReport(HttpSession session) {
        // 2026-12-25 (test boşluğu incelemesi): eskiden yalnız kapsamlı müdür reddediliyordu — system_health.read USER
        // varsayılanında olduğu için her USER / TEAM_ADMIN TÜM takımların dosya okuyan izleme ve şablon adlarını + takım
        // kimliklerini okuyabiliyordu. Belgelenen kural (CLAUDE.md, PROD_DEPLOY_CHECKLIST "genel yönetici oturumuyla"):
        // yalnız global yönetici.
        if (!SessionScope.isGlobalAdmin(session)) {
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Dosya okuma raporunu yalnız global yöneticiler görebilir.",
                    "Only global administrators can view the file-read report."));
        }
        permissionService.require(session, PERMISSION, "view");
        List<ScriptedFileReadAudit.Finding> findings = audit.scan();
        List<ScriptedFileReadAudit.Finding> templates = audit.scanTemplates();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("policy", audit.policy());
        body.put("count", findings.size());
        body.put("data", findings.stream().map(ScriptedSecurityController::row).toList());
        // 2026-10-31 (k6 inceleme A1): şablonlar da taranır — aynı kurallar, ayrı dizi (eski istemci yok sayar).
        body.put("template_count", templates.size());
        body.put("templates", templates.stream().map(ScriptedSecurityController::row).toList());
        body.put("timestamp", ISO.format(Instant.now()));
        return ResponseEntity.ok(body);
    }

    private static Map<String, Object> row(ScriptedFileReadAudit.Finding f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", f.id());
        m.put("name", f.name());
        m.put("team_id", f.teamId());
        m.put("active", f.active());
        m.put("hits", f.hits());
        return m;
    }
}
