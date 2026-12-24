package com.sitemonitor.controller;

import com.sitemonitor.model.AdAccountSyncRun;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.adsync.AdAccountSyncService;
import com.sitemonitor.service.adsync.UserLifecycleSettings;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.userlife.PrivilegedAccessService;
import com.sitemonitor.service.userlife.UserImpactService;
import com.sitemonitor.service.userref.UserPublicIds;
import com.sitemonitor.util.Csv;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Kişi yaşam döngüsü uçları (Y2, 2026-12-03):
 * <ul>
 *   <li>{@code GET /api/admin/users/{id}/impact} — ayrılış etki analizi; kapı = kullanıcı YAZMA kapısı (global yönetici
 *       ya da hedefin birincil takımını yöneten, {@code users.crud/edit}, ADMIN / AUDIT hedefi yalnız global yönetici).
 *       Görüş kapsamı dışındaki takımların kalemleri yalnız sayılır ({@code counts.hidden});</li>
 *   <li>{@code GET /api/admin/users/{id}/effective-access} — etkin erişim açıklayıcısı (kimin hangi takıma hangi
 *       düzeyde eriştiği, ayrıcalıklı yetkiler): global görücü (global yönetici / AUDIT, {@code users.list/view}) ya da
 *       {@code /impact} ile AYNI yazma kapısı (hedefin birincil takımını yöneten + {@code users.crud/edit}, ADMIN / AUDIT
 *       hedefi yalnız global). 2026-12-24 güvenlik: eskiden yalnız okuma kapısıydı — USER / TEAM_ADMIN varsayılan
 *       {@code users.list} ile takım arkadaşlarının erişim haritasını okuyabiliyordu;</li>
 *   <li>{@code GET /api/admin/privileged-access} + {@code …/export?format=csv|json} — ayrıcalıklı erişim panosu: YALNIZ
 *       global yönetici ve AUDIT; dışa aktarım denetlenir ({@code PRIVILEGED_ACCESS_EXPORT}), kişi başı 6 / dk.</li>
 * </ul>
 * Kullanıcı kimlikleri {@code UserRef} / {@code *_user_id} anahtarlarıyla döner — global olmayana opak.
 */
@Slf4j
@RestController
@RequestMapping("/api/admin")
public class UserLifecycleController {

    static final int EXPORTS_PER_MINUTE = 6;
    static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ZoneId.of("Europe/Istanbul"));

    private final AppUserRepository userRepo;
    private final PermissionService permissionService;
    private final AuditService auditService;
    private final UserImpactService impactService;
    private final PrivilegedAccessService privilegedService;
    private UserPublicIds userPublicIds;
    private AdAccountSyncService adSync;
    private AppSettingsService settings;

    private final Map<String, long[]> exportWindow = new ConcurrentHashMap<>();

    public UserLifecycleController(AppUserRepository userRepo, PermissionService permissionService, AuditService auditService,
                                   UserImpactService impactService, PrivilegedAccessService privilegedService) {
        this.userRepo = userRepo;
        this.permissionService = permissionService;
        this.auditService = auditService;
        this.impactService = impactService;
        this.privilegedService = privilegedService;
    }

    @Autowired(required = false)
    void setUserPublicIds(UserPublicIds userPublicIds) {
        this.userPublicIds = userPublicIds;
    }

    @Autowired(required = false)
    void setAdSync(AdAccountSyncService adSync) {
        this.adSync = adSync;
    }

    @Autowired(required = false)
    void setSettings(AppSettingsService settings) {
        this.settings = settings;
    }

    private static final Set<String> NON_GLOBAL_ASSIGNABLE = Set.of("USER", "TEAM_ADMIN");

    // ── Ayrılış etki analizi ──────────────────────────────────────────────────────────

    @GetMapping("/users/{id}/impact")
    public ResponseEntity<Map<String, Object>> impact(@PathVariable("id") String idRef, HttpSession session) {
        AppUser target = resolve(idRef, session);
        boolean global = SessionScope.isGlobalAdmin(session);
        if (!global && !SessionScope.isGlobalViewer(session) && !SessionScope.canView(session, target.getTeamId())) {
            // Göremediği kullanıcının varlığı da sızmasın (2026-12-24 prod kapısı): 403 "yetkiniz yok" hesabın var olduğunu
            // söylüyordu — effective-access ile aynı kural, önce 404.
            throw new NoSuchElementException(Msg.t("Kullanıcı bulunamadı.", "User not found."));
        }
        if (!global && !SessionScope.canManage(session, target.getTeamId())) {
            throw new SecurityException(Msg.t("Bu kullanıcının etki analizini görme yetkiniz yok.",
                    "You are not allowed to see this user's impact analysis."));
        }
        permissionService.require(session, "users.crud", "edit");
        if (!global && !NON_GLOBAL_ASSIGNABLE.contains(target.getSystemRole())) {
            throw new SecurityException(Msg.t("Bu bir " + target.getSystemRole() + " hesabı — etki analizini yalnız global "
                            + "yönetici görür.",
                    "This is an " + target.getSystemRole() + " account — only a global administrator sees its impact analysis."));
        }
        UserImpactService.Analysis a = impactService.analyze(List.of(target.getId()));
        UserImpactService.UserImpact ui = a.byUser().get(target.getId());
        if (ui == null) throw new NoSuchElementException(Msg.t("Kullanıcı bulunamadı.", "User not found."));
        boolean seesAll = SessionScope.isGlobalViewer(session);
        Map<String, Object> data = UserImpactService.toWire(ui, a,
                t -> seesAll || SessionScope.canView(session, t), seesAll);
        return ok(data);
    }

    // ── Etkin erişim açıklayıcısı ────────────────────────────────────────────────────

    @GetMapping("/users/{id}/effective-access")
    public ResponseEntity<Map<String, Object>> effectiveAccess(@PathVariable("id") String idRef, HttpSession session) {
        AppUser target = resolve(idRef, session);
        boolean viewer = SessionScope.isGlobalViewer(session);
        if (!viewer && !SessionScope.canView(session, target.getTeamId())) {
            // Göremediği kullanıcının varlığı da sızmasın
            throw new NoSuchElementException(Msg.t("Kullanıcı bulunamadı.", "User not found."));
        }
        if (viewer) {
            permissionService.require(session, "users.list", "view");
        } else {
            // Global olmayan: /impact ile aynı kapı — hedefin takımını YÖNETEN + kullanıcı yazma izni; görmek yetmez.
            if (!SessionScope.canManage(session, target.getTeamId())) {
                throw new SecurityException(Msg.t("Bu kullanıcının etkin erişimini görme yetkiniz yok.",
                        "You are not allowed to see this user's effective access."));
            }
            permissionService.require(session, "users.crud", "edit");
            if (!NON_GLOBAL_ASSIGNABLE.contains(target.getSystemRole())) {
                throw new SecurityException(Msg.t("Bu bir " + target.getSystemRole() + " hesabı — etkin erişimini yalnız "
                                + "global yönetici ya da AUDIT görür.",
                        "This is an " + target.getSystemRole() + " account — only a global administrator or AUDIT sees its "
                                + "effective access."));
            }
        }
        Map<String, Object> data = privilegedService.effectiveAccess(target.getId());
        if (data == null) throw new NoSuchElementException(Msg.t("Kullanıcı bulunamadı.", "User not found."));
        return ok(data);
    }

    // ── Ayrıcalıklı erişim panosu ────────────────────────────────────────────────────

    @GetMapping("/privileged-access")
    public ResponseEntity<Map<String, Object>> privileged(@RequestParam(value = "fresh", required = false) String fresh,
                                                          HttpSession session) {
        requirePanel(session);
        return ok(privilegedService.snapshot("1".equals(fresh) || "true".equalsIgnoreCase(fresh)));
    }

    @GetMapping("/privileged-access/export")
    public ResponseEntity<?> export(@RequestParam(value = "format", required = false) String format,
                                    HttpSession session, HttpServletRequest request) {
        requirePanel(session);
        String fmt = "json".equalsIgnoreCase(format) ? "json" : "csv";
        String who = String.valueOf(session.getAttribute("username"));
        if (!allowExport(who)) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("code", "RATE_LIMITED");
            err.put("error", Msg.t("Dışa aktarma sınırı (dakikada " + EXPORTS_PER_MINUTE + ") aşıldı — biraz sonra yeniden deneyin.",
                    "Export limit (" + EXPORTS_PER_MINUTE + " per minute) reached — try again shortly."));
            err.put("retry_after_seconds", 60);
            return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, "60").body(err);
        }
        Map<String, Object> panel = privilegedService.snapshot(false);
        List<List<String>> rows = PrivilegedAccessService.flatten(panel);
        auditService.recordAction("PRIVILEGED_ACCESS_EXPORT", session, request, "PRIVILEGED_ACCESS", "-",
                AuditDetail.of("format", fmt, "rows", rows.size()));
        if ("json".equals(fmt)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("panel", panel);
            data.put("row_count", rows.size());
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of("success", true, "data", data));
        }
        StringBuilder sb = new StringBuilder("﻿");
        sb.append(Csv.row("bolum", "kullanici_adi", "ad", "rol", "kaynak", "etkin", "son_giris", "hic_girmedi", "ayrinti"));
        for (List<String> r : rows) sb.append(Csv.row(r.toArray()));
        String file = "ayricalikli-erisim-" + FILE_TS.format(Instant.now()) + ".csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    // ── Gece AD hesap eşitlemesi ────────────────────────────────────────────────────

    /** Eşitleme durumu (global yönetici + AUDIT): ayarlar, son turlar, son turda pasife alınanlar, bağlama parolası. */
    @GetMapping("/ad-sync")
    public ResponseEntity<Map<String, Object>> adSyncStatus(HttpSession session) {
        requirePanel(session);
        Map<String, Object> d = new LinkedHashMap<>();
        if (adSync == null) {
            d.put("available", false);
            return ok(d);
        }
        d.put("available", true);
        d.put("enabled", settings == null || settings.getBoolean(UserLifecycleSettings.KEY_ENABLED, true));
        d.put("cron", adSync.liveCron());
        d.put("next_fire", adSync.nextFire());
        d.put("max_pct", settings == null ? UserLifecycleSettings.DEFAULT_MAX_PCT
                : UserLifecycleSettings.clamp(settings.getInt(UserLifecycleSettings.KEY_MAX_PCT, UserLifecycleSettings.DEFAULT_MAX_PCT),
                UserLifecycleSettings.PCT_MIN, UserLifecycleSettings.PCT_MAX, UserLifecycleSettings.DEFAULT_MAX_PCT));
        d.put("max_min", settings == null ? UserLifecycleSettings.DEFAULT_MAX_MIN
                : UserLifecycleSettings.clamp(settings.getInt(UserLifecycleSettings.KEY_MAX_MIN, UserLifecycleSettings.DEFAULT_MAX_MIN),
                UserLifecycleSettings.MIN_MIN, UserLifecycleSettings.MIN_MAX, UserLifecycleSettings.DEFAULT_MAX_MIN));
        d.put("ldap_configured", adSync.ldapConfigured());
        d.put("running", adSync.latestOpen() != null);
        d.put("can_run", SessionScope.isGlobalAdmin(session));
        try {
            List<AdAccountSyncRun> recent = adSync.recent(10);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (AdAccountSyncRun r : recent) rows.add(runRow(r));
            d.put("runs", rows);
            AdAccountSyncRun last = null;
            for (AdAccountSyncRun r : recent) {
                if (AdAccountSyncRun.DONE.equals(r.getStatus()) || AdAccountSyncRun.DRY_RUN.equals(r.getStatus())
                        || AdAccountSyncRun.ABORTED.equals(r.getStatus()) && "THRESHOLD".equals(r.getOutcome())) { last = r; break; }
            }
            if (last != null) {
                Map<String, Object> det = runRow(last);
                List<Map<String, Object>> people = adSync.parseList(AdAccountSyncRun.DONE.equals(last.getStatus())
                        ? last.getDeactivatedJson() : last.getCandidatesJson());
                List<Map<String, Object>> out = new ArrayList<>();
                for (Map<String, Object> p : people) {
                    if (out.size() >= 200) break;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("user_id", p.get("id") instanceof Number n ? n.longValue() : null);
                    m.put("username", p.get("username"));
                    m.put("name", p.get("name"));
                    m.put("reason", p.get("reason"));
                    out.add(m);
                }
                det.put("people", out);
                det.put("people_total", people.size());
                d.put("last", det);
            } else {
                d.put("last", null);
            }
            d.put("runs_error", false);
        } catch (RuntimeException e) {
            d.put("runs", null);
            d.put("last", null);
            d.put("runs_error", true);
        }
        return ok(d);
    }

    /** Elle başlat (YALNIZ global yönetici). Gövde: {@code {dry_run: true|false}}. */
    @PostMapping("/ad-sync/run")
    public ResponseEntity<Map<String, Object>> adSyncRun(@RequestBody(required = false) Map<String, Object> body,
                                                         HttpSession session, HttpServletRequest request) {
        if (!SessionScope.isGlobalAdmin(session)) {
            throw new SecurityException(Msg.t("AD eşitlemesini yalnız global yönetici başlatır.",
                    "Only a global administrator can start the AD sync."));
        }
        if (adSync == null) throw new IllegalStateException(Msg.t("AD eşitlemesi bu sürümde yok.", "AD sync is not available."));
        boolean dry = body != null && Boolean.TRUE.equals(body.get("dry_run"));
        if (!adSync.ldapConfigured()) {
            return conflict("AD_SYNC_NOT_CONFIGURED", Msg.t("LDAP tümleşimi kapalı ya da sunucu / arama tabanı yapılandırılmamış — "
                    + "önce Ayarlar → LDAP'ı tamamlayın.", "The LDAP integration is off or its server / search base is not set — "
                    + "complete Settings → LDAP first."));
        }
        String who = String.valueOf(session.getAttribute("username"));
        if (!adSync.startManual(who, dry)) {
            return conflict("AD_SYNC_RUNNING", Msg.t("Bir AD eşitlemesi şu an çalışıyor — bitince yeniden deneyin.",
                    "An AD sync is running right now — try again when it finishes."));
        }
        auditService.recordAction("USER_AD_SYNC_RUN", session, request, "AD_SYNC", "-", AuditDetail.of("dry_run", dry));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("started", true);
        d.put("dry_run", dry);
        return ResponseEntity.accepted().header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of("success", true, "data", d));
    }

    /**
     * Son eşitlemenin fark raporu (AD ↔ yerel; yalnız ALAN anahtarları). Okuma kapısı = kullanıcı listesi
     * ({@code users.list/view}); global görücü hepsi, öbürü yalnız görüş kapsamındaki takımların kişileri.
     */
    @GetMapping("/ad-sync/drift")
    public ResponseEntity<Map<String, Object>> adSyncDrift(HttpSession session) {
        permissionService.require(session, "users.list", "view");
        Map<String, Object> d = new LinkedHashMap<>();
        AdAccountSyncRun r = adSync == null ? null : adSync.latestWithDrift();
        if (r == null) {
            d.put("available", false);
            d.put("rows", List.of());
            return ok(d);
        }
        boolean seesAll = SessionScope.isGlobalViewer(session);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> p : adSync.parseList(r.getDriftJson())) {
            Long team = p.get("team_id") instanceof Number n ? n.longValue() : null;
            if (!seesAll && (team == null || !SessionScope.canView(session, team))) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", com.sitemonitor.service.userref.UserRef.of(((Number) p.get("id")).longValue()));
            m.put("username", p.get("username"));
            m.put("display_name", p.get("name"));
            m.put("fields", p.get("fields"));
            rows.add(m);
        }
        d.put("available", true);
        d.put("run_id", r.getId());
        d.put("run_at", r.getFinishedAt() == null ? r.getStartedAt() : r.getFinishedAt());
        d.put("rows", rows);
        int stored = adSync.parseList(r.getDriftJson()).size();
        d.put("truncated", r.getDriftCount() != null && r.getDriftCount() > stored);
        return ok(d);
    }

    private static Map<String, Object> runRow(AdAccountSyncRun r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("started_at", r.getStartedAt());
        m.put("finished_at", r.getFinishedAt());
        m.put("status", r.getStatus());
        m.put("outcome", r.getOutcome());
        m.put("trigger", r.getTriggerKind());
        m.put("triggered_by", r.getTriggeredBy());
        m.put("ldap_users", r.getLdapUsers());
        m.put("checked", r.getChecked());
        m.put("disabled", r.getDisabledCount());
        m.put("not_found", r.getNotFoundCount());
        m.put("expired", r.getExpiredCount());
        m.put("deactivated", r.getDeactivatedCount());
        m.put("drift", r.getDriftCount());
        m.put("threshold_pct", r.getThresholdPct());
        m.put("threshold_min", r.getThresholdMin());
        m.put("notify_state", r.getNotifyState());
        m.put("bind_password_expires_at", r.getBindPasswordExpiresAt());
        m.put("error", r.getError());
        return m;
    }

    private static ResponseEntity<Map<String, Object>> conflict(String code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("success", false);
        err.put("code", code);
        err.put("error", message);
        return ResponseEntity.status(409).header(HttpHeaders.CACHE_CONTROL, "no-store").body(err);
    }

    // ── Yardımcılar ─────────────────────────────────────────────────────────────────

    private static void requirePanel(HttpSession session) {
        if (!SessionScope.isGlobalViewer(session)) {
            throw new SecurityException(Msg.t("Ayrıcalıklı erişim panosu yalnız global yönetici ve denetçi (AUDIT) içindir.",
                    "The privileged access panel is for global administrators and auditors (AUDIT) only."));
        }
    }

    private AppUser resolve(String idRef, HttpSession session) {
        Long id = UserPublicIds.resolve(userPublicIds, idRef, session);
        if (id == null) throw new NoSuchElementException(Msg.t("Kullanıcı bulunamadı.", "User not found."));
        return userRepo.findById(id).orElseThrow(() -> new NoSuchElementException(Msg.t("Kullanıcı bulunamadı.", "User not found.")));
    }

    /** Kişi başı kayan dakika (pod belleği, yük sınırı). Haritada ≤ 1000 anahtar. */
    boolean allowExport(String who) {
        long now = System.currentTimeMillis();
        if (exportWindow.size() > 1000) exportWindow.entrySet().removeIf(e -> now - e.getValue()[0] > 60_000L);
        long[] w = exportWindow.compute(who == null ? "-" : who, (k, v) -> {
            if (v == null || now - v[0] > 60_000L) return new long[] {now, 1};
            v[1]++;
            return v;
        });
        return w[1] <= EXPORTS_PER_MINUTE;
    }

    private static ResponseEntity<Map<String, Object>> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
    }
}
