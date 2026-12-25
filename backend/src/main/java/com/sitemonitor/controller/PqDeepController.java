package com.sitemonitor.controller;

import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.LatestCheckRepository;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.InventoryVisibility;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.crypto.PqDeepFacts;
import com.sitemonitor.service.crypto.PqDeepMeasureJob;
import com.sitemonitor.service.crypto.PqcReadiness;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * Elle derin PQ ölçümü (2026-12-24, kuantum geçişi paket K-A): sertifika penceresinin SSL sekmesindeki "Grupları ve
 * düğümleri ölç" düğmesi. {@code POST /api/certificates/{domain}/pq-deep[?nodes=false]}.
 *
 * <p>Kapılar TLS profil yeniden taramasıyla aynı ({@link TlsGradeController}): okuma kapsamı (görülemeyen kayıt 404),
 * {@code diagnostics.run/execute} + kaydın takımında işlem yetkisi, yüklenen sertifikada 409 {@code MANUAL_CERT}; önce pod
 * başına {@link #MAX_CONCURRENT} eşzamanlı ölçüm, sonra kullanıcı ve alan adı başına dakikada {@link #MAX_PER_MINUTE}.
 * Sonuç {@code latest_checks}'e hedefli güncellemeyle yazılır (günlük işin damgası da yenilenir). Denetim
 * {@code CERT_PQ_DEEP_MEASURE}. Alarm üretmez, bildirim göndermez.
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class PqDeepController {

    static final int MAX_PER_MINUTE = 3;
    static final long WINDOW_MS = 60_000L;
    static final int MAX_CONCURRENT = 2;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final CertificateInventoryRepository inventoryRepo;
    private final LatestCheckRepository latestCheckRepo;
    private final PqDeepMeasureJob deepJob;
    private final PermissionService permissionService;
    private final AuditService auditService;

    @Autowired(required = false)
    private InventoryVisibility inventoryVisibility;

    private final ConcurrentHashMap<String, Deque<Long>> rate = new ConcurrentHashMap<>();
    private final Semaphore inFlight = new Semaphore(MAX_CONCURRENT);

    @PostMapping("/certificates/{domain}/pq-deep")
    public ResponseEntity<Map<String, Object>> measure(@PathVariable String domain,
                                                       @RequestParam(defaultValue = "true") boolean nodes,
                                                       HttpSession session, HttpServletRequest request) {
        if (!permissionService.allows(session, "diagnostics.run", "execute")) {
            throw new SecurityException(Msg.t("Derin kuantum ölçümü için tanılama izni gerekir (diagnostics.run).",
                    "You need the diagnostics permission (diagnostics.run) to run the deep post-quantum measurement."));
        }
        CertificateInventory inv = readable(session, domain, request);
        if (inv == null) return notFound();
        if (!SessionScope.canExecuteTeam(session, inv.getTeamId())) {
            throw new SecurityException(Msg.t(
                    "Bu alan adının takımında işlem yetkiniz yok; kuantum ölçümünü yalnız görüntüleyebilirsiniz.",
                    "You can view this domain's post-quantum data but can't measure it; it belongs to a team outside your scope."));
        }
        if (inv.isManual()) {
            return ResponseEntity.status(409).body(Map.of("success", false, "code", "MANUAL_CERT", "error", Msg.t(
                    "Bu sertifika dosyadan yüklendi; ağ ucu olmadığı için anahtar değişimi ölçülemez.",
                    "This certificate was uploaded from a file; it has no network endpoint, so its key exchange cannot be measured.")));
        }
        // Önce eşzamanlılık yuvası, sonra pencere: meşgul reddi dakikalık hakkı TÜKETMEZ (tanılama deseni).
        if (!inFlight.tryAcquire()) {
            return tooMany(Msg.t("Şu anda başka kuantum ölçümleri sürüyor; birkaç saniye sonra yeniden deneyin.",
                    "Other post-quantum measurements are running right now; try again in a few seconds."));
        }
        PqDeepMeasureJob.Measured m;
        boolean stored;
        try {
            if (!tryAcquireRate(userKey(session), "d:" + inv.getDomain().toLowerCase(Locale.ROOT))) {
                return tooMany(Msg.t("Çok sık kuantum ölçümü — kullanıcı ve alan adı başına dakikada en fazla "
                                + MAX_PER_MINUTE + ". Lütfen biraz bekleyin.",
                        "Too many post-quantum measurements — at most " + MAX_PER_MINUTE
                                + " per minute per user and per domain. Please wait a moment."));
            }
            LatestCheck lc = latestCheckRepo.findById(inv.getDomain()).orElse(null);
            int port = inv.getPort() != null && inv.getPort() > 0 ? inv.getPort() : 443;
            PqDeepMeasureJob.Target t = new PqDeepMeasureJob.Target(inv.getDomain(), port,
                    Boolean.TRUE.equals(inv.getUseProxy()),
                    lc == null ? null : lc.getVia(), lc == null ? null : lc.getTls13Supported());
            m = deepJob.measure(t, nodes);
            stored = lc != null;
            if (stored) {
                PqcReadiness.Deep before = deepJob.deepOf(inv.getDomain(), Instant.now());
                deepJob.store(inv.getDomain(), m);
                PqcReadiness.Deep after = PqDeepFacts.deep(m.groups().json(),
                        m.nodes() == null ? null : m.nodes().json(), m.measuredAt(), Instant.now());
                if (!before.equals(after)) deepJob.evictLatestList();
            }
        } finally {
            inFlight.release();
        }
        auditService.recordAction("CERT_PQ_DEEP_MEASURE", session, "CERTIFICATE", inv.getDomain(),
                AuditDetail.of("domain", inv.getDomain(), "groups_status", m.groups().status(),
                        "nodes_status", m.nodes() == null ? null : m.nodes().status(),
                        "nodes_total", m.nodes() == null ? null : m.nodes().total(), "stored", stored), null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("domain", inv.getDomain());
        data.put("pq_groups", m.groups().asMap());
        data.put("pq_hrr", m.groups().hrr());
        data.put("pq_nodes", m.nodes() == null ? null : m.nodes().asMap());
        data.put("pq_deep_at", m.measuredAt());
        data.put("stored", stored);
        return ok(data);
    }

    // ── Kapılar ─────────────────────────────────────────────────────────────────────────────────

    /** Okuma kapısı — TLS notu ve sertifika sağlık listesiyle AYNI kural. */
    private CertificateInventory readable(HttpSession session, String domain, HttpServletRequest request) {
        CertificateInventory inv = inventoryRepo.findByDomain(domain).orElse(null);
        if (inv == null) return null;
        if (SessionScope.isNocOperator(session)) return inv;
        if (SessionScope.canViewWithGrants(session, inv.getTeamId())) return inv;
        if (inventoryVisibility != null && inventoryVisibility.readableOrgWide(session, inv)) return inv;
        auditService.recordSecurityEvent("CERT_HEALTH_DENIED", request, session, "CERTIFICATE", domain,
                "Yetkisiz kuantum ölçümü erişimi");
        return null;
    }

    /** Elle ölçüm düğmesi gösterilsin mi (önizleme alanı {@code pq_deep_can_measure}). */
    public static boolean canMeasure(PermissionService permissions, HttpSession session, CertificateInventory inv) {
        return inv != null && !inv.isManual() && permissions != null
                && permissions.allows(session, "diagnostics.run", "execute")
                && SessionScope.canExecuteTeam(session, inv.getTeamId());
    }

    boolean tryAcquireRate(String... keys) {
        long now = System.currentTimeMillis();
        synchronized (rate) {
            if (rate.size() > 1_000) {
                rate.entrySet().removeIf(e -> {
                    Deque<Long> dq = e.getValue();
                    while (!dq.isEmpty() && now - dq.peekFirst() > WINDOW_MS) dq.pollFirst();
                    return dq.isEmpty();
                });
                if (rate.size() > 10_000) rate.clear();
            }
            for (String k : keys) {
                Deque<Long> dq = rate.get(k);
                if (dq == null) continue;
                while (!dq.isEmpty() && now - dq.peekFirst() > WINDOW_MS) dq.pollFirst();
                if (dq.size() >= MAX_PER_MINUTE) return false;
            }
            for (String k : keys) rate.computeIfAbsent(k, x -> new ArrayDeque<>()).addLast(now);
            return true;
        }
    }

    private static String userKey(HttpSession session) {
        Object uid = session != null ? session.getAttribute("userId") : null;
        if (uid != null) return "u:" + uid;
        Object u = session != null ? session.getAttribute("username") : null;
        return u != null ? "n:" + u : "s:" + (session != null ? session.getId() : "anon");
    }

    private static ResponseEntity<Map<String, Object>> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("timestamp", ISO.format(Instant.now()));
        return ResponseEntity.ok(body);
    }

    private static ResponseEntity<Map<String, Object>> notFound() {
        return ResponseEntity.status(404).body(Map.of("success", false, "code", "NOT_FOUND", "error", Msg.t(
                "Sertifika kaydı bulunamadı ya da görüntüleme yetkiniz yok.",
                "The certificate record was not found or you are not allowed to view it.")));
    }

    private static ResponseEntity<Map<String, Object>> tooMany(String msg) {
        return ResponseEntity.status(429).body(Map.of("success", false, "code", "RATE_LIMITED", "error", msg));
    }
}
