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
    /**
     * Dakikalık sınır haritasının üst sınırı (anahtar = kişi). Dolunca yalnız süresi geçmiş girdiler atılır; hâlâ doluysa
     * YENİ kişi beklemeden 429 alır — canlı sayaçlar asla sıfırlanmaz (2026-12-24 prod kapısı: eskiden harita bütünüyle
     * temizleniyor, herkesin dakikası birden açılıyordu).
     */
    static final int CBOM_LIMITER_MAX_KEYS = 1000;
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
    /** Takım hazırlık hedefi (paket F2) — isteğe bağlı: yoksa varsayılan hedef. */
    @Autowired(required = false)
    private com.sitemonitor.service.AppSettingsService appSettings;

    /** Simülasyonun okuduğu önbellekli liste (paket F2) — isteğe bağlı: dilim testlerinde yoksa uç 404. */
    @Autowired(required = false)
    private com.sitemonitor.service.CertificateService certificateService;

    /** Seviye değişiklik geçmişi (2026-12-24) — isteğe bağlı: dilim testlerinde yoksa uç 404. */
    @Autowired(required = false)
    private com.sitemonitor.service.crypto.PqcLevelChangeService levelChangeService;

    /**
     * Paket K-D: seri yanıtlarına etkin hedef gün ({@code target_date}; iç hedef yoksa Chrome kural günü) ve iç hedefin
     * kendisi ({@code internal_target_date}, null = ayar yok). Hız kartı gereken çizgiyi bu güne çizer.
     */
    void putTarget(Map<String, Object> data) {
        LocalDate internal = com.sitemonitor.service.crypto.PqcTarget.internal(appSettings);
        data.put("internal_target_date", internal == null ? null : internal.toString());
        data.put("target_date", (internal == null ? com.sitemonitor.service.crypto.PqcOverviewService.DEADLINE : internal).toString());
    }

    /** Takım hedefi (0–100): ayar okunamazsa / aralık dışıysa varsayılan. */
    int teamTarget() {
        if (appSettings == null) return com.sitemonitor.service.crypto.PqcTeamScore.DEFAULT_TARGET;
        try {
            return com.sitemonitor.service.crypto.PqcTeamScore.targetOrDefault(appSettings.getInt(
                    com.sitemonitor.service.crypto.PqcTeamScore.KEY_TARGET, com.sitemonitor.service.crypto.PqcTeamScore.DEFAULT_TARGET));
        } catch (RuntimeException e) {
            return com.sitemonitor.service.crypto.PqcTeamScore.DEFAULT_TARGET;
        }
    }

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
        // Takım hazırlık hedefi (paket F2): canlı ayar, bellekte saklanmaz; hedef tarih kural günü
        data.put("team_target", teamTarget());
        // Paket K-D: iç hedef tarih (ayar; boş = Chrome kural günü) — canlı okunur, bellekte saklanmaz. Takım hedefi,
        // geri sayım, hız ve takım hızı ETKİN hedefi kullanır; sayfa iki tarihi de gösterir.
        LocalDate today = LocalDate.now(ORG_ZONE);
        LocalDate internal = com.sitemonitor.service.crypto.PqcTarget.internal(appSettings);
        LocalDate target = internal == null ? com.sitemonitor.service.crypto.PqcOverviewService.DEADLINE : internal;
        data.put("internal_target_date", internal == null ? null : internal.toString());
        data.put("target_date", target.toString());
        data.put("target_days_left", java.time.temporal.ChronoUnit.DAYS.between(today, target));
        data.put("team_target_date", target.toString());
        data.put("team_pace", teamPace(data.get("by_team"), target));
        // Paket G3: takım sıralamasında 30 gün önceye göre değişim (yalnız bu yanıtın takım satırları — sızıntı yok)
        data.put("team_baseline", teamBaseline(data.get("by_team")));
        maskExceptionPeople(data, session);
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    /**
     * K-D inceleme (bulgu 8): kabul edilmiş riskin sorumlusu (kişi adı, hesap durumu) YALNIZ kaydın takımını kendi
     * kapsamıyla gören oturuma gider ({@link SessionScope#canView}: genel görüntüleyici ya da kendi takım kapsamı).
     * Takım erişim paylaşımıyla ya da 7/24 operatörlüğüyle okunan satırda ad düşer, {@code people_hidden: true} eklenir
     * (istisna listesi {@code PqcExceptionController.hidePeople} ile aynı kural). Özet org geneli önbellekten gelir;
     * önbellekteki haritalar DEĞİŞTİRİLMEZ, yalnız etkilenen satırlar kopyalanır.
     */
    @SuppressWarnings("unchecked")
    static void maskExceptionPeople(Map<String, Object> data, HttpSession session) {
        if (SessionScope.isGlobalViewer(session)) return;
        for (String key : new String[] {"top", "top_by_priority"}) {
            if (data.get(key) instanceof List<?> rows) data.put(key, maskRows(rows, session, true));
        }
        if (data.get("accepted_risk") instanceof Map<?, ?> ar && ar.get("items") instanceof List<?> items) {
            Map<String, Object> copy = new java.util.LinkedHashMap<>((Map<String, Object>) ar);
            copy.put("items", maskRows(items, session, false));
            data.put("accepted_risk", copy);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> maskRows(List<?> rows, HttpSession session, boolean nested) {
        List<Object> out = new java.util.ArrayList<>(rows.size());
        for (Object o : rows) {
            if (!(o instanceof Map<?, ?> row) || SessionScope.canView(session, teamIdOf(row.get("team_id")))) {
                out.add(o);
                continue;
            }
            Map<String, Object> copy = new java.util.LinkedHashMap<>((Map<String, Object>) row);
            if (nested) {
                if (copy.get("exception") instanceof Map<?, ?> exc) {
                    Map<String, Object> e = new java.util.LinkedHashMap<>((Map<String, Object>) exc);
                    e.remove("owner_name");
                    e.put("people_hidden", true);
                    copy.put("exception", e);
                }
            } else {
                copy.put("owner_name", null);
                copy.put("owner_active", null);
                copy.put("owner_assigned", null);
                copy.put("people_hidden", true);
            }
            out.add(copy);
        }
        return out;
    }

    private static Long teamIdOf(Object v) {
        return v instanceof Number n ? Long.valueOf(n.longValue()) : null;
    }

    /**
     * Etkin hedef gün (paket K-D): sertifika penceresinin "Hatırlatma oluştur" düğmesi bitiş gününü buradan hesaplar
     * (iç hedef − 30 gün). Kapı özetle aynı; ayar okunur, sorgu yok, denetim kaydı yok.
     */
    @GetMapping("/target")
    public ResponseEntity<Map<String, Object>> target(HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("deadline", com.sitemonitor.service.crypto.PqcOverviewService.DEADLINE.toString());
        putTarget(data);
        data.put("today", LocalDate.now(ORG_ZONE).toString());
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    /**
     * {@code team_pace} (paket K-D): yalnız bu yanıtın {@code by_team} takımları (sızıntı yok) — anahtar {@code "<id>"},
     * takımsız {@code "none"}; değer {@link com.sitemonitor.service.crypto.PqcTeamPace#of}. Günlük seri okunamazsa
     * {@code status: unavailable} (ekran "bilinmiyor" der, asla yeşil).
     */
    Map<String, Object> teamPace(Object byTeam, LocalDate target) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("min_days", com.sitemonitor.service.crypto.PqcTeamPace.MIN_DAYS);
        out.put("window_days", com.sitemonitor.service.crypto.PqcTeamPace.WINDOW_DAYS);
        if (dailyService == null) {
            out.put("status", "unavailable");
            return out;
        }
        PqcDailyService.TeamHistory history;
        try {
            history = dailyService.teamCriticalHistory();
        } catch (RuntimeException e) {
            log.warn("Kuantum takım hızı okunamadı: {}", e.getClass().getSimpleName());
            out.put("status", "unavailable");
            return out;
        }
        if (history == null) {
            out.put("status", "unavailable");
            return out;
        }
        Map<String, Object> teams = new java.util.LinkedHashMap<>();
        if (byTeam instanceof List<?> rows) {
            for (Object o : rows) {
                if (!(o instanceof Map<?, ?> row)) continue;
                Object id = row.get("team_id");
                long key = id instanceof Number n ? n.longValue() : PqcDailyService.TEAMLESS_KEY;
                Integer live = null;
                Integer unknown = null;
                if (row.get("levels") instanceof Map<?, ?> lv) {
                    live = lv.get(com.sitemonitor.service.crypto.PqcReadiness.CRITICAL) instanceof Number n ? n.intValue() : null;
                    unknown = lv.get(com.sitemonitor.service.crypto.PqcReadiness.UNKNOWN) instanceof Number n ? n.intValue() : null;
                }
                teams.put(id == null ? "none" : String.valueOf(id), com.sitemonitor.service.crypto.PqcTeamPace.of(
                        history.pointsOf(key), live, unknown, history.today(), target));
            }
        }
        out.put("status", "ok");
        out.put("teams", teams);
        return out;
    }

    /**
     * {@code team_baseline}: {@code status} {@code ok} | {@code none} (o tarihte görüntü yok) | {@code unavailable}
     * (okunamadı — ekran "bilinmiyor" der, asla 0). {@code scores} yalnız {@code by_team} içindeki takımlar.
     */
    Map<String, Object> teamBaseline(Object byTeam) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        if (dailyService == null) {
            out.put("status", "unavailable");
            return out;
        }
        Map<String, Object> raw;
        try {
            raw = dailyService.teamScoresAgo();
        } catch (RuntimeException e) {
            log.warn("Kuantum takım karşılaştırması okunamadı: {}", e.getClass().getSimpleName());
            out.put("status", "unavailable");
            return out;
        }
        out.put("status", raw.get("status"));
        out.put("day", raw.get("day"));
        out.put("days_ago", raw.get("days_ago"));
        Map<String, Object> scores = new java.util.LinkedHashMap<>();
        @SuppressWarnings("unchecked") Map<String, Integer> all = raw.get("scores") instanceof Map<?, ?> m
                ? (Map<String, Integer>) m : Map.of();
        if (byTeam instanceof List<?> rows) {
            for (Object o : rows) {
                if (!(o instanceof Map<?, ?> row)) continue;
                Object id = row.get("team_id");
                String key = id == null ? "none" : String.valueOf(id);
                if (all.containsKey(key)) scores.put(key, all.get(key));
            }
        }
        out.put("scores", scores);
        return out;
    }

    /**
     * Günlük eğilim (paket D2): {@code GET /api/pqc/series?scope=mine|all&days=90} (7–365). Kapsam {@link #overview} ile
     * AYNI: tüm envanteri gören kurum serisini, kapsamlı kullanıcı görebildiği takımların toplamını alır. Okuma hatası
     * genel hata işleyicisine gider (503) — arayüz asla boş seri çizmez.
     */
    @GetMapping("/series")
    public ResponseEntity<Map<String, Object>> series(@RequestParam(defaultValue = "mine") String scope,
                                                      @RequestParam(defaultValue = "90") int days,
                                                      @RequestParam(value = "team", required = false) String team,
                                                      HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        if (dailyService == null) {
            return ResponseEntity.status(404).body(Map.of("success", false, "code", "NOT_FOUND"));
        }
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        List<Long> teams = all ? null : SessionScope.monitoringViewTeamIds(session);
        if (team != null && !team.isBlank()) {
            // Takım eğilimi (paket F2): tek takım kovası (SY takımı; "none" = takımsız). Görünmeyen takım → 403,
            // takımsız kova yalnız kurum genelini görene (tüm envanter ya da tüm izleme); bozuk kimlik → 400 alan hatası.
            Long key = teamKey(team);
            if (key == null) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("team",
                        com.sitemonitor.util.Msg.t("Takım kimliği geçersiz.", "The team id is not valid."));
            }
            // Tüm izlemeyi gören (genel yönetici, AUDIT, 7/24 operatörü — teams == null) her takımı ve takımsız kovayı
            // görür; özet sayfası da onlara bu takımları listeler (2026-12-23: kapsam 'mine' iken 403 dönüyordu).
            boolean visible = all || teams == null || (key > 0 && teams.contains(key));
            if (!visible) {
                return ResponseEntity.status(403).body(Map.of("success", false, "code", "FORBIDDEN",
                        "error", com.sitemonitor.util.Msg.t("Bu takımın eğilimini görme yetkiniz yok.",
                                "You are not allowed to see this team's trend.")));
            }
            Map<String, Object> data = new java.util.LinkedHashMap<>(dailyService.series(List.of(key), days));
            data.put("scope", all ? "all" : "mine");
            data.put("team", key == com.sitemonitor.service.crypto.PqcDailyService.TEAMLESS_KEY ? "none" : String.valueOf(key));
            data.put("team_target", teamTarget());
            putTarget(data);
            return ResponseEntity.ok(Map.of("success", true, "data", data));
        }
        Map<String, Object> data = new java.util.LinkedHashMap<>(dailyService.series(teams, days));
        data.put("scope", all ? "all" : "mine");
        data.put("team_target", teamTarget());
        putTarget(data);
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    /**
     * Takım hazırlık puanı eğilimi (2026-12-24, paket H): {@code GET /api/pqc/team-scores?scope=mine|all&days=30|90}.
     * Kapsam {@link #overview} ile AYNI; takımlar özetin {@code by_team} sırasından (en kötü önce) ilk
     * {@value PqcDailyService#TEAM_SCORE_LIMIT} takım — yalnız bu yanıtın takımları (sızıntı yok), adlar özetten.
     * {@code pqc_daily}'den SABİT 3 sorgu. Geçersiz gün → 400 alan hatası; günlük servis yoksa 404; okuma hatası genel
     * hata işleyicisine (503) — arayüz asla boş eğilim çizmez.
     */
    @GetMapping("/team-scores")
    public ResponseEntity<Map<String, Object>> teamScores(@RequestParam(defaultValue = "mine") String scope,
                                                          @RequestParam(defaultValue = "30") String days,
                                                          HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        String dt = days == null ? "" : days.trim();
        Integer d = !dt.isEmpty() && dt.length() <= 3 && dt.chars().allMatch(c -> c >= '0' && c <= '9')
                ? Integer.valueOf(dt) : null;
        if (d == null || !PqcDailyService.TEAM_SCORE_DAYS.contains(d)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("days",
                    com.sitemonitor.util.Msg.t("Gün sayısı 30 ya da 90 olmalı.", "The number of days must be 30 or 90."));
        }
        if (dailyService == null) {
            return ResponseEntity.status(404).body(Map.of("success", false, "code", "NOT_FOUND"));
        }
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        List<Long> teams = all ? null : SessionScope.monitoringViewTeamIds(session);
        Object byTeam = overviewService.overview(teams, false).get("by_team");
        List<Long> keys = new java.util.ArrayList<>();
        Map<Long, Object> names = new java.util.LinkedHashMap<>();
        int total = 0;
        if (byTeam instanceof List<?> rows) {
            for (Object o : rows) {
                if (!(o instanceof Map<?, ?> row)) continue;
                total++;
                if (keys.size() >= PqcDailyService.TEAM_SCORE_LIMIT) continue;
                Long key = row.get("team_id") instanceof Number n ? Long.valueOf(n.longValue()) : PqcDailyService.TEAMLESS_KEY;
                keys.add(key);
                names.put(key, row.get("team_name"));
            }
        }
        Map<String, Object> raw = dailyService.teamScoreSeries(keys, d);
        @SuppressWarnings("unchecked") Map<Long, List<Map<String, Object>>> series = raw.get("series") instanceof Map<?, ?> m
                ? (Map<Long, List<Map<String, Object>>>) m : Map.of();
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Long key : keys) {
            Map<String, Object> t = new java.util.LinkedHashMap<>();
            boolean teamless = key == PqcDailyService.TEAMLESS_KEY;
            t.put("team_id", teamless ? null : key);
            t.put("team_name", names.get(key));
            t.put("points", series.getOrDefault(key, List.of()));
            out.add(t);
        }
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("days", raw.get("days"));
        data.put("today", raw.get("today"));
        data.put("deadline", com.sitemonitor.service.crypto.PqcOverviewService.DEADLINE.toString());
        data.put("team_target", teamTarget());
        putTarget(data);
        data.put("teams", out);
        data.put("teams_total", total);
        data.put("truncated", total > keys.size());
        data.put("collecting_since", raw.get("collecting_since"));
        data.put("scope", all ? "all" : "mine");
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    /**
     * Seviye değişiklik geçmişi (2026-12-24): {@code GET /api/pqc/level-changes?scope=mine|all&domain=&kind=all|regress|
     * improve&days=1–400&page=&size=1–200}. Kapı ve kapsam {@link #overview} ile AYNI ({@code scope=all} yalnız org geneli
     * görünürlük açıkken); kapsamlı kişi yalnız SY ya da UG takımı görebildiği takımlardan olan satırları, takımsız satırı
     * yalnız kurum genelini gören alır — süzgeç SQL'de. En yeni önce, {@code id DESC} eşitlik bozucu. Bildirim sonucu kod
     * olarak döner (SMTP metni yok). Bozuk girdi → 400 alan hatası; salt okuma, denetim kaydı yok.
     */
    @GetMapping("/level-changes")
    public ResponseEntity<Map<String, Object>> levelChanges(@RequestParam(defaultValue = "mine") String scope,
                                                            @RequestParam(value = "domain", required = false) String domain,
                                                            @RequestParam(value = "kind", required = false) String kind,
                                                            @RequestParam(value = "days", required = false) String days,
                                                            @RequestParam(value = "page", required = false) String page,
                                                            @RequestParam(value = "size", required = false) String size,
                                                            HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        String k = kind == null || kind.isBlank() ? "all" : kind.trim().toLowerCase(java.util.Locale.ROOT);
        if (!com.sitemonitor.service.crypto.PqcLevelChangeService.KINDS.contains(k)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("kind",
                    Msg.t("Tür all, regress ya da improve olmalı.", "The kind must be all, regress or improve."));
        }
        int d = boundedInt(days, com.sitemonitor.service.crypto.PqcLevelChangeService.DEFAULT_DAYS, 1,
                com.sitemonitor.service.crypto.PqcLevelChangeService.MAX_DAYS, "days",
                Msg.t("Gün sayısı 1 ile 400 arasında olmalı.", "The number of days must be between 1 and 400."));
        int p = boundedInt(page, 0, 0, com.sitemonitor.service.crypto.PqcLevelChangeService.MAX_PAGE, "page",
                Msg.t("Sayfa numarası geçersiz.", "The page number is not valid."));
        int s = boundedInt(size, com.sitemonitor.service.crypto.PqcLevelChangeService.DEFAULT_SIZE, 1,
                com.sitemonitor.service.crypto.PqcLevelChangeService.MAX_SIZE, "size",
                Msg.t("Sayfa boyutu 1 ile 200 arasında olmalı.", "The page size must be between 1 and 200."));
        String dom = domain == null || domain.isBlank() ? null : domain.trim();
        if (dom != null && dom.length() > com.sitemonitor.service.crypto.PqcLevelChangeService.MAX_DOMAIN_CHARS) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("domain",
                    Msg.t("Alan adı çok uzun.", "The domain is too long."));
        }
        if (levelChangeService == null) {
            return ResponseEntity.status(404).body(Map.of("success", false, "code", "NOT_FOUND"));
        }
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        List<Long> teams = all ? null : SessionScope.monitoringViewTeamIds(session);
        Map<String, Object> data = new java.util.LinkedHashMap<>(levelChangeService.list(
                new com.sitemonitor.service.crypto.PqcLevelChangeService.Query(teams, dom, k, d, p, s), Instant.now()));
        data.put("scope", all ? "all" : "mine");
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    /** Sertifika penceresi özetinde kabul edilen en uzun alan adı (DNS sınırı). */
    static final int CERT_INSIGHT_MAX_DOMAIN = 253;

    /**
     * Sertifika penceresinin kuantum bölümü (2026-12-24, paket K-C): {@code GET /api/pqc/cert-insight?scope=&domain=&port=}
     * — tek kaydın "yenilendi, hâlâ etkilenen" hükmü, veren CA rehberi, sabitleme uyarısı ve ömür hazırlığı. Kapı ve kapsam
     * {@link #overview} ile AYNI (kayıt sayfanın önbellekli listesinden; görülmeyen kayıt 404 {@code PQC_CERT_NOT_FOUND}).
     * Salt okunur, denetim kaydı yok.
     */
    @GetMapping("/cert-insight")
    public ResponseEntity<Map<String, Object>> certInsight(@RequestParam(defaultValue = "mine") String scope,
                                                           @RequestParam(value = "domain", required = false) String domain,
                                                           @RequestParam(value = "port", required = false) String port,
                                                           HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        String dom = domain == null ? "" : domain.trim();
        if (dom.isEmpty()) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("domain",
                    Msg.t("Alan adı gerekli.", "The domain is required."));
        }
        if (dom.length() > CERT_INSIGHT_MAX_DOMAIN) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("domain",
                    Msg.t("Alan adı çok uzun.", "The domain is too long."));
        }
        Integer p = port == null || port.isBlank() ? null : boundedInt(port, 0, 1, 65535, "port",
                Msg.t("Port 1 ile 65535 arasında olmalı.", "The port must be between 1 and 65535."));
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        List<Long> teams = all ? null : SessionScope.monitoringViewTeamIds(session);
        Map<String, Object> found = overviewService.certInsight(teams, dom, p);
        if (found == null) {
            return ResponseEntity.status(404).body(Map.of("success", false, "code", "PQC_CERT_NOT_FOUND",
                    "error", Msg.t("Sertifika bulunamadı ya da görme yetkiniz yok.",
                            "The certificate was not found or you may not see it.")));
        }
        Map<String, Object> data = new java.util.LinkedHashMap<>(found);
        data.put("scope", all ? "all" : "mine");
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    /** Boş → varsayılan; yalnız ASCII rakam ve aralık içi; aksi hâlde 400 alan hatası. */
    static int boundedInt(String raw, int def, int min, int max, String field, String message) {
        if (raw == null || raw.isBlank()) return def;
        String t = raw.trim();
        if (t.length() > 6 || !t.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(field, message);
        }
        int v = Integer.parseInt(t);
        if (v < min || v > max) throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(field, message);
        return v;
    }

    /** "none" → takımsız kova; pozitif tam sayı → o takım; başka her şey null (geçersiz). */
    static Long teamKey(String raw) {
        String t = raw.trim();
        if (t.equalsIgnoreCase("none")) return com.sitemonitor.service.crypto.PqcDailyService.TEAMLESS_KEY;
        if (t.length() > 18 || !t.chars().allMatch(c -> c >= '0' && c <= '9')) return null;
        long v = Long.parseLong(t);
        return v > 0 ? v : null;
    }

    /**
     * "Ne olursa" simülasyonu (paket F2): {@code GET /api/pqc/simulate?scope=mine|all&target=chain|chain_pq} ve TAM BİR
     * seçici — {@code ca=<CA adı>} | {@code team=<id|none>} | {@code domains=a,b,…} (≤ 50). SALT OKUMA: hiçbir şey
     * yazmaz, ağ isteği yapmaz, denetim kaydı yok; sayfanın aynı (önbellekli) listesi ve kapsamı. Bozuk girdi → 400 alan
     * hatası; görünmeyen takım için seçilen kayıt zaten kapsam dışındadır (0 eşleşme).
     */
    @GetMapping("/simulate")
    public ResponseEntity<Map<String, Object>> simulate(@RequestParam(defaultValue = "mine") String scope,
                                                        @RequestParam(defaultValue = "chain") String target,
                                                        @RequestParam(value = "ca", required = false) String ca,
                                                        @RequestParam(value = "team", required = false) String team,
                                                        @RequestParam(value = "domains", required = false) String domains,
                                                        HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        if (certificateService == null) {
            return ResponseEntity.status(404).body(Map.of("success", false, "code", "NOT_FOUND"));
        }
        String tgt = target == null ? "" : target.trim().toLowerCase(java.util.Locale.ROOT);
        if (!com.sitemonitor.service.crypto.PqcSimulation.TARGETS.contains(tgt)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("target",
                    com.sitemonitor.util.Msg.t("Hedef chain ya da chain_pq olmalı.", "The target must be chain or chain_pq."));
        }
        int given = (ca != null && !ca.isBlank() ? 1 : 0) + (team != null && !team.isBlank() ? 1 : 0)
                + (domains != null && !domains.isBlank() ? 1 : 0);
        if (given != 1) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("selector",
                    com.sitemonitor.util.Msg.t("Bir CA, bir takım ya da alan adı listesi seçin (yalnız biri).",
                            "Pick a CA, a team or a list of domains (exactly one)."));
        }
        com.sitemonitor.service.crypto.PqcSimulation.Selector sel;
        if (ca != null && !ca.isBlank()) {
            if (ca.length() > com.sitemonitor.service.crypto.PqcSimulation.MAX_CA_CHARS) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("ca",
                        com.sitemonitor.util.Msg.t("CA adı çok uzun.", "The CA name is too long."));
            }
            sel = new com.sitemonitor.service.crypto.PqcSimulation.Selector(
                    com.sitemonitor.service.crypto.PqcSimulation.SEL_CA, ca.trim(), null, null);
        } else if (team != null && !team.isBlank()) {
            Long key = teamKey(team);
            if (key == null) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("team",
                        com.sitemonitor.util.Msg.t("Takım kimliği geçersiz.", "The team id is not valid."));
            }
            sel = new com.sitemonitor.service.crypto.PqcSimulation.Selector(com.sitemonitor.service.crypto.PqcSimulation.SEL_TEAM,
                    null, key == com.sitemonitor.service.crypto.PqcDailyService.TEAMLESS_KEY ? null : key, null);
        } else {
            if (domains.length() > com.sitemonitor.service.crypto.PqcSimulation.MAX_DOMAINS
                    * (com.sitemonitor.service.crypto.PqcSimulation.MAX_DOMAIN_CHARS + 1)) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("domains",
                        com.sitemonitor.util.Msg.t("Alan adı listesi çok uzun.", "The domain list is too long."));
            }
            java.util.Set<String> set = new java.util.LinkedHashSet<>();
            for (String d : domains.split(",")) {
                String v = d.trim().toLowerCase(java.util.Locale.ROOT);
                if (v.isEmpty()) continue;
                if (v.length() > com.sitemonitor.service.crypto.PqcSimulation.MAX_DOMAIN_CHARS
                        || set.size() >= com.sitemonitor.service.crypto.PqcSimulation.MAX_DOMAINS) {
                    throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("domains",
                            com.sitemonitor.util.Msg.t("En çok 50 alan adı seçilebilir.", "At most 50 domains can be selected."));
                }
                set.add(v);
            }
            if (set.isEmpty()) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("domains",
                        com.sitemonitor.util.Msg.t("En az bir alan adı seçin.", "Pick at least one domain."));
            }
            sel = new com.sitemonitor.service.crypto.PqcSimulation.Selector(
                    com.sitemonitor.service.crypto.PqcSimulation.SEL_DOMAINS, null, null, set);
        }
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        List<Long> teams = all ? null : SessionScope.monitoringViewTeamIds(session);
        Map<String, Object> data = new java.util.LinkedHashMap<>(com.sitemonitor.service.crypto.PqcSimulation.simulate(
                certificateService.getAllLatestForTeams(teams), sel, tgt, java.time.Instant.now()));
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
            CbomRefusal refusal = reserveCbom(who, System.currentTimeMillis());
            if (refusal != null && refusal.busy()) {
                return tooMany("EXPORT_BUSY", refusal.retrySeconds(), Msg.t(
                        "CBOM dışa aktarımı şu an çok yoğun; " + refusal.retrySeconds() + " saniye sonra yeniden deneyin.",
                        "CBOM export is very busy right now; try again in " + refusal.retrySeconds() + " seconds."));
            }
            if (refusal != null) {
                long retry = refusal.retrySeconds();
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

    /** Dakikalık hak reddi: {@code busy} = harita dolu (yeni kişi alınamadı), değilse kişinin dakikası dolu. */
    record CbomRefusal(boolean busy, long retrySeconds) {}

    /**
     * Dakikalık hak — verilirse null (hak düşülür), verilmezse ret. Harita {@link #CBOM_LIMITER_MAX_KEYS} kişiye ulaştığında
     * yeni kişi için önce süresi geçmiş girdiler atılır; hâlâ doluysa yeni kişi reddedilir (busy). Var olan kişilerin
     * sayaçlarına dokunulmaz. Budama en çok harita boyu kadar (sınırlı) tek geçiştir.
     */
    CbomRefusal reserveCbom(String who, long now) {
        synchronized (cbomCalls) {
            Deque<Long> q = cbomCalls.get(who);
            if (q == null) {
                if (cbomCalls.size() >= CBOM_LIMITER_MAX_KEYS) {
                    long soonest = pruneCbom(now);
                    if (cbomCalls.size() >= CBOM_LIMITER_MAX_KEYS) {
                        return new CbomRefusal(true, Math.max(1L, Math.min(60L, (soonest + 999) / 1000)));
                    }
                }
                q = new ArrayDeque<>();
                cbomCalls.put(who, q);
            }
            while (!q.isEmpty() && now - q.peekFirst() >= 60_000L) q.pollFirst();
            if (q.size() >= CBOM_PER_MINUTE) {
                return new CbomRefusal(false, Math.max(1L, (60_000L - (now - q.peekFirst()) + 999) / 1000));
            }
            q.addLast(now);
            return null;
        }
    }

    /**
     * Süresi geçmiş istekleri ve boşalan kişileri atar; kalan kişilerden birinin boşalmasına en az ne kadar kaldığını (ms)
     * döner. Yalnız {@code cbomCalls} kilidi altında çağrılır.
     */
    private long pruneCbom(long now) {
        long soonest = 60_000L;
        java.util.Iterator<Map.Entry<String, Deque<Long>>> it = cbomCalls.entrySet().iterator();
        while (it.hasNext()) {
            Deque<Long> d = it.next().getValue();
            while (!d.isEmpty() && now - d.peekFirst() >= 60_000L) d.pollFirst();
            if (d.isEmpty()) {
                it.remove();
            } else {
                soonest = Math.min(soonest, Math.max(0L, 60_000L - (now - d.peekLast())));
            }
        }
        return soonest;
    }

    /** Test dikişi: dakikalık sınır haritasındaki kişi sayısı. */
    int cbomLimiterKeys() {
        synchronized (cbomCalls) {
            return cbomCalls.size();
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
