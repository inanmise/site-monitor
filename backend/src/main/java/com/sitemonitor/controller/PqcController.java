package com.sitemonitor.controller;

import com.sitemonitor.service.InventoryVisibility;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.crypto.PqcDailyService;
import com.sitemonitor.service.crypto.PqcOverviewService;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Kuantum geçişi analiz sayfası (paket D, 2026-12-11): {@code GET /api/pqc/overview?scope=mine|all&fresh=1}.
 *
 * <p>İzin {@code inventory.list/view}; kapsam Tüm Sertifikalar tablosununkiyle BİREBİR ({@code scope=all} yalnız
 * org geneli görünürlük ayarı açık ve izin varken tüm envanter, aksi hâlde oturumun izleme okuma kapsamı) — sayfadaki
 * sayılar tablonun {@code c_pq} süzgeciyle aynı satırları sayar. Salt okuma, denetim kaydı yok.
 */
@RestController
@RequestMapping("/api/pqc")
@RequiredArgsConstructor
public class PqcController {

    private final PqcOverviewService overviewService;
    private final PermissionService permissionService;

    /** İsteğe bağlı: dilim testlerinde bean yoksa {@code scope=all} bugünkü takım kapsamına düşer. */
    @Autowired(required = false)
    private InventoryVisibility inventoryVisibility;

    /** Günlük seri (paket D2) — isteğe bağlı: dilim testlerinde yoksa uç 404 benzeri {@code unsupported} döner. */
    @Autowired(required = false)
    private PqcDailyService dailyService;

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> overview(@RequestParam(defaultValue = "mine") String scope,
                                                        @RequestParam(value = "fresh", required = false) String fresh,
                                                        HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        List<Long> teams = all ? null : SessionScope.monitoringViewTeamIds(session);
        Map<String, Object> data = new java.util.LinkedHashMap<>(
                overviewService.overview(teams, MonitoringOverviewController.isFresh(fresh)));
        data.put("scope", all ? "all" : "mine");
        data.put("visible_to_all", inventoryVisibility != null && inventoryVisibility.enabledFor(session));
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    /**
     * Günlük eğilim (paket D2): {@code GET /api/pqc/series?scope=mine|all&days=90} (7–365). Kapsam {@link #overview} ile
     * AYNI: tüm envanteri gören kurum serisini, kapsamlı kullanıcı görebildiği takımların toplamını alır. Okuma hatası
     * genel hata işleyicisine gider (503) — arayüz asla boş seri çizmez.
     */
    @GetMapping("/series")
    public ResponseEntity<Map<String, Object>> series(@RequestParam(defaultValue = "mine") String scope,
                                                      @RequestParam(defaultValue = "90") int days,
                                                      HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        if (dailyService == null) {
            return ResponseEntity.status(404).body(Map.of("success", false, "code", "NOT_FOUND"));
        }
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        List<Long> teams = all ? null : SessionScope.monitoringViewTeamIds(session);
        Map<String, Object> data = new java.util.LinkedHashMap<>(dailyService.series(teams, days));
        data.put("scope", all ? "all" : "mine");
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }
}
