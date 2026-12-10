package com.sitemonitor.controller;

import com.sitemonitor.service.AvailabilityWeekService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Kişisel Panom "7 günlük erişilebilirlik" (2026-11-14): {@code GET /api/monitoring/availability-week} — görüş kapsamındaki
 * izlemelerin son 7 günde ölçülen erişilebilirliği ve filo hedefiyle karşılaştırması (tek küçük yanıt; istemci 9 türün kart
 * SLA yanıtını ayrı ayrı çekip toplamaz). Kapı ve kapsam kardeş uçlarla ({@code /sparklines}, {@code /sla}) aynı:
 * {@code monitoring.read/view} + izleme okuma kapsamı ({@link SessionScope#canViewMonitoring}: görüş takımları, erişim
 * paylaşımları, 7/24 operatörü). Okuma hatası → 503 {@code DB_UNAVAILABLE} (asla sıfır / %100).
 */
@RestController
@RequestMapping("/api/monitoring")
@RequiredArgsConstructor
public class AvailabilityWeekController {

    private final AvailabilityWeekService availabilityWeekService;
    private final PermissionService permissionService;

    @GetMapping("/availability-week")
    public ResponseEntity<Map<String, Object>> availabilityWeek(
            @org.springframework.web.bind.annotation.RequestParam(required = false) String team, HttpSession session) {
        permissionService.require(session, "monitoring.read", "view");
        // Panom kutu kapsamı (R3, 2026-12-10): yalnız DARALTIR — takımsız satır ve görünmeyen takım düşer
        java.util.List<Long> scopeTeams = WidgetTeamScope.parse(team);
        try {
            if (scopeTeams == null) {
                return ResponseEntity.ok(Map.of("success", true, "data",
                        availabilityWeekService.build(teamId -> SessionScope.canViewMonitoring(session, teamId))));
            }
            java.util.List<Long> effective = WidgetTeamScope.visible(scopeTeams, id -> SessionScope.canViewMonitoring(session, id));
            Map<String, Object> data = new java.util.LinkedHashMap<>(availabilityWeekService.build(
                    teamId -> teamId != null && effective.contains(teamId)));
            WidgetTeamScope.annotate(data, scopeTeams, effective);
            return ResponseEntity.ok(Map.of("success", true, "data", data));
        } catch (AvailabilityWeekService.UnavailableException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("success", false, "code", "DB_UNAVAILABLE",
                    "error", Msg.t("7 günlük erişilebilirlik şu an okunamıyor; veritabanına geçici olarak ulaşılamıyor olabilir. Birkaç saniye sonra yeniden deneyin.",
                            "The 7-day availability can’t be read right now; the database may be briefly unreachable. Try again in a few seconds.")));
        }
    }
}
