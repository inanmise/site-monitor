package com.sitemonitor.controller;

import com.sitemonitor.service.TodayPanelService;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * "Sizin için — bugün" (2026-09-12, #3): {@code GET /api/me/today}. Kapsam oturumdan: görüntüleme takımları
 * ({@link SessionScope#canView}); haftalık rapor sorumluluğu = kullanıcının kendi takımları (global
 * görüntüleyicide yalnız oturumdaki takım, yoksa boş — "tüm takımların raporu eksik" gürültüsü yok).
 */
@RestController
@RequestMapping("/api/me")
@RequiredArgsConstructor
public class TodayPanelController {

    private final TodayPanelService todayPanelService;
    private final com.sitemonitor.service.InboxService inboxService;
    private final com.sitemonitor.service.PermissionService permissionService;
    private final com.sitemonitor.service.OpenAlertsSummaryService openAlertsSummary;
    /** 7/24 operatörü tüm alarmları görür (AdminController.seesAllAlerts ile aynı) — alan enjeksiyonu, null-güvenli. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.noc.NocCallLogService nocCallLog;

    /**
     * İzleme menüsü rozetleri (2026-09-30): {@code GET /api/me/open-alerts} — görüş kapsamındaki açık alarmların izleme
     * türü başına özeti. Alarm Geçmişi'ni açamayan kullanıcı ({@code alerts.read/view} yok) boş özet alır — rozet
     * gidemeyeceği bir sayfayı işaret etmesin.
     *
     * <p>Performans (2026-10-01): sonuç görüş kapsamı başına kısa süre (varsayılan 15 sn) sunucuda paylaşılır;
     * {@code ?fresh=1} (alarm eylemi sonrası tazeleme) belleği atlar. HTTP yanıtı yine {@code no-store}.
     */
    @GetMapping("/open-alerts")
    public ResponseEntity<Map<String, Object>> openAlerts(HttpSession session,
                                                          @RequestParam(required = false) String fresh,
                                                          @RequestParam(required = false) String team) {
        // Panom kutu kapsamı (R3, 2026-12-10): yalnız DARALTIR — görünmeyen takım düşer, parametre yoksa bugünkü yanıt
        List<Long> scopeTeams = WidgetTeamScope.parse(team);
        boolean visible = permissionService.allows(session, "alerts.read", "view");
        boolean seesAll = SessionScope.isGlobalViewer(session) || (nocCallLog != null && nocCallLog.seesAllAlerts(session));
        boolean bypass = fresh != null && ("1".equals(fresh.trim()) || "true".equalsIgnoreCase(fresh.trim()));
        List<Long> viewTeams = SessionScope.viewTeamIdsWithGrants(session);
        List<Long> effective = scopeTeams == null ? null
                : WidgetTeamScope.visible(scopeTeams, WidgetTeamScope.byList(seesAll, viewTeams));
        Map<String, Object> data = !visible ? openAlertsSummary.build(false, List.of())
                : effective == null ? openAlertsSummary.cached(seesAll, viewTeams, bypass)   // + paylaşım (2026-10-12)
                : openAlertsSummary.cached(false, effective, bypass);
        Map<String, Object> out = new java.util.LinkedHashMap<>(data);
        out.put("visible", visible);
        if (visible && effective != null) WidgetTeamScope.annotate(out, scopeTeams, effective);
        return ResponseEntity.ok(Map.of("success", true, "data", out));
    }

    @GetMapping("/today")
    public ResponseEntity<Map<String, Object>> today(@org.springframework.web.bind.annotation.RequestParam(defaultValue = "false") boolean full,
                                                     HttpSession session) {
        List<Long> own = new ArrayList<>();
        List<Long> view = SessionScope.viewTeamIds(session);
        if (view != null) own.addAll(view);
        else if (session.getAttribute("teamId") instanceof Long tid) own.add(tid);
        // full=true: "Tümünü gör" pop-up'ı — kart başına tavan kalkar (2026-09-18).
        // Bakım satırları ("Susturulmuş ve bakımda" kartı, 2026-09-23) yalnız bakım sayfasını görebilene.
        boolean showMaintenance = permissionService.allows(session, "maintenance.view", "view");
        // Açık alarm kartı Alarm Geçmişi'ni açabilene (2026-10-22, L-H8) — /me/open-alerts ile aynı kural.
        boolean showAlerts = permissionService.allows(session, "alerts.read", "view");
        // İzleme OKUMA kapsamı (2026-10-04): 7/24 operatörünün "Bugün" kartları kurum genelidir; haftalık KENDİ takım
        // bloğu (own) üyelikten kalır. Bildirim kutusu (inbox) kişiseldir — bilerek genişlemez.
        // Performans 2026-11-06 (PF2 #5): sonuç izleme okuma kapsamı anahtarıyla kısa süre (30 sn) paylaşılır — anahtar yüklemi
        // TAM belirler (monitoringScopeKey), kendi takımları + tavan + iki izin de anahtarda.
        Map<String, Object> data = todayPanelService.cached(monitoringScopeKey(session),
                teamId -> SessionScope.canViewMonitoring(session, teamId), own,
                full ? Integer.MAX_VALUE : com.sitemonitor.service.TodayPanelService.TOP, showMaintenance, showAlerts);
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    /**
     * {@link SessionScope#canViewMonitoring} yüklemini TAM belirleyen bellek anahtarı: tüm izlemeleri gören (global
     * görüntüleyici ya da 7/24 operatörü) → {@code ALL}; aksi hâlde görüş takımları ∪ paylaşımla okunan takımlar (sıralı,
     * tekil). {@code monitoringViewTeamIds}'ten farkı: görüş listesi olmayan (null) kapsamlı oturumda da paylaşımlar anahtara
     * girer — iki farklı paylaşımı olan kullanıcı aynı anahtarı ASLA paylaşmaz.
     */
    static String monitoringScopeKey(HttpSession session) {
        if (SessionScope.seesAllMonitoring(session)) return "ALL";
        List<Long> ids = new ArrayList<>();
        List<Long> view = SessionScope.viewTeamIds(session);
        if (view != null) ids.addAll(view);
        ids.addAll(SessionScope.grantViewTeamIds(session));
        return com.sitemonitor.util.TtlMemo.scopeKey(false, ids);
    }

    /** Bildirim kutusu (2026-09-12, #2): {@code GET /api/me/inbox}. Okundu durumu istemcide (anahtar bazlı). */
    @GetMapping("/inbox")
    public ResponseEntity<Map<String, Object>> inbox(HttpSession session,
                                                     @RequestParam(defaultValue = "current") String view,
                                                     @RequestParam(defaultValue = "0") int page,
                                                     @RequestParam(defaultValue = "25") int size) {
        List<Long> own = new ArrayList<>();
        List<Long> viewIds = SessionScope.viewTeamIds(session);
        if (viewIds != null) own.addAll(viewIds);
        else if (session.getAttribute("teamId") instanceof Long tid) own.add(tid);
        // Geçmiş (2026-09-20): çözülmüş alarmlar 30 gün, sayfalı — güncel liste yalnız son 24 saati gösterir.
        if ("history".equals(view)) {
            // Kapsam ve sayfa SQL'de (2026-10-22, DATA-11) — SessionScope.canView ile aynı küme: global görüntüleyici hepsi,
            // diğerleri görüş takımları (yoksa boş).
            List<Long> scope = SessionScope.isGlobalViewer(session) ? null
                    : (viewIds == null ? List.of() : viewIds);
            var h = inboxService.history(scope, page, size);
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("success", true);
            out.put("data", h.items().stream().map(TodayPanelController::inboxItem).toList());
            out.put("total", h.total()); out.put("page", h.page()); out.put("size", h.size()); out.put("total_pages", h.totalPages());
            return ResponseEntity.ok(out);
        }
        // Sorun bildirimi haberleri (2026-09-26): kullanıcı adı OTURUMDAN; yeniden-açma haberi yalnız GLOBAL yöneticiye
        // (kapsamlı müdür "ADMIN" rolüyle gelir ama global değildir — SessionScope.isGlobalAdmin).
        Object u = session.getAttribute("username");
        var built = inboxService.buildWithStatus(teamId -> SessionScope.canView(session, teamId), own,
                        u != null ? u.toString() : null, SessionScope.isGlobalAdmin(session), weeklyContext(session),
                        taskContext(session));
        List<Map<String, Object>> items = built.items().stream().map(TodayPanelController::inboxItem).toList();
        if (built.unreadableTasks().isEmpty()) return ResponseEntity.ok(Map.of("success", true, "data", items));
        // Eklemeli (2026-12-10, D1): bazı görev türleri okunamadı — istemci "iş yok" demesin. Normal yanıt birebir aynı.
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("success", true);
        out.put("data", items);
        out.put("tasks_partial", true);
        out.put("tasks_unreadable", built.unreadableTasks());
        return ResponseEntity.ok(out);
    }

    /** Haftalık rapor onay / iade haberleri (2026-11-26, P5) — servis yoksa (dilim / elle kurulan testler) bugünkü kutu. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.WeeklyReportService weeklyReportService;

    /**
     * Kişinin haftalık rapor bağlamı: yalnız {@code weekly_reports.read/view} izni olan oturuma. Onay yetkisi P1 kuralıyla ve
     * TEMBEL (inceleme O2): kutu onu yalnız kişinin takımında onay bekleyen rapor varken sorar — o zaman da yalnız org rolü
     * (dar sorgu; fotoğraflı tam kullanıcı satırı ASLA). İade süresi ayar belleğinden. Okunamazsa null — haftalık onay / iade
     * satırı yok, kutu düşmez.
     */
    private com.sitemonitor.service.InboxService.WeeklyContext weeklyContext(HttpSession session) {
        if (weeklyReportService == null || !permissionService.allows(session, "weekly_reports.read", "view")) return null;
        try {
            com.sitemonitor.service.WeeklyReportService.Actor a = WeeklyReportController.actorOf(session);
            if (a.teamId() == null) return null;
            com.sitemonitor.service.WeeklyReportService svc = weeklyReportService;
            return new com.sitemonitor.service.InboxService.WeeklyContext(a.teamId(),
                    () -> svc.approverOfOwnTeam(a), a.isAudit(), svc.rejectedEditDays());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * "Görevlerim" bağlamı (2026-12-03, D1): her görev türü KENDİ okuma izniyle — izin yoksa o türün sorgusu atılmaz.
     * Onay: {@code tech_error_reports.read/view} + {@code tech_error_reports.approve/execute} (kişinin PO olduğu takım kuralı
     * serviste); aksiyon: {@code incidents.view/view}; nöbet: {@code oncall.read/view}; iletilen alarm: {@code alerts.read/view}
     * (bağlantı yalnız alarm okuma kapsamında). Oturumda kullanıcı kimliği yoksa null (görev yok).
     */
    private com.sitemonitor.service.InboxTaskService.Context taskContext(HttpSession session) {
        Long userId = IncidentPostmortemController.sessionUserId(session);
        if (userId == null) return null;
        boolean alertsRead = permissionService.allows(session, "alerts.read", "view");
        boolean seesAll = SessionScope.isGlobalViewer(session) || (nocCallLog != null && nocCallLog.seesAllAlerts(session));
        List<Long> readTeams = SessionScope.viewTeamIdsWithGrants(session);
        java.util.Set<Long> readSet = readTeams == null ? java.util.Set.of() : new java.util.HashSet<>(readTeams);
        return new com.sitemonitor.service.InboxTaskService.Context(userId, SessionScope.memberTeamIds(session),
                permissionService.allows(session, "tech_error_reports.read", "view")
                        && permissionService.allows(session, "tech_error_reports.approve", "execute"),
                permissionService.allows(session, "incidents.view", "view"),
                permissionService.allows(session, "oncall.read", "view"),
                alertsRead, t -> t != null && readSet.contains(t), seesAll,
                permissionService.allows(session, "reminders.read", "view"),
                permissionService.allows(session, "oncall_routines.read", "view"));
    }

    private static Map<String, Object> inboxItem(com.sitemonitor.service.InboxService.Item i) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("key", i.key()); m.put("kind", i.kind()); m.put("level", i.level()); m.put("title", i.title()); m.put("sub", i.sub());
        m.put("at", i.at()); m.put("tab", i.tab()); m.put("params", i.params());
        // 2026-09-20: takım, başlangıç/bitiş (süre arayüzde canlı), izlemeye git
        m.put("team_id", i.teamId()); m.put("team_name", i.teamName());
        m.put("started_at", i.startedAt()); m.put("ended_at", i.endedAt());
        m.put("monitor_tab", i.monitorTab()); m.put("monitor_params", i.monitorParams()); m.put("monitor_name", i.monitorName());
        return m;
    }
}
