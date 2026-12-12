package com.sitemonitor.controller;

import com.sitemonitor.service.AppVersion;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.InventoryVisibility;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.crypto.ChromeRootStore;
import com.sitemonitor.service.crypto.PqcCbom;
import com.sitemonitor.service.crypto.PqcDailyService;
import com.sitemonitor.service.crypto.PqcOverviewService;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Kuantum geçişi analiz sayfası (paket D, 2026-12-11): {@code GET /api/pqc/overview?scope=mine|all&fresh=1}.
 *
 * <p>İzin {@code inventory.list/view}; kapsam Tüm Sertifikalar tablosununkiyle BİREBİR ({@code scope=all} yalnız
 * org geneli görünürlük ayarı açık ve izin varken tüm envanter, aksi hâlde oturumun izleme okuma kapsamı) — sayfadaki
 * sayılar tablonun {@code c_pq} süzgeciyle aynı satırları sayar. Salt okuma, denetim kaydı yok.
 */
@Slf4j
@RestController
@RequestMapping("/api/pqc")
@RequiredArgsConstructor
public class PqcController {

    private static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");
    /** CBOM dışa aktarımı: kişi başına dakikada (pod belleği — yük sınırı). */
    static final int CBOM_PER_MINUTE = 6;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private final Map<String, Deque<Long>> cbomCalls = new HashMap<>();
    private final Set<String> cbomRunning = ConcurrentHashMap.newKeySet();

    private final PqcOverviewService overviewService;
    private final PermissionService permissionService;

    /** İsteğe bağlı: dilim testlerinde bean yoksa {@code scope=all} bugünkü takım kapsamına düşer. */
    @Autowired(required = false)
    private InventoryVisibility inventoryVisibility;

    /** Günlük seri (paket D2) — isteğe bağlı: dilim testlerinde yoksa uç 404 benzeri {@code unsupported} döner. */
    @Autowired(required = false)
    private PqcDailyService dailyService;

    /** İsteğe bağlı (dilim testleri): CBOM denetim kaydı ve araç sürümü. */
    @Autowired(required = false)
    private AuditService auditService;

    @Autowired(required = false)
    private Environment environment;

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
        // Paket F3: gömülü Chrome Root Store kataloğunun künyesi + tazeliği (bellekten; sayfa bilgi satırı çizer)
        data.put("catalog", ChromeRootStore.catalogStatus(LocalDate.now(ORG_ZONE)));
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

    /**
     * Kriptografi malzeme listesi (paket F3, 2026-12-12): {@code GET /api/pqc/cbom?scope=mine|all} — CycloneDX 1.6 JSON
     * ({@link PqcCbom}). Kapı ve kapsam {@link #overview} ile AYNI; dış istek yok, yalnız sunucunun bildiği alanlar. En çok
     * {@value PqcCbom#MAX_COMPONENTS} bileşen ({@code X-Export-Truncated}). Kişi başına aynı anda tek ({@code EXPORT_BUSY})
     * + dakikada {@value #CBOM_PER_MINUTE} ({@code RATE_LIMITED}); denetim {@code PQC_CBOM_EXPORT} (yalnız sayılar).
     */
    @GetMapping("/cbom")
    public ResponseEntity<?> cbom(@RequestParam(defaultValue = "mine") String scope,
                                  HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "inventory.list", "view");
        String who = exportKey(session);
        if (!cbomRunning.add(who)) {
            return tooMany("EXPORT_BUSY", 5L, Msg.t(
                    "Önceki CBOM dışa aktarımınız hâlâ hazırlanıyor; kişi başına aynı anda tek dışa aktarım yapılabilir. Bitince yeniden deneyin.",
                    "Your previous CBOM export is still being prepared; one export per person can run at a time. Try again when it has finished."));
        }
        try {
            Long retry = reserve(who);
            if (retry != null) {
                return tooMany("RATE_LIMITED", retry, Msg.t(
                        "CBOM dışa aktarım sınırına ulaşıldı: kişi başına dakikada en çok " + CBOM_PER_MINUTE + ". "
                                + retry + " saniye sonra yeniden deneyin.",
                        "CBOM export limit reached: at most " + CBOM_PER_MINUTE + " per person per minute. Try again in "
                                + retry + " seconds."));
            }
            boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
            List<Long> teams = all ? null : SessionScope.monitoringViewTeamIds(session);
            Instant now = Instant.now();
            String version = environment == null ? null : AppVersion.resolve(environment);
            PqcCbom.Result r = PqcCbom.build(overviewService.rows(teams), now, version, all ? "all" : "mine", UUID.randomUUID());
            byte[] body;
            try {
                body = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(r.bom());
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("CBOM yazılamadı", e);
            }
            if (auditService != null) {
                try {
                    auditService.recordAction("PQC_CBOM_EXPORT", session, request, "CERTIFICATE", "cbom",
                            AuditDetail.of("scope", all ? "all" : "mine", "certificates", r.certificates(),
                                    "components", r.components(), "records", r.rowsTotal(), "truncated", r.truncated()));
                } catch (Exception e) {
                    log.debug("PQC_CBOM_EXPORT denetimi yazılamadı: {}", e.toString());
                }
            }
            HttpHeaders h = new HttpHeaders();
            h.setCacheControl("no-store");
            h.setContentType(MediaType.parseMediaType("application/vnd.cyclonedx+json"));
            h.set("X-Export-Truncated", String.valueOf(r.truncated()));
            h.set("X-Export-Max-Rows", String.valueOf(PqcCbom.MAX_COMPONENTS));
            h.set("X-Cbom-Certificates", String.valueOf(r.certificates()));
            h.setContentDisposition(ContentDisposition.attachment()
                    .filename("sitemonitor-cbom-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ORG_ZONE).format(now)
                            + ".cdx.json").build());
            return ResponseEntity.ok().headers(h).body(body);
        } finally {
            cbomRunning.remove(who);
        }
    }

    private static String exportKey(HttpSession session) {
        Object u = session == null ? null : session.getAttribute("username");
        return u != null ? "u:" + u : "s:" + (session == null ? "-" : session.getId());
    }

    /** Dakikalık hak — doluysa kalan saniye, yoksa null (hak düşülür). */
    private Long reserve(String who) {
        long now = System.currentTimeMillis();
        synchronized (cbomCalls) {
            if (cbomCalls.size() > 1000) cbomCalls.clear();
            Deque<Long> q = cbomCalls.computeIfAbsent(who, k -> new ArrayDeque<>());
            while (!q.isEmpty() && now - q.peekFirst() >= 60_000L) q.pollFirst();
            if (q.size() >= CBOM_PER_MINUTE) return Math.max(1L, (60_000L - (now - q.peekFirst()) + 999) / 1000);
            q.addLast(now);
            return null;
        }
    }

    private static ResponseEntity<Map<String, Object>> tooMany(String code, long retry, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("code", code);
        body.put("error", message);
        body.put("retry_after_seconds", retry);
        String rid = org.slf4j.MDC.get("requestId");
        if (rid != null) body.put("request_id", rid);
        return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, String.valueOf(retry)).body(body);
    }
}
