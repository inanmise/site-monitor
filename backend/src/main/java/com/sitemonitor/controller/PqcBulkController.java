package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.crypto.PqcBulkScanService;
import com.sitemonitor.service.crypto.PqcHostList;
import com.sitemonitor.service.crypto.PqcWatchService;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Kuantum geçişi paket B (2026-12-11): toplu tarama + tedarikçi izleme listesi.
 *
 * <p><b>İzinler.</b> Okuma {@code inventory.list/view}. Toplu tarama BAŞLATMA ve tedarikçi listesini DÜZENLEME
 * {@code inventory.crud/edit} ister (üçüncü taraf ana bilgisayarlara trafik — envanter "Bağlantıyı dene"
 * ({@code /certificates/test}) ile aynı izin). Toplu tarama KİŞİSELDİR: yalnız başlatan görür / durdurur (başkasının
 * taraması 404). Tedarikçi listesi TAKIM belgesidir: okuma kişinin kendi görüş kapsamı ({@link SessionScope#canView};
 * global görüntüleyici hepsi), yazma kendi yazma kapsamı ({@link SessionScope#canWriteInventoryOwn}); erişim paylaşımı
 * ve 7/24 operatörlüğü açmaz.
 */
@RestController
@RequestMapping("/api/pqc")
public class PqcBulkController {

    private final PqcBulkScanService bulk;
    private final PqcWatchService watch;
    private final PermissionService permissionService;

    @Autowired(required = false)
    private AuditService auditService;

    public PqcBulkController(PqcBulkScanService bulk, PqcWatchService watch, PermissionService permissionService) {
        this.bulk = bulk;
        this.watch = watch;
        this.permissionService = permissionService;
    }

    // ── Toplu tarama ─────────────────────────────────────────────────────────────────────────────────────────────

    @PostMapping("/bulk-scans")
    public ResponseEntity<Map<String, Object>> start(@RequestBody(required = false) Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "inventory.crud", "edit");
        Long uid = requireUser(session);
        Object rawText = body == null ? null : body.get("text");
        if (rawText != null && !(rawText instanceof String)) {
            throw new FieldValidationException("text", Msg.t("Liste metin olmalı.", "The list must be text."));
        }
        String text = rawText == null ? "" : (String) rawText;
        if (text.length() > PqcHostList.MAX_INPUT_CHARS) {
            throw new FieldValidationException("text", Msg.t("Liste çok uzun (en çok " + PqcHostList.MAX_INPUT_CHARS
                    + " karakter).", "The list is too long (at most " + PqcHostList.MAX_INPUT_CHARS + " characters)."));
        }
        boolean useProxy = body != null && Boolean.TRUE.equals(body.get("use_proxy"));
        // Paket K-A: her A/AAAA adresini ayrıca ölç (isteğe bağlı; vekilden geçen kayıtta yapılmaz)
        boolean nodes = body != null && Boolean.TRUE.equals(body.get("nodes"));
        PqcBulkScanService.StartResult r = nodes ? bulk.start(uid, displayName(session), text, useProxy, true)
                : bulk.start(uid, displayName(session), text, useProxy);
        Map<String, Object> parsed = parsedDto(r.parsed());
        switch (r.outcome()) {
            case NO_HOSTS -> {
                Map<String, Object> b = error("VALIDATION_FAILED", Msg.t("Listede ölçülebilecek ana bilgisayar yok.",
                        "The list has no host that can be measured."));
                b.put("field", "text");
                b.put("fields", Map.of("text", b.get("error")));
                b.put("parsed", parsed);
                return ResponseEntity.badRequest().body(b);
            }
            case RUNNING_EXISTS -> {
                Map<String, Object> b = error("PQC_SCAN_RUNNING", Msg.t("Koşan bir toplu taramanız var; bitmesini bekleyin ya da durdurun.",
                        "You already have a bulk scan running; wait for it or stop it."));
                b.put("running_id", r.runningId());
                return ResponseEntity.status(409).body(b);
            }
            case RATE_LIMITED -> {
                Map<String, Object> b = error("RATE_LIMITED", Msg.t("Saatte en çok " + PqcBulkScanService.PER_HOUR
                        + " toplu tarama başlatabilirsiniz; " + r.retryAfterSeconds() + " sn sonra yeniden deneyin.",
                        "You can start at most " + PqcBulkScanService.PER_HOUR + " bulk scans an hour; try again in "
                                + r.retryAfterSeconds() + " s."));
                b.put("retry_after_seconds", r.retryAfterSeconds());
                return ResponseEntity.status(429).header("Retry-After", String.valueOf(r.retryAfterSeconds())).body(b);
            }
            case BUSY -> {
                Map<String, Object> b = error("PQC_SCAN_BUSY", Msg.t("Sunucu şu an başka toplu taramalar koşuyor; birkaç saniye sonra yeniden deneyin.",
                        "The server is running other bulk scans right now; try again in a few seconds."));
                b.put("retry_after_seconds", 5);
                return ResponseEntity.status(429).header("Retry-After", "5").body(b);
            }
            case CLOSING -> {
                return ResponseEntity.status(503).header("Retry-After", "10").body(error("PQC_SCAN_UNAVAILABLE",
                        Msg.t("Toplu tarama şu an başlatılamıyor (sunucu yeniden başlıyor ya da kapalı); biraz sonra yeniden deneyin.",
                                "A bulk scan cannot be started right now (the server is restarting or the feature is off); try again shortly.")));
            }
            default -> { }
        }
        if (auditService != null) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("hosts", r.parsed().entries().size());
            detail.put("invalid", r.parsed().errors().size());
            detail.put("duplicates", r.parsed().duplicates());
            detail.put("kinds", kindCounts(r.parsed()));
            detail.put("use_proxy", useProxy);
            if (nodes) detail.put("nodes", true);
            auditService.recordAction("PQC_BULK_SCAN_START", session, "PQC_BULK_SCAN",
                    r.scan() == null ? null : String.valueOf(r.scan().get("id")), toJson(detail), null);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("scan", r.scan());
        data.put("parsed", parsed);
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    @GetMapping("/bulk-scans")
    public ResponseEntity<Map<String, Object>> list(HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        Long uid = requireUser(session);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("scans", bulk.list(uid));
        data.put("limits", limits());
        data.put("can_start", permissionService.allows(session, "inventory.crud", "edit"));
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    @GetMapping("/bulk-scans/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable long id, @RequestParam(defaultValue = "0") long after,
                                                   HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        Long uid = requireUser(session);
        Map<String, Object> data = bulk.get(uid, id, after);
        if (data == null) return notFound();
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    @PostMapping("/bulk-scans/{id}/cancel")
    public ResponseEntity<Map<String, Object>> cancel(@PathVariable long id, HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        Long uid = requireUser(session);
        if (bulk.get(uid, id, Long.MAX_VALUE) == null) return notFound();
        boolean requested = bulk.cancel(uid, id);
        return ResponseEntity.ok(Map.of("success", true, "data", Map.of("requested", requested)));
    }

    // ── Tedarikçi listesi ────────────────────────────────────────────────────────────────────────────────────────

    @GetMapping("/watch")
    public ResponseEntity<Map<String, Object>> watchList(@RequestParam(value = "team", required = false) Long team,
                                                         HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        List<Long> teams = SessionScope.isGlobalViewer(session) ? null : readTeams(session);
        if (team != null && !SessionScope.canView(session, team)) team = -1L;
        Map<String, Object> data = new LinkedHashMap<>(watch.list(teams, team, watch.now()));
        boolean canEdit = permissionService.allows(session, "inventory.crud", "edit");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hosts = (List<Map<String, Object>>) data.get("hosts");
        for (Map<String, Object> h : hosts) {
            h.put("can_edit", canEdit && SessionScope.canWriteInventoryOwn(session, (Long) h.get("team_id")));
        }
        data.put("can_edit", canEdit);
        data.put("write_team_ids", !canEdit ? List.of() : SessionScope.isGlobalAdmin(session) ? null : writeTeams(session));
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    @PostMapping("/watch")
    public ResponseEntity<Map<String, Object>> watchAdd(@RequestBody(required = false) Map<String, Object> body,
                                                        HttpSession session) {
        permissionService.require(session, "inventory.crud", "edit");
        Long teamId = longOf(body == null ? null : body.get("team_id"));
        if (teamId == null || teamId <= 0) {
            throw new FieldValidationException("team_id", Msg.t("Bir takım seçin.", "Choose a team."));
        }
        if (!SessionScope.canWriteInventoryOwn(session, teamId)) {
            throw new SecurityException(Msg.t("Bu takımın tedarikçi sunucularına ekleyemezsiniz.",
                    "You cannot add to this team's supplier servers."));
        }
        Object host = body.get("host");
        Object note = body.get("note");
        if (host != null && !(host instanceof String)) throw new FieldValidationException("host", Msg.t("Ana bilgisayar metin olmalı.", "The host must be text."));
        if (note != null && !(note instanceof String)) throw new FieldValidationException("note", Msg.t("Not metin olmalı.", "The note must be text."));
        PqcWatchService.Saved s = watch.add(teamId, (String) host, Boolean.TRUE.equals(body.get("use_proxy")), (String) note,
                displayName(session));
        audit("PQC_WATCH_ADD", session, s.host());
        return ResponseEntity.ok(Map.of("success", true, "data", Map.of("host", s.host())));
    }

    @PutMapping("/watch/{id}")
    public ResponseEntity<Map<String, Object>> watchUpdate(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body,
                                                           HttpSession session) {
        permissionService.require(session, "inventory.crud", "edit");
        Map<String, Object> cur = requireWritable(id, session);
        if (cur == null) return notFound();
        Map<String, Object> b = body == null ? Map.of() : body;
        Object proxy = b.get("use_proxy");
        if (proxy != null && !(proxy instanceof Boolean)) {
            throw new FieldValidationException("use_proxy", Msg.t("Vekil seçimi evet / hayır olmalı.", "The proxy choice must be yes / no."));
        }
        Object note = b.get("note");
        if (note != null && !(note instanceof String)) throw new FieldValidationException("note", Msg.t("Not metin olmalı.", "The note must be text."));
        PqcWatchService.Saved s = watch.update(id, (Boolean) proxy, b.containsKey("note"), (String) note);
        if (s == null) return notFound();
        if (s.changed()) audit("PQC_WATCH_UPDATE", session, s.host());
        return ResponseEntity.ok(Map.of("success", true, "data", Map.of("host", s.host(), "changed", s.changed())));
    }

    @DeleteMapping("/watch/{id}")
    public ResponseEntity<Map<String, Object>> watchDelete(@PathVariable long id, HttpSession session) {
        permissionService.require(session, "inventory.crud", "edit");
        Map<String, Object> cur = requireWritable(id, session);
        if (cur == null) return notFound();
        boolean removed = watch.delete(id);
        if (removed) audit("PQC_WATCH_DELETE", session, cur);
        return ResponseEntity.ok(Map.of("success", true, "data", Map.of("removed", removed)));
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────────────────────────────────────────

    /** Görünmeyen kayıt → null (404, varlık sızmaz); görünür ama yazılamaz → 403. */
    private Map<String, Object> requireWritable(long id, HttpSession session) {
        Map<String, Object> cur = watch.row(id);
        if (cur == null) return null;
        Long team = (Long) cur.get("team_id");
        if (!SessionScope.canView(session, team)) return null;
        if (!SessionScope.canWriteInventoryOwn(session, team)) {
            throw new SecurityException(Msg.t("Bu takımın tedarikçi sunucularını değiştiremezsiniz.",
                    "You cannot change this team's supplier servers."));
        }
        return cur;
    }

    static List<Long> readTeams(HttpSession session) {
        List<Long> v = SessionScope.viewTeamIds(session);
        Set<Long> out = new LinkedHashSet<>();
        if (v != null) out.addAll(v);
        out.remove(null);
        return new ArrayList<>(out);
    }

    static List<Long> writeTeams(HttpSession session) {
        Set<Long> out = new LinkedHashSet<>();
        List<Long> m = SessionScope.manageTeamIds(session);
        if (m != null) out.addAll(m);
        out.addAll(SessionScope.memberTeamIds(session));
        out.remove(null);
        List<Long> res = new ArrayList<>();
        for (Long t : out) if (SessionScope.canView(session, t)) res.add(t);
        return res;
    }

    static Map<String, Object> limits() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("max_hosts", PqcHostList.MAX_HOSTS);
        m.put("max_input_chars", PqcHostList.MAX_INPUT_CHARS);
        m.put("per_hour", PqcBulkScanService.PER_HOUR);
        m.put("deadline_seconds", PqcBulkScanService.DEADLINE_MS / 1000);
        m.put("host_cap_seconds", PqcBulkScanService.HOST_CAP_MS / 1000);
        m.put("keep_days", PqcBulkScanService.KEEP_MS / 86_400_000L);
        m.put("watch_max_per_team", PqcWatchService.MAX_PER_TEAM);
        return m;
    }

    static Map<String, Object> parsedDto(PqcHostList.Parsed p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hosts", p.entries().size());
        m.put("kinds", kindCounts(p));
        m.put("duplicates", p.duplicates());
        m.put("lines_truncated", p.linesTruncated());
        List<Map<String, Object>> errs = new ArrayList<>();
        for (PqcHostList.LineError e : p.errors()) {
            if (errs.size() >= 200) break;
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("line", e.line());
            x.put("text", e.text());
            x.put("code", e.code());
            errs.add(x);
        }
        m.put("errors", errs);
        m.put("error_count", p.errors().size());
        return m;
    }

    /** Paket K-B: türe göre girdi sayıları (tls / ssh / mail; sıfırlar dahil). */
    static Map<String, Integer> kindCounts(PqcHostList.Parsed p) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (String k : PqcHostList.KINDS) m.put(k, 0);
        for (PqcHostList.Entry e : p.entries()) m.merge(e.kind() == null ? PqcHostList.KIND_TLS : e.kind(), 1, Integer::sum);
        return m;
    }

    private void audit(String type, HttpSession session, Map<String, Object> host) {
        if (auditService == null || host == null) return;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("team_id", host.get("team_id"));
        d.put("host", host.get("host"));
        d.put("port", host.get("port"));
        if (host.get("kind") != null) d.put("kind", host.get("kind"));
        auditService.recordAction(type, session, "PQC_WATCH_HOST", String.valueOf(host.get("id")), toJson(d), null);
    }

    private static String toJson(Map<String, Object> m) {
        try {
            return new tools.jackson.databind.ObjectMapper().writeValueAsString(m);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Long requireUser(HttpSession session) {
        Long uid = OnCallRoutineController.userId(session);
        if (uid == null) throw new SecurityException(Msg.t("Oturum bulunamadı.", "No session."));
        return uid;
    }

    private static String displayName(HttpSession session) {
        Object dn = session == null ? null : session.getAttribute("displayName");
        Object un = session == null ? null : session.getAttribute("username");
        return dn instanceof String s && !s.isBlank() ? s : (un == null ? null : String.valueOf(un));
    }

    private static Long longOf(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o instanceof String s && s.matches("\\d{1,18}")) return Long.valueOf(s);
        return null;
    }

    private static Map<String, Object> error(String code, String msg) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("success", false);
        b.put("code", code);
        b.put("error", msg);
        return b;
    }

    private static ResponseEntity<Map<String, Object>> notFound() {
        return ResponseEntity.status(404).body(error("PQC_NOT_FOUND",
                Msg.t("Kayıt bulunamadı ya da görme yetkiniz yok.", "Not found, or you may not see it.")));
    }
}
