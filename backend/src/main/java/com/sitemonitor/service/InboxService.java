package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.model.WeakAlgorithmException;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.repository.WeakAlgorithmExceptionRepository;
import com.sitemonitor.repository.WeeklyReportRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.model.Team;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.WeekFields;
import java.util.*;
import java.util.function.Predicate;

/**
 * Bildirim kutusu (2026-09-12, zenginleştirme #2): dört ayrı sekmeye dağılan "haber"leri tek listede toplar —
 * açık alarmlar, son 24 saatte çözülenler, aktif / 24 saat içinde başlayacak bakım pencereleri, bugün son
 * giriş günüyse eksik haftalık rapor, süresi dolan zayıf-algoritma istisnası. Okundu durumu İSTEMCİDE
 * (localStorage, anahtar = {@code key}); sunucu yalnız kararlı anahtar üretir. Kapsam çağıranın predicate'i.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InboxService {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    static final int MAX_ITEMS = 60;

    private final AlertEventRepository alertEventRepo;
    private final CertificateInventoryRepository inventoryRepo;
    private final MaintenanceWindowRepository maintenanceRepo;
    private final MaintenanceService maintenanceService;
    private final WeakAlgorithmExceptionRepository exceptionRepo;
    private final WeeklyReportRepository weeklyReportRepo;
    private final AppSettingsService appSettings;
    // 2026-09-20 zenginleştirme (kullanıcı bildirimi): takım adı, başlangıç/süre, izlemeye git, geçmiş.
    // Yapıcıya @Lazy/optional eklemek yerine alan enjeksiyonu: mevcut 7-arg yapıcı (test) olduğu gibi kalır.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TeamRepository teamRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MonitorRefResolver monitorRefResolver;
    // Sorun bildirimi konuşma dizisi (2026-09-26): yönetici yanıtı / durum geçişi → bildirene; yeniden açma → global
    // yöneticiye. Aynı alan-enjeksiyonu deseni (7-arg yapıcı testte olduğu gibi kalır).
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.IssueReportCommentRepository issueCommentRepo;
    // "Görevlerim" (2026-12-03, D1 günlük akış): kişiye düşen işler + bana / takımıma iletilen açık alarmlar. Alan
    // enjeksiyonu (7-arg yapıcı testte olduğu gibi kalır); yoksa görev satırı yok.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private InboxTaskService taskService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.sitemonitor.service.forward.AlertForwardRouting> forwardRoutingProvider;
    private volatile com.sitemonitor.service.forward.AlertForwardRouting forwardRouting;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** Test kancaları. */
    void setTaskService(InboxTaskService t) { this.taskService = t; }
    void setForwardRouting(com.sitemonitor.service.forward.AlertForwardRouting r) { this.forwardRouting = r; }

    /** İletim yönlendirmesi — yoksa null (iletim satırı yok). Yalnız bellek okur ({@code anyLive} / {@code targetsFor}). */
    private com.sitemonitor.service.forward.AlertForwardRouting forwardRouting() {
        var r = forwardRouting;
        if (r != null) return r;
        var p = forwardRoutingProvider;
        if (p == null) return null;
        try { r = p.getIfAvailable(); } catch (Exception e) { return null; }
        if (r != null) forwardRouting = r;
        return r;
    }

    /**
     * Kurum geneli ham verinin bellek penceresi (ms) — performans 2026-11-06 (PF2 #1). Zil her kullanıcıda dakikada bir
     * yoklanıyor; her çağrı envanteri, takımları, TÜM açık alarmları, son 24 saatte çözülenleri, bakım pencerelerini,
     * istisnaları ve izleme tablolarını okuyordu (7–17 sorgu). Artık bu KULLANICIDAN BAĞIMSIZ kısım ({@link OrgInbox}) pod
     * başına en çok bu kadar paylaşılır; kapsam süzgeci (görüş takımı / görünür envanter) HER çağrıda bellekte uygulanır —
     * kullanıcılar arası sızıntı yok. Zaman kesimleri (24 sa çözülen penceresi, bakımın "şimdi aktif / 24 sa içinde",
     * dolmuş istisna günü) de çağrı anında hesaplanır. Bir bloğu okunamayan görüntü saklanmaz (bir sonraki çağrı yeniden
     * okur). 0 → kapalı (elle kurulan birim testlerinin varsayılanı: her çağrı okur).
     */
    @org.springframework.beans.factory.annotation.Value("${site.monitor.inbox.cache-ms:15000}")
    long cacheMs;

    /** Final değil: birim testi saat enjekte edilmiş bellekle değiştirir. */
    private com.sitemonitor.util.TtlMemo<OrgInbox> orgMemo = new com.sitemonitor.util.TtlMemo<>(4);

    /** Bu pod'daki kurum geneli belleği düşürür (kendi alarm eylemi sonrası — {@code AdminController}). */
    public void invalidateLocal() { orgMemo.clear(); }
    static final int HISTORY_DAYS = 30;
    static final int HISTORY_SIZE_MAX = 100;
    /** Sorun bildirimi haberleri: son {@value} gün, en çok {@link #ISSUE_ITEMS_MAX} satır. */
    static final int ISSUE_DAYS = 30;
    static final int ISSUE_ITEMS_MAX = 20;
    /** Sorun bildirimi sayfası sekmesi + derin bağlantı anahtarı (useUrlQuerySync PAGE_STATE_PREFIXES 'ir_'). */
    static final String ISSUE_TAB = "login-issues";
    static final String ISSUE_PARAM = "ir_id";

    /**
     * Bildirim satırı. {@code startedAt}/{@code endedAt}: alarmın açıldığı / çözüldüğü an (UTC ISO) — süre arayüzde
     * canlı hesaplanır; {@code teamId}/{@code teamName}: hangi takıma ait; {@code monitorTab}/{@code monitorParams}:
     * "İzlemeye git" derin bağlantısı (alarm sekmesinden ayrı). Eski 8-arg yapıcı korunur (yardımcı alanlar null).
     */
    public record Item(String key, String kind, String level, String title, String sub, String at, String tab, Map<String, Object> params,
                       Long teamId, String teamName, String startedAt, String endedAt, String monitorTab, Map<String, Object> monitorParams, String monitorName) {
        public Item(String key, String kind, String level, String title, String sub, String at, String tab, Map<String, Object> params) {
            this(key, kind, level, title, sub, at, tab, params, null, null, null, null, null, null, null);
        }
        Item withTeam(Long teamId, String teamName) {
            return new Item(key, kind, level, title, sub, at, tab, params, teamId, teamName, startedAt, endedAt, monitorTab, monitorParams, monitorName);
        }
    }

    /** Geçmiş sayfası: çözülmüş alarmlar (son {@value #HISTORY_DAYS} gün), çözülme zamanına göre yeniden eskiye. */
    public record HistoryPage(List<Item> items, long total, int page, int size) {
        public int totalPages() { return size <= 0 ? 0 : (int) Math.ceil(total / (double) size); }
    }

    private Map<Long, String> teamNames() {
        Map<Long, String> m = new HashMap<>();
        if (teamRepo == null) return m;
        try { for (Team t : teamRepo.findAll()) if (t.getId() != null) m.put(t.getId(), t.getName()); } catch (Exception e) { log.debug("inbox: takımlar okunamadı: {}", e.toString()); }
        return m;
    }

    private Map<Long, MonitorRefResolver.Ref> monitorRefs(List<AlertEvent> events) {
        if (monitorRefResolver == null || events.isEmpty()) return Map.of();
        try { return monitorRefResolver.resolve(events); } catch (Exception e) { log.debug("inbox: izleme çözümü düştü: {}", e.toString()); return Map.of(); }
    }

    /** Alarm olayı → satır (açık ya da çözülmüş); takım, başlangıç/bitiş ve izleme bağlantısıyla. */
    private Item alertItem(AlertEvent e, boolean resolved, Map<Long, String> teamNames, Map<Long, MonitorRefResolver.Ref> refs) {
        String title = e.getDomain() != null ? e.getDomain() : String.valueOf(e.getAlertType());
        MonitorRefResolver.Ref ref = refs.get(e.getId());
        String key = resolved ? "resolved:" + e.getId() + ":" + e.getResolvedAt() : "alert:" + e.getId();
        return new Item(key, resolved ? "alert_resolved" : "alert_open", resolved ? "OK" : e.getAlertLevel(), title, e.getAlertType(),
                resolved ? e.getResolvedAt() : e.getCreatedAt(), "alerthistory", alertParams(e, resolved),
                e.getTeamId(), e.getTeamId() != null ? teamNames.get(e.getTeamId()) : null,
                e.getCreatedAt(), resolved ? e.getResolvedAt() : null,
                ref != null ? ref.tab() : null, ref != null ? MonitorRefResolver.paramsFor(ref, e.getDomain()) : null,
                ref != null ? ref.name() : null);
    }

    /**
     * Geçmiş (2026-09-20): son {@value #HISTORY_DAYS} günde çözülen alarmlar, sayfalı — bildirim kutusunda geriye
     * dönük bakış (güncel liste yalnız son 24 saati gösterir).
     */
    public HistoryPage history(Predicate<Long> canViewTeam, int page, int size) {
        int p = Math.max(0, page), s = Math.max(1, Math.min(size, HISTORY_SIZE_MAX));
        Instant now = Instant.now();
        Set<String> domains = visibleDomains(canViewTeam);
        List<AlertEvent> resolvedAll = new ArrayList<>();
        try {
            // Açılış tarihinden BAĞIMSIZ (2026-10-22, DATA-11): eskiden son 60 günde AÇILAN alarmlar okunuyordu — 60 günden
            // önce açılıp bu ay çözülen (ör. 60 gün önceden uyaran sertifika alarmı) geçmişte hiç görünmüyordu.
            String since = ISO.format(now.minus(HISTORY_DAYS, ChronoUnit.DAYS));
            for (AlertEvent e : alertEventRepo.findByResolvedAtGreaterThanEqual(since)) {
                if (!Boolean.TRUE.equals(e.getResolved()) || e.getResolvedAt() == null || e.getResolvedAt().compareTo(since) < 0) continue;
                if (!visible(e, canViewTeam, domains)) continue;
                resolvedAll.add(e);
            }
        } catch (Exception ex) { log.debug("inbox: geçmiş düştü: {}", ex.toString()); }
        resolvedAll.sort(RESOLVED_NEWEST_FIRST);
        int from = Math.min(p * s, resolvedAll.size()), to = Math.min(from + s, resolvedAll.size());
        List<AlertEvent> slice = resolvedAll.subList(from, to);
        Map<Long, String> teamNames = teamNames();
        Map<Long, MonitorRefResolver.Ref> refs = monitorRefs(slice);
        List<Item> items = new ArrayList<>();
        for (AlertEvent e : slice) items.add(alertItem(e, true, teamNames, refs));
        return new HistoryPage(items, resolvedAll.size(), p, s);
    }

    /** Çözülme anı yeniden eskiye; eşitlikte kimlik azalan (sayfalar arası kararlı). */
    private static final Comparator<AlertEvent> RESOLVED_NEWEST_FIRST = (a, b) -> {
        int c = String.valueOf(b.getResolvedAt()).compareTo(String.valueOf(a.getResolvedAt()));
        if (c != 0) return c;
        return Long.compare(b.getId() == null ? 0L : b.getId(), a.getId() == null ? 0L : a.getId());
    };

    /**
     * Geçmiş — SQL'de sayfalanmış (2026-10-22, DATA-11): kapsam (damgalı takım ya da görülebilir AKTİF envanterin SY / UG
     * takımı) ve sayfa veritabanında; 30 günlük çözülmüş alarmların TAMAMI belleğe alınmaz. {@code scope} null = global
     * görüntüleyici (hepsi). Sıra çözülme anı + kimlik (eşitlikte kararlı).
     */
    public HistoryPage history(List<Long> scope, int page, int size) {
        int p = Math.max(0, page), s = Math.max(1, Math.min(size, HISTORY_SIZE_MAX));
        String since = ISO.format(Instant.now().minus(HISTORY_DAYS, ChronoUnit.DAYS));
        boolean scoped = scope != null;
        List<Long> scopeList = scoped && !scope.isEmpty() ? scope : List.of(-1L);
        org.springframework.data.domain.Page<AlertEvent> pg;
        try {
            pg = alertEventRepo.findResolvedHistory(since, scoped, scopeList, org.springframework.data.domain.PageRequest.of(p, s));
        } catch (Exception ex) {
            log.debug("inbox: geçmiş düştü: {}", ex.toString());
            return new HistoryPage(List.of(), 0, p, s);
        }
        if (pg == null) return new HistoryPage(List.of(), 0, p, s);
        List<AlertEvent> slice = pg.getContent();
        Map<Long, String> teamNames = teamNames();
        Map<Long, MonitorRefResolver.Ref> refs = monitorRefs(slice);
        List<Item> items = new ArrayList<>();
        for (AlertEvent e : slice) items.add(alertItem(e, true, teamNames, refs));
        return new HistoryPage(items, pg.getTotalElements(), p, s);
    }

    /**
     * Görülebilir aktif envanter alanları (2026-10-22, ALERTS-3 / DATA-5): SY ya da UG takımı görülebilen kayıt. Eskiden
     * yalnız SY sorulurdu — UG takımı kendine postalanan sertifika alarmını bildirim kutusunda göremiyordu.
     */
    private Set<String> visibleDomains(Predicate<Long> canViewTeam) {
        return visibleDomains(canViewTeam, activeInventory());
    }

    /**
     * Aktif envanter (alan adı, SY, UG) — dar sütunlar (performans 2026-11-06: tam varlık listesi gerekmiyordu). Okunamazsa
     * {@code null} (çağıran boş küme sayar; kurum görüntüsü saklanmaz).
     */
    private List<Object[]> activeInventory() {
        try { return inventoryRepo.findActiveDomainTeams(); }
        catch (Exception e) { log.debug("inbox: envanter okunamadı: {}", e.toString()); return null; }
    }

    /** SY ya da UG takımı görülebilen AKTİF envanter alanları — satırlar {@code [domain, teamId, ugTeamId]}. */
    private static Set<String> visibleDomains(Predicate<Long> canViewTeam, List<Object[]> inventory) {
        Set<String> domains = new HashSet<>();
        if (inventory == null) return domains;
        for (Object[] r : inventory) {
            if (r == null || r.length == 0) continue;
            Long team = r.length > 1 ? asLong(r[1]) : null;
            Long ug = r.length > 2 ? asLong(r[2]) : null;
            if (canViewTeam.test(team) || (ug != null && canViewTeam.test(ug))) domains.add((String) r[0]);
        }
        return domains;
    }

    private static Long asLong(Object o) { return o instanceof Number n ? n.longValue() : null; }

    /**
     * Bildirim kutusu + sorun bildirimi haberleri (2026-09-26). {@code username}: bildirenin kendi raporlarına gelen
     * yönetici yanıtı / durum geçişi; {@code globalAdmin}: bildirenin yorumuyla yeniden açılan raporlar (yalnız global
     * yönetici — kapsamlı müdür değil). İki-arg {@link #build(Predicate, List)} eski davranışıyla kalır (testler).
     */
    public List<Item> build(Predicate<Long> canViewTeam, List<Long> ownTeamIds, String username, boolean globalAdmin) {
        return build(canViewTeam, ownTeamIds, username, globalAdmin, null);
    }

    /** {@link #build(Predicate, List, String, boolean)} + haftalık rapor onay / iade satırları (P5; {@code weekly} null = yok). */
    public List<Item> build(Predicate<Long> canViewTeam, List<Long> ownTeamIds, String username, boolean globalAdmin,
                            WeeklyContext weekly) {
        List<Item> out = new ArrayList<>(build(canViewTeam, ownTeamIds, weekly));
        List<Item> issues = issueItems(username, globalAdmin);
        if (issues.isEmpty()) return out;
        out.addAll(issues);
        sortItems(out);
        return out.size() > MAX_ITEMS ? out.subList(0, MAX_ITEMS) : out;
    }

    /**
     * {@link #build(Predicate, List, String, boolean, WeeklyContext)} + "Görevlerim" (2026-12-03, D1): onayımı bekleyen raporlar,
     * gecikmiş aksiyonlarım, 24 saat içinde başlayacak nöbetim ve bana / takımıma iletilen açık alarmlar ({@code tasks} null =
     * yok). Görev satırları kutunun alarm tavanına ({@link #MAX_ITEMS}) TAKILMAZ — çok açık alarm görevleri sayfa dışına
     * itmesin; her görev türü kendi tavanıyla ({@link InboxTaskService#MAX_PER_KIND}) gelir.
     */
    public List<Item> build(Predicate<Long> canViewTeam, List<Long> ownTeamIds, String username, boolean globalAdmin,
                            WeeklyContext weekly, InboxTaskService.Context tasks) {
        return buildWithStatus(canViewTeam, ownTeamIds, username, globalAdmin, weekly, tasks).items();
    }

    /**
     * Kutu satırları + OKUNAMAYAN görev türleri (2026-12-10, D1 "bilinmeyen ≠ yok"). {@code unreadableTasks} boşsa yanıt
     * bugünküyle birebir; doluysa istemci "iş yok" demez ("bazı görevler okunamadı" + yeniden dene).
     */
    public record Built(List<Item> items, List<String> unreadableTasks) {
        public Built {
            items = items == null ? List.of() : items;
            unreadableTasks = unreadableTasks == null ? List.of() : List.copyOf(new java.util.LinkedHashSet<>(unreadableTasks));
        }
    }

    public Built buildWithStatus(Predicate<Long> canViewTeam, List<Long> ownTeamIds, String username, boolean globalAdmin,
                                 WeeklyContext weekly, InboxTaskService.Context tasks) {
        List<Item> base = build(canViewTeam, ownTeamIds, username, globalAdmin, weekly);
        if (tasks == null || tasks.userId() == null) return new Built(base, List.of());
        List<Item> extra = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        try { extra.addAll(forwardItems(canViewTeam, tasks)); }
        catch (Exception ex) {
            log.debug("inbox: iletilen alarmlar düştü: {}", ex.toString());
            unreadable.add("forward_received");
        }
        if (taskService != null) {
            try {
                InboxTaskService.Outcome o = taskService.read(tasks);
                extra.addAll(o.items());
                unreadable.addAll(o.unreadable());
            } catch (Exception ex) {
                log.debug("inbox: görevler düştü: {}", ex.toString());
                if (tasks.approvals()) unreadable.add("approval_pending");
                if (tasks.actions()) unreadable.add("action_overdue");
                if (tasks.oncall()) unreadable.add("oncall_upcoming");
            }
        }
        if (extra.isEmpty()) return new Built(base, unreadable);
        List<Item> all = new ArrayList<>(base);
        all.addAll(extra);
        sortItems(all);
        // Görev satırları tavana sayılmaz; görev dışı satırlar MAX_ITEMS ile sınırlı kalır (sıra korunur).
        List<Item> out = new ArrayList<>();
        int others = 0;
        for (Item i : all) {
            if (isTask(i)) { out.add(i); continue; }
            if (others++ < MAX_ITEMS) out.add(i);
        }
        return new Built(out, unreadable);
    }

    static boolean isTask(Item i) {
        return i != null && InboxTaskService.KINDS.contains(i.kind());
    }

    /**
     * Bana / takımıma iletilen AÇIK alarmlar — kurum belleğindeki iletim alıcılarından, kişiye göre süzülür: alıcı takımın
     * üyesiyim ve (iletim tüm takıma ya da seçilen üyeler arasındayım). Kutuda zaten "açık alarm" olarak görünen alarm (kişi
     * onu kendi kapsamından görüyor) tekrar listelenmez. Bağlantı yalnız kişi alarmı okuyabiliyorsa (7/24 konsolu, global
     * görüntüleyici ya da sahip takımlardan biri okuma + paylaşım kapsamında); değilse bilgi satırı.
     */
    List<Item> forwardItems(Predicate<Long> canViewTeam, InboxTaskService.Context ctx) {
        if (ctx == null || !ctx.forwards() || ctx.userId() == null || ctx.memberTeamIds().isEmpty()) return List.of();
        var routing = forwardRouting();
        if (routing == null || !safeAnyLive(routing)) return List.of();
        OrgInbox org = orgInbox(Instant.now());
        // Açık alarm bloğu okunamadı: iletilen alarm var mı BİLİNMİYOR — "yok" değil (çağıran türü okunamadı sayar)
        if (org.open() == null) throw new IllegalStateException("açık alarmlar okunamadı");
        Set<String> domains = visibleDomains(canViewTeam, org.inventory());
        Set<Long> mine = new HashSet<>(ctx.memberTeamIds());
        Map<Long, String> teamNames = org.teamNames();
        List<Item> out = new ArrayList<>();
        for (AlertRow r : org.open()) {
            if (out.size() >= InboxTaskService.MAX_PER_KIND) break;
            if (r.forwards().isEmpty()) continue;
            ForwardRecipient hit = null;
            for (ForwardRecipient f : r.forwards()) {
                if (!mine.contains(f.teamId())) continue;
                if (f.wholeTeam() || f.memberUserIds().contains(ctx.userId())) { hit = f; break; }
            }
            if (hit == null) continue;
            if (visible(r.teamId(), r.domain(), canViewTeam, domains)) continue;   // zaten "açık alarm" satırı var
            Item a = r.item();
            boolean readable = ctx.seesAllAlerts() || r.owners().stream().anyMatch(ctx.canReadAlertTeam());
            Object alertId = a.params() == null ? null : a.params().get("alert");
            Long ownerTeam = r.owners().isEmpty() ? null : r.owners().iterator().next();
            String ownerName = !hit.ownerTeamNames().isEmpty() ? String.join(", ", hit.ownerTeamNames())
                    : (ownerTeam == null ? null : teamNames.get(ownerTeam));
            Map<String, Object> params = readable && alertId != null ? Map.of("alert", alertId) : Map.of();
            out.add(new Item("fwd:" + alertId + ":" + hit.teamId(), "forward_received", a.level(), a.title(), a.sub(), a.at(),
                    readable ? "alerthistory" : null, params, ownerTeam, ownerName, a.startedAt(), null, null, null, null));
        }
        return out;
    }

    /**
     * Sorun bildirimi satırları — kalıcı bildirim tablosu YOK: her satır konuşma dizisindeki bir yönetici hareketinden
     * (herkese açık yanıt ya da durum geçişi) türer; anahtar satır kimliğidir ({@code issue:<commentId>}) → her yönetici
     * eylemi tam BİR kez haber olur, bildirenin kendi yorumu ve iç notlar hiç olmaz. Derin bağlantı: raporu doğrudan açar.
     */
    List<Item> issueItems(String username, boolean globalAdmin) {
        List<Item> out = new ArrayList<>();
        if (issueCommentRepo == null) return out;
        String since = ISO.format(Instant.now().minus(ISSUE_DAYS, ChronoUnit.DAYS));
        if (username != null && !username.isBlank()) {
            try {
                int n = 0;
                for (Object[] row : issueCommentRepo.findAdminActivityForReporter(username.strip().toLowerCase(Locale.ROOT), since)) {
                    if (n++ >= ISSUE_ITEMS_MAX) break;
                    com.sitemonitor.model.IssueReportComment c = (com.sitemonitor.model.IssueReportComment) row[0];
                    com.sitemonitor.model.LoginIssueReport r = (com.sitemonitor.model.LoginIssueReport) row[1];
                    boolean status = com.sitemonitor.model.IssueReportComment.KIND_STATUS.equals(c.getKind());
                    String kind = status ? "issue_status_" + String.valueOf(c.getBody()).toLowerCase(Locale.ROOT) : "issue_reply";
                    String level = status && LoginIssueService.RESOLVED.equals(c.getBody()) ? "OK" : "INFO";
                    String sub = status ? (LoginIssueService.RESOLVED.equals(c.getBody()) ? excerpt(r.getResolutionNote()) : null)
                                        : excerpt(c.getBody());
                    out.add(new Item("issue:" + c.getId(), kind, level, LoginIssueService.refCode(r), sub, c.getCreatedAt(),
                            ISSUE_TAB, Map.of(ISSUE_PARAM, r.getId())));
                }
            } catch (Exception ex) { log.debug("inbox: sorun bildirimi yanıtları düştü: {}", ex.toString()); }
        }
        if (globalAdmin) {
            try {
                int n = 0;
                for (Object[] row : issueCommentRepo.findReopensSince(since)) {
                    if (n++ >= ISSUE_ITEMS_MAX) break;
                    com.sitemonitor.model.IssueReportComment c = (com.sitemonitor.model.IssueReportComment) row[0];
                    com.sitemonitor.model.LoginIssueReport r = (com.sitemonitor.model.LoginIssueReport) row[1];
                    Map<String, Object> params = new LinkedHashMap<>();
                    params.put(ISSUE_PARAM, r.getId());
                    params.put("ir_view", "all");   // yönetici ekranı: "Tüm bildirimler" sekmesi
                    out.add(new Item("issue:" + c.getId(), "issue_reopened", "WARNING", LoginIssueService.refCode(r),
                            r.getUsername(), c.getCreatedAt(), ISSUE_TAB, params));
                }
            } catch (Exception ex) { log.debug("inbox: yeniden açılan bildirimler düştü: {}", ex.toString()); }
        }
        return out;
    }

    private static String excerpt(String s) {
        if (s == null || s.isBlank()) return null;
        String one = s.strip().replaceAll("\\s+", " ");
        return one.length() > 90 ? one.substring(0, 90) + "…" : one;
    }

    private static void sortItems(List<Item> out) {
        out.sort((a, b) -> {
            int c = Integer.compare(rank(b), rank(a));
            if (c != 0) return c;
            return String.valueOf(b.at()).compareTo(String.valueOf(a.at()));
        });
    }

    public List<Item> build(Predicate<Long> canViewTeam, List<Long> ownTeamIds) {
        return build(canViewTeam, ownTeamIds, (WeeklyContext) null);
    }

    public List<Item> build(Predicate<Long> canViewTeam, List<Long> ownTeamIds, WeeklyContext weekly) {
        List<Item> out = new ArrayList<>();
        Instant now = Instant.now();
        OrgInbox org = orgInbox(now);
        Set<String> domains = visibleDomains(canViewTeam, org.inventory());
        Map<Long, String> teamNames = org.teamNames();

        // Açık alarmlar — hedef: Alarm Geçmişi (alerthistory). "Uyarılar" SERTİFİKA uyarıları sayfasıdır ve alarm olayını
        // tanımaz; bildirim oraya gidince kullanıcı tıkladığı alarmı bulamıyordu (2026-09-16 kullanıcı bildirimi). Artık:
        // açık sekmesi + tipe süzme + olay kimliği (arayüz grubu açar, kartı vurgular ve kaydırır).
        if (org.open() != null) {
            for (AlertRow r : org.open()) if (visible(r.teamId(), r.domain(), canViewTeam, domains)) out.add(r.item());
        }
        // Son 24 saatte çözülenler — pencere ÇAĞRI anından (bellekteki liste daha geniş bir kesimle okunmuş olabilir).
        if (org.resolved() != null) {
            String since = ISO.format(now.minus(24, ChronoUnit.HOURS));
            for (AlertRow r : org.resolved()) {
                if (r.resolvedAt() == null || r.resolvedAt().compareTo(since) < 0) continue;
                if (visible(r.teamId(), r.domain(), canViewTeam, domains)) out.add(r.item());
            }
        }

        // Bakım pencereleri: aktif ya da 24 saat içinde başlayacak (zaman kesimi çağrı anında)
        if (org.windows() != null) {
            try {
                Instant horizon = now.plus(24, ChronoUnit.HOURS);
                for (MaintenanceWindow w : org.windows()) {
                    if (w.getTeamId() != null && !canViewTeam.test(w.getTeamId())) continue;
                    if (maintenanceService.isActiveAt(w, now)) {
                        out.add(new Item("maint:" + w.getId() + ":active", "maintenance_active", "INFO", w.getName(), null, w.getStartAt(), "maintenance", Map.of("window", w.getId()))
                                .withTeam(w.getTeamId(), w.getTeamId() != null ? teamNames.get(w.getTeamId()) : null));
                        continue;
                    }
                    String next = maintenanceService.nextOccurrence(w, now);
                    if (next == null) continue;
                    Instant n = Instant.parse(next.endsWith("Z") ? next : next + "Z");
                    if (n.isBefore(horizon))
                        out.add(new Item("maint:" + w.getId() + ":" + next, "maintenance_soon", "INFO", w.getName(), null, next, "maintenance", Map.of("window", w.getId()))
                                .withTeam(w.getTeamId(), w.getTeamId() != null ? teamNames.get(w.getTeamId()) : null));
                }
            } catch (Exception ex) { log.debug("inbox: bakım pencereleri düştü: {}", ex.toString()); }
        }

        // Haftalık rapor: bugün son giriş günü ve kendi takımının raporu eksikse (kullanıcıya özgü — bellekte DEĞİL)
        try {
            WeeklyReportDeadline d = WeeklyReportDeadline.resolve(appSettings);
            LocalDate today = LocalDate.now(IST);
            if (today.getDayOfWeek() == d.day() && ownTeamIds != null) {
                int year = today.get(WeekFields.ISO.weekBasedYear()), week = today.get(WeekFields.ISO.weekOfWeekBasedYear());
                for (Long tid : ownTeamIds) {
                    if (tid == null) continue;
                    // P5: modülü kapalı (ya da pasif) olduğu BİLİNEN takımda "rapor eksik" haberi yok — takım sayfayı bile göremez
                    if (org.weeklyOffTeams() != null && org.weeklyOffTeams().contains(tid)) continue;
                    String status = weeklyReportRepo.findByTeamIdAndReportYearAndWeekNo(tid, year, week).map(WeeklyReport::getStatus).orElse("MISSING");
                    if ("MISSING".equals(status) || "DRAFT".equals(status) || "REJECTED".equals(status))
                        out.add(new Item("weekly:" + tid + ":" + year + "-" + week, "weekly_due", "WARNING", "W" + week, status + " · " + d.timeText(),
                                today + "T" + d.timeText() + ":00", "weeklyreports", Map.of("team", tid, "w_week", week))   // w_week: sayfa o haftaya süzer (2026-09-13)
                                .withTeam(tid, teamNames.get(tid)));
                }
            }
        } catch (Exception ex) { log.debug("inbox: haftalık rapor düştü: {}", ex.toString()); }

        // Onayımı bekleyen / iade edilen haftalık raporlar (P5) — kurum belleğinden, süzgeç bellekte
        try { weeklyItems(org, weekly, now, out); }
        catch (Exception ex) { log.debug("inbox: haftalık onay / iade satırları düştü: {}", ex.toString()); }
        // Rapor başına TEK öğe (inceleme D8): bu haftanın raporu iade edildiyse "iade edildi" öğesi kazanır — aynı takım /
        // hafta için "rapor zamanı" (weekly_due) öğesi düşer.
        dropDueShadowedByRejected(out);

        // Süresi dolan istisnalar (gün kesimi çağrı anında)
        if (org.exceptions() != null) {
            String today = LocalDate.now(IST).toString();
            for (WeakAlgorithmException ex : org.exceptions()) {
                if (ex.getDomain() == null || !domains.contains(ex.getDomain()) || ex.getUntil() == null || ex.getUntil().compareTo(today) >= 0) continue;
                out.add(new Item("exception:" + ex.getDomain() + ":" + ex.getUntil(), "exception_expired", "WARNING", ex.getDomain(), ex.getReason(), ex.getUntil() + "T00:00:00", "weakalgo", Map.of()));
            }
        }

        out.sort((a, b) -> {
            int c = Integer.compare(rank(b), rank(a));
            if (c != 0) return c;
            return String.valueOf(b.at()).compareTo(String.valueOf(a.at()));
        });
        return out.size() > MAX_ITEMS ? out.subList(0, MAX_ITEMS) : out;
    }

    // ── Kurum geneli ham veri (performans 2026-11-06, PF2 #1) ─────────────────────────────────────────────────────────

    /** Bir alarmın KULLANICIDAN BAĞIMSIZ satırı (takım adı + izleme bağlantısı dahil) ve görünürlük ipuçları. */
    record AlertRow(Item item, Long teamId, String domain, String resolvedAt, List<ForwardRecipient> forwards, Set<Long> owners) {
        AlertRow(Item item, Long teamId, String domain, String resolvedAt) {
            this(item, teamId, domain, resolvedAt, List.of(), Set.of());
        }
        AlertRow {
            forwards = forwards == null ? List.of() : List.copyOf(forwards);
            owners = owners == null ? Set.of() : Set.copyOf(owners);
        }
    }

    /**
     * Açık alarmın İLETİLDİĞİ alıcı takım (2026-12-03, D1 "Görevlerim") — kurum belleğinde, yönlendirmenin şu anki hâlinden
     * ({@link com.sitemonitor.service.forward.AlertForwardRouting#targetsFor}, yalnız bellek). {@code wholeTeam}: takımın tüm
     * üyelerine; değilse yalnız {@code memberUserIds}. Sahip takım adları "kimden" bilgisi için.
     */
    record ForwardRecipient(long teamId, boolean wholeTeam, List<Long> memberUserIds, List<String> ownerTeamNames) {
        ForwardRecipient {
            memberUserIds = memberUserIds == null ? List.of() : List.copyOf(memberUserIds);
            ownerTeamNames = ownerTeamNames == null ? List.of() : List.copyOf(ownerTeamNames);
        }
    }

    /**
     * Kurum geneli bildirim kutusu girdileri — hiçbiri kullanıcıya göre süzülmemiş. {@code null} blok = okunamadı (o blok
     * listede yok, eski davranış: her blok kendi try/catch'inde). {@code complete} değilse görüntü saklanmaz.
     */
    record OrgInbox(List<Object[]> inventory, Map<Long, String> teamNames, List<AlertRow> open, List<AlertRow> resolved,
                    List<MaintenanceWindow> windows, List<WeakAlgorithmException> exceptions, boolean complete,
                    Set<Long> weeklyOffTeams, List<WeeklyOpenRow> weeklyOpen) {
        /** Haftalık rapor blokları olmadan (eski 7-arg biçim — testler): kapalı takım bilinmiyor, açık rapor yok. */
        OrgInbox(List<Object[]> inventory, Map<Long, String> teamNames, List<AlertRow> open, List<AlertRow> resolved,
                 List<MaintenanceWindow> windows, List<WeakAlgorithmException> exceptions, boolean complete) {
            this(inventory, teamNames, open, resolved, windows, exceptions, complete, null, null);
        }
    }

    /**
     * Onay bekleyen ya da yakın zamanda iade edilmiş haftalık rapor (2026-11-26, P5) — KURUM GENELİ, dar sütunlar; kişiye göre
     * süzme çağrıda ({@link WeeklyContext}).
     */
    record WeeklyOpenRow(Long id, Long teamId, Integer year, Integer week, String status, String submittedAt,
                         String submittedBy, String rejectedAt, String rejectedBy) {}

    /**
     * Kişinin haftalık rapor bağlamı (P5): birincil takımı, o takımın onaylayıcısı mı (P1 kuralı — global yönetici dahil),
     * AUDIT mi ve iade süresi (gün). {@code null} bağlam = haftalık onay / iade satırları yok (bugünkü davranış).
     */
    public record WeeklyContext(Long primaryTeamId, java.util.function.BooleanSupplier approverCheck, boolean audit, int graceDays) {
        /** Önceden bilinen onay yetkisiyle (testler / eski çağıranlar). */
        public WeeklyContext(Long primaryTeamId, boolean approver, boolean audit, int graceDays) {
            this(primaryTeamId, approver ? () -> true : () -> false, audit, graceDays);
        }

        /**
         * Kişi birincil takımının onaylayıcısı mı — TEMBEL (inceleme O2): {@link InboxService} yalnız takımda onay bekleyen
         * rapor varken ve en çok bir kez sorar; yoklama başına kullanıcı satırı okunmaz. Hata / yok → false.
         */
        public boolean approver() {
            try {
                return approverCheck != null && approverCheck.getAsBoolean();
            } catch (RuntimeException e) {
                return false;
            }
        }
    }

    /** Açık haftalık rapor satır tavanı (kurum geneli, en yeni önce). */
    static final int WEEKLY_OPEN_MAX = 500;

    private OrgInbox orgInbox(Instant now) {
        return orgMemo.get("org", cacheMs, false, () -> loadOrgInbox(now), o -> o.complete() ? Long.MAX_VALUE : 0L);
    }

    /** Tek seferlik kurum okuması — bloklar bağımsız düşer (eski davranış). */
    OrgInbox loadOrgInbox(Instant now) {
        boolean complete = true;
        List<Object[]> inventory = activeInventory();
        if (inventory == null) complete = false;
        Map<Long, String> teamNames = new HashMap<>();
        Set<Long> weeklyOff = null;   // null = bilinmiyor (takımlar okunamadı / depo yok) → süzgeç yok, bugünkü davranış
        if (teamRepo != null) {
            try {
                Set<Long> off = new HashSet<>();
                for (Team t : teamRepo.findAll()) {
                    if (t.getId() == null) continue;
                    teamNames.put(t.getId(), t.getName());
                    // P5: modülü kapalı ya da pasif takım — haftalık rapor satırı üretmez
                    if (!Boolean.TRUE.equals(t.getActive()) || !Boolean.TRUE.equals(t.getWeeklyReportsEnabled())) off.add(t.getId());
                }
                weeklyOff = java.util.Collections.unmodifiableSet(off);
            }
            catch (Exception e) { log.debug("inbox: takımlar okunamadı: {}", e.toString()); complete = false; }
        }
        // Onay bekleyen / yakın zamanda iade edilmiş haftalık raporlar (P5) — kişiden bağımsız, en çok WEEKLY_OPEN_MAX satır.
        // Pencere ayardan bağımsız (en uzun iade süresi + 1 gün): bellek kişiye / ayara göre değişmez, süre çağrıda uygulanır.
        List<WeeklyOpenRow> weeklyOpen = null;
        try {
            String since = ISO.format(now.minus(WeeklyReportEditRule.MAX_DAYS + 1L, ChronoUnit.DAYS));
            List<WeeklyOpenRow> rows = new ArrayList<>();
            List<Object[]> raw = weeklyReportRepo.findInboxOpenRows(since,
                    org.springframework.data.domain.PageRequest.of(0, WEEKLY_OPEN_MAX));
            if (raw != null) {
                for (Object[] r : raw) {
                    if (r == null || r.length < 9) continue;
                    rows.add(new WeeklyOpenRow(asLong(r[0]), asLong(r[1]), asInt(r[2]), asInt(r[3]), str(r[4]), str(r[5]),
                            str(r[6]), str(r[7]), str(r[8])));
                }
            }
            weeklyOpen = java.util.Collections.unmodifiableList(rows);
        } catch (Exception ex) { log.debug("inbox: açık haftalık raporlar düştü: {}", ex.toString()); complete = false; }
        List<AlertEvent> openEvents = null;
        try { openEvents = alertEventRepo.findAllOpenOrderBySeverity(); }
        catch (Exception ex) { log.debug("inbox: açık alarmlar düştü: {}", ex.toString()); complete = false; }
        List<AlertEvent> resolvedEvents = null;
        try {
            String since = ISO.format(now.minus(24, ChronoUnit.HOURS));
            // Yalnız son 24 saatte çözülenler DB'de süzülür (2026-10-09); açılış alt sınırı YOK (2026-10-22, DATA-11): 30 günden
            // uzun açık kalıp bugün çözülen alarm da "çözüldü" haberidir. Kesin pencere çağrıda yeniden uygulanır.
            List<AlertEvent> rows = new ArrayList<>();
            for (AlertEvent e : alertEventRepo.findByResolvedAtGreaterThanEqual(since)) {
                if (!Boolean.TRUE.equals(e.getResolved()) || e.getResolvedAt() == null || e.getResolvedAt().compareTo(since) < 0) continue;
                rows.add(e);
            }
            resolvedEvents = rows;
        } catch (Exception ex) { log.debug("inbox: çözülenler düştü: {}", ex.toString()); complete = false; }
        // Takım adı + izleme bağlantısı TEK geçişte (2026-09-20)
        List<AlertEvent> all = new ArrayList<>();
        if (openEvents != null) all.addAll(openEvents);
        if (resolvedEvents != null) all.addAll(resolvedEvents);
        Map<Long, MonitorRefResolver.Ref> refs = Map.of();
        if (monitorRefResolver != null && !all.isEmpty()) {
            try { refs = monitorRefResolver.resolve(all); }
            catch (Exception e) { log.debug("inbox: izleme çözümü düştü: {}", e.toString()); complete = false; }
        }
        List<AlertRow> open = null;
        if (openEvents != null) {
            open = new ArrayList<>(openEvents.size());
            Map<String, Long[]> invTeams = inventoryTeams(inventory);
            var routing = forwardRouting();
            boolean forwardsLive = routing != null && safeAnyLive(routing);
            for (AlertEvent e : openEvents) {
                Long[] inv = e.getDomain() == null ? null : invTeams.get(e.getDomain());
                Set<Long> owners = AlertOwnership.ownerTeamIds(e, inv == null ? null : inv[0], inv == null ? null : inv[1]);
                List<ForwardRecipient> fw = forwardsLive ? forwardsOf(routing, e, owners) : List.of();
                open.add(new AlertRow(alertItem(e, false, teamNames, refs), e.getTeamId(), e.getDomain(), null, fw, owners));
            }
        }
        List<AlertRow> resolved = null;
        if (resolvedEvents != null) {
            resolved = new ArrayList<>(resolvedEvents.size());
            for (AlertEvent e : resolvedEvents) resolved.add(new AlertRow(alertItem(e, true, teamNames, refs), e.getTeamId(), e.getDomain(), e.getResolvedAt()));
        }
        List<MaintenanceWindow> windows = null;
        try { windows = maintenanceRepo.findByActiveTrue(); }
        catch (Exception ex) { log.debug("inbox: bakım pencereleri düştü: {}", ex.toString()); complete = false; }
        List<WeakAlgorithmException> exceptions = null;
        try { exceptions = exceptionRepo.findAll(); }
        catch (Exception ex) { log.debug("inbox: istisnalar düştü: {}", ex.toString()); complete = false; }
        return new OrgInbox(inventory, java.util.Collections.unmodifiableMap(teamNames),
                open == null ? null : java.util.Collections.unmodifiableList(open),
                resolved == null ? null : java.util.Collections.unmodifiableList(resolved),
                windows == null ? null : java.util.Collections.unmodifiableList(new ArrayList<>(windows)),
                exceptions == null ? null : java.util.Collections.unmodifiableList(new ArrayList<>(exceptions)), complete,
                weeklyOff, weeklyOpen);
    }

    private static Integer asInt(Object o) { return o instanceof Number n ? n.intValue() : null; }

    /** Envanter satırları → alan adı → [SY, UG] (2 ya da 3 sütunlu satır). */
    private static Map<String, Long[]> inventoryTeams(List<Object[]> inventory) {
        Map<String, Long[]> m = new HashMap<>();
        if (inventory == null) return m;
        for (Object[] r : inventory) {
            if (r == null || r.length < 2 || r[0] == null) continue;
            m.put(String.valueOf(r[0]), new Long[]{ asLong(r[1]), r.length > 2 ? asLong(r[2]) : null });
        }
        return m;
    }

    private static boolean safeAnyLive(com.sitemonitor.service.forward.AlertForwardRouting r) {
        try { return r.anyLive(); } catch (RuntimeException e) { return false; }
    }

    /** Açık alarmın iletim alıcıları — yönlendirmenin bellek görüntüsünden; sahip takım alıcı değildir. Hata → boş. */
    private static List<ForwardRecipient> forwardsOf(com.sitemonitor.service.forward.AlertForwardRouting routing, AlertEvent e, Set<Long> owners) {
        if (owners == null || owners.isEmpty()) return List.of();
        try {
            if (!routing.anyFor(owners)) return List.of();
            var targets = routing.targetsFor(new com.sitemonitor.service.forward.AlertForwardRouting.AlertRef(
                    List.copyOf(owners), e.getAlertType(), e.getDomain(), monitorIdOf(e.getContextJson())));
            if (targets == null || targets.isEmpty()) return List.of();
            List<ForwardRecipient> out = new ArrayList<>();
            for (var t : com.sitemonitor.service.forward.ForwardTarget.mergeByRecipient(targets)) {
                if (t == null || owners.contains(t.recipientTeamId())) continue;
                out.add(new ForwardRecipient(t.recipientTeamId(), t.wholeTeam(), t.memberUserIds(), t.ownerTeamNames()));
            }
            return out;
        } catch (RuntimeException ex) {
            log.debug("inbox: iletim alıcıları okunamadı ({}): {}", e.getId(), ex.toString());
            return List.of();
        }
    }

    private static Long monitorIdOf(String contextJson) {
        if (contextJson == null || contextJson.isBlank() || contextJson.length() > 200_000) return null;
        try {
            Object v = JSON.readValue(contextJson, Map.class).get("monitor_id");
            return v instanceof Number n ? Long.valueOf(n.longValue()) : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static String str(Object o) { return o == null ? null : o.toString(); }

    /**
     * Aynı rapor için iki öğe olmasın (D8): {@code weekly_rejected} öğesi olan (takım, yıl, hafta) için {@code weekly_due}
     * çıkarılır. Anahtar biçimi {@code weekly:<takım>:<yıl>-<hafta>} (weekly_due) ile karşılaştırılır; öğe sayısı sınırlı.
     */
    static void dropDueShadowedByRejected(List<Item> out) {
        Set<String> rejected = new HashSet<>();
        for (Item i : out) {
            if (!"weekly_rejected".equals(i.kind()) || i.params() == null) continue;
            Object team = i.params().get("team"), year = i.params().get("w_year"), week = i.params().get("w_week");
            if (team != null && year != null && week != null) rejected.add("weekly:" + team + ":" + year + "-" + week);
        }
        if (rejected.isEmpty()) return;
        out.removeIf(i -> "weekly_due".equals(i.kind()) && rejected.contains(i.key()));
    }

    /**
     * Haftalık rapor onay / iade satırları (P5) — yalnız kişinin BİRİNCİL takımı, modülü açık (kapalı olduğu biliniyorsa
     * yok). Onay: kişi o takımın onaylayıcısı (P1). İade: AUDIT değil ve rapor hâlâ düzenlenebilir (P4 zaman kuralı).
     */
    private void weeklyItems(OrgInbox org, WeeklyContext ctx, Instant now, List<Item> out) {
        if (ctx == null || ctx.primaryTeamId() == null || org.weeklyOpen() == null) return;
        Long team = ctx.primaryTeamId();
        if (org.weeklyOffTeams() != null && org.weeklyOffTeams().contains(team)) return;
        String teamName = org.teamNames().get(team);
        Boolean approver = null;   // tembel: yalnız takımın onay bekleyen raporu varsa, en çok bir kez (O2)
        for (WeeklyOpenRow r : org.weeklyOpen()) {
            if (r.id() == null || !team.equals(r.teamId())) continue;
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("team", team);
            if (r.year() != null) params.put("w_year", r.year());
            if (r.week() != null) params.put("w_week", r.week());
            params.put("w_id", r.id());
            String title = "W" + (r.week() == null ? "?" : r.week());
            if ("PENDING_APPROVAL".equals(r.status())) {
                if (approver == null) approver = ctx.approver();
                if (!approver) continue;
                out.add(new Item("weekly-approval:" + r.id() + ":" + r.submittedAt(), "weekly_approval", "INFO", title,
                        r.submittedBy(), r.submittedAt(), "weeklyreports", params).withTeam(team, teamName));
            } else if ("REJECTED".equals(r.status()) && !ctx.audit()
                    && WeeklyReportEditRule.timeAllows(r.year(), r.week(),
                            // iade süresi yalnız iade son kararsa (D3); REJECTED satırda onay anı yoktur
                            WeeklyReportEditRule.graceRejectedAt(r.status(), r.rejectedAt(), r.submittedAt(), null),
                            ctx.graceDays(), now)) {
                out.add(new Item("weekly-rejected:" + r.id() + ":" + r.rejectedAt(), "weekly_rejected", "WARNING", title,
                        r.rejectedBy(), r.rejectedAt(), "weeklyreports", params).withTeam(team, teamName));
            }
        }
    }

    /**
     * Alarm Geçmişi derin bağlantısı (2026-09-16): {@code alert} olay kimliği (kart vurgusu + grubun
     * açılması), {@code type} tip süzgeci, {@code q} alan adı araması, çözülenlerde {@code view=closed}.
     * Alan adı yoksa arama konmaz — boş arama tüm listeyi süzerdi.
     */
    private static Map<String, Object> alertParams(AlertEvent e, boolean resolved) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("alert", e.getId());
        if (e.getAlertType() != null) p.put("type", e.getAlertType());
        if (e.getDomain() != null && !e.getDomain().isBlank()) p.put("q", e.getDomain());
        if (resolved) p.put("view", "closed");
        return p;
    }

    private static int rank(Item i) {
        return switch (i.kind()) { case "alert_open" -> "CRITICAL".equalsIgnoreCase(i.level()) ? 5 : 4;
            case "weekly_due", "weekly_approval", "weekly_rejected" -> 3; case "maintenance_active" -> 2; case "exception_expired" -> 2; case "maintenance_soon" -> 1;
            // Görevlerim (2026-12-03, D1): kişiye düşen bekleyen işler haftalık rapor seviyesinde; yaklaşan nöbet bilgi
            case "approval_pending", "action_overdue", "forward_received" -> 3; case "oncall_upcoming" -> 2;
            // sorun bildirimi haberleri (yanıt / durum / yeniden açma): haftalık rapor seviyesi — kişiye yönelik, bekleyen iş
            default -> i.kind().startsWith("issue_") ? 3 : 0; };
    }

    private static boolean visible(AlertEvent e, Predicate<Long> canViewTeam, Set<String> domains) {
        return visible(e.getTeamId(), e.getDomain(), canViewTeam, domains);
    }

    private static boolean visible(Long teamId, String domain, Predicate<Long> canViewTeam, Set<String> domains) {
        return (teamId != null && canViewTeam.test(teamId)) || (domain != null && domains.contains(domain));
    }
}
