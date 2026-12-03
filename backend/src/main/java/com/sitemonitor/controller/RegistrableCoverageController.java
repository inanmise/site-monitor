package com.sitemonitor.controller;

import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.RegistrableCoverageService;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Envanter kayıt alanı kapsaması (2026-12-03, S1 madde 3): {@code GET /api/inventory/registrable-coverage}.
 *
 * <p>Kapı {@code inventory.list/view}; kapsam izleme okuma kuralı — org geneli görüntüleyici ve 7/24 operatörü tümünü,
 * diğerleri görüş takımları + erişim paylaşımlarını görür ({@link SessionScope#canViewMonitoring}). "İzleme oluştur"
 * yalnız {@code monitoring.crud/edit} izni ve takım yazma kapsamı ({@link SessionScope#canOperateTeam}) olan takımlar için
 * önerilir (mevcut oluşturma ucunun kapısıyla aynı). Okuma hatası → 503 {@code DB_UNAVAILABLE} (asla "her şey izleniyor").
 */
@Slf4j
@RestController
@RequestMapping("/api/inventory")
@RequiredArgsConstructor
public class RegistrableCoverageController {

    private final RegistrableCoverageService coverageService;
    private final PermissionService permissionService;

    @GetMapping("/registrable-coverage")
    public ResponseEntity<Map<String, Object>> coverage(@RequestParam(defaultValue = "false") boolean fresh, HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        Predicate<Long> canSee = SessionScope.seesAllMonitoring(session) ? null : t -> SessionScope.canViewMonitoring(session, t);
        boolean canCreate = permissionService.allows(session, "monitoring.crud", "edit");
        Predicate<Long> canCreateIn = canCreate ? t -> t != null && SessionScope.canOperateTeam(session, t) : null;
        // Yalnız erişim paylaşımıyla yazılan takım (S1 inceleme L8): 7/24 / bildirim yönlendirmesi paylaşılmaz
        Predicate<Long> ownWrite = t -> t != null && SessionScope.canOperateTeamOwn(session, t);
        try {
            return ResponseEntity.ok(Map.of("success", true,
                    "data", coverageService.view(canSee, canCreateIn, ownWrite, fresh, Instant.now())));
        } catch (RuntimeException e) {
            log.warn("Kayıt alanı kapsaması okunamadı: {}", e.toString());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("success", false, "code", "DB_UNAVAILABLE",
                    "error", Msg.t("Kayıt alanı kapsaması şu an okunamıyor; veritabanına geçici olarak ulaşılamıyor olabilir. Birkaç saniye sonra yeniden deneyin.",
                            "Registration coverage can’t be read right now; the database may be briefly unreachable. Try again in a few seconds.")));
        }
    }
}
