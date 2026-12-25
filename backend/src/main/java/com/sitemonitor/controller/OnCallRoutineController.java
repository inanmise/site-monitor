package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.IncidentRecord;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditDiff;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineCalendar.Period;
import com.sitemonitor.service.oncallroutine.OnCallRoutineCodes;
import com.sitemonitor.service.oncallroutine.OnCallRoutineErrors;
import com.sitemonitor.service.oncallroutine.OnCallRoutineEvidence;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Row;
import com.sitemonitor.service.oncallroutine.OnCallRoutineQuality;
import com.sitemonitor.service.oncallroutine.OnCallRoutineSampleTemplate;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Actor;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Completion;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Perms;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Responsible;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TodaySummary;
import com.sitemonitor.service.oncallroutine.OnCallRoutineSettings;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineSignals;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStatsService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.DayRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ImageMeta;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate;
import com.sitemonitor.service.oncallroutine.OnCallRoutineVisibility;
import com.sitemonitor.service.oncallroutine.OnCallRoutineWire;
import com.sitemonitor.service.techerror.TechErrorImageValidator;
import com.sitemonitor.service.userref.UserPublicIds;
import com.sitemonitor.util.ErrorTexts;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.LongSupplier;

/**
 * Nöbet rutinleri uçları (2026-11-26, {@code /api/oncall-routines}). Kapsam kuralları bu sınıfın statik yardımcılarında —
 * TEK kaynak (§3.2): okuma = görüş + yönetim + üyelik takımları (kurum geneli görüntüleyici hepsi; paylaşım ve 7/24
 * operatörlüğü ASLA açmaz), çalışma / şablon = takımın üyesi, yöneticisi ya da global admin + matris izni + modül açık.
 * Görülemeyen ya da bilinmeyen takım 404 {@code TEAM_NOT_FOUND}; görülüp yazılamayan 403. Modül takım için kapalıysa (kurum
 * geneli görüntüleyici dışında) 403 {@code ROUTINE_MODULE_HIDDEN}; yazma her oturumda modülün açık olmasını ister.
 */
@Slf4j
@RestController
@RequestMapping("/api/oncall-routines")
public class OnCallRoutineController {

    static final String R_READ = OnCallRoutineCodes.PERM_READ;
    static final String R_WORK = "oncall_routines.work";
    static final String R_MANAGE = "oncall_routines.manage";

    static final int UPLOADS_PER_MINUTE = 30;
    static final int EXPORTS_PER_MINUTE = 6;
    static final long WINDOW_MS = 60_000L;
    static final int ITEM_NOTE_MAX = 1000;
    static final int DAY_NOTE_MAX = 4000;
    /** Devralma notu sınırı = kolon ({@code note} VARCHAR(200)) — 200 üstü 400 {@code note} (sessiz kesme yok, inceleme #6). */
    static final int ASSIGN_NOTE_MAX = 200;
    static final int MAX_BULK_ITEMS = 200;
    static final int OVERVIEW_SCAN = 1000;
    /** Genel bakışta en çok gösterilen takım (ada göre ilkleri; fazlası {@code truncated: true}). */
    static final int OVERVIEW_MAX = 200;
    static final int MAX_EVENTS = 200;
    static final int MAX_PROBLEM_PAGE = 100;
    /** Görüntülenebilen gün aralığı (bugünden geri / ileri) — sınırsız tarih hesabı yapılmaz. */
    static final int VIEW_BACK_DAYS = 3 * 366;
    static final int VIEW_AHEAD_DAYS = 366;
    static final int CALENDAR_AHEAD_DAYS = 31;

    private final OnCallRoutineService svc;
    private final OnCallRoutineStatsService stats;
    private final PermissionService permissionService;
    private final AuditService auditService;

    @Autowired(required = false)
    private UserPublicIds userPublicIds;
    @Autowired(required = false)
    private OnCallRoutineSignals signals;
    @Autowired(required = false)
    private AppSettingsService appSettings;
    @Autowired(required = false)
    private SystemMaintenanceService maintenance;
    /** Sorun ↔ izleme / alarm bağı (2026-12-11, paket B) — yoksa bağ uçları 503. */
    @Autowired(required = false)
    private com.sitemonitor.service.oncallroutine.OnCallRoutineProblemLinks problemLinks;
    /** Görevden "Şimdi kontrol et" (N-B) — izlemenin kendi tetik ucu + kanıt okuması; yoksa uç 500 (dilim testleri). */
    @Autowired(required = false)
    private OnCallRoutineMonitorChecks monitorChecks;
    /** 7/24 operatörü tüm alarmları okur (Alarm Geçmişi kuralı). */
    @Autowired(required = false)
    private com.sitemonitor.service.noc.NocCallLogService nocCallLog;
    /** "Kişiye bildir" (2026-12-02): gelen kutusu sayısı, çözüldü bildirimi — yoksa (dilim testleri) atlanır. */
    @Autowired(required = false)
    private OnCallRoutineShareService shares;

    /** Kişi başı yük sınırlarının saati (testlerde sabitlenir). */
    LongSupplier clock = System::currentTimeMillis;
    final SlidingLimiter uploads = new SlidingLimiter(UPLOADS_PER_MINUTE, WINDOW_MS);
    final SlidingLimiter exports = new SlidingLimiter(EXPORTS_PER_MINUTE, WINDOW_MS);
    final Set<String> exportsRunning = ConcurrentHashMap.newKeySet();

    public OnCallRoutineController(OnCallRoutineService svc, OnCallRoutineStatsService stats,
                                   PermissionService permissionService, AuditService auditService) {
        this.svc = svc;
        this.stats = stats;
        this.permissionService = permissionService;
        this.auditService = auditService;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Kapsam kuralları (§3.2) — tek kaynak
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Okunabilir takımlar; {@code null} = hepsi (kurum geneli görüntüleyici). Paylaşım ve 7/24 EKLENMEZ. */
    public static Set<Long> readableTeams(HttpSession session) {
        if (SessionScope.isGlobalViewer(session)) return null;
        return OnCallRoutineVisibility.ownTeamIds(session);
    }

    static boolean inScope(HttpSession session, Long teamId) {
        if (teamId == null) return false;
        Set<Long> r = readableTeams(session);
        return r == null || r.contains(teamId);
    }

    /** Takımın kendi kapsamı: global admin, takımı yöneten ya da takımın üyesi. */
    static boolean ownTeam(HttpSession session, Long teamId) {
        return SessionScope.isGlobalAdmin(session) || SessionScope.canManage(session, teamId)
                || SessionScope.isMemberOf(session, teamId);
    }

    public static boolean canRead(HttpSession session, PermissionService ps, Long teamId) {
        return inScope(session, teamId) && ps.allows(session, R_READ, "view")
                && (SessionScope.isGlobalViewer(session) || OnCallRoutineVisibility.visible(teamId));
    }

    public static boolean canWork(HttpSession session, PermissionService ps, Long teamId) {
        return canRead(session, ps, teamId) && OnCallRoutineVisibility.visible(teamId)
                && ps.allows(session, R_WORK, "edit") && ownTeam(session, teamId);
    }

    public static boolean canEditTemplate(HttpSession session, PermissionService ps, Long teamId) {
        return canRead(session, ps, teamId) && OnCallRoutineVisibility.visible(teamId)
                && ps.allows(session, R_MANAGE, "edit") && ownTeam(session, teamId);
    }

    /**
     * Rutini silmek / geri getirmek / sıfırdan başlamak (2026-12-02): takım yöneticisi ya da global admin + matris izni
     * {@code oncall_routines.manage/edit} + modül açık. Takım üyeleri (şablonu düzenleyebilenler dahil) SİLEMEZ; paylaşım ve
     * 7/24 operatörlüğü hiçbir şey açmaz ({@link SessionScope#canManage} bunları saymaz).
     */
    public static boolean canDeleteRoutine(HttpSession session, PermissionService ps, Long teamId) {
        return canRead(session, ps, teamId) && OnCallRoutineVisibility.visible(teamId)
                && ps.allows(session, R_MANAGE, "edit") && SessionScope.canManage(session, teamId);
    }

    /** Başkasını sorumlu yapmak: yönetici ya da takımın ETKİN nöbet çizelgesi yok. */
    public static boolean canAssignOther(HttpSession session, Perms p, TeamCtx c) {
        return p.canWork() && (SessionScope.canManage(session, c.teamId()) || !c.scheduleEnabled());
    }

    /** Kendini sorumlu yapmak: takımın üyesi. */
    public static boolean canSelfAssign(HttpSession session, Perms p, Long teamId) {
        return p.canWork() && SessionScope.isMemberOf(session, teamId);
    }

    /** Oturumun takımdaki yetkileri. */
    Perms perms(HttpSession session, TeamCtx c) {
        Long t = c.teamId();
        boolean visible = OnCallRoutineVisibility.visible(t);
        boolean own = ownTeam(session, t);
        boolean work = visible && own && permissionService.allows(session, R_READ, "view")
                && permissionService.allows(session, R_WORK, "edit");
        boolean edit = visible && own && permissionService.allows(session, R_READ, "view")
                && permissionService.allows(session, R_MANAGE, "edit");
        // Silinmiş rutin (2026-12-02): okunur, kimse işaretleyemez / şablonu değiştiremez (geri getirme ayrı kapı)
        if (c.deleted()) {
            work = false;
            edit = false;
        }
        boolean incidentView = permissionService.allows(session, "incidents.view", "view");
        BiPredicate<Long, Long> incidentReadable = (team, by) -> incidentView
                && IncidentController.canReadIncident(session, team, by);
        return new Perms(work, edit, SessionScope.canManage(session, t), SessionScope.isMemberOf(session, t),
                userId(session), incidentReadable, linkViewer(session));
    }

    /**
     * Sorun bağı görünürlüğü (2026-12-11, paket B): izleme = {@code monitoring.read/view} + izlemenin etkin takımı ya da
     * envanter UG takımı {@code canViewMonitoring}; alarm = {@code alerts.read/view} + (global görüntüleyici / 7/24 operatörü
     * ya da sahip takımlardan biri görüş + paylaşım kapsamında) — Alarm Geçmişi okuma kuralı.
     */
    com.sitemonitor.service.oncallroutine.OnCallRoutineProblemLinks.Viewer linkViewer(HttpSession session) {
        boolean monRead = permissionService.allows(session, "monitoring.read", "view");
        // Sertifika (SSL) bağı envanter kaydıdır: envanter listesinin izni (inceleme B8)
        boolean invRead = permissionService.allows(session, "inventory.list", "view");
        boolean alertRead = permissionService.allows(session, "alerts.read", "view");
        boolean seesAllAlerts = SessionScope.isGlobalViewer(session) || (nocCallLog != null && nocCallLog.seesAllAlerts(session));
        List<Long> alertScope = SessionScope.viewTeamIdsWithGrants(session);
        List<Long> monScope = SessionScope.seesAllMonitoring(session) ? null : SessionScope.monitoringViewTeamIds(session);
        return new com.sitemonitor.service.oncallroutine.OnCallRoutineProblemLinks.Viewer() {
            private boolean permitted(com.sitemonitor.service.noc.NocType type) {
                return type == com.sitemonitor.service.noc.NocType.SSL ? invRead : monRead;
            }

            @Override
            public boolean monitor(Long teamId, Long ugTeamId) {
                if (!monRead) return false;
                return scoped(teamId, ugTeamId);
            }

            @Override
            public boolean monitor(com.sitemonitor.service.noc.NocType type, Long teamId, Long ugTeamId) {
                return permitted(type) && scoped(teamId, ugTeamId);
            }

            private boolean scoped(Long teamId, Long ugTeamId) {
                return SessionScope.canViewMonitoring(session, teamId)
                        || (ugTeamId != null && SessionScope.canViewMonitoring(session, ugTeamId));
            }

            @Override
            public java.util.Collection<Long> monitorScope(com.sitemonitor.service.noc.NocType type) {
                return permitted(type) ? monScope : List.of();
            }

            @Override
            public java.util.Collection<Long> alertScope() {
                if (!alertRead) return List.of();
                return seesAllAlerts ? null : alertScope;
            }

            @Override
            public boolean canReadKind(String kind, com.sitemonitor.service.noc.NocType type) {
                return OnCallRoutineCodes.LINK_ALERT.equals(kind) ? alertRead : type != null && permitted(type);
            }

            @Override
            public boolean alert(Set<Long> owners) {
                if (!alertRead) return false;
                if (seesAllAlerts) return true;
                return com.sitemonitor.service.AlertOwnership.ownedByAny(owners, alertScope);
            }

            /*
             * Görevden "Şimdi kontrol et" (2026-12-25, N-B): izlemenin KENDİ elle tetik ucunun kapısı — sertifika = envanter
             * okuma + /check'in görüş-ya-da-EXECUTE-paylaşımı kuralı; nabız (tetik ucu yok, durum okunur) = monitoring.trigger
             * + çalıştırma kapsamı; sentetik kendi izni (monitoring.scripted), diğerleri monitoring.trigger + canExecuteTeam.
             */
            @Override
            public boolean canTrigger(com.sitemonitor.service.noc.NocType type, Long teamId, Long ugTeamId) {
                if (type == null) return false;
                if (type == com.sitemonitor.service.noc.NocType.SSL) {
                    if (!invRead) return false;
                    if (SessionScope.canView(session, teamId)) return true;
                    if (ugTeamId != null && SessionScope.canView(session, ugTeamId)) return true;
                    List<Long> exec = SessionScope.grantExecuteTeamIds(session);
                    return (teamId != null && exec.contains(teamId)) || (ugTeamId != null && exec.contains(ugTeamId));
                }
                String family = type.name().toLowerCase(Locale.ROOT);
                String perm = type == com.sitemonitor.service.noc.NocType.HEARTBEAT ? "monitoring.trigger"
                        : com.sitemonitor.service.AlertLiveContextService.triggerPermission(family);
                return monRead && permissionService.allows(session, perm, "execute")
                        && SessionScope.canExecuteTeam(session, teamId);
            }

            @Override
            public boolean allows(String resource, String action) {
                return permissionService.allows(session, resource, action);
            }
        };
    }

    /** Okuma kapısı: izin → kapsam (404) → modül (403) → bağlam. */
    TeamCtx readable(Long teamId, HttpSession session) {
        permissionService.require(session, R_READ, "view");
        if (!inScope(session, teamId)) throw OnCallRoutineErrors.teamNotFound();
        if (!SessionScope.isGlobalViewer(session) && !OnCallRoutineVisibility.visible(teamId)) {
            throw OnCallRoutineErrors.moduleHidden();
        }
        return svc.ctx(teamId);
    }

    static void requireWork(TeamCtx c, Perms p) {
        if (!OnCallRoutineVisibility.visible(c.teamId())) throw OnCallRoutineErrors.moduleHidden();
        if (c.deleted()) throw OnCallRoutineErrors.routineDeleted();
        if (!p.canWork()) {
            throw OnCallRoutineErrors.forbidden(
                    "Bu takımın nöbet rutininde işlem yapma yetkiniz yok (yalnız görüntüleme). Takımın üyesi ya da yöneticisi olmanız gerekir.",
                    "You can't act on this team's on-call routine (view only). You need to be a member or a manager of the team.");
        }
    }

    static void requireEdit(TeamCtx c, Perms p) {
        if (!OnCallRoutineVisibility.visible(c.teamId())) throw OnCallRoutineErrors.moduleHidden();
        if (c.deleted()) throw OnCallRoutineErrors.routineDeleted();
        if (!p.canEditTemplate()) {
            throw OnCallRoutineErrors.forbidden(
                    "Bu takımın rutin şablonunu ve ayarlarını değiştirme yetkiniz yok. Takımın üyesi ya da yöneticisi olmanız gerekir.",
                    "You can't change this team's routine template and settings. You need to be a member or a manager of the team.");
        }
    }

    static void requireConfigured(TeamCtx c) {
        if (!c.configured()) throw OnCallRoutineErrors.notConfigured();
    }

    /** Silme / geri getirme kapısı: modül açık, sonra yetki (403). */
    static void requireDelete(HttpSession session, PermissionService ps, TeamCtx c) {
        if (!OnCallRoutineVisibility.visible(c.teamId())) throw OnCallRoutineErrors.moduleHidden();
        if (!canDeleteRoutine(session, ps, c.teamId())) {
            throw OnCallRoutineErrors.forbidden(
                    "Bu takımın nöbet rutinini silme ya da geri getirme yetkiniz yok. Yalnız takım yöneticisi ya da genel yönetici yapabilir.",
                    "You can't delete or restore this team's on-call routine. Only a team manager or a global administrator can.");
        }
    }

    /** Silinme durumunun tel biçimi (silinmemiş → null) — {@code can_restore} silme kapısıdır. */
    Map<String, Object> deletedWire(HttpSession session, TeamCtx c) {
        return OnCallRoutineService.deletedWire(c.row(), c.deleted() && canDeleteRoutine(session, permissionService, c.teamId()));
    }

    record ProblemCtx(ProblemRow pr, TeamCtx c, Perms p) { }

    /** Sorun kapısı: görülemeyen takımın sorunu da {@code PROBLEM_NOT_FOUND} (varlık sızmaz). */
    ProblemCtx problemCtx(Long id, HttpSession session, boolean write) {
        permissionService.require(session, R_READ, "view");
        ProblemRow pr = svc.problemOrThrow(id);
        if (!inScope(session, pr.teamId())) throw OnCallRoutineErrors.problemNotFound();
        if (!SessionScope.isGlobalViewer(session) && !OnCallRoutineVisibility.visible(pr.teamId())) {
            throw OnCallRoutineErrors.moduleHidden();
        }
        TeamCtx c = svc.ctx(pr.teamId());
        Perms p = perms(session, c);
        if (write) {
            requireWork(c, p);
            requireConfigured(c);
        }
        return new ProblemCtx(pr, c, p);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Okuma uçları (§4.1)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> overview(HttpSession session) {
        permissionService.require(session, R_READ, "view");
        boolean global = SessionScope.isGlobalViewer(session);
        Set<Long> ids = new LinkedHashSet<>();
        boolean scanCut = false;
        if (global) {
            // Yalnız kimlikler (inceleme 2026-12-24): şablon JSON'u kimlik için okunmaz; kesilme bayrağı için bir fazla istenir
            List<Long> scanned = svc.store().configuredTeamIds(OVERVIEW_SCAN + 1);
            scanCut = scanned.size() > OVERVIEW_SCAN;
            ids.addAll(scanCut ? scanned.subList(0, OVERVIEW_SCAN) : scanned);
            ids.addAll(SessionScope.memberTeamIds(session));
        } else {
            for (Long t : OnCallRoutineVisibility.ownTeamIds(session)) {
                if (OnCallRoutineVisibility.visible(t)) ids.add(t);
            }
        }
        ids.remove(null);
        // Ada göre sıralayıp keser, sonra yalnız gösterilecek takımların şablonunu okur (genel görüntüleyicide ≤ 1000 aday)
        OnCallRoutineService.CtxPage page = svc.ctxsByName(ids, OVERVIEW_MAX);
        List<TeamCtx> ctxs = page.ctxs();
        boolean truncated = page.truncated() || scanCut;
        Map<Long, TodaySummary> today = svc.todaySummaries(ctxs);
        Long me = userId(session);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TeamCtx c : ctxs) {
            Perms p = perms(session, c);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("team_id", c.teamId());
            m.put("team_name", c.teamName());
            m.put("member", p.isMember());
            m.put("can_work", p.canWork());
            m.put("can_edit_template", p.canEditTemplate());
            m.put("can_manage", p.canManage());
            m.put("configured", c.configured());
            m.put("enabled", c.enabled());
            m.put("tasks_active", c.row() == null ? 0 : c.row().tasksActive());
            m.put("module_visible", OnCallRoutineVisibility.visible(c.teamId()));
            m.put("deleted", deletedWire(session, c));
            TodaySummary s = today.get(c.teamId());
            if (s == null) {
                m.put("today", null);
                m.put("responsible", null);
            } else {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("date", s.date().toString());
                t.put("workday", s.workday());
                t.put("non_workday_reason", c.nonWorkdayReason(s.date()));
                t.put("holiday_name", c.holidayName(s.date()));
                t.put("status", s.status());
                t.put("required", s.progress().required());
                t.put("resolved", s.progress().resolved());
                t.put("overdue", s.progress().overdue());
                t.put("problems_open", s.problemsOpen());
                m.put("today", t);
                Responsible r = s.responsible();
                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("user_id", r.userId());
                rm.put("name", r.name());
                rm.put("is_me", r.userId() != null && r.userId().equals(me));
                rm.put("active", r.userId() != null && r.active());
                rm.put("source", r.source());
                m.put("responsible", rm);
            }
            rows.add(m);
        }
        Long primary = SessionScope.primaryTeamId(session);
        Long def = null;
        for (Map<String, Object> r : rows) if (r.get("team_id").equals(primary)) def = primary;
        if (def == null) {
            for (Map<String, Object> r : rows) {
                if (Boolean.TRUE.equals(r.get("member"))) {
                    def = (Long) r.get("team_id");
                    break;
                }
            }
        }
        if (def == null && !rows.isEmpty()) def = (Long) rows.get(0).get("team_id");
        OnCallRoutineVisibility vis = OnCallRoutineVisibility.current();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("module_visible", vis == null || vis.sessionSees(session));
        data.put("default_team_id", def);
        data.put("teams", rows);
        data.put("truncated", truncated);
        return ok(data);
    }

    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> me(HttpSession session) {
        permissionService.require(session, R_READ, "view");
        Set<Long> ids = new LinkedHashSet<>(SessionScope.memberTeamIds(session));
        List<Long> manage = SessionScope.manageTeamIds(session);
        if (manage != null) ids.addAll(manage);
        ids.remove(null);
        ids.removeIf(t -> !OnCallRoutineVisibility.visible(t));
        // Uygun (kurulu + etkin + silinmemiş) kimlikler önce, ada göre ilk 20 — şablon yalnız onlar için ayrıştırılır.
        List<TeamCtx> ctxs = svc.liveCtxsByName(ids, 20);
        Map<Long, TodaySummary> sums = svc.todaySummaries(ctxs);
        Long me = userId(session);
        LocalTime nowLocal = LocalDateTime.ofInstant(svc.now(), OnCallRoutineCodes.TZ).toLocalTime();
        int count = 0;
        int assignedTotal = 0;
        boolean critical = false;
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TeamCtx c : ctxs) {
            TodaySummary s = sums.get(c.teamId());
            if (s == null) continue;
            boolean mine = s.responsible().userId() != null && s.responsible().userId().equals(me);
            int pending = s.progress().pending();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("team_id", c.teamId());
            m.put("team_name", c.teamName());
            m.put("date", s.date().toString());
            m.put("workday", s.workday());
            m.put("non_workday_reason", c.nonWorkdayReason(s.date()));
            m.put("holiday_name", c.holidayName(s.date()));
            m.put("status", s.status());
            m.put("required", s.progress().required());
            m.put("resolved", s.progress().resolved());
            m.put("pending", pending);
            m.put("overdue", s.progress().overdue());
            m.put("problems_open", s.problemsOpen());
            m.put("responsible_me", mine);
            m.put("responsible_name", s.responsible().name());
            // N-C: bana atanmış bekleyen görevler (sorumlu olmasam da)
            int assigned = s.assignedTo(me);
            m.put("assigned_to_me", assigned);
            assignedTotal += assigned;
            m.put("next_reminder", svc.nextReminder(c, s));
            m.put("handover_pending_ack", s.handoverPendingAck());
            rows.add(m);
            boolean open = OnCallRoutineCodes.DAY_OPEN.equals(s.status()) || OnCallRoutineCodes.DAY_NONE.equals(s.status());
            if (mine && s.workday() && open && pending > 0) {
                count += pending;
                List<String> times = c.settings().reminders().times();
                boolean afterFirst = !times.isEmpty() && !nowLocal.isBefore(LocalTime.parse(times.get(0)));
                if (s.progress().overdue() > 0 || afterFirst) critical = true;
            }
        }
        Map<String, Object> badge = new LinkedHashMap<>();
        badge.put("count", count);
        badge.put("level", count == 0 ? "none" : critical ? "critical" : "warning");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("generated_at", svc.now().toString());
        data.put("badge", badge);
        data.put("teams", rows);
        data.put("assigned_total", assignedTotal);
        // "Kişiye bildir" (2026-12-02): bana iletilen, görülmemiş bildirimler (okunamazsa null — bilinmiyor, 0 değil)
        Map<String, Object> inbox = new LinkedHashMap<>();
        Integer unseen = null;
        if (shares != null && me != null) {
            try {
                unseen = shares.countUnseen(me);
            } catch (RuntimeException e) {
                log.debug("Gelen kutusu sayısı okunamadı: {}", e.toString());
            }
        }
        inbox.put("unseen", unseen);
        data.put("inbox", inbox);
        return ok(data);
    }

    @GetMapping("/teams/{teamId}/day")
    public ResponseEntity<Map<String, Object>> day(@PathVariable Long teamId,
                                                   @RequestParam(value = "date", required = false) String date,
                                                   HttpSession session) {
        TeamCtx c = readable(teamId, session);
        LocalDate d = viewDate(date, "date");
        Map<String, Object> data = svc.day(c, perms(session, c), d);
        data.put("deleted", deletedWire(session, c));
        return ok(data);
    }

    @GetMapping("/teams/{teamId}/week")
    public ResponseEntity<Map<String, Object>> week(@PathVariable Long teamId,
                                                    @RequestParam(value = "week", required = false) String week,
                                                    HttpSession session) {
        TeamCtx c = readable(teamId, session);
        LocalDate d = viewDate(week, "week");
        LocalDate monday = d.with(DayOfWeek.MONDAY);
        Map<String, Object> data = svc.week(c, perms(session, c), monday);
        data.put("deleted", deletedWire(session, c));
        return ok(data);
    }

    @GetMapping("/teams/{teamId}/template")
    public ResponseEntity<Map<String, Object>> template(@PathVariable Long teamId, HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        Map<String, Object> data = svc.templateView(c, p.canEditTemplate(), (r, a) -> permissionService.allows(session, r, a));
        data.put("contact_people", svc.contactPeople(c.template()));
        // N-B: her zaman yazılır (boş = bağ yok) — anahtarın varlığı istemciye "bu sürüm izleme bağını bilir" der
        Map<String, Object> monitorRefs = svc.monitorRefsWire(c, p);
        data.put("monitor_refs", monitorRefs != null ? monitorRefs : new LinkedHashMap<>());
        data.put("deleted", deletedWire(session, c));
        data.put("can_delete", canDeleteRoutine(session, permissionService, c.teamId()));
        return ok(data);
    }

    @GetMapping("/teams/{teamId}/template/versions")
    public ResponseEntity<Map<String, Object>> versions(@PathVariable Long teamId, HttpSession session) {
        TeamCtx c = readable(teamId, session);
        return okList(svc.versions(c.teamId()));
    }

    @GetMapping("/teams/{teamId}/template/versions/{version}")
    public ResponseEntity<Map<String, Object>> version(@PathVariable Long teamId, @PathVariable int version,
                                                       HttpSession session) {
        TeamCtx c = readable(teamId, session);
        return ok(svc.version(c.teamId(), version));
    }

    @GetMapping("/sample-template")
    public ResponseEntity<Map<String, Object>> sampleTemplate(@RequestParam(value = "lang", required = false) String lang,
                                                              HttpSession session) {
        permissionService.require(session, R_READ, "view");
        String l = "en".equals(lang) ? "en" : "tr";
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("template", OnCallRoutineTemplate.toWire(OnCallRoutineSampleTemplate.build(l)));
        return ok(data);
    }

    @GetMapping("/teams/{teamId}/people")
    public ResponseEntity<Map<String, Object>> people(@PathVariable Long teamId, HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        return okList(svc.people(c.teamId(), p.me()));
    }

    @GetMapping("/teams/{teamId}/signals")
    public ResponseEntity<Map<String, Object>> signals(@PathVariable Long teamId,
                                                       @RequestParam(value = "fresh", required = false) String fresh,
                                                       HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Set<String> wanted = new LinkedHashSet<>();
        for (OnCallRoutineTemplate.Section s : c.template().sections()) {
            for (OnCallRoutineTemplate.Task t : s.tasks()) if (t.active()) wanted.addAll(t.allSignalKeys());
        }
        wanted.retainAll(OnCallRoutineSignals.KEYS);
        boolean isFresh = "1".equals(fresh) || "true".equalsIgnoreCase(fresh);
        if (signals == null) {
            Map<String, Object> sig = new LinkedHashMap<>();
            for (String k : OnCallRoutineSignals.KEYS) {
                if (!wanted.contains(k)) continue;
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("value", null);
                v.put("tone", "neutral");
                v.put("partial", false);
                v.put("hidden", false);
                v.put("error", "unavailable");
                v.put("link", null);
                sig.put(k, v);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("team_id", c.teamId());
            data.put("generated_at", svc.now().toString());
            data.put("signals", sig);
            return ok(data);
        }
        return ok(signals.compute(c.teamId(), wanted, (r, a) -> permissionService.allows(session, r, a),
                SessionScope.isGlobalViewer(session), isFresh, svc.today()));
    }

    @GetMapping("/teams/{teamId}/problems")
    public ResponseEntity<Map<String, Object>> problems(@PathVariable Long teamId,
                                                        @RequestParam(value = "status", required = false) String status,
                                                        @RequestParam(value = "page", required = false) Integer page,
                                                        @RequestParam(value = "size", required = false) Integer size,
                                                        HttpSession session) {
        TeamCtx c = readable(teamId, session);
        String st = status == null || status.isBlank() ? "open" : status;
        if (!List.of("open", "resolved", "all").contains(st)) {
            throw OnCallRoutineErrors.field("status", "Durum open, resolved ya da all olmalı.",
                    "The status must be open, resolved or all.");
        }
        int pg = page == null ? 0 : page;
        int sz = size == null ? 25 : size;
        if (pg < 0 || pg > 10_000) throw OnCallRoutineErrors.field("page", "Sayfa 0 ile 10000 arasında olmalı.",
                "The page must be between 0 and 10000.");
        if (sz < 1 || sz > MAX_PROBLEM_PAGE) {
            throw OnCallRoutineErrors.field("size", "Sayfa boyu 1 ile " + MAX_PROBLEM_PAGE + " arasında olmalı.",
                    "The page size must be between 1 and " + MAX_PROBLEM_PAGE + ".");
        }
        return ok(svc.problemList(c, perms(session, c), st, pg, sz));
    }

    @GetMapping("/teams/{teamId}/events")
    public ResponseEntity<Map<String, Object>> events(@PathVariable Long teamId,
                                                      @RequestParam(value = "date", required = false) String date,
                                                      @RequestParam(value = "before", required = false) Long before,
                                                      @RequestParam(value = "limit", required = false) Integer limit,
                                                      HttpSession session) {
        TeamCtx c = readable(teamId, session);
        String day = date == null || date.isBlank() ? null : OnCallRoutineService.parseDate(date, "date").toString();
        int lim = limit == null ? 100 : Math.max(1, Math.min(MAX_EVENTS, limit));
        return ok(svc.events(c.teamId(), day, before, lim));
    }

    /**
     * "Sorunlar ve notlar" paneli (2026-12-10): seçili gün ya da son 7 gün. Okuma kapısı gün sayfasınınki (silinmiş rutinde
     * de okunur); aralık ≤ {@link OnCallRoutineService#NOTES_MAX_DAYS} gün, bitiş bugünden sonra olamaz → 400 alan hatası.
     */
    @GetMapping("/teams/{teamId}/notes")
    public ResponseEntity<Map<String, Object>> notes(@PathVariable Long teamId,
                                                     @RequestParam(value = "from", required = false) String from,
                                                     @RequestParam(value = "to", required = false) String to,
                                                     HttpSession session) {
        TeamCtx c = readable(teamId, session);
        LocalDate today = svc.today();
        LocalDate t = to == null || to.isBlank() ? today : OnCallRoutineService.parseDate(to, "to");
        LocalDate f = from == null || from.isBlank() ? t : OnCallRoutineService.parseDate(from, "from");
        if (t.isAfter(today)) {
            throw OnCallRoutineErrors.field("to", "Bitiş tarihi bugünden sonra olamaz.", "The end date can't be after today.");
        }
        if (f.isAfter(t)) {
            throw OnCallRoutineErrors.field("from", "Başlangıç tarihi bitişten sonra olamaz.",
                    "The start date can't be after the end date.");
        }
        if (ChronoUnit.DAYS.between(f, t) + 1 > OnCallRoutineService.NOTES_MAX_DAYS) {
            throw OnCallRoutineErrors.field("from", "Aralık en çok " + OnCallRoutineService.NOTES_MAX_DAYS + " gün olabilir.",
                    "The range can be at most " + OnCallRoutineService.NOTES_MAX_DAYS + " days.");
        }
        if (f.isBefore(today.minusDays(VIEW_BACK_DAYS))) {
            throw OnCallRoutineErrors.field("from", "Tarih en çok 3 yıl geriye gidebilir.", "The date can go back at most 3 years.");
        }
        return ok(svc.notes(c, f, t));
    }

    @GetMapping("/teams/{teamId}/calendar")
    public ResponseEntity<Map<String, Object>> calendar(@PathVariable Long teamId,
                                                        @RequestParam(value = "from", required = false) String from,
                                                        @RequestParam(value = "to", required = false) String to,
                                                        HttpSession session) {
        TeamCtx c = readable(teamId, session);
        LocalDate today = svc.today();
        LocalDate[] r = range(from, to, today.minusDays(364), today, today.plusDays(CALENDAR_AHEAD_DAYS));
        return ok(svc.calendar(c, r[0], r[1]));
    }

    @GetMapping("/teams/{teamId}/stats")
    public ResponseEntity<Map<String, Object>> stats(@PathVariable Long teamId,
                                                     @RequestParam(value = "from", required = false) String from,
                                                     @RequestParam(value = "to", required = false) String to,
                                                     HttpSession session) {
        TeamCtx c = readable(teamId, session);
        LocalDate today = svc.today();
        LocalDate[] r = range(from, to, today.minusDays(29), today, today);
        return ok(stats.stats(c, r[0], r[1]));
    }

    @GetMapping("/teams/{teamId}/export")
    public ResponseEntity<Map<String, Object>> export(@PathVariable Long teamId,
                                                      @RequestParam(value = "from", required = false) String from,
                                                      @RequestParam(value = "to", required = false) String to,
                                                      HttpSession session, HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        LocalDate today = svc.today();
        LocalDate[] r = range(from, to, today.minusDays(29), today, today);
        String key = userKey(session);
        // Yük sınırı kapsam ve doğrulamadan SONRA (reddedilen istek hak yemez)
        if (!exportsRunning.add(key)) {
            return tooMany("EXPORT_BUSY", Msg.t(
                    "Bir dışa aktarımınız zaten hazırlanıyor. Bitmesini bekleyip yeniden deneyin.",
                    "One of your exports is already being prepared. Wait for it to finish and try again."), 5);
        }
        try {
            long now = clock.getAsLong();
            Long retry = exports.reserve(key, now);
            if (retry != null) {
                return tooMany("RATE_LIMITED", Msg.t(
                        "Dışa aktarım sınırına ulaşıldı: kişi başına dakikada en çok " + EXPORTS_PER_MINUTE + " dışa aktarım. "
                                + retry + " saniye sonra yeniden deneyin.",
                        "Export limit reached: at most " + EXPORTS_PER_MINUTE + " exports per person per minute. Try again in "
                                + retry + " seconds."), retry);
            }
            Map<String, Object> data;
            try {
                data = stats.export(c, perms(session, c), r[0], r[1]);
            } catch (FieldValidationException e) {
                exports.refund(key, now);
                throw e;
            }
            auditService.recordAction(OnCallRoutineCodes.AUDIT_EXPORT, session, request, "TEAM", String.valueOf(c.teamId()),
                    AuditDetail.of("team_id", c.teamId(), "from", r[0].toString(), "to", r[1].toString(),
                            "days", sizeOf(data.get("days")), "items", sizeOf(data.get("items")),
                            "problems", sizeOf(data.get("problems"))));
            return ok(data);
        } finally {
            exportsRunning.remove(key);
        }
    }

    @GetMapping("/problems/{id}/images/{imageId}")
    public ResponseEntity<byte[]> image(@PathVariable Long id, @PathVariable Long imageId,
                                        @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch,
                                        HttpSession session) {
        ProblemCtx pc;
        try {
            pc = problemCtx(id, session, false);
        } catch (CodedNotFoundException e) {
            throw OnCallRoutineErrors.imageNotFound();
        }
        ImageMeta meta = svc.imageMeta(imageId);
        if (meta == null || !id.equals(meta.problemId())) throw OnCallRoutineErrors.imageNotFound();
        String etag = imageEtag("or-img", meta.id(), meta.sizeBytes(), meta.createdAt());
        if (etagMatches(ifNoneMatch, etag)) {
            return ResponseEntity.status(304)
                    .header(HttpHeaders.ETAG, etag)
                    .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                    .header("X-Content-Type-Options", "nosniff")
                    .build();
        }
        byte[] bytes = svc.imageBytes(imageId);
        if (bytes == null) throw OnCallRoutineErrors.imageNotFound();
        String name = meta.fileName() == null || meta.fileName().isBlank() ? "gorsel-" + meta.id() : meta.fileName();
        return ResponseEntity.ok()
                .contentType(servedType(meta.contentType()))
                .header(HttpHeaders.ETAG, etag)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline()
                        .filename(name, StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(bytes);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yazma uçları (§4.2)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @PutMapping("/teams/{teamId}/template")
    public ResponseEntity<Map<String, Object>> saveTemplate(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                            HttpSession session, HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireEdit(c, p);
        // 512 KB: bildirilen gövde uzunluğu (biliniyorsa) — servis kanonik JSON'u da ölçer
        if (request != null) OnCallRoutineTemplate.checkSize(request.getContentLengthLong());
        Integer version = intField(body.get("version"), "version", true);
        if (!body.containsKey("template")) {
            throw OnCallRoutineErrors.field("template", "Şablon gönderilmedi.", "The template is missing.");
        }
        String source = body.get("source") instanceof String s ? s : null;
        // Z2 (2026-12-02): görevlerin "ilgili kişiler"i telde opak kimlik — iç kimliğe çevrilir; çözülemeyen sessizce düşer
        Object template = resolveTemplateContacts(body.get("template"),
                raw -> UserPublicIds.resolve(userPublicIds, raw, session));
        // N-B: yeni / değişen izleme bağları kaydedenin görebildiği, takımın izlemeleri arasında olmalı
        OnCallRoutineService.SaveResult res = svc.saveTemplate(c.teamId(), version, template, source,
                actor(session), p.links());
        if (res.changed() && res.audit() != null) {
            auditService.recordAction(OnCallRoutineCodes.AUDIT_TEMPLATE_SAVE, session, request, "TEAM",
                    String.valueOf(c.teamId()), AuditDetail.ofMap(res.audit()));
        }
        // N-B: kayıttan sonra bağlı izlemelerin adı / durumu (taze şablondan; okunamazsa satırlar "unavailable")
        if (res.changed() && res.data() != null) {
            Map<String, Object> refs = svc.monitorRefsWire(svc.ctx(c.teamId()), p);
            res.data().put("monitor_refs", refs != null ? refs : new LinkedHashMap<>());
        }
        return ok(res.data());
    }

    /** Rutini yumuşak siler (2026-12-02). Zaten silinmiş → {@code changed: false}, denetim yok. */
    @PostMapping("/teams/{teamId}/delete")
    public ResponseEntity<Map<String, Object>> deleteRoutine(@PathVariable Long teamId, HttpSession session,
                                                             HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        requireDelete(session, permissionService, c);
        OnCallRoutineService.DeleteResult res = svc.deleteRoutine(c.teamId(), actor(session));
        if (res.changed()) {
            Map<String, Object> det = new LinkedHashMap<>(res.audit());
            det.put("team_id", c.teamId());
            det.put("team_name", c.teamName());
            auditService.recordAction(OnCallRoutineCodes.AUDIT_DELETE, session, request, "TEAM", String.valueOf(c.teamId()),
                    AuditDetail.ofMap(det));
        }
        return ok(res.data());
    }

    /** Silinmiş rutini geri getirir. Silinmemiş → {@code changed: false}, denetim yok. */
    @PostMapping("/teams/{teamId}/restore")
    public ResponseEntity<Map<String, Object>> restoreRoutine(@PathVariable Long teamId, HttpSession session,
                                                              HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        requireDelete(session, permissionService, c);
        OnCallRoutineService.DeleteResult res = svc.restoreRoutine(c.teamId(), actor(session));
        if (res.changed()) {
            Map<String, Object> det = new LinkedHashMap<>(res.audit());
            det.put("team_id", c.teamId());
            det.put("team_name", c.teamName());
            auditService.recordAction(OnCallRoutineCodes.AUDIT_RESTORE, session, request, "TEAM", String.valueOf(c.teamId()),
                    AuditDetail.ofMap(det));
        }
        return ok(res.data());
    }

    /** Silinmiş rutinde sıfırdan başlar: boş şablon yeni sürüm olur. Silinmemiş → 409 ROUTINE_NOT_DELETED. */
    @PostMapping("/teams/{teamId}/start-fresh")
    public ResponseEntity<Map<String, Object>> startFresh(@PathVariable Long teamId, HttpSession session,
                                                          HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        requireDelete(session, permissionService, c);
        OnCallRoutineService.DeleteResult res = svc.startFresh(c.teamId(), actor(session));
        Map<String, Object> det = new LinkedHashMap<>(res.audit());
        det.put("team_id", c.teamId());
        det.put("team_name", c.teamName());
        auditService.recordAction(OnCallRoutineCodes.AUDIT_START_FRESH, session, request, "TEAM", String.valueOf(c.teamId()),
                AuditDetail.ofMap(det));
        return ok(res.data());
    }

    /**
     * Silinmiş rutini KALICI siler (2026-12-12): şablon, sürümler, ayarlar, günler, görevler, sorunlar + görseller, olaylar,
     * devirler, devralmalar, bildirimler, "kişiye bildir" satırları, aylık rapor ayarı / kayıtları — hepsi; takım kalır.
     * Gövde {@code {confirm_name}} = takımın adı (Türkçe katlamayla eşit; değilse 400 alan {@code confirm_name}). Yetki
     * silmeyle aynı ({@link #canDeleteRoutine}); silinmemiş → 409 ROUTINE_NOT_DELETED. Tek denetim kaydı (satır sayıları).
     */
    @PostMapping("/teams/{teamId}/purge")
    public ResponseEntity<Map<String, Object>> purgeRoutine(@PathVariable Long teamId,
                                                            @RequestBody(required = false) Map<String, Object> body,
                                                            HttpSession session, HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        requireDelete(session, permissionService, c);
        Object confirm = body == null ? null : body.get("confirm_name");
        OnCallRoutineService.PurgeResult res = svc.purgeRoutine(c.teamId(), c.teamName(), confirm, actor(session));
        Map<String, Object> det = new LinkedHashMap<>(res.audit());
        det.put("team_id", c.teamId());
        det.put("team_name", c.teamName());
        auditService.recordAction(OnCallRoutineCodes.AUDIT_PURGE, session, request, "TEAM", String.valueOf(c.teamId()),
                AuditDetail.ofMap(det));
        return ok(res.data());
    }

    @PutMapping("/teams/{teamId}/settings")
    public ResponseEntity<Map<String, Object>> saveSettings(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                            HttpSession session, HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireEdit(c, p);
        Integer version = intField(body.get("version"), "version", true);
        if (!(body.get("settings") instanceof Map<?, ?> patch)) {
            throw OnCallRoutineErrors.field("settings", "Ayarlar bir nesne olarak gönderilmeli.",
                    "The settings must be sent as an object.");
        }
        // Z7 (2026-12-02): hazır mesaj kalıplarını DEĞİŞTİRMEK yalnız takım yöneticisi / genel yönetici (aynı liste serbest)
        if (patch.containsKey("message_templates") && !SessionScope.isGlobalAdmin(session)
                && !SessionScope.canManage(session, c.teamId())) {
            List<String> next = OnCallRoutineSettings.templatesOrNull(patch.get("message_templates"), false);
            if (next != null && !next.equals(c.settings().messageTemplates())) {
                throw OnCallRoutineErrors.messageTemplatesManagerOnly();
            }
        }
        OnCallRoutineService.SaveResult res = svc.saveSettings(c.teamId(), version, patch, actor(session));
        if (res.changed() && res.audit() != null) {
            @SuppressWarnings("unchecked")
            Map<String, Object> before = (Map<String, Object>) res.audit().get("before");
            @SuppressWarnings("unchecked")
            Map<String, Object> after = (Map<String, Object>) res.audit().get("after");
            auditService.recordAction(OnCallRoutineCodes.AUDIT_SETTINGS_SAVE, session, request, "TEAM",
                    String.valueOf(c.teamId()), AuditDetail.of("team_id", c.teamId()), AuditDiff.diff(before, after));
        }
        return ok(res.data());
    }

    @PostMapping("/teams/{teamId}/items/state")
    public ResponseEntity<Map<String, Object>> setItemState(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                            HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(body.get("date"), "date");
        ItemRef ref = itemRef(body);
        String state = stateField(body.get("state"), List.of(OnCallRoutineCodes.DONE, OnCallRoutineCodes.PENDING,
                OnCallRoutineCodes.SKIPPED));
        String expected = expectedState(body.get("expected_state"));
        String reason = OnCallRoutineCodes.SKIPPED.equals(state)
                ? OnCallRoutineService.skipReason(body.get("skip_reason"), "skip_reason") : null;
        OnCallRoutineService.TickInput in = OnCallRoutineCodes.DONE.equals(state)
                ? tickInput(c, ref, body, session) : OnCallRoutineService.TickInput.NONE;
        OnCallRoutineService.StateResult res = svc.applyState(c, d, ref.taskId(), ref.kind(), ref.key(), state, expected,
                reason, actor(session), true, in);
        Map<String, Object> data = svc.afterWrite(c, p, d, ref.kind(), ref.key(), ref.taskId());
        data.put("changed", !"unchanged".equals(res.status()));
        return ok(data);
    }

    /**
     * Paket A: "yapıldı" tikinin ölçüm değeri ve sistem doğrulaması. Doğrulamada sinyal SUNUCUDA, oturumun izinleriyle
     * okunur (istemcinin gördüğü değere güvenilmez); gizli / okunamayan / kısmi sinyal doğrulanmış sayılmaz.
     */
    OnCallRoutineService.TickInput tickInput(TeamCtx c, ItemRef ref, Map<String, Object> body, HttpSession session) {
        Object measure = body.get("measure_value");
        if (measure != null && !(measure instanceof String) && !(measure instanceof Number) && !(measure instanceof Boolean)) {
            throw OnCallRoutineErrors.field("measure_value", "Ölçüm değeri geçersiz.", "The measured value is invalid.");
        }
        boolean verify = Boolean.TRUE.equals(body.get("verify"));
        OnCallRoutineTemplate.Located loc = c.template() == null ? null : c.template().find(ref.taskId());
        OnCallRoutineQuality.Verify v = !verify || loc == null || loc.task().quality() == null ? null
                : loc.task().quality().verify();
        // N-B: görevin bağlı sinyalleri + doğrulama sinyali TEK okumada (işlemin dışında, oturumun izinleriyle)
        List<String> keys = loc == null || loc.task().signals() == null ? List.of() : loc.task().signals();
        Set<String> wanted = new LinkedHashSet<>(keys);
        if (v != null) wanted.add(v.signal());
        Map<String, Object> out = wanted.isEmpty() ? null : computeSignals(c, wanted, session);
        String snapshot = OnCallRoutineEvidence.signalsSnapshot(keys, out);
        if (!verify) return new OnCallRoutineService.TickInput(measure, false, null, false, snapshot);
        if (v == null || out == null) return new OnCallRoutineService.TickInput(measure, true, null, false, snapshot);
        Long value = null;
        boolean readable = false;
        Object sig = out.get("signals") instanceof Map<?, ?> m ? m.get(v.signal()) : null;
        if (sig instanceof Map<?, ?> sm && !Boolean.TRUE.equals(sm.get("hidden")) && !Boolean.TRUE.equals(sm.get("partial"))
                && sm.get("error") == null && sm.get("value") instanceof Number n) {
            value = n.longValue();
            readable = true;
        }
        return new OnCallRoutineService.TickInput(measure, true, value, readable, snapshot);
    }

    /** Sinyal okuması (yok / hata → null = bilinmiyor; tik yine yazılır). */
    Map<String, Object> computeSignals(TeamCtx c, Set<String> wanted, HttpSession session) {
        if (signals == null || wanted == null || wanted.isEmpty()) return null;
        try {
            return signals.compute(c.teamId(), wanted, (r, a) -> permissionService.allows(session, r, a),
                    SessionScope.isGlobalViewer(session), true, svc.today());
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini sinyalleri okunamadı (takım {}, {}): {}", c.teamId(), wanted, e.toString());
            return null;
        }
    }

    /** Toplu "yapıldı": görevlerin sinyal birleşimi tek okumada; görev başına anlık görüntü (sinyali yoksa null). */
    Map<String, String> bulkSignalSnapshots(TeamCtx c, List<ItemRef> refs, HttpSession session) {
        Map<String, List<String>> keysByTask = new LinkedHashMap<>();
        Set<String> wanted = new LinkedHashSet<>();
        for (ItemRef r : refs) {
            OnCallRoutineTemplate.Located loc = c.template() == null ? null : c.template().find(r.taskId());
            List<String> keys = loc == null || loc.task().signals() == null ? List.of() : loc.task().signals();
            if (keys.isEmpty()) continue;
            keysByTask.put(r.taskId(), keys);
            wanted.addAll(keys);
        }
        if (wanted.isEmpty()) return Map.of();
        Map<String, Object> out = computeSignals(c, wanted, session);
        Map<String, String> snaps = new HashMap<>();
        keysByTask.forEach((task, keys) -> snaps.put(task, OnCallRoutineEvidence.signalsSnapshot(keys, out)));
        return snaps;
    }

    /** Alt adım işaretle / kaldır (paket A). Gövde: {@code date, task_id, period_kind, period_key, step_id, checked, expected}. */
    @PostMapping("/teams/{teamId}/items/step")
    public ResponseEntity<Map<String, Object>> setItemStep(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                           HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(body.get("date"), "date");
        ItemRef ref = itemRef(body);
        Object sid = body.get("step_id");
        if (!(sid instanceof String stepId) || !OnCallRoutineTemplate.ID.matcher(stepId).matches()) {
            throw OnCallRoutineErrors.field("step_id", "Adım kimliği geçersiz. Sayfayı yenileyin.",
                    "The step id is invalid. Reload the page.");
        }
        if (!(body.get("checked") instanceof Boolean checked)) {
            throw OnCallRoutineErrors.field("checked", "İşaret değeri true ya da false olmalı.", "Checked must be true or false.");
        }
        Boolean expected = body.get("expected") instanceof Boolean b ? b : null;
        boolean changed = svc.setStep(c, d, ref.taskId(), ref.kind(), ref.key(), stepId, checked, expected, actor(session));
        Map<String, Object> data = svc.afterWrite(c, p, d, ref.kind(), ref.key(), ref.taskId());
        data.put("changed", changed);
        return ok(data);
    }

    /**
     * Görevden "Şimdi kontrol et" (N-B, 2026-12-25). Gövde: {@code date, task_id, period_kind, period_key}. Görevin şablondaki
     * izleme bağı izlemenin KENDİ elle tetik ucuyla kontrol edilir (aynı izin / kapsam / bekleme / kota; elle kontrol alarm
     * açmaz), sonuç görevin kanıtı olarak yazılır. Sıra: gün yazılabilir mi → izleme takımın mı → tetik kapısı → tetik (işlem
     * DIŞINDA) → kilit altında kanıt. Tetik ucunun 2xx dışı yanıtı aynen döner; taze sonuç yoksa {@code pending}.
     */
    @PostMapping("/teams/{teamId}/items/check")
    public ResponseEntity<Map<String, Object>> checkItemMonitor(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                                HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(body.get("date"), "date");
        ItemRef ref = itemRef(body);
        com.sitemonitor.service.oncallroutine.OnCallRoutineMonitorRef.Ref mref = svc.monitorRefOf(c, ref.taskId());
        if (mref == null || mref.nocType() == null) throw OnCallRoutineErrors.taskMonitorMissing();
        svc.checkEvidenceWritable(c, d, ref.taskId(), ref.kind(), ref.key());
        if (problemLinks == null || monitorChecks == null) throw new IllegalStateException("İzleme kontrol bileşeni yok");
        com.sitemonitor.service.noc.NocMonitorDirectory.Row row = problemLinks.monitorRow(mref.nocType(), mref.id());
        if (row == null || !(teamId.equals(row.teamId()) || teamId.equals(row.ugTeamId()))) {
            throw OnCallRoutineErrors.taskMonitorMissing();
        }
        // Duraklatılmış izleme: "Şimdi kontrol et" çizilmez (can_check), sunucu da aynı kuralla reddeder
        if (!row.active()) throw OnCallRoutineErrors.monitorCheckNotAllowed();
        if (!p.links().monitor(mref.nocType(), row.teamId(), row.ugTeamId())
                || !p.links().canTrigger(mref.nocType(), row.teamId(), row.ugTeamId())) {
            throw OnCallRoutineErrors.monitorCheckNotAllowed();
        }
        OnCallRoutineMonitorChecks.Outcome out = monitorChecks.run(row, session);
        if (out.refusal() != null) return out.refusal();
        boolean written = false;
        if (out.evidence() != null) {
            written = svc.attachEvidence(c, d, ref.taskId(), ref.kind(), ref.key(), out.evidence(), actor(session));
        }
        Map<String, Object> data = svc.afterWrite(c, p, d, ref.kind(), ref.key(), ref.taskId());
        data.put("changed", written);
        if (out.pending() != null) data.put("pending", out.pending());
        return ok(data);
    }

    /** Dört göz onayı / geri alma (paket A). Gövde: {@code date, task_id, period_kind, period_key, approve, version}. */
    @PostMapping("/teams/{teamId}/items/approve")
    public ResponseEntity<Map<String, Object>> approveItem(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                           HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(body.get("date"), "date");
        ItemRef ref = itemRef(body);
        if (!(body.get("approve") instanceof Boolean approve)) {
            throw OnCallRoutineErrors.field("approve", "Onay değeri true ya da false olmalı.", "Approve must be true or false.");
        }
        Integer version = intField(body.get("version"), "version", false);
        boolean changed = svc.setApproval(c, p, d, ref.taskId(), ref.kind(), ref.key(), approve, version, actor(session));
        Map<String, Object> data = svc.afterWrite(c, p, d, ref.kind(), ref.key(), ref.taskId());
        data.put("changed", changed);
        return ok(data);
    }

    /** Göreve kanıt görseli yükler (paket A). Çok parçalı: {@code file, date, task_id, period_kind, period_key}. */
    @PostMapping("/teams/{teamId}/items/images")
    public ResponseEntity<Map<String, Object>> uploadItemImage(@PathVariable Long teamId,
                                                               @RequestParam("file") MultipartFile file,
                                                               @RequestParam Map<String, String> params,
                                                               HttpSession session) throws IOException {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(params.get("date"), "date");
        ItemRef ref = itemRef(params);
        if (file == null || file.isEmpty()) {
            throw OnCallRoutineErrors.field("file", "Dosya seçilmedi ya da boş.", "No file was chosen, or it's empty.");
        }
        if (file.getSize() > TechErrorImageValidator.MAX_BYTES) {
            throw OnCallRoutineErrors.field("file",
                    "Görsel en çok 5 MB olabilir. Ekran görüntüsünü küçültüp ya da JPEG olarak kaydedip yeniden yükleyin.",
                    "An image can be at most 5 MB. Make the screenshot smaller or save it as JPEG, then upload it again.");
        }
        long now = clock.getAsLong();
        String key = userKey(session);
        Long retry = uploads.reserve(key, now);
        if (retry != null) {
            return tooMany("RATE_LIMITED", Msg.t(
                    "Görsel yükleme sınırına ulaşıldı: kişi başına dakikada en çok " + UPLOADS_PER_MINUTE + " görsel. "
                            + retry + " saniye sonra yeniden deneyin; bu deneme sayılmadı.",
                    "Image upload limit reached: at most " + UPLOADS_PER_MINUTE + " images per person per minute. Try again in "
                            + retry + " seconds; this attempt wasn't counted."), retry);
        }
        OnCallRoutineStore.ItemImageMeta meta;
        try {
            meta = svc.uploadItemImage(c, d, ref.taskId(), ref.kind(), ref.key(), file.getBytes(), file.getOriginalFilename(),
                    actor(session));
        } catch (RuntimeException | IOException e) {
            // Sorun görseliyle aynı kural (2026-12-11): kaydedilmeden reddedilen her deneme dakika hakkını geri verir
            uploads.refund(key, now);
            throw e;
        }
        Map<String, Object> data = svc.afterWrite(c, p, d, ref.kind(), ref.key(), ref.taskId());
        data.put("image", OnCallRoutineWire.itemImage(meta));
        return ok(data);
    }

    /** Kanıt görselini siler (paket A). {@code date}: sayfanın günü (gün yazım kuralları için). */
    @DeleteMapping("/teams/{teamId}/items/{itemId}/images/{imageId}")
    public ResponseEntity<Map<String, Object>> deleteItemImage(@PathVariable Long teamId, @PathVariable Long itemId,
                                                               @PathVariable Long imageId,
                                                               @RequestParam("date") String date, HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(date, "date");
        Row row = svc.itemById(itemId);
        if (row == null || !teamId.equals(svc.itemTeamOf(itemId))) throw OnCallRoutineErrors.imageNotFound();
        OnCallRoutineStore.ItemImageMeta meta = svc.itemImageMeta(imageId);
        if (meta == null || !itemId.equals(meta.itemId())) throw OnCallRoutineErrors.imageNotFound();
        svc.deleteItemImage(c, d, row, imageId, actor(session));
        Map<String, Object> data = svc.afterWrite(c, p, d, row.periodKind(), row.periodKey(), row.taskId());
        data.put("deleted", true);
        return ok(data);
    }

    @GetMapping("/teams/{teamId}/items/{itemId}/images/{imageId}")
    public ResponseEntity<byte[]> itemImage(@PathVariable Long teamId, @PathVariable Long itemId, @PathVariable Long imageId,
                                            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch,
                                            HttpSession session) {
        try {
            readable(teamId, session);
        } catch (CodedNotFoundException e) {
            throw OnCallRoutineErrors.imageNotFound();
        }
        OnCallRoutineStore.ItemImageMeta meta = svc.itemImageMeta(imageId);
        if (meta == null || !itemId.equals(meta.itemId()) || !teamId.equals(meta.teamId())) {
            throw OnCallRoutineErrors.imageNotFound();
        }
        String etag = imageEtag("or-iimg", meta.id(), meta.sizeBytes(), meta.createdAt());
        if (etagMatches(ifNoneMatch, etag)) {
            return ResponseEntity.status(304)
                    .header(HttpHeaders.ETAG, etag)
                    .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                    .header("X-Content-Type-Options", "nosniff")
                    .build();
        }
        byte[] bytes = svc.itemImageBytes(imageId);
        if (bytes == null) throw OnCallRoutineErrors.imageNotFound();
        String name = meta.fileName() == null || meta.fileName().isBlank() ? "kanit-" + meta.id() : meta.fileName();
        return ResponseEntity.ok()
                .contentType(servedType(meta.contentType()))
                .header(HttpHeaders.ETAG, etag)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline()
                        .filename(name, StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(bytes);
    }

    @PostMapping("/teams/{teamId}/items/bulk-state")
    public ResponseEntity<Map<String, Object>> bulkItemState(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                             HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(body.get("date"), "date");
        String state = stateField(body.get("state"), List.of(OnCallRoutineCodes.DONE, OnCallRoutineCodes.PENDING));
        if (!(body.get("items") instanceof List<?> raw) || raw.isEmpty() || raw.size() > MAX_BULK_ITEMS) {
            throw OnCallRoutineErrors.field("items", "1 ile " + MAX_BULK_ITEMS + " arasında görev gönderin.",
                    "Send between 1 and " + MAX_BULK_ITEMS + " tasks.");
        }
        List<BulkItem> items = new ArrayList<>();
        for (Object o : raw) {
            if (!(o instanceof Map<?, ?> m)) {
                throw OnCallRoutineErrors.field("items", "Her görev bir nesne olmalı.", "Each task must be an object.");
            }
            items.add(new BulkItem(itemRef(m), expectedState(m.get("expected_state"))));
        }
        items.sort(Comparator.comparing(i -> i.ref().kind() + ":" + i.ref().key() + ":" + i.ref().taskId()));
        // İstek düzeyi retler ÖNCE ve bütün olarak (hiçbir şey yazılmaz)
        LocalDate today = svc.today();
        svc.checkDayWrite(c, d, today);
        DayRow dayRow = svc.dayRow(c.teamId(), d);
        if (dayRow != null && OnCallRoutineCodes.completed(dayRow.status())
                && items.stream().anyMatch(i -> OnCallRoutineCodes.KIND_DAY.equals(i.ref().kind()))) {
            throw OnCallRoutineErrors.dayCompleted(OnCallRoutineService.dayBrief(dayRow));
        }
        Actor a = actor(session);
        Map<String, String> snaps = OnCallRoutineCodes.DONE.equals(state)
                ? bulkSignalSnapshots(c, items.stream().map(BulkItem::ref).toList(), session) : Map.of();
        List<Map<String, Object>> results = new ArrayList<>();
        int changed = 0;
        for (BulkItem it : items) {
            ItemRef ref = it.ref();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("task_id", ref.taskId());
            row.put("period_kind", ref.kind());
            row.put("period_key", ref.key());
            String status;
            String message = null;
            try {
                String snap = snaps.get(ref.taskId());
                OnCallRoutineService.StateResult res = snap == null
                        ? svc.applyState(c, d, ref.taskId(), ref.kind(), ref.key(), state, it.expected(), null, a, false)
                        : svc.applyState(c, d, ref.taskId(), ref.kind(), ref.key(), state, it.expected(), null, a, false,
                        new OnCallRoutineService.TickInput(null, false, null, false, snap));
                status = "unchanged".equals(res.status()) ? "unchanged" : "done";
                if ("done".equals(status)) changed++;
            } catch (CodedConflictException e) {
                if ("ITEM_CHANGED".equals(e.getCode())) {
                    status = "changed_meanwhile";
                } else {
                    status = "failed";
                    message = e.getMessage();
                }
            } catch (CodedNotFoundException | FieldValidationException e) {
                status = "failed";
                message = e.getMessage();
            } catch (RuntimeException e) {
                log.warn("Nöbet rutini toplu işaretinde bir görev yazılamadı (takım {}, {}): {}", c.teamId(), ref.taskId(),
                        e.getClass().getSimpleName());
                status = "failed";
                message = ErrorTexts.safeMessage(e, "Görev işaretlenemedi; sayfayı yenileyip yeniden deneyin.",
                        "The task couldn't be ticked; reload the page and try again.");
            }
            row.put("status", status);
            row.put("item", safeItem(c, p, d, ref));
            if (message != null) row.put("message", message);
            results.add(row);
        }
        if (changed > 0) svc.sectionEvent(c.teamId(), d, state, changed, a);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("results", results);
        Map<String, Object> after = svc.afterWrite(c, p, d, null, null, null);
        data.put("progress", after.get("progress"));
        data.put("day", after.get("day"));
        return ok(data);
    }

    @PutMapping("/teams/{teamId}/items/note")
    public ResponseEntity<Map<String, Object>> saveItemNote(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                            HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(body.get("date"), "date");
        ItemRef ref = itemRef(body);
        String note = OnCallRoutineService.freeNote(body.get("note"), ITEM_NOTE_MAX, "note");
        int nv = intField(body.get("note_version"), "note_version", true);
        OnCallRoutineService.NoteResult res = svc.saveItemNote(c, d, ref.taskId(), ref.kind(), ref.key(), note, nv,
                actor(session));
        Map<String, Object> data = new LinkedHashMap<>(res.current());
        data.put("changed", res.changed());
        data.put("item", svc.itemOnSheet(c, p, d, ref.kind(), ref.key(), ref.taskId()));
        return ok(data);
    }

    @PostMapping("/teams/{teamId}/problems")
    public ResponseEntity<Map<String, Object>> createProblem(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                             HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(body.get("date"), "date");
        ItemRef ref = body.get("task_id") == null ? null : itemRef(body);
        String severity = OnCallRoutineService.severityOf(body.get("severity"), "MEDIUM");
        String note = OnCallRoutineService.problemNote(body.get("note"));
        boolean markDone = !Boolean.FALSE.equals(body.get("mark_done"));
        OnCallRoutineService.ProblemCreated res = svc.createProblem(c, d, ref == null ? null : ref.taskId(),
                ref == null ? null : ref.kind(), ref == null ? null : ref.key(), severity, note, markDone, actor(session));
        Map<String, Object> after = svc.afterWrite(c, p, d, ref == null ? null : ref.kind(), ref == null ? null : ref.key(),
                ref == null ? null : ref.taskId());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("problem", svc.problemWire(c, p, res.problem()));
        if (ref != null) data.put("item", after.get("item"));
        data.put("progress", after.get("progress"));
        data.put("day", after.get("day"));
        return ok(data);
    }

    @PatchMapping("/problems/{id}")
    public ResponseEntity<Map<String, Object>> updateProblem(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                             HttpSession session) {
        ProblemCtx pc = problemCtx(id, session, true);
        int version = intField(body.get("version"), "version", true);
        Actor a = actor(session);
        ProblemRow updated = svc.updateProblem(pc.pr(), version, body, a, pc.c(), pc.p());
        // Z6: çözüldü bildirimi — kaydedilmiş güncellemeden SONRA, kendi işleminde (asla fırlatmaz; çözüm başına bir kez)
        if (shares != null && OnCallRoutineCodes.PROBLEM_RESOLVED.equals(updated.status())
                && !OnCallRoutineCodes.PROBLEM_RESOLVED.equals(pc.pr().status())) {
            shares.onResolved(updated, a);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("problem", svc.problemWire(pc.c(), pc.p(), updated));
        return ok(data);
    }

    @DeleteMapping("/problems/{id}")
    public ResponseEntity<Map<String, Object>> deleteProblem(@PathVariable Long id, HttpSession session,
                                                             HttpServletRequest request) {
        ProblemCtx pc = problemCtx(id, session, true);
        if (!OnCallRoutineService.canDeleteProblem(pc.p(), pc.pr())) {
            throw OnCallRoutineErrors.forbidden(
                    "Bu sorunu yalnız açan kişi ya da takımın yöneticisi silebilir. Gerekirse çözüldü olarak işaretleyin.",
                    "Only the person who opened this problem or a team manager can delete it. Mark it resolved instead if needed.");
        }
        svc.deleteProblem(pc.pr(), actor(session));
        auditService.recordAction(OnCallRoutineCodes.AUDIT_PROBLEM_DELETE, session, request, "TEAM",
                String.valueOf(pc.c().teamId()), AuditDetail.of("team_id", pc.c().teamId(), "problem_id", pc.pr().id(),
                        "day", pc.pr().day(), "severity", pc.pr().severity()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deleted", true);
        return ok(data);
    }

    @PostMapping("/problems/{id}/images")
    public ResponseEntity<Map<String, Object>> uploadProblemImage(@PathVariable Long id,
                                                                  @RequestParam("file") MultipartFile file,
                                                                  HttpSession session) throws IOException {
        ProblemCtx pc = problemCtx(id, session, true);
        if (file == null || file.isEmpty()) {
            throw OnCallRoutineErrors.field("file", "Dosya seçilmedi ya da boş.", "No file was chosen, or it's empty.");
        }
        if (file.getSize() > TechErrorImageValidator.MAX_BYTES) {
            throw OnCallRoutineErrors.field("file",
                    "Görsel en çok 5 MB olabilir. Ekran görüntüsünü küçültüp ya da JPEG olarak kaydedip yeniden yükleyin.",
                    "An image can be at most 5 MB. Make the screenshot smaller or save it as JPEG, then upload it again.");
        }
        long now = clock.getAsLong();
        String key = userKey(session);
        Long retry = uploads.reserve(key, now);
        if (retry != null) {
            return tooMany("RATE_LIMITED", Msg.t(
                    "Görsel yükleme sınırına ulaşıldı: kişi başına dakikada en çok " + UPLOADS_PER_MINUTE + " görsel. "
                            + retry + " saniye sonra yeniden deneyin; bu deneme sayılmadı.",
                    "Image upload limit reached: at most " + UPLOADS_PER_MINUTE + " images per person per minute. Try again in "
                            + retry + " seconds; this attempt wasn't counted."), retry);
        }
        ImageMeta meta;
        try {
            meta = svc.uploadImage(pc.pr(), file.getBytes(), file.getOriginalFilename(), actor(session));
        } catch (RuntimeException | IOException e) {
            // Hiçbir şey kaydedilmeden reddedilen HER deneme dakika hakkını geri verir (2026-12-11 kullanıcı kararı; önce
            // yalnız doğrulama / sınır retleri, inceleme #8): tür, boyut, piksel, görsel sayısı, takım toplamı, kilit çakışması,
            // silinmiş rutin, bulunamayan sorun, okuma / veritabanı hatası. Yükleme tek işlemdir (doğrulama işlemden önce,
            // ekleme + olay işlem içinde) — atılan istisna = geri alındı, yalnız gerçekten kaydedilen yükleme hak tüketir.
            uploads.refund(key, now);
            throw e;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("image", OnCallRoutineWire.image(meta));
        return ok(data);
    }

    @DeleteMapping("/problems/{id}/images/{imageId}")
    public ResponseEntity<Map<String, Object>> deleteProblemImage(@PathVariable Long id, @PathVariable Long imageId,
                                                                  HttpSession session) {
        ProblemCtx pc = problemCtx(id, session, true);
        svc.deleteImage(pc.pr(), imageId, actor(session));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deleted", true);
        return ok(data);
    }

    @PutMapping("/problems/{id}/incident")
    public ResponseEntity<Map<String, Object>> linkIncident(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                            HttpSession session, HttpServletRequest request) {
        ProblemCtx pc = problemCtx(id, session, true);
        int version = intField(body.get("version"), "version", true);
        Long incidentId = longField(body.get("incident_id"), "incident_id");
        if (incidentId != null) {
            IncidentRecord rec = svc.incident(incidentId);
            if (rec == null || !pc.p().incidentReadable().test(rec.getTeamId(), rec.getCreatedByTeamId())) {
                throw OnCallRoutineErrors.incidentNotFound();
            }
        }
        ProblemRow updated = svc.linkIncident(pc.pr(), version, incidentId, actor(session), pc.c(), pc.p());
        auditService.recordAction(OnCallRoutineCodes.AUDIT_INCIDENT_LINK, session, request, "TEAM",
                String.valueOf(pc.c().teamId()), AuditDetail.of("team_id", pc.c().teamId(), "problem_id", pc.pr().id(),
                        "incident_id", incidentId));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("problem", svc.problemWire(pc.c(), pc.p(), updated));
        return ok(data);
    }

    /**
     * Sorunu bir izlemeye ya da alarma bağla / bağı kaldır (2026-12-11, paket B). Gövde {@code {version, link: {kind:
     * "MONITOR"|"ALERT", type, id} | null}}. Bağlanacak kayıt okuyanın GÖREBİLDİĞİ bir kayıt olmalı (değilse 400 {@code link};
     * görünmeyen kaydın varlığı söylenmez).
     */
    @PutMapping("/problems/{id}/link")
    public ResponseEntity<Map<String, Object>> linkProblem(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                           HttpSession session, HttpServletRequest request) {
        ProblemCtx pc = problemCtx(id, session, true);
        if (problemLinks == null) throw new IllegalStateException("Sorun bağı bileşeni yok");
        int version = intField(body.get("version"), "version", true);
        String kind = null;
        String type = null;
        Long refId = null;
        Object raw = body.get("link");
        if (raw != null) {
            if (!(raw instanceof Map<?, ?> lm)) {
                throw OnCallRoutineErrors.field("link", "Bağ bozuk gönderildi.", "The link was sent broken.");
            }
            Object k = lm.get("kind");
            kind = k instanceof String ks ? ks.trim().toUpperCase(Locale.ROOT) : null;
            if (!OnCallRoutineCodes.LINK_KINDS.contains(kind)) {
                throw OnCallRoutineErrors.field("link", "Bağ türü MONITOR ya da ALERT olmalı.", "The link kind must be MONITOR or ALERT.");
            }
            refId = longField(lm.get("id"), "link");
            if (refId == null || refId <= 0) {
                throw OnCallRoutineErrors.field("link", "Bağlanacak kaydın kimliği gönderilmeli.", "The id of the record to link must be sent.");
            }
            com.sitemonitor.service.noc.NocType t = null;
            if (OnCallRoutineCodes.LINK_MONITOR.equals(kind)) {
                t = com.sitemonitor.service.noc.NocType.parse(lm.get("type") instanceof String ts ? ts : null);
                if (t == null) {
                    throw OnCallRoutineErrors.field("link", "İzleme türü tanınmadı.", "The monitor type was not recognised.");
                }
                type = t.name();
            }
            if (problemLinks.resolveVisible(kind, t, refId, pc.p().links()) == null) {
                throw OnCallRoutineErrors.field("link",
                        "Bu kayıt bulunamadı ya da görme yetkiniz yok. Listeden görebildiğiniz bir kaydı seçin.",
                        "This record was not found or you can't see it. Pick a record you can see from the list.");
            }
        }
        com.sitemonitor.service.oncallroutine.OnCallRoutineService.LinkOutcome done =
                svc.linkTargetOutcome(pc.pr(), version, kind, type, refId, actor(session), pc.c(), pc.p());
        if (done.changed()) {   // aynı bağ tekrar gönderildiyse yazılmadı → denetim satırı da yok (inceleme B11)
            auditService.recordAction(OnCallRoutineCodes.AUDIT_PROBLEM_LINK, session, request, "TEAM",
                    String.valueOf(pc.c().teamId()), AuditDetail.of("team_id", pc.c().teamId(), "problem_id", pc.pr().id(),
                            "link_kind", kind, "link_type", type, "link_id", refId));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("changed", done.changed());
        data.put("problem", svc.problemWire(pc.c(), pc.p(), done.problem()));
        return ok(data);
    }

    /**
     * Bağ seçicisi araması (2026-12-11, paket B): {@code kind=monitor|alert}, {@code q} (izlemede en az 2 karakter; alarmda
     * {@code #id} de olur). Yalnız okuyanın GÖREBİLDİĞİ kayıtlar, en çok {@link OnCallRoutineCodes#LINK_SEARCH_MAX}.
     */
    @GetMapping("/teams/{teamId}/link-search")
    public ResponseEntity<Map<String, Object>> linkSearch(@PathVariable Long teamId, @RequestParam(required = false) String kind,
                                                          @RequestParam(required = false) String q,
                                                          @RequestParam(required = false) String scope, HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        if (problemLinks == null) throw new IllegalStateException("Sorun bağı bileşeni yok");
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        if (!OnCallRoutineCodes.LINK_KINDS.contains(k)) {
            throw OnCallRoutineErrors.field("kind", "Arama türü monitor ya da alert olmalı.", "The search kind must be monitor or alert.");
        }
        if (q != null && q.length() > 4 * com.sitemonitor.service.oncallroutine.OnCallRoutineProblemLinks.SEARCH_MAX_CHARS) {
            throw OnCallRoutineErrors.field("q", "Arama metni çok uzun.", "The search text is too long.");
        }
        // N-B: scope=team → yalnız rutinin takımının izlemeleri (şablon görev izleme seçicisi; kayıt da aynı kuralı uygular)
        Long ownerTeam = "team".equals(scope) ? c.teamId() : null;
        com.sitemonitor.service.oncallroutine.OnCallRoutineProblemLinks.SearchResult found =
                problemLinks.search(k, q, p.links(), svc.now(), ownerTeam);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", found.items());
        data.put("truncated", found.truncated());
        data.put("max", OnCallRoutineCodes.LINK_SEARCH_MAX);
        return ok(data);
    }

    @PostMapping("/teams/{teamId}/days/{date}/complete")
    public ResponseEntity<Map<String, Object>> completeDay(@PathVariable Long teamId, @PathVariable String date,
                                                           @RequestBody(required = false) Map<String, Object> body,
                                                           HttpSession session, HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        Map<String, Object> b = body == null ? Map.of() : body;
        LocalDate d = OnCallRoutineService.parseDate(date, "date");
        Integer version = intField(b.get("version"), "version", true);
        String skipReason = null;
        Object sp = b.get("skip_pending");
        if (sp != null) {
            if (!(sp instanceof Map<?, ?> spm)) {
                throw OnCallRoutineErrors.field("skip_pending.reason", "Atlama nedeni gönderilmeli.",
                        "A skip reason must be sent.");
            }
            skipReason = OnCallRoutineService.skipReason(spm.get("reason"), "skip_pending.reason");
        }
        String note = b.get("note") == null ? null : OnCallRoutineService.freeNote(b.get("note"), DAY_NOTE_MAX, "note");
        Completion done = svc.completeDay(c, d, version, skipReason, note, actor(session));
        auditService.recordAction(OnCallRoutineCodes.AUDIT_DAY_COMPLETE, session, request, "TEAM",
                String.valueOf(c.teamId()), AuditDetail.ofMap(done.audit()));
        svc.kickNotices();
        int problemsOpen = done.audit().get("problems_open") instanceof Number n ? n.intValue() : 0;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("day", OnCallRoutineWire.day(done.day(), done.status()));
        data.put("progress", OnCallRoutineWire.progress(done.progress(), problemsOpen));
        data.put("notice", noticeInfo(c));
        return ok(data);
    }

    /** Tamamlama bildiriminin durumu (yanıt için; gönderim arka planda). */
    Map<String, Object> noticeInfo(TeamCtx c) {
        OnCallRoutineSettings.Notice n = c.settings().completionNotice();
        boolean adminOn = OnCallRoutineVisibility.switchOn(appSettings, OnCallRoutineVisibility.KEY_COMPLETION_NOTICE);
        boolean enabled = adminOn && n.enabled() && (n.mail() || n.push());
        boolean muted = false;
        try {
            muted = maintenance != null && maintenance.notificationsMuted();
        } catch (RuntimeException e) {
            log.debug("Sistem bakımı durumu okunamadı (bildirim yanıtı): {}", e.toString());
        }
        Map<String, Object> ch = new LinkedHashMap<>();
        ch.put("mail", enabled && n.mail());
        ch.put("push", enabled && n.push());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled);
        m.put("channels", ch);
        m.put("reason", !enabled ? "DISABLED" : muted ? "MAINTENANCE" : null);
        return m;
    }

    @PostMapping("/teams/{teamId}/days/{date}/reopen")
    public ResponseEntity<Map<String, Object>> reopenDay(@PathVariable Long teamId, @PathVariable String date,
                                                         @RequestBody(required = false) Map<String, Object> body,
                                                         HttpSession session, HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(date, "date");
        Integer version = intField(body == null ? null : body.get("version"), "version", true);
        DayRow row = svc.dayRow(c.teamId(), d);
        if (row != null && OnCallRoutineCodes.completed(row.status())
                && !OnCallRoutineService.canReopen(p, row, svc.responsible(c, d))) {
            throw OnCallRoutineErrors.forbidden(
                    "Günü yalnız tamamlayan kişi, günün sorumlusu ya da takımın yöneticisi yeniden açabilir.",
                    "Only the person who completed the day, the day's responsible person or a team manager can reopen it.");
        }
        DayRow reopened = svc.reopenDay(c, d, version, actor(session));
        auditService.recordAction(OnCallRoutineCodes.AUDIT_DAY_REOPEN, session, request, "TEAM", String.valueOf(c.teamId()),
                AuditDetail.of("team_id", c.teamId(), "date", d.toString(), "from", row == null ? null : row.status()));
        Map<String, Object> after = svc.afterWrite(c, p, d, null, null, null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("day", OnCallRoutineWire.day(reopened, svc.wireStatus(c, d, reopened, svc.today())));
        data.put("progress", after.get("progress"));
        return ok(data);
    }

    @PutMapping("/teams/{teamId}/days/{date}/note")
    public ResponseEntity<Map<String, Object>> saveDayNote(@PathVariable Long teamId, @PathVariable String date,
                                                           @RequestBody Map<String, Object> body, HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(date, "date");
        String note = OnCallRoutineService.freeNote(body.get("note"), DAY_NOTE_MAX, "note");
        int nv = intField(body.get("note_version"), "note_version", true);
        OnCallRoutineService.NoteResult res = svc.saveDayNote(c, d, note, nv, actor(session));
        Map<String, Object> data = new LinkedHashMap<>(res.current());
        data.put("changed", res.changed());
        return ok(data);
    }

    @PutMapping("/teams/{teamId}/handovers/{periodKey}/note")
    public ResponseEntity<Map<String, Object>> saveHandoverNote(@PathVariable Long teamId, @PathVariable String periodKey,
                                                                @RequestBody Map<String, Object> body, HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        Period period = svc.periodForKey(c, periodKey, true);
        String note = OnCallRoutineService.freeNote(body.get("note"), DAY_NOTE_MAX, "note");
        int nv = intField(body.get("note_version"), "note_version", true);
        OnCallRoutineService.NoteResult res = svc.saveHandoverNote(c, period, note, nv, actor(session));
        Map<String, Object> data = new LinkedHashMap<>(res.current());
        data.put("changed", res.changed());
        return ok(data);
    }

    @PostMapping("/teams/{teamId}/handovers/{periodKey}/ack")
    public ResponseEntity<Map<String, Object>> ackHandover(@PathVariable Long teamId, @PathVariable String periodKey,
                                                           HttpSession session, HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        Period period = svc.periodForKey(c, periodKey, true);
        OnCallRoutineService.AckResult res = svc.ackHandover(c, period, actor(session));
        if (res.changed()) {
            auditService.recordAction(OnCallRoutineCodes.AUDIT_HANDOVER_ACK, session, request, "TEAM",
                    String.valueOf(c.teamId()), AuditDetail.of("team_id", c.teamId(), "period_key", periodKey));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("changed", res.changed());
        data.put("acknowledged", res.row() != null && res.row().ackAt() != null);
        data.put("ack_by_name", res.row() == null ? null : res.row().ackByName());
        data.put("ack_at", res.row() == null ? null : OnCallRoutineWire.z(res.row().ackAt()));
        return ok(data);
    }

    @PostMapping("/teams/{teamId}/assignments")
    public ResponseEntity<Map<String, Object>> assign(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                      HttpSession session, HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        String scope = body.get("scope") instanceof String s ? s : null;
        String key = body.get("key") instanceof String s ? s : null;
        LocalDate first = svc.assignmentFirstDay(c, scope, key);
        Long assignee = UserPublicIds.resolve(userPublicIds, body.get("user_id"), session);
        if (assignee == null) throw OnCallRoutineErrors.assigneeNotMember();
        boolean self = assignee.equals(p.me());
        if (self ? !canSelfAssign(session, p, c.teamId()) : !canAssignOther(session, p, c)) {
            throw OnCallRoutineErrors.assignNotAllowed();
        }
        if (!svc.activeMember(c.teamId(), assignee)) throw OnCallRoutineErrors.assigneeNotMember();
        String note = body.get("note") == null ? "" : OnCallRoutineService.freeNote(body.get("note"), ASSIGN_NOTE_MAX, "note");
        String name = svc.personName(assignee);
        Responsible r = svc.assign(c, scope, key, first, assignee, name, note.isEmpty() ? null : note, actor(session));
        auditService.recordAction(OnCallRoutineCodes.AUDIT_TAKEOVER, session, request, "TEAM", String.valueOf(c.teamId()),
                AuditDetail.of("team_id", c.teamId(), "scope", scope, "key", key, "assignee_name", name));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("responsible", svc.responsibleWire(c, r, p.me()));
        putShiftResponsible(data, c, p, scope, key, first);
        return ok(data);
    }

    // Yol değişkeni adı "key" değil: OtelAgentQueryRedactionGateTest kimlik benzeri yol değişkeni adını reddeder (URL aynı)
    @DeleteMapping("/teams/{teamId}/assignments/{scope}/{scopeKey}")
    public ResponseEntity<Map<String, Object>> clearAssignment(@PathVariable Long teamId, @PathVariable String scope,
                                                               @PathVariable("scopeKey") String key, HttpSession session,
                                                               HttpServletRequest request) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        // Vardiyası şablondan kaldırılmış devralma da silinebilir (2026-12-25 inceleme)
        LocalDate first = svc.assignmentFirstDay(c, scope, key, false);
        var existing = svc.assignment(c.teamId(), scope, key);
        boolean deleted = false;
        if (existing != null) {
            boolean self = existing.userId() != null && existing.userId().equals(p.me());
            if (self ? !canSelfAssign(session, p, c.teamId()) : !canAssignOther(session, p, c)) {
                throw OnCallRoutineErrors.assignNotAllowed();
            }
            deleted = svc.clearAssignment(c, scope, key, actor(session));
            if (deleted) {
                auditService.recordAction(OnCallRoutineCodes.AUDIT_TAKEOVER_CLEAR, session, request, "TEAM",
                        String.valueOf(c.teamId()), AuditDetail.of("team_id", c.teamId(), "scope", scope, "key", key,
                                "assignee_name", existing.userName()));
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deleted", deleted);
        data.put("responsible", svc.responsibleWire(c, svc.responsible(c, first), p.me()));
        putShiftResponsible(data, c, p, scope, key, first);
        return ok(data);
    }

    /** Vardiya devralmasında (N-C) o vardiyanın güncel sorumlusu da yanıta eklenir. */
    private void putShiftResponsible(Map<String, Object> data, TeamCtx c, Perms p, String scope, String key, LocalDate first) {
        if (!OnCallRoutineCodes.SCOPE_SHIFT.equals(scope) || key == null || key.length() < 12) return;
        String sid = key.substring(11);
        Responsible sr = svc.shiftResponsibles(c, first).getOrDefault(sid, Responsible.none());
        data.put("shift_id", sid);
        data.put("shift_responsible", svc.responsibleWire(c, sr, p.me()));
    }

    /** Vardiya devir notu (N-C): yalnız o vardiyanın sorumlusu ya da takım yöneticisi. */
    @PutMapping("/teams/{teamId}/days/{date}/shifts/{shiftId}/note")
    public ResponseEntity<Map<String, Object>> saveShiftNote(@PathVariable Long teamId, @PathVariable String date,
                                                             @PathVariable String shiftId,
                                                             @RequestBody Map<String, Object> body, HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(date, "date");
        if (shiftId == null || !OnCallRoutineTemplate.ID.matcher(shiftId).matches()) throw OnCallRoutineErrors.shiftNotFound();
        String note = OnCallRoutineService.freeNote(body.get("note"), OnCallRoutineCodes.SHIFT_NOTE_MAX, "note");
        int nv = intField(body.get("note_version"), "note_version", true);
        OnCallRoutineService.NoteResult res = svc.saveShiftNote(c, p, d, shiftId, note, nv, actor(session));
        Map<String, Object> data = new LinkedHashMap<>(res.current());
        data.put("changed", res.changed());
        return ok(data);
    }

    /**
     * Görevi bu dönem için bir üyeye ata (N-C). Gövde: görev başvurusu + {@code user_id} (opak; boş / null = kimseye) ya da
     * {@code reset: true} (şablonun varsayılanına dön). Atanan takımın ETKİN üyesi olmalı. Atama işareti engellemez.
     */
    @PutMapping("/teams/{teamId}/items/assignee")
    public ResponseEntity<Map<String, Object>> assignTask(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                          HttpSession session) {
        TeamCtx c = readable(teamId, session);
        Perms p = perms(session, c);
        requireWork(c, p);
        requireConfigured(c);
        LocalDate d = OnCallRoutineService.parseDate(body.get("date"), "date");
        ItemRef ref = itemRef(body);
        boolean reset = Boolean.TRUE.equals(body.get("reset"));
        Long assignee = null;
        String name = null;
        if (!reset) {
            Object raw = body.get("user_id");
            if (raw == null || (raw instanceof String str && str.isBlank())) {
                assignee = OnCallRoutineCodes.ASSIGNEE_NOBODY;
            } else {
                assignee = UserPublicIds.resolve(userPublicIds, raw, session);
                if (assignee == null || !svc.activeMember(c.teamId(), assignee)) throw OnCallRoutineErrors.assigneeNotMember();
                name = svc.personName(assignee);
            }
        }
        boolean changed = svc.assignTask(c, d, ref.taskId(), ref.kind(), ref.key(), assignee, name, actor(session));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("changed", changed);
        data.put("item", svc.itemOnSheet(c, p, d, ref.kind(), ref.key(), ref.taskId()));
        return ok(data);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yardımcılar
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    record ItemRef(String taskId, String kind, String key) { }

    private record BulkItem(ItemRef ref, String expected) { }

    static ItemRef itemRef(Map<?, ?> body) {
        Object t = body.get("task_id");
        if (!(t instanceof String task) || !OnCallRoutineTemplate.ID.matcher(task).matches()) {
            throw OnCallRoutineErrors.field("task_id", "Görev kimliği geçersiz. Sayfayı yenileyip yeniden deneyin.",
                    "The task id is invalid. Reload the page and try again.");
        }
        Object k = body.get("period_kind");
        if (!(k instanceof String kind) || !OnCallRoutineCodes.PERIOD_KINDS.contains(kind)) {
            throw OnCallRoutineErrors.field("period_kind", "Dönem türü DAY, WEEK ya da MONTH olmalı.",
                    "The period kind must be DAY, WEEK or MONTH.");
        }
        Object pk = body.get("period_key");
        if (!(pk instanceof String key) || key.isEmpty() || key.length() > 10) {
            throw OnCallRoutineErrors.periodMismatch();
        }
        return new ItemRef(task, kind, key);
    }

    static String stateField(Object raw, List<String> allowed) {
        if (raw instanceof String s && allowed.contains(s)) return s;
        throw OnCallRoutineErrors.field("state", "Durum " + String.join(", ", allowed) + " değerlerinden biri olmalı.",
                "The state must be one of " + String.join(", ", allowed) + ".");
    }

    static String expectedState(Object raw) {
        if (raw == null) return null;
        if (raw instanceof String s && OnCallRoutineCodes.ITEM_STATES.contains(s)) return s;
        throw OnCallRoutineErrors.field("expected_state", "Beklenen durum geçersiz.", "The expected state is invalid.");
    }

    static Integer intField(Object raw, String field, boolean required) {
        if (raw == null) {
            if (!required) return null;
            throw OnCallRoutineErrors.field(field, "Sürüm bilgisi eksik. Sayfayı yenileyip yeniden deneyin.",
                    "The version is missing. Reload the page and try again.");
        }
        if (raw instanceof Integer i) return i;
        if (raw instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())
                && Math.abs(n.doubleValue()) <= Integer.MAX_VALUE) {
            return n.intValue();
        }
        throw OnCallRoutineErrors.field(field, "Tam sayı olmalı.", "Must be a whole number.");
    }

    static Long longField(Object raw, String field) {
        if (raw == null) return null;
        if (raw instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue()) && n.longValue() > 0) {
            return n.longValue();
        }
        if (raw instanceof String s && !s.isEmpty() && s.length() <= 18 && s.chars().allMatch(Character::isDigit)) {
            long v = Long.parseLong(s);
            if (v > 0) return v;
        }
        throw OnCallRoutineErrors.field(field, "Kimlik geçersiz.", "The id is invalid.");
    }

    /** Görev başına çözülecek en çok "ilgili kişi" kimliği (fazlası şablon ayrıştırmasında alan hatası verir). */
    static final int MAX_CONTACT_RESOLVE = 2 * OnCallRoutineCodes.MAX_TASK_CONTACTS;

    /**
     * Şablon gövdesindeki görev {@code contact_user_ids} listelerini iç kimliğe çevirir (Z2): çözülemeyen / silinmiş kişi
     * SESSİZCE düşer (nöbet çizelgesi kuralı). Gövde kopyalanır (gelen harita değişmez); biçimi bozuk gövde olduğu gibi
     * döner — şablon ayrıştırması alan hatasını verir. Sınırlı: görev başına en çok {@link #MAX_CONTACT_RESOLVE} kimlik.
     */
    static Object resolveTemplateContacts(Object template, java.util.function.Function<Object, Long> resolver) {
        if (!(template instanceof Map<?, ?> tm) || !(tm.get("sections") instanceof List<?> sections)) return template;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : tm.entrySet()) out.put(String.valueOf(e.getKey()), e.getValue());
        List<Object> secs = new ArrayList<>(sections.size());
        for (Object s : sections) {
            if (!(s instanceof Map<?, ?> sm) || !(sm.get("tasks") instanceof List<?> tasks)) {
                secs.add(s);
                continue;
            }
            Map<String, Object> sec = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : sm.entrySet()) sec.put(String.valueOf(e.getKey()), e.getValue());
            List<Object> ts = new ArrayList<>(tasks.size());
            for (Object t : tasks) {
                boolean hasContacts = t instanceof Map<?, ?> tm0 && tm0.get("contact_user_ids") instanceof List<?>;
                boolean hasAssignee = t instanceof Map<?, ?> tm1 && tm1.get("assignee_user_id") != null;
                if (!(t instanceof Map<?, ?> task) || (!hasContacts && !hasAssignee)) {
                    ts.add(t);
                    continue;
                }
                Map<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : task.entrySet()) copy.put(String.valueOf(e.getKey()), e.getValue());
                if (hasContacts) {
                    List<Long> ids = new ArrayList<>();
                    int n = 0;
                    for (Object r : (List<?>) task.get("contact_user_ids")) {
                        if (n++ >= MAX_CONTACT_RESOLVE) break;
                        Long id = r == null ? null : resolver.apply(r);
                        if (id != null && id > 0 && !ids.contains(id)) ids.add(id);
                    }
                    copy.put("contact_user_ids", ids);
                }
                if (hasAssignee) {
                    // N-C: varsayılan atanan telde opak kimlik; çözülemeyen (silinmiş / geçersiz) atanan SESSİZCE düşer
                    Long id = resolver.apply(task.get("assignee_user_id"));
                    if (id != null && id > 0) copy.put("assignee_user_id", id);
                    else copy.remove("assignee_user_id");
                }
                ts.add(copy);
            }
            sec.put("tasks", ts);
            secs.add(sec);
        }
        out.put("sections", secs);
        return out;
    }

    /** Görüntülenecek gün: boş = bugün; [bugün − 3 yıl, bugün + 1 yıl] dışı alan hatası. */
    LocalDate viewDate(String raw, String field) {
        LocalDate today = svc.today();
        if (raw == null || raw.isBlank()) return today;
        LocalDate d = OnCallRoutineService.parseDate(raw, field);
        if (d.isBefore(today.minusDays(VIEW_BACK_DAYS)) || d.isAfter(today.plusDays(VIEW_AHEAD_DAYS))) {
            throw OnCallRoutineErrors.field(field, "Tarih en çok 3 yıl geriye ve 1 yıl ileriye gidebilir.",
                    "The date can go back at most 3 years and forward at most 1 year.");
        }
        return d;
    }

    /** Tarih aralığı: varsayılanlar, {@code to ≤ maxTo}, {@code from ≤ to}, ≤ 366 gün. */
    static LocalDate[] range(String from, String to, LocalDate defFrom, LocalDate defTo, LocalDate maxTo) {
        LocalDate t = to == null || to.isBlank() ? defTo : OnCallRoutineService.parseDate(to, "to");
        LocalDate f = from == null || from.isBlank() ? defFrom : OnCallRoutineService.parseDate(from, "from");
        if (t.isAfter(maxTo)) {
            throw OnCallRoutineErrors.field("to", "Bitiş tarihi en çok " + maxTo + " olabilir.",
                    "The end date can be at most " + maxTo + ".");
        }
        if (f.isAfter(t)) {
            throw OnCallRoutineErrors.field("from", "Başlangıç tarihi bitişten sonra olamaz.",
                    "The start date can't be after the end date.");
        }
        if (ChronoUnit.DAYS.between(f, t) + 1 > OnCallRoutineCodes.MAX_RANGE_DAYS) {
            throw OnCallRoutineErrors.field("from", "Aralık en çok " + OnCallRoutineCodes.MAX_RANGE_DAYS + " gün olabilir.",
                    "The range can be at most " + OnCallRoutineCodes.MAX_RANGE_DAYS + " days.");
        }
        return new LocalDate[] {f, t};
    }

    private Map<String, Object> safeItem(TeamCtx c, Perms p, LocalDate d, ItemRef ref) {
        try {
            return svc.itemOnSheet(c, p, d, ref.kind(), ref.key(), ref.taskId());
        } catch (RuntimeException e) {
            return null;
        }
    }

    static int sizeOf(Object o) {
        return o instanceof List<?> l ? l.size() : 0;
    }

    /**
     * Görsel ETag'i: kimlik + boyut + OLUŞTURMA ANI (epoch ms) — inceleme 2026-12-11 #9: kimliği yeniden kullanan geri
     * yüklenmiş bir veritabanında aynı kimlik + boyuttaki başka içerik 304 ile eski bayt olarak sunulmasın (teknik hata
     * raporu görsellerinin {@code te-img-<id>-<size>-<uploadedAt>} kuralı). Okunamayan zaman 0 yazılır.
     */
    public static String imageEtag(String prefix, Long id, long size, String createdAt) {
        long at = 0;
        if (createdAt != null) {
            try {
                at = java.time.LocalDateTime.parse(createdAt.endsWith("Z") ? createdAt.substring(0, createdAt.length() - 1)
                        : createdAt).toInstant(java.time.ZoneOffset.UTC).toEpochMilli();
            } catch (RuntimeException e) {
                at = 0;
            }
        }
        return "\"" + prefix + "-" + id + "-" + size + "-" + at + "\"";
    }

    /** {@code If-None-Match} eşleşmesi: liste, {@code *}, zayıf önek; sınırlı (≤ 1024 karakter, ≤ 32 parça). */
    static boolean etagMatches(String header, String etag) {
        if (header == null || header.isBlank() || header.length() > 1024) return false;
        String[] parts = header.split(",", 33);
        for (int i = 0; i < Math.min(parts.length, 32); i++) {
            String p = parts[i].trim();
            if ("*".equals(p)) return true;
            if (p.startsWith("W/")) p = p.substring(2);
            if (p.equals(etag)) return true;
        }
        return false;
    }

    /** Yalnız saklanan iki tür sunulur; beklenmeyen bir değer tarayıcıya "çalıştırılabilir" tür olarak gitmez. */
    static MediaType servedType(String stored) {
        if ("image/png".equals(stored)) return MediaType.IMAGE_PNG;
        if ("image/jpeg".equals(stored)) return MediaType.IMAGE_JPEG;
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    static Long userId(HttpSession session) {
        Object v = session == null ? null : session.getAttribute("userId");
        if (v instanceof Number n) return n.longValue();
        try {
            return v == null ? null : Long.valueOf(String.valueOf(v));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Actor actor(HttpSession session) {
        Object u = session == null ? null : session.getAttribute("username");
        Object dn = session == null ? null : session.getAttribute("displayName");
        String username = u == null ? null : String.valueOf(u);
        String name = dn instanceof String s && !s.isBlank() ? s : username;
        return new Actor(userId(session), name, username);
    }

    static String userKey(HttpSession session) {
        Long uid = userId(session);
        if (uid != null) return "u:" + uid;
        Object u = session.getAttribute("username");
        return u != null ? "n:" + u : "s:" + session.getId();
    }

    static ResponseEntity<Map<String, Object>> tooMany(String code, String message, long retryAfter) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("code", code);
        body.put("error", message);
        String rid = MDC.get("requestId");
        if (rid != null) body.put("request_id", rid);
        body.put("retry_after_seconds", retryAfter);
        return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter)).body(body);
    }

    static ResponseEntity<Map<String, Object>> ok(Map<String, Object> data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("timestamp", java.time.Instant.now().toString());
        return ResponseEntity.ok(body);
    }

    static ResponseEntity<Map<String, Object>> okList(List<?> data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("timestamp", java.time.Instant.now().toString());
        return ResponseEntity.ok(body);
    }

    /** Kişi başı kayan pencere sınırı (pod belleği; yük sınırı). Reddedilen istek sayılmaz; sınırlı harita. */
    static final class SlidingLimiter {
        private final int max;
        private final long windowMs;
        private final Map<String, Deque<Long>> calls = new HashMap<>();

        SlidingLimiter(int max, long windowMs) {
            this.max = max;
            this.windowMs = windowMs;
        }

        /** Hak varsa ayırır ({@code null}); yoksa kaç saniye sonra deneneceği. */
        synchronized Long reserve(String key, long now) {
            if (calls.size() > 1_000) {
                calls.values().removeIf(q -> {
                    while (!q.isEmpty() && now - q.peekFirst() >= windowMs) q.pollFirst();
                    return q.isEmpty();
                });
                if (calls.size() > 10_000) calls.clear();
            }
            Deque<Long> q = calls.computeIfAbsent(key, k -> new ArrayDeque<>());
            while (!q.isEmpty() && now - q.peekFirst() >= windowMs) q.pollFirst();
            if (q.size() >= max) {
                long ms = q.peekFirst() + windowMs - now;
                return Math.max(1L, (ms + 999) / 1000);
            }
            q.addLast(now);
            return null;
        }

        /** Sayılmaması gereken bir denemeyi geri verir (aynı damga). */
        synchronized void refund(String key, long stamp) {
            Deque<Long> q = calls.get(key);
            if (q != null) q.removeLastOccurrence(stamp);
        }
    }
}
