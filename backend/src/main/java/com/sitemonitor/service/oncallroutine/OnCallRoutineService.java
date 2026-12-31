package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.IncidentRecord;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.IncidentRecordRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.dbquery.HolidayCalendarService;
import com.sitemonitor.service.oncall.OnCallRotation;
import com.sitemonitor.service.oncall.OnCallService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineCalendar.Period;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Item;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Progress;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Row;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Sheet;
import com.sitemonitor.service.oncallroutine.OnCallRoutineSettings.Settings;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.AssignmentRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.DayRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.HandoverRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ImageMeta;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.TeamRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate.Template;
import com.sitemonitor.service.techerror.TechErrorImageValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Nöbet rutinleri iş mantığı (2026-11-26): okuma (genel bakış, gün sayfası, hafta, şablon, sürümler, sorunlar, geçmiş) ve
 * yazma (şablon / ayar CAS, işaret, toplu işaret, not, sorun + görsel + olay bağı, gün tamamla / yeniden aç, gün / devir
 * notu, devir onayı, devralma) ve kapanış. Yazmalar {@link TransactionTemplate} ile dar işlemde; kilit sırası takım → gün →
 * görev. Kapsam / izin kararı denetleyicide ({@link Perms} ile gelir); bu sınıf yalnız kuralları uygular.
 */
@Slf4j
@Service
public class OnCallRoutineService {

    static final int MAX_OVERVIEW_TEAMS = 200;
    static final int MAX_ME_TEAMS = 20;
    static final int MAX_OPEN_PROBLEMS = 50;
    static final int MAX_PEOPLE = 300;

    private final OnCallRoutineStore store;
    private final TeamRepository teams;
    private final AppUserRepository users;
    private final TransactionTemplate tx;

    @Autowired(required = false) OnCallService onCall;
    @Autowired(required = false) HolidayCalendarService holidays;
    @Autowired(required = false) IncidentRecordRepository incidents;
    @Autowired(required = false) ObjectProvider<OnCallRoutineJob> job;
    /** "Kişiye bildir" kart alanları (2026-12-02) — yoksa kart alanları gönderilmez. */
    @Autowired(required = false) OnCallRoutineShareStore shareStore;
    /** Sorun ↔ izleme / alarm bağı (2026-12-11, paket B); yoksa bağ alanı yazılmaz. */
    @Autowired(required = false) OnCallRoutineProblemLinks problemLinks;
    /** Koşullu günlük görevlerin girdisi (2026-12-24, N-A); yoksa koşullar bilinmiyor sayılır. */
    @Autowired(required = false) OnCallRoutineConditions conditions;

    /** Saat (testlerde sabitlenir). */
    Clock clock = Clock.systemUTC();

    /** Bildirim kutusu "Görevlerim" — kişiye atanmış görevler pod belleği ömrü (2026-12-25 inceleme). */
    static final long ASSIGNED_MEMO_MS = 30_000L;
    /** Bellek ömrü (ms); 0 = kapalı (test donanımı kapatır). */
    long assignedMemoMs = ASSIGNED_MEMO_MS;
    /**
     * Anahtar = kişi + görünür takım kümesi + üst sınır + İstanbul günü; hata saklanmaz, sınırlı (2 000 anahtar). Her
     * {@code /api/me/inbox} yoklamasında takım bağlamları yeniden kurulmasın — en çok 30 sn bayat (tik / atama sonrası).
     */
    private final com.sitemonitor.util.TtlMemo<List<AssignedRow>> assignedMemo =
            new com.sitemonitor.util.TtlMemo<>(2_000, () -> clock.millis());

    public OnCallRoutineService(OnCallRoutineStore store, TeamRepository teams, AppUserRepository users,
                                PlatformTransactionManager txm) {
        this.store = store;
        this.teams = teams;
        this.users = users;
        this.tx = new TransactionTemplate(txm);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Bağlam
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** İşlemi yapan kişi (oturumdan). */
    public record Actor(Long id, String name, String username) {
        public static Actor system() {
            return new Actor(null, "SiteMonitor", null);
        }
    }

    /** Oturumun bu takımdaki yetkileri (denetleyici hesaplar). */
    public record Perms(boolean canWork, boolean canEditTemplate, boolean canManage, boolean isMember, Long me,
                        BiPredicate<Long, Long> incidentReadable, OnCallRoutineProblemLinks.Viewer links) {
        public Perms {
            if (links == null) links = OnCallRoutineProblemLinks.Viewer.NONE;
        }

        /** İzleme / alarm bağı görünürlüğü olmadan (paket B öncesi çağıranlar; bağlı kayıt "görme yetkin yok"). */
        public Perms(boolean canWork, boolean canEditTemplate, boolean canManage, boolean isMember, Long me,
                     BiPredicate<Long, Long> incidentReadable) {
            this(canWork, canEditTemplate, canManage, isMember, me, incidentReadable, null);
        }

        public static Perms readOnly(Long me) {
            return new Perms(false, false, false, false, me, (a, b) -> false);
        }
    }

    /**
     * Takım bağlamı: takım satırı, şablon, ayarlar, tatiller, çizelge ve koşullu görevlerin canlı girdisi ({@code facts},
     * 2026-12-24 N-A; tembel, bağlam ömrünce önbellekli — null = her koşul bilinmiyor).
     */
    public record TeamCtx(Long teamId, String teamName, boolean teamActive, TeamRow row, Template template,
                          boolean templateUnreadable, Settings settings, Set<LocalDate> holidays,
                          Map<LocalDate, String> holidayNames, OnCallRotation.Config rotation,
                          OnCallRoutinePlan.Facts facts) {

        public TeamCtx {
            if (facts == null) facts = OnCallRoutinePlan.Facts.UNKNOWN;
        }

        /** Koşul girdisiz biçim (2026-12-24 N-A öncesi çağıranlar): koşullu görevler bilinmiyor sayılır. */
        public TeamCtx(Long teamId, String teamName, boolean teamActive, TeamRow row, Template template,
                       boolean templateUnreadable, Settings settings, Set<LocalDate> holidays,
                       Map<LocalDate, String> holidayNames, OnCallRotation.Config rotation) {
            this(teamId, teamName, teamActive, row, template, templateUnreadable, settings, holidays, holidayNames, rotation,
                    null);
        }

        /** Günün koşul girdisi: gün satırının anlık görüntüsü (varsa) canlı okumanın önüne geçer. */
        public OnCallRoutinePlan.Facts factsOn(LocalDate d, DayRow day) {
            return OnCallRoutineConditionSnapshot.overlay(facts, day == null ? null
                    : OnCallRoutineConditionSnapshot.parse(day.conditionsJson()), d);
        }

        /** Günün sayfası (koşul girdili). */
        public Sheet sheetOn(Template tpl, LocalDate d, DayRow day, List<Row> rows, boolean frozen) {
            return OnCallRoutinePlan.sheet(tpl, settings, holidays, d, rows, frozen, factsOn(d, day));
        }

        public boolean configured() {
            return row != null && row.configured();
        }

        public boolean enabled() {
            return row != null && row.enabled() && !row.deleted();
        }

        /** Rutin yumuşak silinmiş (2026-12-02): okunur, yazılamaz; iş ve bildirimler durur. */
        public boolean deleted() {
            return row != null && row.deleted();
        }

        /** Gün rutinin silinmiş olduğu döneme düşüyor (kapanmış aralık ya da şu anki silinme). */
        public boolean inDeletedSpan(LocalDate d) {
            return row != null && row.inDeletedSpan(d);
        }

        public LocalTime dayStart() {
            return settings.dayStartTime();
        }

        public boolean workday(LocalDate d) {
            return OnCallRoutineCalendar.isWorkday(d, settings, holidays);
        }

        /**
         * İş günü olmayan günün nedeni: {@code HOLIDAY} (haftanın günü takımın iş günü ama resmî tatil ve tatiller
         * atlanıyor), {@code WEEKEND} (haftanın günü takımın iş günü değil — o gün tatil olsa da); iş günüyse null.
         */
        public String nonWorkdayReason(LocalDate d) {
            if (d == null || workday(d)) return null;
            boolean weekdayWorks = settings != null && settings.workdays().contains(d.getDayOfWeek().getValue());
            return weekdayWorks && settings.skipHolidays() && holidays != null && holidays.contains(d) ? "HOLIDAY" : "WEEKEND";
        }

        /** Resmî tatil adı (tatil takviminde yoksa null). */
        public String holidayName(LocalDate d) {
            return d == null || holidayNames == null ? null : holidayNames.get(d);
        }

        /** Rutin bu gün duraklatılmış mı (ayar kapalı ve gün duraklatma tarihinden sonra). */
        public boolean paused(LocalDate d) {
            if (settings.enabled()) return false;
            String since = row == null ? null : row.pausedSince();
            return since == null || d.toString().compareTo(since) >= 0;
        }

        public int templateVersion() {
            return row == null ? 0 : row.templateVersion();
        }

        public Period period(LocalDate d) {
            return OnCallRoutineCalendar.handoverPeriod(rotation, dayStart(), d);
        }

        public boolean scheduleConfigured() {
            return rotation != null;
        }

        public boolean scheduleEnabled() {
            return rotation != null && rotation.enabled();
        }
    }

    public Instant now() {
        return clock.instant();
    }

    public LocalDate today() {
        return OnCallRoutineCalendar.localDate(now());
    }

    LocalTime nowLocal() {
        return LocalDateTime.ofInstant(now(), OnCallRoutineCodes.TZ).toLocalTime();
    }

    String stamp() {
        return OnCallRoutineStore.ts(now());
    }

    public Team teamOrNull(Long teamId) {
        return teamId == null ? null : teams.findById(teamId).orElse(null);
    }

    public TeamCtx ctx(Long teamId) {
        Team t = teamOrNull(teamId);
        if (t == null) throw OnCallRoutineErrors.teamNotFound();
        TeamRow row = store.team(teamId);
        OnCallRotation.Config rot = onCall == null ? null : onCall.rotationConfig(teamId).orElse(null);
        return build(t, row, rot);
    }

    /** Toplu bağlam (sabit sorgu sayısı: takımlar, rutin satırları, çizelgeler). Bilinmeyen takım atlanır. */
    public List<TeamCtx> ctxs(Collection<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) return List.of();
        Map<Long, Team> byId = new HashMap<>();
        for (Team t : teams.findAllById(teamIds)) byId.put(t.getId(), t);
        Map<Long, TeamRow> rows = new HashMap<>();
        for (TeamRow r : store.teams(teamIds)) rows.put(r.teamId(), r);
        Map<Long, OnCallRotation.Config> rots = onCall == null ? Map.of() : onCall.rotationConfigs(teamIds);
        List<TeamCtx> out = new ArrayList<>();
        for (Long id : teamIds) {
            Team t = byId.get(id);
            if (t == null) continue;
            out.add(build(t, rows.get(id), rots.get(id)));
        }
        return out;
    }

    /**
     * Ada göre sıralı (Türkçe harmanlama, sonra kimlik) ilk {@code limit} takımın bağlamı — sıralama ve kesme şablonlar
     * AYRIŞTIRILMADAN önce yapılır (genel görüntüleyicide 1000 takımın şablonu okunmasın). Sabit sorgu sayısı.
     */
    public record CtxPage(List<TeamCtx> ctxs, int total) {
        public boolean truncated() {
            return total > ctxs.size();
        }
    }

    public CtxPage ctxsByName(Collection<Long> teamIds, int limit) {
        return ctxsByName(teamIds, limit, false);
    }

    /**
     * {@link #ctxsByName(Collection, int)} — {@code activeOnly}: pasif takımlar kesmeden ÖNCE düşer (inceleme 2026-12-24 —
     * yönetici panosunda pasif takımlar sonuç yerlerini tüketiyordu); {@code total} aktif takım sayısıdır.
     */
    public CtxPage ctxsByName(Collection<Long> teamIds, int limit, boolean activeOnly) {
        if (teamIds == null || teamIds.isEmpty() || limit <= 0) return new CtxPage(List.of(), 0);
        List<Team> found = new ArrayList<>();
        for (Team t : teams.findAllById(teamIds)) {
            if (t == null || t.getId() == null) continue;
            if (activeOnly && Boolean.FALSE.equals(t.getActive())) continue;
            found.add(t);
        }
        int total = found.size();
        java.text.Collator coll = java.text.Collator.getInstance(java.util.Locale.forLanguageTag("tr"));
        found.sort(Comparator.comparing((Team t) -> t.getName() == null ? "" : t.getName(), coll).thenComparing(Team::getId));
        if (found.size() > limit) found = new ArrayList<>(found.subList(0, limit));
        List<Long> ids = found.stream().map(Team::getId).toList();
        Map<Long, TeamRow> rows = new HashMap<>();
        for (TeamRow r : store.teams(ids)) rows.put(r.teamId(), r);
        Map<Long, OnCallRotation.Config> rots = onCall == null ? Map.of() : onCall.rotationConfigs(ids);
        List<TeamCtx> out = new ArrayList<>(found.size());
        for (Team t : found) out.add(build(t, rows.get(t.getId()), rots.get(t.getId())));
        return new CtxPage(out, total);
    }

    /**
     * {@code /me} rozeti (60 sn'de bir sorulur; inceleme 2026-12-24): verilen takımlardan rutini kurulu + etkin + silinmemiş
     * olanların ada göre ilk {@code limit}'i. Uygun kimlikler ÖNCE okunur, sıralanıp kesilir; şablon yalnız seçilen takımlar için
     * ayrıştırılır (eskiden okunabilen her takımın şablonu her istekte ayrıştırılıp sonra süzülüyordu). Sonuç
     * {@code ctxs(ids)} + süz + sırala + kes ile aynıdır; okuma ile kurma arasında değişen satır yine süzülür.
     */
    public List<TeamCtx> liveCtxsByName(Collection<Long> teamIds, int limit) {
        if (teamIds == null || teamIds.isEmpty() || limit <= 0) return List.of();
        List<Long> live = store.liveConfiguredTeamIdsAmong(teamIds);
        if (live.isEmpty()) return List.of();
        List<TeamCtx> out = new ArrayList<>();
        for (TeamCtx c : ctxsByName(live, limit).ctxs()) if (c.configured() && c.enabled()) out.add(c);
        return out;
    }

    private TeamCtx build(Team t, TeamRow row, OnCallRotation.Config rot) {
        OnCallRoutineTemplate.Read read = row == null ? new OnCallRoutineTemplate.Read(Template.empty(), false)
                : OnCallRoutineTemplate.readStored(row.templateJson());
        Settings s = row == null ? OnCallRoutineSettings.defaults() : OnCallRoutineSettings.read(row.settingsJson());
        Set<LocalDate> hol = Set.of();
        Map<LocalDate, String> names = Map.of();
        if (holidays != null) {
            try {
                hol = holidays.days();
                names = holidays.names();
            } catch (RuntimeException e) {
                log.debug("Tatil takvimi okunamadı (nöbet rutini tatilsiz hesaplar): {}", e.toString());
            }
        }
        OnCallRoutinePlan.Facts facts = conditions == null ? null : conditions.forTeam(t.getId(), s, hol);
        return new TeamCtx(t.getId(), t.getName(), !Boolean.FALSE.equals(t.getActive()), row, read.template(),
                read.unreadable(), s, hol, names, rot, facts);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Sorumlu (§1.4)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * {@code ignored} = bu gün için kaydı olan ama devralanı artık takımın ETKİN üyesi olmadığı için yok sayılan devralma
     * (takımdan çıkarılmış ya da pasif kişi; inceleme 2026-11-26 #9) — sorumlu bir alt kaynağa (haftalık devralma / çizelge)
     * düşer, sayfa "devralan takımdan ayrıldı" der.
     */
    public record Responsible(Long userId, String name, String username, boolean active, String source,
                              AssignmentRow assignment, AssignmentRow ignored) {
        public Responsible(Long userId, String name, String username, boolean active, String source,
                           AssignmentRow assignment) {
            this(userId, name, username, active, source, assignment, null);
        }

        public static Responsible none() {
            return new Responsible(null, null, null, false, OnCallRoutineCodes.RESP_NONE, null, null);
        }

        Responsible withIgnored(AssignmentRow a) {
            return a == null || ignored != null ? this
                    : new Responsible(userId, name, username, active, source, assignment, a);
        }
    }

    record Person(Long id, String username, String name, String email, boolean active) { }

    public Responsible responsible(TeamCtx c, LocalDate d) {
        return responsibles(List.of(c), d).getOrDefault(c.teamId(), Responsible.none());
    }

    /** Takımların {@code d} günündeki sorumlusu (sabit sorgu: devralmalar + nöbet dilimleri + kişiler). */
    public Map<Long, Responsible> responsibles(List<TeamCtx> ctxs, LocalDate d) {
        Map<Long, Responsible> out = new HashMap<>();
        if (ctxs.isEmpty()) return out;
        Map<Long, String> periodKey = new HashMap<>();
        Set<String> keys = new LinkedHashSet<>();
        keys.add(d.toString());
        for (TeamCtx c : ctxs) {
            String k = c.period(d).key().toString();
            periodKey.put(c.teamId(), k);
            keys.add(k);
        }
        List<Long> ids = ctxs.stream().map(TeamCtx::teamId).toList();
        Map<Long, AssignmentRow> dayAssign = new HashMap<>();
        Map<Long, AssignmentRow> weekAssign = new HashMap<>();
        for (AssignmentRow a : store.assignmentsOf(ids, keys)) {
            if ("DAY".equals(a.scope()) && d.toString().equals(a.scopeKey())) dayAssign.put(a.teamId(), a);
            if ("WEEK".equals(a.scope()) && a.scopeKey().equals(periodKey.get(a.teamId()))) weekAssign.put(a.teamId(), a);
        }
        Set<Long> userIds = new HashSet<>();
        for (AssignmentRow a : dayAssign.values()) userIds.add(a.userId());
        for (AssignmentRow a : weekAssign.values()) userIds.add(a.userId());
        Map<Long, Person> people = persons(userIds);
        Set<Long> assignTeams = new HashSet<>(dayAssign.keySet());
        assignTeams.addAll(weekAssign.keySet());
        Map<Long, Set<Long>> memberOf = memberships(assignTeams);
        Map<Long, AssignmentRow> ignored = new HashMap<>();
        Map<Long, Instant> needSlot = new LinkedHashMap<>();
        for (TeamCtx c : ctxs) {
            AssignmentRow a = dayAssign.get(c.teamId());
            if (a != null) {
                if (takeoverValid(a, people, memberOf)) {
                    out.put(c.teamId(), fromPerson(people.get(a.userId()), OnCallRoutineCodes.RESP_TAKEOVER_DAY, a));
                    continue;
                }
                ignored.putIfAbsent(c.teamId(), a);
            }
            a = weekAssign.get(c.teamId());
            if (a != null) {
                if (takeoverValid(a, people, memberOf)) {
                    out.put(c.teamId(), fromPerson(people.get(a.userId()), OnCallRoutineCodes.RESP_TAKEOVER_WEEK, a)
                            .withIgnored(ignored.get(c.teamId())));
                    continue;
                }
                ignored.putIfAbsent(c.teamId(), a);
            }
            if (c.scheduleEnabled()) needSlot.put(c.teamId(), OnCallRoutineCalendar.at(d, c.dayStart()));
        }
        if (!needSlot.isEmpty() && onCall != null) {
            try {
                Map<Long, OnCallService.OnCallPerson> slots = onCall.slotsAt(needSlot);
                for (Map.Entry<Long, OnCallService.OnCallPerson> e : slots.entrySet()) {
                    OnCallService.OnCallPerson p = e.getValue();
                    String name = p.displayName() == null || p.displayName().isBlank() ? p.username() : p.displayName();
                    out.put(e.getKey(), new Responsible(p.userId(), name, p.username(), p.active(),
                            p.override() ? OnCallRoutineCodes.RESP_OVERRIDE : OnCallRoutineCodes.RESP_SCHEDULE, null));
                }
            } catch (RuntimeException ex) {
                log.debug("Nöbet dilimi okunamadı (rutin sorumlusu atanmamış görünür): {}", ex.toString());
            }
        }
        for (TeamCtx c : ctxs) {
            out.putIfAbsent(c.teamId(), Responsible.none());
            AssignmentRow ig = ignored.get(c.teamId());
            if (ig != null) out.computeIfPresent(c.teamId(), (k, r) -> r.withIgnored(ig));
        }
        return out;
    }

    /**
     * Tek takımın birden çok gündeki sorumlusu (hafta görünümü — inceleme 2026-12-24): {@link #responsibles} kuralı aynen (gün
     * devralması → hafta devralması → nöbet çizelgesi → yok; yok sayılan devralma), SABİT sorgu: devralmalar, kişiler, üyelik
     * ve nöbet dilimleri birer kez okunur (gün başına dört-beş sorgu değil).
     */
    public Map<LocalDate, Responsible> responsiblesForDays(TeamCtx c, Collection<LocalDate> days) {
        Map<LocalDate, Responsible> out = new LinkedHashMap<>();
        if (c == null || days == null || days.isEmpty()) return out;
        Map<LocalDate, String> periodKey = new HashMap<>();
        Set<String> keys = new LinkedHashSet<>();
        for (LocalDate d : days) {
            keys.add(d.toString());
            String k = c.period(d).key().toString();
            periodKey.put(d, k);
            keys.add(k);
        }
        Map<String, AssignmentRow> dayAssign = new HashMap<>();
        Map<String, AssignmentRow> weekAssign = new HashMap<>();
        for (AssignmentRow a : store.assignmentsOf(List.of(c.teamId()), keys)) {
            if ("DAY".equals(a.scope())) dayAssign.put(a.scopeKey(), a);
            if ("WEEK".equals(a.scope())) weekAssign.put(a.scopeKey(), a);
        }
        Set<Long> userIds = new HashSet<>();
        for (AssignmentRow a : dayAssign.values()) userIds.add(a.userId());
        for (AssignmentRow a : weekAssign.values()) userIds.add(a.userId());
        Map<Long, Person> people = persons(userIds);
        Map<Long, Set<Long>> memberOf = dayAssign.isEmpty() && weekAssign.isEmpty() ? new HashMap<>()
                : memberships(Set.of(c.teamId()));
        Map<LocalDate, AssignmentRow> ignored = new HashMap<>();
        Map<LocalDate, Instant> needSlot = new LinkedHashMap<>();
        for (LocalDate d : days) {
            AssignmentRow a = dayAssign.get(d.toString());
            if (a != null) {
                if (takeoverValid(a, people, memberOf)) {
                    out.put(d, fromPerson(people.get(a.userId()), OnCallRoutineCodes.RESP_TAKEOVER_DAY, a));
                    continue;
                }
                ignored.putIfAbsent(d, a);
            }
            a = weekAssign.get(periodKey.get(d));
            if (a != null) {
                if (takeoverValid(a, people, memberOf)) {
                    out.put(d, fromPerson(people.get(a.userId()), OnCallRoutineCodes.RESP_TAKEOVER_WEEK, a)
                            .withIgnored(ignored.get(d)));
                    continue;
                }
                ignored.putIfAbsent(d, a);
            }
            if (c.scheduleEnabled()) needSlot.put(d, OnCallRoutineCalendar.at(d, c.dayStart()));
        }
        if (!needSlot.isEmpty() && onCall != null) {
            try {
                Map<Instant, OnCallService.OnCallPerson> slots = onCall.slotsOfTeamAt(c.teamId(), needSlot.values());
                for (Map.Entry<LocalDate, Instant> e : needSlot.entrySet()) {
                    OnCallService.OnCallPerson p = slots.get(e.getValue());
                    if (p == null) continue;
                    String name = p.displayName() == null || p.displayName().isBlank() ? p.username() : p.displayName();
                    out.put(e.getKey(), new Responsible(p.userId(), name, p.username(), p.active(),
                            p.override() ? OnCallRoutineCodes.RESP_OVERRIDE : OnCallRoutineCodes.RESP_SCHEDULE, null));
                }
            } catch (RuntimeException ex) {
                log.debug("Nöbet dilimleri okunamadı (rutin sorumlusu atanmamış görünür): {}", ex.toString());
            }
        }
        for (LocalDate d : days) {
            out.putIfAbsent(d, Responsible.none());
            AssignmentRow ig = ignored.get(d);
            if (ig != null) out.computeIfPresent(d, (k, r) -> r.withIgnored(ig));
        }
        return out;
    }

    /**
     * Devralma geçerli mi: kişi var VE (üyelik okunamadıysa) ya da takımın etkin üyesi. Üyelik okunamazsa (null) devralma
     * KORUNUR — okuma hatası kimsenin sorumluluğunu sessizce düşürmez.
     */
    private static boolean takeoverValid(AssignmentRow a, Map<Long, Person> people, Map<Long, Set<Long>> memberOf) {
        Person p = people.get(a.userId());
        if (p == null) return false;
        if (memberOf == null) return true;
        Set<Long> teams = memberOf.get(a.userId());
        return p.active() && teams != null && teams.contains(a.teamId());
    }

    /**
     * Kullanıcı → üyesi olduğu takımlar ({@code teamIds} ile kesişen; birincil takım VEYA çoklu üyelik) — TEK toplu sorgu.
     * Boş küme → boş harita (sorgu yok); okuma hatası → {@code null} (bilinmiyor).
     */
    Map<Long, Set<Long>> memberships(Set<Long> teamIds) {
        Map<Long, Set<Long>> out = new HashMap<>();
        if (teamIds.isEmpty()) return out;
        try {
            for (Object[] r : users.findActiveMemberRowsOfTeams(teamIds)) {
                if (r == null || r.length < 7 || !(r[0] instanceof Number id)) continue;
                Set<Long> s = out.computeIfAbsent(id.longValue(), k -> new HashSet<>());
                if (r[5] instanceof Number t && teamIds.contains(t.longValue())) s.add(t.longValue());
                if (r[6] instanceof Number t && teamIds.contains(t.longValue())) s.add(t.longValue());
            }
            return out;
        } catch (RuntimeException e) {
            log.debug("Takım üyelikleri okunamadı (devralmalar korunur): {}", e.toString());
            return null;
        }
    }

    private static Responsible fromPerson(Person p, String source, AssignmentRow a) {
        return new Responsible(p.id(), p.name(), p.username(), p.active(), source, a);
    }

    Map<Long, Person> persons(Collection<Long> ids) {
        Map<Long, Person> out = new HashMap<>();
        Set<Long> wanted = new HashSet<>();
        for (Long id : ids) if (id != null) wanted.add(id);
        if (wanted.isEmpty()) return out;
        for (Object[] r : users.findOnCallPersonRows(wanted)) {
            if (r == null || r.length < 5 || !(r[0] instanceof Number id)) continue;
            String username = (String) r[1];
            String display = (String) r[2];
            String name = display == null || display.isBlank() ? username : display;
            out.put(id.longValue(), new Person(id.longValue(), username, name, (String) r[3], !Boolean.FALSE.equals(r[4])));
        }
        return out;
    }

    public Map<String, Object> responsibleWire(TeamCtx c, Responsible r, Long me) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("user_id", r.userId());
        m.put("name", r.name());
        m.put("username", r.username());
        m.put("active", r.userId() != null && r.active());
        m.put("is_me", r.userId() != null && r.userId().equals(me));
        m.put("source", r.source());
        m.put("schedule_configured", c.scheduleConfigured());
        m.put("schedule_enabled", c.scheduleEnabled());
        Map<String, Object> a = null;
        if (r.assignment() != null) {
            a = new LinkedHashMap<>();
            a.put("scope", r.assignment().scope());
            a.put("key", r.assignment().scopeKey());
            a.put("note", r.assignment().note());
            a.put("created_by_name", r.assignment().createdByName());
            a.put("created_at", OnCallRoutineWire.z(r.assignment().createdAt()));
        }
        m.put("assignment", a);
        Map<String, Object> ig = null;
        if (r.ignored() != null) {
            ig = new LinkedHashMap<>();
            ig.put("scope", r.ignored().scope());
            ig.put("key", r.ignored().scopeKey());
            ig.put("name", r.ignored().userName());
            ig.put("reason", "not_member");
        }
        m.put("ignored_assignment", ig);
        return m;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Gün sayfası (planı + durum)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Telde gün durumu (§1.6): satırdaki son durum önce, sonra gelecek / iş günü değil / duraklatılmış / satırsız. */
    public String wireStatus(TeamCtx c, LocalDate d, DayRow row, LocalDate today) {
        if (row != null && !OnCallRoutineCodes.DAY_OPEN.equals(row.status())) return row.status();
        if (d.isAfter(today)) return OnCallRoutineCodes.DAY_FUTURE;
        if (!c.workday(d)) return OnCallRoutineCodes.DAY_NOT_WORKDAY;
        if (c.inDeletedSpan(d)) return OnCallRoutineCodes.DAY_DELETED;
        if (c.paused(d)) return OnCallRoutineCodes.DAY_PAUSED;
        if (row != null) return row.status();
        return OnCallRoutineCodes.DAY_NONE;
    }

    /** Görünüm donmuş mu: satır tamamlanmış / kapanmış ya da gün düzenleme penceresinin dışında. */
    boolean frozen(DayRow row, LocalDate d, LocalDate today) {
        return (row != null && !OnCallRoutineCodes.DAY_OPEN.equals(row.status()))
                || d.isBefore(today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS));
    }

    public Sheet sheet(TeamCtx c, LocalDate d, DayRow row, List<Row> rows, LocalDate today) {
        return c.sheetOn(c.template(), d, row, rows, frozen(row, d, today));
    }

    /** Günün sayfası — tam tel biçimi (§4.1 {@code /day}). */
    public Map<String, Object> day(TeamCtx c, Perms p, LocalDate d) {
        LocalDate today = today();
        LocalTime nowLocal = nowLocal();
        Instant now = now();
        DayRow row = store.day(c.teamId(), d.toString());
        List<Row> rows = store.items(c.teamId(), OnCallRoutinePlan.periodsSeenFrom(d));
        boolean frozen = frozen(row, d, today);
        Sheet sheet = c.sheetOn(c.template(), d, row, rows, frozen);
        Map<Long, Integer> byItem = store.openProblemsByItem(c.teamId());
        int problemsOpen = store.countProblems(c.teamId(), OnCallRoutineCodes.PROBLEM_OPEN);
        Progress prog = OnCallRoutinePlan.progress(sheet, today, nowLocal);
        String status = wireStatus(c, d, row, today);
        Responsible resp = responsible(c, d);

        String locked = lockedReason(c, p, d, row, today);
        boolean recorded = row != null || !d.isBefore(today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS))
                || rows.stream().anyMatch(r -> OnCallRoutineCodes.KIND_DAY.equals(r.periodKind()));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("team_id", c.teamId());
        m.put("team_name", c.teamName());
        m.put("configured", c.configured());
        m.put("enabled", c.enabled());
        m.put("template_unreadable", c.templateUnreadable());
        m.put("date", d.toString());
        m.put("today", today.toString());
        m.put("now", now.toString());
        m.put("weekday", d.getDayOfWeek().getValue());
        boolean workday = c.workday(d);
        m.put("workday", workday);
        m.put("non_workday_reason", c.nonWorkdayReason(d));
        m.put("holiday_name", c.holidayName(d));
        // Tatil atlanmıyorsa tatil gününün rutini sürer; ekran bunu söyleyebilsin diye takım ayarı da gider
        m.put("skip_holidays", c.settings().skipHolidays());
        m.put("recorded", recorded);
        m.put("editable", locked == null);
        m.put("locked_reason", locked);
        m.put("can_work", p.canWork());
        m.put("can_edit_template", p.canEditTemplate());
        m.put("can_manage", p.canManage());
        m.put("can_reopen", canReopen(p, row, resp) && OnCallRoutineCodes.completed(row == null ? null : row.status())
                && inWindow(d, today));
        m.put("template_version", c.templateVersion());
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("day_start", c.settings().dayStart());
        Map<String, Object> rem = new LinkedHashMap<>();
        rem.put("times", new ArrayList<>(c.settings().reminders().times()));
        st.put("reminders", rem);
        // Tamamlama penceresinin önizlemesi şablonun tamamını okumasın: /template yanıtındaki nesnenin aynısı
        st.put("completion_notice", OnCallRoutineSettings.noticeWire(c.settings().completionNotice()));
        m.put("settings", st);
        m.put("responsible", responsibleWire(c, resp, p.me()));
        m.put("day", OnCallRoutineWire.day(row, status));
        m.put("progress", recorded ? OnCallRoutineWire.progress(prog, problemsOpen) : OnCallRoutineWire.progress(
                new Progress(0, 0, 0, 0, 0, 0), problemsOpen));
        m.put("week", weekBlock(c, d, today, nowLocal));
        m.put("groups", groups(c, sheet, d, today, nowLocal, p, row != null && OnCallRoutineCodes.completed(row.status()),
                byItem));
        // N-C: vardiyalar (yalnız şablonda vardiya varsa — vardiyasız takımın teli eskisiyle aynı)
        List<Map<String, Object>> shiftBlock = shiftsBlock(c, p, sheet, d, today, now);
        if (shiftBlock != null) m.put("shifts", shiftBlock);
        m.put("previous_workday", previousWorkday(c, d, today, nowLocal));
        List<ProblemRow> open = store.openProblems(c.teamId(), MAX_OPEN_PROBLEMS);
        m.put("open_problems", problemsWire(c, p, open, today));
        m.put("open_problems_total", problemsOpen);
        Period period = c.period(d);
        m.put("handover", handoverPanel(c, p, d, period, today, now));
        m.put("handover_current", handoverCurrent(c, p, period));
        return m;
    }

    String lockedReason(TeamCtx c, Perms p, LocalDate d, DayRow row, LocalDate today) {
        if (!c.configured()) return "NOT_CONFIGURED";
        if (c.deleted()) return "DELETED";
        if (!p.canWork()) return "NO_PERMISSION";
        if (d.isAfter(today)) return "FUTURE";
        if (d.isBefore(today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS))) return "TOO_OLD";
        if (!c.workday(d)) return "NOT_WORKDAY";
        if (c.inDeletedSpan(d)) return "DELETED";
        if (c.paused(d)) return "PAUSED";
        if (row != null && OnCallRoutineCodes.completed(row.status())) return "COMPLETED";
        return null;
    }

    static boolean inWindow(LocalDate d, LocalDate today) {
        return !d.isAfter(today) && !d.isBefore(today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS));
    }

    public static boolean canReopen(Perms p, DayRow row, Responsible resp) {
        if (!p.canWork() || row == null) return false;
        if (p.canManage()) return true;
        if (p.me() != null && p.me().equals(row.completedById())) return true;
        Long r = row.responsibleUserId() != null ? row.responsibleUserId() : resp == null ? null : resp.userId();
        return p.me() != null && p.me().equals(r);
    }

    /**
     * Görev grupları (DAY / WEEK / MONTH; boş türler yok; bölümler şablon sırasında). Bölüm adı / penceresi güncel
     * şablondan; şablonda olmayan (kaldırılmış) bölüm satırın anlık görüntüsündeki adla gelir.
     */
    List<Map<String, Object>> groups(TeamCtx c, Sheet sheet, LocalDate d, LocalDate today, LocalTime nowLocal, Perms p,
                                     boolean dayCompleted, Map<Long, Integer> byItem) {
        Long me = p.me();
        Map<String, OnCallRoutineTemplate.Section> tplSections = new HashMap<>();
        for (OnCallRoutineTemplate.Section s : c.template().sections()) tplSections.put(s.id(), s);
        Map<Long, List<OnCallRoutineStore.ItemImageMeta>> imgs = imagesFor(sheet.items());
        Map<String, Map<String, List<Item>>> byKind = new LinkedHashMap<>();
        for (String k : OnCallRoutineCodes.PERIOD_KINDS) byKind.put(k, new LinkedHashMap<>());
        for (Item i : sheet.items()) {
            String sid = i.sectionId() == null ? "_" : i.sectionId();
            Map<String, List<Item>> kind = byKind.get(i.periodKind());
            if (kind != null) kind.computeIfAbsent(sid, k -> new ArrayList<>()).add(i);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        List<Item> allItems = new ArrayList<>();
        List<Map<String, Object>> allWires = new ArrayList<>();
        for (Map.Entry<String, Map<String, List<Item>>> g : byKind.entrySet()) {
            if (g.getValue().isEmpty()) continue;
            String kind = g.getKey();
            Map<String, Object> gm = new LinkedHashMap<>();
            gm.put("kind", kind);
            gm.put("period_key", switch (kind) {
                case OnCallRoutineCodes.KIND_WEEK -> OnCallRoutineCalendar.weekKey(d);
                case OnCallRoutineCodes.KIND_MONTH -> OnCallRoutineCalendar.monthKey(d);
                default -> d.toString();
            });
            List<Map<String, Object>> secs = new ArrayList<>();
            for (Map.Entry<String, List<Item>> s : g.getValue().entrySet()) {
                List<Item> items = s.getValue();
                Item head = items.get(0);
                OnCallRoutineTemplate.Section tsec = head.sectionId() == null ? null : tplSections.get(head.sectionId());
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("id", head.sectionId());
                sm.put("title", tsec != null ? tsec.title() : head.sectionTitle());
                sm.put("window_from", tsec != null ? tsec.windowFrom() : null);
                sm.put("window_to", tsec != null ? tsec.windowTo() : null);
                boolean overdue = false;
                int pending = 0;
                List<Map<String, Object>> iw = new ArrayList<>();
                for (Item i : items) {
                    if (!i.removed() && !i.resolved()) pending++;
                    if (i.overdue(today, nowLocal)) overdue = true;
                    iw.add(OnCallRoutineWire.item(i, d, today, nowLocal, me, byItem, imgs));
                }
                allItems.addAll(items);
                allWires.addAll(iw);
                sm.put("overdue", overdue);
                sm.put("pending", pending);
                sm.put("items", iw);
                secs.add(sm);
            }
            gm.put("sections", secs);
            out.add(gm);
        }
        // N-C: vardiya + atanan alanları tek toplu okumayla (atananı olan görev yoksa sorgu yok)
        annotateItems(c, allItems, allWires, me);
        // N-B: izleme bağı, "Şimdi kontrol et", kanıt ve tik anı sayaçları (bağ / kanıt yoksa okuma yok)
        annotateMonitors(c, p, d, today, dayCompleted, allItems, allWires);
        return out;
    }

    // ── Hafta şeridi ─────────────────────────────────────────────────────────────────────────────

    public record DayCell(LocalDate date, boolean workday, String holidayName, String nonWorkdayReason, String status, Integer required,
                          Integer resolved, Integer done, Integer skipped, Integer problemsOpened, String responsibleName,
                          String completedByName, String completedAt, boolean completedLate, boolean today) { }

    /** Haftanın günleri (Pzt–Paz) — durum + sayılar. Satırı açık / olmayan pencere içi günler canlı hesaplanır. */
    public List<DayCell> weekCells(TeamCtx c, LocalDate monday, LocalDate today, LocalTime nowLocal) {
        LocalDate sunday = monday.plusDays(6);
        return cells(c, monday, sunday, today, nowLocal);
    }

    /** Aralığın günleri (en çok 366). Pencere içindeki açık günler canlı; diğerleri anlık görüntü / tel durumu. */
    public List<DayCell> cells(TeamCtx c, LocalDate from, LocalDate to, LocalDate today, LocalTime nowLocal) {
        Map<String, DayRow> rowByDay = new HashMap<>();
        for (DayRow r : store.days(c.teamId(), from.toString(), to.toString())) rowByDay.put(r.day(), r);
        Map<String, Integer> probs = store.problemCountsByDay(c.teamId(), from.toString(), to.toString());
        // Canlı hesap gereken günler (pencere içi, satırı açık ya da yok, iş günü, duraklatılmamış)
        LocalDate liveFrom = today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS);
        List<LocalDate> live = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            DayRow r = rowByDay.get(d.toString());
            if (!d.isBefore(liveFrom) && !d.isAfter(today) && c.workday(d) && !c.paused(d) && c.configured()
                    && !c.inDeletedSpan(d) && (r == null || OnCallRoutineCodes.DAY_OPEN.equals(r.status()))) {
                live.add(d);
            }
        }
        List<Row> rows = List.of();
        if (!live.isEmpty()) {
            Set<String> seen = new HashSet<>();
            List<String[]> periods = new ArrayList<>();
            for (LocalDate d : live) {
                for (String[] pk : OnCallRoutinePlan.periodsSeenFrom(d)) {
                    if (seen.add(pk[0] + "|" + pk[1])) periods.add(pk);
                }
            }
            rows = store.items(c.teamId(), periods);
        }
        List<DayCell> out = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            DayRow r = rowByDay.get(d.toString());
            String status = wireStatus(c, d, r, today);
            Integer req = null, res = null, done = null, skipped = null;
            if (r != null && !OnCallRoutineCodes.DAY_OPEN.equals(r.status())) {
                req = r.requiredCount();
                done = r.doneCount();
                skipped = r.skippedCount();
                res = (done == null ? 0 : done) + (skipped == null ? 0 : skipped);
            } else if (live.contains(d)) {
                Sheet s = c.sheetOn(c.template(), d, r, rows, false);
                Progress pg = OnCallRoutinePlan.progress(s, today, nowLocal);
                req = pg.required();
                done = pg.done();
                skipped = pg.skipped();
                res = pg.resolved();
            }
            Integer po = r != null && r.problemsOpened() != null && !OnCallRoutineCodes.DAY_OPEN.equals(r.status())
                    ? r.problemsOpened() : probs.getOrDefault(d.toString(), 0);
            out.add(new DayCell(d, c.workday(d), c.holidayName(d), c.nonWorkdayReason(d), status, req, res, done, skipped, po,
                    r == null ? null : r.responsibleName(), r == null ? null : r.completedByName(),
                    r == null ? null : OnCallRoutineWire.z(r.completedAt()),
                    r != null && r.completedLate() && OnCallRoutineCodes.completed(r.status()), d.equals(today)));
        }
        return out;
    }

    Map<String, Object> weekBlock(TeamCtx c, LocalDate d, LocalDate today, LocalTime nowLocal) {
        LocalDate mon = OnCallRoutineCalendar.monday(d);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", mon.toString());
        m.put("from", mon.toString());
        m.put("to", mon.plusDays(6).toString());
        List<Map<String, Object>> days = new ArrayList<>();
        for (DayCell cell : weekCells(c, mon, today, nowLocal)) {
            Map<String, Object> dm = new LinkedHashMap<>();
            dm.put("date", cell.date().toString());
            dm.put("workday", cell.workday());
            dm.put("holiday_name", cell.holidayName());
            dm.put("non_workday_reason", cell.nonWorkdayReason());
            dm.put("status", cell.status());
            dm.put("required", cell.required());
            dm.put("resolved", cell.resolved());
            dm.put("problems_opened", cell.problemsOpened());
            dm.put("today", cell.today());
            days.add(dm);
        }
        m.put("days", days);
        return m;
    }

    // ── Önceki iş günü ───────────────────────────────────────────────────────────────────────────

    Map<String, Object> previousWorkday(TeamCtx c, LocalDate d, LocalDate today, LocalTime nowLocal) {
        if (!c.configured()) return null;
        LocalDate p = null;
        for (int i = 1; i <= 14; i++) {
            LocalDate x = d.minusDays(i);
            if (c.workday(x)) {
                p = x;
                break;
            }
        }
        if (p == null) return null;
        DayRow row = store.day(c.teamId(), p.toString());
        List<Row> rows = store.items(c.teamId(), OnCallRoutinePlan.periodsSeenFrom(p));
        Sheet s = sheet(c, p, row, rows, today);
        List<Item> pending = s.pendingRequired();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("date", p.toString());
        m.put("status", wireStatus(c, p, row, today));
        m.put("pending_total", pending.size());
        List<Map<String, Object>> list = new ArrayList<>();
        for (Item i : pending) {
            if (list.size() >= 10) break;
            Map<String, Object> im = new LinkedHashMap<>();
            im.put("task_id", i.taskId());
            im.put("title", i.title());
            list.add(im);
        }
        m.put("pending", list);
        return m;
    }

    // ── Sorunlar (tel) ───────────────────────────────────────────────────────────────────────────

    public List<Map<String, Object>> problemsWire(TeamCtx c, Perms p, List<ProblemRow> list, LocalDate today) {
        if (list.isEmpty()) return new ArrayList<>();
        Map<Long, List<ImageMeta>> imgs = store.imagesOf(list.stream().map(ProblemRow::id).toList());
        Map<Long, IncidentRecord> inc = incidentsOf(list);
        List<Map<String, Object>> out = new ArrayList<>();
        for (ProblemRow pr : list) {
            out.add(OnCallRoutineWire.problem(pr, imgs.getOrDefault(pr.id(), List.of()), incidentWire(pr, inc, p), today,
                    p.canWork(), canDeleteProblem(p, pr)));
        }
        enrichShares(out, list, p);
        enrichManagement(c, out, list, p, today);
        return out;
    }

    /**
     * Sorun yönetimi kart alanları (2026-12-11, paket B) — YALNIZ uygulanınca yazılır (ayarlar kapalı ve bağ yokken tel
     * bugünküyle aynı): {@code sla} (takım çözüm süresi açık + sorun açık), {@code recurring} (açık + eşik aşıldı; tek gruplu
     * sorgu), {@code link} (bağlı kayıt; sabit sayıda sorgu). Bir okuma düşerse o alan yazılmaz (bilinmiyor).
     */
    private static boolean isOpenProblem(ProblemRow pr) {
        return OnCallRoutineCodes.PROBLEM_OPEN.equals(pr.status());
    }

    private void enrichManagement(TeamCtx c, List<Map<String, Object>> out, List<ProblemRow> list, Perms p, LocalDate today) {
        Settings st = c == null ? null : c.settings();
        if (st != null && st.problems().sla().enabled()) {
            Instant now = now();
            for (int i = 0; i < list.size(); i++) {
                Map<String, Object> w = OnCallRoutineProblemRules.slaWire(
                        OnCallRoutineProblemRules.sla(st.problems().sla(), list.get(i), now));
                if (w != null) out.get(i).put("sla", w);
            }
        }
        if (st != null && st.problems().recurring().enabled() && c.teamId() != null) {
            Set<String> tasks = new LinkedHashSet<>();
            // Yalnız AÇIK sorunlar işaretlenir (inceleme B10): çözülmüş sorunda "olay kaydı açın" önerisi anlamsız
            for (ProblemRow pr : list) {
                if (isOpenProblem(pr) && pr.taskId() != null && !pr.taskId().isBlank()) tasks.add(pr.taskId());
            }
            if (!tasks.isEmpty()) {
                try {
                    OnCallRoutineSettings.Recurring r = st.problems().recurring();
                    Map<String, Integer> counts = store.problemCountsByTask(c.teamId(), tasks,
                            OnCallRoutineProblemRules.recurringFrom(today, r).toString());
                    for (int i = 0; i < list.size(); i++) {
                        ProblemRow pr = list.get(i);
                        Integer n = counts.get(pr.taskId());
                        if (isOpenProblem(pr) && OnCallRoutineProblemRules.recurring(r, pr.taskId(), n)) {
                            out.get(i).put("recurring", OnCallRoutineProblemRules.recurringWire(r, n));
                        }
                    }
                } catch (RuntimeException e) {
                    log.debug("Tekrarlayan sorun sayıları okunamadı (alan gönderilmez): {}", e.toString());
                }
            }
        }
        if (problemLinks != null) {
            try {
                Map<Long, Map<String, Object>> links = problemLinks.wire(list, p.links());
                for (int i = 0; i < list.size(); i++) {
                    Map<String, Object> l = links.get(list.get(i).id());
                    if (l != null) out.get(i).put("link", l);
                }
            } catch (RuntimeException e) {
                log.debug("Sorun bağları okunamadı (alan gönderilmez): {}", e.toString());
            }
        }
    }

    /**
     * "Kişiye bildir" (2026-12-02) kart alanları: {@code assignee}, {@code comment_count}, {@code notified} (kişi başına en
     * yeni elle bildirim / atama: ad, takım dışı, gördü mü), {@code my_unseen}. Sabit sorgu sayısı (sayılar, alıcılar, kişiler,
     * görülmemiş). Okunamazsa alanlar YOK (bilinmiyor — istemci "kimse" demez); sorun listesi yine döner.
     */
    private void enrichShares(List<Map<String, Object>> out, List<ProblemRow> list, Perms p) {
        if (shareStore == null || list.isEmpty()) return;
        try {
            List<Long> ids = list.stream().map(ProblemRow::id).toList();
            Map<Long, Integer> counts = shareStore.commentCounts(ids);
            Map<Long, List<Map<String, Object>>> notified = new HashMap<>();
            for (OnCallRoutineShareStore.CardRecipient r : shareStore.cardRecipients(ids, OnCallRoutineCodes.MAX_CARD_SHARES)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("user_id", r.userId());
                m.put("name", r.userName());
                m.put("external", r.external());
                m.put("kind", r.kind());
                m.put("seen_at", OnCallRoutineWire.z(r.seenAt()));
                m.put("at", OnCallRoutineWire.z(r.createdAt()));
                m.put("is_me", r.userId() != null && r.userId().equals(p.me()));
                notified.computeIfAbsent(r.problemId(), k -> new ArrayList<>()).add(m);
            }
            Map<Long, Integer> unseen = shareStore.unseenByProblem(p.me(), ids);
            Set<Long> assignees = new HashSet<>();
            for (ProblemRow pr : list) if (pr.assigneeId() != null) assignees.add(pr.assigneeId());
            Map<Long, Person> people = persons(assignees);
            for (int i = 0; i < list.size(); i++) {
                ProblemRow pr = list.get(i);
                Map<String, Object> m = out.get(i);
                Map<String, Object> a = null;
                if (pr.assigneeId() != null) {
                    Person person = people.get(pr.assigneeId());
                    a = new LinkedHashMap<>();
                    a.put("user_id", person == null ? null : pr.assigneeId());
                    a.put("name", person == null ? pr.assigneeName() : person.name());
                    a.put("active", person != null && person.active());
                    a.put("deleted", person == null);
                    a.put("is_me", pr.assigneeId().equals(p.me()));
                } else if (pr.assigneeName() != null && !pr.assigneeName().isBlank()) {
                    // kişi silindi: kimlik düştü, ad anlık görüntüsü kaldı ("silinmiş hesap")
                    a = new LinkedHashMap<>();
                    a.put("user_id", null);
                    a.put("name", pr.assigneeName());
                    a.put("active", false);
                    a.put("deleted", true);
                    a.put("is_me", false);
                }
                m.put("assignee", a);
                m.put("comment_count", counts.getOrDefault(pr.id(), 0));
                List<Map<String, Object>> nl = notified.getOrDefault(pr.id(), List.of());
                // en eskiden yeniye (kart "Bildirilenler" sırası)
                List<Map<String, Object>> ordered = new ArrayList<>(nl);
                java.util.Collections.reverse(ordered);
                m.put("notified", ordered);
                m.put("my_unseen", unseen.getOrDefault(pr.id(), 0));
            }
        } catch (RuntimeException e) {
            log.debug("Sorun kartı bildirim alanları okunamadı (alanlar gönderilmez): {}", e.toString());
        }
    }

    public static boolean canDeleteProblem(Perms p, ProblemRow pr) {
        return p.canWork() && (p.canManage() || (p.me() != null && p.me().equals(pr.createdById())));
    }

    private Map<Long, IncidentRecord> incidentsOf(List<ProblemRow> list) {
        Set<Long> ids = new HashSet<>();
        for (ProblemRow pr : list) if (pr.incidentRecordId() != null) ids.add(pr.incidentRecordId());
        Map<Long, IncidentRecord> out = new HashMap<>();
        if (ids.isEmpty() || incidents == null) return out;
        try {
            for (IncidentRecord r : incidents.findAllById(ids)) out.put(r.getId(), r);
        } catch (RuntimeException e) {
            log.debug("Olay kayıtları okunamadı (rutin sorunlarında gizli gösterilir): {}", e.toString());
        }
        return out;
    }

    private static Map<String, Object> incidentWire(ProblemRow pr, Map<Long, IncidentRecord> inc, Perms p) {
        if (pr.incidentRecordId() == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", pr.incidentRecordId());
        IncidentRecord r = inc.get(pr.incidentRecordId());
        if (r == null || p.incidentReadable() == null || !p.incidentReadable().test(r.getTeamId(), r.getCreatedByTeamId())) {
            m.put("hidden", true);
            return m;
        }
        m.put("title", r.getTitle());
        m.put("status", r.getStatus());
        return m;
    }

    // ── Devir paneli ─────────────────────────────────────────────────────────────────────────────

    Map<String, Object> handoverCurrent(TeamCtx c, Perms p, Period period) {
        HandoverRow h = store.handover(c.teamId(), period.key().toString());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("period_key", period.key().toString());
        m.put("from", period.first().toString());
        m.put("to", period.last().toString());
        m.put("note", h == null || h.note() == null ? "" : h.note());
        m.put("note_version", h == null ? 0 : h.noteVersion());
        m.put("note_by_name", h == null ? null : h.noteByName());
        m.put("note_at", h == null ? null : OnCallRoutineWire.z(h.noteAt()));
        m.put("writable", handoverNoteWritable(c, p, period.key().toString()));
        return m;
    }

    /** Önceki dönemin devir paneli: yeni dönemin ilk 3 iş gününde (dönem bittiyse); aksi halde null. */
    Map<String, Object> handoverPanel(TeamCtx c, Perms p, LocalDate d, Period current, LocalDate today, Instant now) {
        if (!c.configured() || d.isAfter(today)) return null;
        int idx = 0;
        boolean within = false;
        for (LocalDate x : current.days()) {
            if (!c.workday(x)) continue;
            idx++;
            if (x.equals(d)) {
                within = idx <= OnCallRoutineCodes.HANDOVER_SHOW_WORKDAYS;
                break;
            }
        }
        if (!within) return null;
        Period prev = OnCallRoutineCalendar.previous(c.rotation(), c.dayStart(), current);
        if (prev.end().isAfter(now)) return null;
        return handoverWire(c, p, prev, now);
    }

    public Map<String, Object> handoverWire(TeamCtx c, Perms p, Period prev, Instant now) {
        HandoverRow h = store.handover(c.teamId(), prev.key().toString());
        Map<String, Object> summary;
        boolean ready;
        if (h != null && h.summaryJson() != null) {
            summary = OnCallRoutineWire.readMap(h.summaryJson());
            ready = true;
        } else {
            summary = handoverSummary(c, prev).toMap();
            ready = false;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("period_key", prev.key().toString());
        m.put("from", prev.first().toString());
        m.put("to", prev.last().toString());
        m.put("show", true);
        m.put("responsible_names", responsibleNames(c, prev));
        m.put("note", h == null ? null : h.note());
        m.put("note_by_name", h == null ? null : h.noteByName());
        m.put("note_at", h == null ? null : OnCallRoutineWire.z(h.noteAt()));
        m.put("summary", summary);
        m.put("summary_ready", ready);
        boolean acked = h != null && h.ackAt() != null;
        m.put("acknowledged", acked);
        m.put("ack_by_name", h == null ? null : h.ackByName());
        m.put("ack_at", h == null ? null : OnCallRoutineWire.z(h.ackAt()));
        m.put("can_ack", p.canWork() && !acked && !prev.end().isAfter(now));
        return m;
    }

    List<String> responsibleNames(TeamCtx c, Period prev) {
        Set<String> names = new LinkedHashSet<>();
        for (DayRow r : store.days(c.teamId(), prev.first().toString(), prev.last().toString())) {
            if (r.responsibleName() != null && !r.responsibleName().isBlank()) names.add(r.responsibleName());
        }
        if (names.isEmpty()) {
            Responsible r = responsible(c, prev.first());
            if (r.name() != null) names.add(r.name());
        }
        return new ArrayList<>(names);
    }

    /** Devir özeti (§5.5) — gün durumları, atlanan / kaçırılan görev, sorunlar, gün notları. */
    public record HandoverSummary(int workdays, int completed, int partial, int incomplete, int missed, int skippedItems,
                                  int missedItems, int problemsOpened, int problemsOpen, List<Map<String, Object>> dayNotes,
                                  int openDays) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("workdays", workdays);
            m.put("completed", completed);
            m.put("partial", partial);
            m.put("incomplete", incomplete);
            m.put("missed", missed);
            m.put("skipped_items", skippedItems);
            m.put("missed_items", missedItems);
            m.put("problems_opened", problemsOpened);
            m.put("problems_open", problemsOpen);
            m.put("day_notes", dayNotes);
            m.put("open_days", openDays);
            return m;
        }
    }

    /**
     * Gün devir özetine girer mi: tamamlanmış, kapanmış ya da kapanma zamanı ({@link #dayCloseAt}) gelmiş. Devir saati gün
     * başlangıcından geç olan rotasyonda devir günü önceki döneme aittir ama devir anında hâlâ sürer — özete girmez
     * ({@code open_days} sayılır), işaretlenmeye devam eder. Gece yarısını geçen son vardiyası süren gün de henüz bitmemiştir.
     */
    public static boolean daySettled(Template t, DayRow r, LocalDate d, Instant now) {
        if (r != null && (OnCallRoutineCodes.completed(r.status()) || OnCallRoutineCodes.DAY_INCOMPLETE.equals(r.status())
                || OnCallRoutineCodes.DAY_MISSED.equals(r.status()))) {
            return true;
        }
        return !now.isBefore(dayCloseAt(t, d));
    }

    /**
     * Günün kapanma anı (2026-12-25 inceleme — TEK kural): vardiyasız şablonda ertesi gün 00:30 (İstanbul; önceki kural,
     * birebir); vardiyalı şablonda max(ertesi gün 00:30, son vardiyanın bitişi + {@link OnCallRoutineCodes#SHIFT_CLOSE_GRACE}) —
     * gece yarısını geçen son vardiya ertesi gün biter (22:00–06:00 → ertesi gün 06:30). Günün kapanma zamanının geldiğine
     * karar veren her yol bunu okur: gün kapanışı ({@code OnCallRoutineJob.closeDue} / {@code stillPending}), borç günleri
     * ({@code owedDue}), devir kapanışı ve devir özeti ({@link #daySettled}). Şablon = takımın GÜNCEL şablonu (kapanış her tur
     * gün gün sorulur, sürüm okumak tur başına sorgu demektir): kapanmamış günün vardiyası sonradan silinirse gün 00:30
     * kuralına döner.
     */
    public static Instant dayCloseAt(Template t, LocalDate d) {
        Instant close = OnCallRoutineCalendar.at(d.plusDays(1), OnCallRoutineJob.CLOSE_AFTER);
        if (t == null || t.shifts() == null || t.shifts().isEmpty()) return close;
        for (OnCallRoutineTemplate.Shift sh : t.shifts()) {
            Instant end = shiftEnd(d, sh).plus(OnCallRoutineCodes.SHIFT_CLOSE_GRACE);
            if (end.isAfter(close)) close = end;
        }
        return close;
    }

    /**
     * Günün bittiği an (geç tamamlama kararı): vardiyasız şablonda ertesi gün 00:00 (önceki "geçmiş gün" kuralı, birebir);
     * vardiyalı şablonda max(ertesi gün 00:00, son vardiyanın bitişi) — gece vardiyası sabah 05:50'de günü tamamlarsa geç
     * sayılmaz.
     */
    public static Instant dayEndAt(Template t, LocalDate d) {
        Instant end = OnCallRoutineCalendar.at(d.plusDays(1), LocalTime.MIDNIGHT);
        if (t == null || t.shifts() == null || t.shifts().isEmpty()) return end;
        for (OnCallRoutineTemplate.Shift sh : t.shifts()) {
            Instant e = shiftEnd(d, sh);
            if (e.isAfter(end)) end = e;
        }
        return end;
    }

    public HandoverSummary handoverSummary(TeamCtx c, Period prev) {
        Instant now = now();
        Map<String, DayRow> byDay = new HashMap<>();
        for (DayRow r : store.days(c.teamId(), prev.first().toString(), prev.last().toString())) byDay.put(r.day(), r);
        int workdays = 0, openDays = 0;
        List<DayRow> settled = new ArrayList<>();
        for (LocalDate x : prev.days()) {
            if (!c.workday(x)) continue;
            DayRow r = byDay.get(x.toString());
            if (!daySettled(c.template(), r, x, now)) {
                openDays++;
                continue;
            }
            workdays++;
            if (r != null) settled.add(r);
        }
        int completed = 0, partial = 0, incomplete = 0, missed = 0, skippedItems = 0, missedItems = 0;
        List<Map<String, Object>> notes = new ArrayList<>();
        for (DayRow r : settled) {
            switch (r.status()) {
                case OnCallRoutineCodes.DAY_COMPLETED -> completed++;
                case OnCallRoutineCodes.DAY_COMPLETED_PARTIAL -> partial++;
                case OnCallRoutineCodes.DAY_INCOMPLETE -> incomplete++;
                case OnCallRoutineCodes.DAY_MISSED -> missed++;
                default -> { }
            }
            if (r.skippedCount() != null) skippedItems += r.skippedCount();
            if ((OnCallRoutineCodes.DAY_INCOMPLETE.equals(r.status()) || OnCallRoutineCodes.DAY_MISSED.equals(r.status()))
                    && r.pendingCount() != null) {
                missedItems += r.pendingCount();
            }
            if (r.note() != null && !r.note().isBlank() && notes.size() < 7) {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("date", r.day());
                n.put("note", r.note().length() > 500 ? r.note().substring(0, 499) + "…" : r.note());
                n.put("by", r.noteByName());
                notes.add(n);
            }
        }
        int opened = store.countProblemsOnDays(c.teamId(), prev.first().toString(), prev.last().toString());
        int open = store.countProblems(c.teamId(), OnCallRoutineCodes.PROBLEM_OPEN);
        return new HandoverSummary(workdays, completed, partial, incomplete, missed, skippedItems, missedItems, opened, open, notes,
                openDays);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Hafta görünümü / takvim
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    static Map<String, Object> cellWire(DayCell cell, boolean full) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("date", cell.date().toString());
        m.put("workday", cell.workday());
        m.put("holiday_name", cell.holidayName());
        m.put("non_workday_reason", cell.nonWorkdayReason());
        m.put("status", cell.status());
        m.put("required", cell.required());
        if (full) m.put("resolved", cell.resolved());
        m.put("done", cell.done());
        m.put("skipped", cell.skipped());
        m.put("problems_opened", cell.problemsOpened());
        m.put("responsible_name", cell.responsibleName());
        if (full) m.put("completed_by_name", cell.completedByName());
        m.put("completed_at", cell.completedAt());
        m.put("completed_late", cell.completedLate());
        if (full) m.put("today", cell.today());
        return m;
    }

    /** Hafta görünümü (§4.1 {@code /week}): günler, haftalık / aylık bantlar, devir, günlük sorumlular. */
    public Map<String, Object> week(TeamCtx c, Perms p, LocalDate monday) {
        LocalDate today = today();
        LocalTime nowLocal = nowLocal();
        Instant now = now();
        LocalDate sunday = monday.plusDays(6);
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> wk = new LinkedHashMap<>();
        wk.put("key", monday.toString());
        wk.put("from", monday.toString());
        wk.put("to", sunday.toString());
        m.put("week", wk);
        List<Map<String, Object>> days = new ArrayList<>();
        for (DayCell cell : cells(c, monday, sunday, today, nowLocal)) days.add(cellWire(cell, true));
        m.put("days", days);
        // Bantlar: haftanın bugüne en yakın iş günü bağlamında (yoksa Pazartesi) — yalnız WEEK / MONTH görevleri
        LocalDate ctx = monday;
        LocalDate upTo = today.isBefore(sunday) ? today : sunday;
        for (LocalDate x = upTo; !x.isBefore(monday); x = x.minusDays(1)) {
            if (c.workday(x)) {
                ctx = x;
                break;
            }
        }
        List<Map<String, Object>> groups = List.of();
        if (c.configured()) {
            List<Row> rows = store.items(c.teamId(), OnCallRoutinePlan.periodsSeenFrom(ctx));
            boolean fz = ctx.isBefore(today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS));
            Sheet all = OnCallRoutinePlan.sheet(c.template(), c.settings(), c.holidays(), ctx, rows, fz);
            Sheet bands = new Sheet(all.items().stream()
                    .filter(i -> !OnCallRoutineCodes.KIND_DAY.equals(i.periodKind())).toList());
            groups = groups(c, bands, ctx, today, nowLocal, p, false, store.openProblemsByItem(c.teamId()));
        }
        m.put("groups", groups);
        Period period = c.period(ctx);
        m.put("handover_current", handoverCurrent(c, p, period));
        Period prev = OnCallRoutineCalendar.previous(c.rotation(), c.dayStart(), period);
        m.put("handover_previous", c.configured() && !prev.end().isAfter(now) ? handoverWire(c, p, prev, now) : null);
        Map<String, DayRow> rowByDay = new HashMap<>();
        for (DayRow r : store.days(c.teamId(), monday.toString(), sunday.toString())) rowByDay.put(r.day(), r);
        // Satırında sorumlu olmayan iş günleri toplu çözülür (sabit sorgu — gün başına responsible() çağrısı değil)
        List<LocalDate> unresolved = new ArrayList<>();
        for (LocalDate x = monday; !x.isAfter(sunday); x = x.plusDays(1)) {
            DayRow r = rowByDay.get(x.toString());
            if ((r == null || r.responsibleSource() == null) && c.workday(x)) unresolved.add(x);
        }
        Map<LocalDate, Responsible> resolved = unresolved.isEmpty() ? Map.of() : responsiblesForDays(c, unresolved);
        Map<String, Object> byDay = new LinkedHashMap<>();
        for (LocalDate x = monday; !x.isAfter(sunday); x = x.plusDays(1)) {
            DayRow r = rowByDay.get(x.toString());
            Map<String, Object> rm = new LinkedHashMap<>();
            if (r != null && r.responsibleSource() != null) {
                rm.put("name", r.responsibleName());
                rm.put("source", r.responsibleSource());
                rm.put("is_me", r.responsibleUserId() != null && r.responsibleUserId().equals(p.me()));
            } else if (c.workday(x)) {
                Responsible rs = resolved.getOrDefault(x, Responsible.none());
                rm.put("name", rs.name());
                rm.put("source", rs.source());
                rm.put("is_me", rs.userId() != null && rs.userId().equals(p.me()));
            } else {
                continue;
            }
            byDay.put(x.toString(), rm);
        }
        m.put("responsible_by_day", byDay);
        m.put("can_work", p.canWork());
        return m;
    }

    /** Takvim (§4.1 {@code /calendar}). */
    public Map<String, Object> calendar(TeamCtx c, LocalDate from, LocalDate to) {
        LocalDate today = today();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from.toString());
        m.put("to", to.toString());
        m.put("today", today.toString());
        m.put("routine_since", c.row() == null ? null : c.row().enabledSince());
        List<Map<String, Object>> days = new ArrayList<>();
        for (DayCell cell : cells(c, from, to, today, nowLocal())) days.add(cellWire(cell, false));
        m.put("days", days);
        return m;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Genel bakış / kişisel özet
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * {@code assigneesPending} (N-C): bugün bekleyen (çözülmemiş, kaldırılmamış) ve bir üyeye atanmış görevlerin atananları
     * (görev anahtarı → kullanıcı kimliği) — "bana atananlar" sayısı oturuma göre süzülür.
     */
    public record TodaySummary(LocalDate date, boolean workday, String status, Progress progress, int problemsOpen,
                               Responsible responsible, boolean handoverPendingAck, Map<String, Long> assigneesPending) {
        public TodaySummary {
            assigneesPending = assigneesPending == null ? Map.of() : Map.copyOf(assigneesPending);
        }

        public TodaySummary(LocalDate date, boolean workday, String status, Progress progress, int problemsOpen,
                            Responsible responsible, boolean handoverPendingAck) {
            this(date, workday, status, progress, problemsOpen, responsible, handoverPendingAck, Map.of());
        }

        /** Bu kişiye atanmış bekleyen görev sayısı. */
        public int assignedTo(Long userId) {
            if (userId == null) return 0;
            int n = 0;
            for (Long v : assigneesPending.values()) if (userId.equals(v)) n++;
            return n;
        }
    }

    /** Takımların bugünkü özeti (sabit sorgu sayısı). Yalnız yapılandırılmış + etkin takımlar. */
    public Map<Long, TodaySummary> todaySummaries(List<TeamCtx> ctxs) {
        Map<Long, TodaySummary> out = new HashMap<>();
        List<TeamCtx> active = ctxs.stream().filter(c -> c.configured() && c.enabled()).toList();
        if (active.isEmpty()) return out;
        LocalDate today = today();
        LocalTime nowLocal = nowLocal();
        Instant now = now();
        List<Long> ids = active.stream().map(TeamCtx::teamId).toList();
        Map<Long, DayRow> days = new HashMap<>();
        for (DayRow r : store.daysOfTeamsOn(ids, today.toString())) days.put(r.teamId(), r);
        Map<Long, List<Row>> rows = store.itemsOfTeams(ids, OnCallRoutinePlan.periodsSeenFrom(today));
        Map<Long, Integer> problems = store.openProblemCounts(ids);
        Map<Long, Responsible> resp = responsibles(active, today);
        // Devir onayı bekleyen önceki dönemler (tek sorgu)
        Map<Long, String> prevKey = new HashMap<>();
        for (TeamCtx c : active) {
            Period cur = c.period(today);
            if (!showsHandover(c, cur, today)) continue;
            Period prev = OnCallRoutineCalendar.previous(c.rotation(), c.dayStart(), cur);
            if (!prev.end().isAfter(now)) prevKey.put(c.teamId(), prev.key().toString());
        }
        Map<Long, HandoverRow> hand = new HashMap<>();
        if (!prevKey.isEmpty()) {
            for (HandoverRow h : store.handoversOf(prevKey.keySet(), new HashSet<>(prevKey.values()))) {
                if (h.periodKey().equals(prevKey.get(h.teamId()))) hand.put(h.teamId(), h);
            }
        }
        for (TeamCtx c : active) {
            DayRow row = days.get(c.teamId());
            Sheet s = sheet(c, today, row, rows.getOrDefault(c.teamId(), List.of()), today);
            Progress pg = OnCallRoutinePlan.progress(s, today, nowLocal);
            HandoverRow h = hand.get(c.teamId());
            boolean pendingAck = prevKey.containsKey(c.teamId()) && (h == null || h.ackAt() == null);
            Map<String, Long> assigned = new HashMap<>();
            String st = wireStatus(c, today, row, today);
            if (c.workday(today) && (OnCallRoutineCodes.DAY_OPEN.equals(st) || OnCallRoutineCodes.DAY_NONE.equals(st))) {
                for (Item i : s.items()) {
                    if (i.removed() || i.resolved()) continue;
                    Assignee a = assigneeOf(c.template(), i);
                    if (a != null) assigned.put(i.key(), a.userId());
                }
            }
            out.put(c.teamId(), new TodaySummary(today, c.workday(today), st, pg,
                    problems.getOrDefault(c.teamId(), 0), resp.getOrDefault(c.teamId(), Responsible.none()), pendingAck,
                    assigned));
        }
        return out;
    }

    /** Bir kişiye BUGÜN atanmış, bekleyen görev sayısı (N-C, bildirim kutusu "Görevlerim"). */
    public record AssignedRow(Long teamId, String teamName, LocalDate date, int count) { }

    /**
     * Kişiye bugün atanmış bekleyen görevler takım takım (N-C). Yalnız modülün açık olduğu, kurulu + etkin + silinmemiş
     * takımlar (ada göre ilk {@code maxTeams}); sayımı {@link #todaySummaries} yapar (sabit sorgu sayısı). Sonuç pod
     * belleğinde {@link #ASSIGNED_MEMO_MS} tutulur (modül görünürlüğü anahtardadır — gizlenen takım hemen düşer).
     */
    public List<AssignedRow> assignedTasksFor(Long userId, Collection<Long> teamIds, int maxTeams) {
        if (userId == null || teamIds == null || teamIds.isEmpty()) return List.of();
        Set<Long> ids = new java.util.TreeSet<>();
        for (Long t : teamIds) if (t != null && OnCallRoutineVisibility.visible(t)) ids.add(t);
        if (ids.isEmpty()) return List.of();
        String key = userId + "|" + ids + "|" + maxTeams + "|" + today();
        return assignedMemo.get(key, assignedMemoMs, false, () -> List.copyOf(computeAssigned(userId, ids, maxTeams)));
    }

    private List<AssignedRow> computeAssigned(Long userId, Set<Long> ids, int maxTeams) {
        List<TeamCtx> ctxs = liveCtxsByName(ids, maxTeams);
        Map<Long, TodaySummary> sums = todaySummaries(ctxs);
        List<AssignedRow> out = new ArrayList<>();
        for (TeamCtx c : ctxs) {
            TodaySummary s = sums.get(c.teamId());
            if (s == null) continue;
            int n = s.assignedTo(userId);
            if (n > 0) out.add(new AssignedRow(c.teamId(), c.teamName(), s.date(), n));
        }
        return out;
    }

    boolean showsHandover(TeamCtx c, Period current, LocalDate d) {
        int idx = 0;
        for (LocalDate x : current.days()) {
            if (!c.workday(x)) continue;
            idx++;
            if (x.equals(d)) return idx <= OnCallRoutineCodes.HANDOVER_SHOW_WORKDAYS;
        }
        return false;
    }

    /** Sonraki hatırlatma saati (bugün, gün tamamlanmamışsa; yoksa null). */
    public String nextReminder(TeamCtx c, TodaySummary s) {
        if (s == null || !s.workday() || OnCallRoutineCodes.completed(s.status()) || !c.settings().reminders().enabled()) return null;
        LocalTime now = nowLocal();
        for (String t : c.settings().reminders().times()) {
            if (LocalTime.parse(t).isAfter(now)) return t;
        }
        return null;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Şablon / ayarlar
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public Map<String, Object> templateView(TeamCtx c, boolean canEdit, BiPredicate<String, String> allows) {
        Map<String, Object> m = new LinkedHashMap<>();
        TeamRow r = c.row();
        boolean saved = r != null && r.templateVersion() > 0;
        m.put("configured", c.configured());
        m.put("template", saved ? OnCallRoutineTemplate.toWire(c.template()) : null);
        m.put("template_version", r == null ? 0 : r.templateVersion());
        m.put("template_updated_by_name", r == null ? null : r.templateUpdatedByName());
        m.put("template_updated_at", r == null ? null : OnCallRoutineWire.z(r.templateUpdatedAt()));
        m.put("template_unreadable", c.templateUnreadable());
        m.put("settings", OnCallRoutineSettings.toWire(c.settings()));
        m.put("settings_version", r == null ? 0 : r.settingsVersion());
        m.put("settings_updated_by_name", r == null ? null : r.settingsUpdatedByName());
        m.put("settings_updated_at", r == null ? null : OnCallRoutineWire.z(r.settingsUpdatedAt()));
        m.put("can_edit_template", canEdit);
        m.put("limits", OnCallRoutineTemplate.limits());
        m.put("signal_defs", OnCallRoutineSignals.defs(allows));
        return m;
    }

    public record SaveResult(boolean changed, Map<String, Object> data, Map<String, Object> audit) { }

    public SaveResult saveTemplate(Long teamId, Integer expectedVersion, Object templateRaw, String source, Actor actor) {
        return saveTemplate(teamId, expectedVersion, templateRaw, source, actor, null);
    }

    /**
     * Şablon kaydı; {@code viewer} verildiyse yeni / değişen izleme bağları kaydedenin görebildiği izlemeler arasında olmalı
     * (N-B). Bağın izlemesi her durumda var olmalı ve takımın (SY ya da UG) olmalı.
     */
    public SaveResult saveTemplate(Long teamId, Integer expectedVersion, Object templateRaw, String source, Actor actor,
                                   OnCallRoutineProblemLinks.Viewer viewer) {
        Template t = OnCallRoutineTemplate.parseStrict(templateRaw, today());
        // N-B: izleme bağları işlemden ÖNCE doğrulanır (dış dizin işlem içinde okunmaz); sürüm CAS eşzamanlı kaydı yakalar
        checkMonitorRefs(teamId, t, viewer);
        String json = OnCallRoutineTemplate.toJson(t);
        OnCallRoutineTemplate.checkSize(json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        String src = source != null && OnCallRoutineCodes.TEMPLATE_SOURCES.contains(source) ? source : "EDITOR";
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        String today = today().toString();
        // Tatil takvimi yazma işleminden ÖNCE okunur (işlem içinde dış kaynak okunmaz; 2026-12-24, N-A düzeltme).
        // takvim servisi hiç yoksa (dar test dilimi) tatil yoktur — uyarı yok; servis var ama okunamıyorsa uyarı verilir
        Set<LocalDate> hol = Set.of();
        boolean holKnown = holidays == null;
        if (holidays != null) {
            try {
                holKnown = holidays.known();
                hol = holidays.days();
            } catch (RuntimeException e) {
                log.debug("Tatil takvimi okunamadı (tek seferlik görev günü tatilsiz denetlenir): {}", e.toString());
            }
        }
        final Set<LocalDate> holidaysNow = hol;
        final boolean holidaysKnown = holKnown;
        return tx.execute(st -> {
            store.ensureTeamRow(teamId, now);
            TeamRow row = store.lockTeam(teamId);
            if (row.deleted()) throw OnCallRoutineErrors.routineDeleted();
            OnCallRoutineTemplate.Read old = OnCallRoutineTemplate.readStored(row.templateJson());
            if (row.templateJson() != null && !old.unreadable() && OnCallRoutineTemplate.toJson(old.template()).equals(json)) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("template", OnCallRoutineTemplate.toWire(old.template()));
                d.put("template_version", row.templateVersion());
                d.put("template_updated_by_name", row.templateUpdatedByName());
                d.put("template_updated_at", OnCallRoutineWire.z(row.templateUpdatedAt()));
                d.put("changed", false);
                return new SaveResult(false, d, null);
            }
            if (expectedVersion == null || row.templateVersion() != expectedVersion) {
                throw templateConflict(row.templateVersion(), row.templateUpdatedByName(), row.templateUpdatedAt());
            }
            // N-C: yeni / değişen varsayılan atanan etkin takım üyesi olmalı (eski, değişmeyen değer kaydı kilitlemez)
            checkDefaultAssignees(teamId, t, old.unreadable() ? null : old.template());
            int active = t.activeCount();
            Settings s = OnCallRoutineSettings.read(row.settingsJson());
            List<String> unchecked = checkOnceDates(t, old.unreadable() ? null : old.template(), s, today(),
                    holidaysNow, holidaysKnown);
            boolean enabled = s.enabled() && active > 0;
            String[] since = transitions(row, enabled, today);
            recordOwedDays(teamId, row, enabled, today());
            if (row.enabled() && !enabled) recordOwedPeriods(teamId, row, today().minusDays(1), today());
            int n = store.saveTemplate(teamId, row.templateVersion(), json, active, at, actor.id(), actor.name(), enabled,
                    since[0], since[1]);
            if (n != 1) throw templateConflict(row.templateVersion(), row.templateUpdatedByName(), row.templateUpdatedAt());
            int version = row.templateVersion() + 1;
            OnCallRoutineTemplateDiff.Summary sum = OnCallRoutineTemplateDiff.summary(old.template(), t);
            store.insertTemplateVersion(teamId, version, json, OnCallRoutineWire.json(sum.toMap()), src, at, actor.name());
            store.pruneTemplateVersions(teamId, OnCallRoutineCodes.MAX_TEMPLATE_VERSIONS);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("template", OnCallRoutineTemplate.toWire(t));
            d.put("template_version", version);
            d.put("template_updated_by_name", actor.name());
            d.put("template_updated_at", OnCallRoutineWire.z(at));
            d.put("summary", sum.toMap());
            d.put("changed", true);
            if (!unchecked.isEmpty()) d.put("warnings", onceHolidayWarnings(unchecked));
            Map<String, Object> audit = new LinkedHashMap<>(sum.toMap());
            audit.put("version", version);
            audit.put("source", src);
            return new SaveResult(true, d, audit);
        });
    }

    /**
     * Tek seferlik görevlerin günü (2026-12-24, N-A): YENİ ya da günü DEĞİŞEN tek seferlik görev bugün ya da ileride, en çok
     * {@link OnCallRoutineCodes#ONCE_MAX_AHEAD_DAYS} gün sonra ve takımın İŞ GÜNÜ olmalı (iş günü olmayan gün hiç gelmez).
     * Değişmeyen görev yeniden denetlenmez (günü geçmiş tek seferlik görev geçmişte kalır, şablon kaydı kilitlenmez).
     * Tatil takvimi çağıran tarafından işlemden önce okunur. Takvim hiç okunamadıysa ({@code holidaysKnown} false) ve takım
     * tatilleri atlıyorsa gün tatil denetimi YAPILMADAN kabul edilir (kayıt engellenmez); döndürülen listede o görevlerin
     * alan adı vardır — yanıt {@code warnings} ile söyler, sessizce kabul edilmez.
     */
    List<String> checkOnceDates(Template t, Template old, Settings s, LocalDate today, Set<LocalDate> hol,
                                boolean holidaysKnown) {
        List<String> unchecked = new ArrayList<>();
        if (hol == null) hol = Set.of();
        for (OnCallRoutineTemplate.Section sec : t.sections()) {
            for (OnCallRoutineTemplate.Task k : sec.tasks()) {
                if (!OnCallRoutineCodes.FREQ_ONCE.equals(k.frequency())) continue;
                OnCallRoutineTemplate.Located prev = old == null ? null : old.find(k.id());
                if (prev != null && OnCallRoutineCodes.FREQ_ONCE.equals(prev.task().frequency())
                        && Objects.equals(prev.task().onceDate(), k.onceDate())) continue;
                String f = "template." + sec.id() + "." + k.id() + ".once_date";
                LocalDate d = k.onceDay();
                if (d == null) {
                    throw OnCallRoutineTemplate.field(f, "Tek seferlik görev için bir gün seçin.", "Choose a day for the one-off task.");
                }
                if (d.isBefore(today)) {
                    throw OnCallRoutineTemplate.field(f, "Tek seferlik görevin günü geçmiş olamaz. Bugünü ya da ileri bir günü seçin.",
                            "A one-off task cannot be set for a past day. Choose today or a later day.");
                }
                if (d.isAfter(today.plusDays(OnCallRoutineCodes.ONCE_MAX_AHEAD_DAYS))) {
                    throw OnCallRoutineTemplate.field(f, "Tek seferlik görevin günü en çok " + OnCallRoutineCodes.ONCE_MAX_AHEAD_DAYS
                                    + " gün sonrası olabilir. Daha yakın bir gün seçin.",
                            "A one-off task can be at most " + OnCallRoutineCodes.ONCE_MAX_AHEAD_DAYS
                                    + " days ahead. Choose a nearer day.");
                }
                if (!OnCallRoutineCalendar.isWorkday(d, s, hol)) {
                    throw OnCallRoutineTemplate.field(f, "Seçilen gün takımın iş günü değil (hafta sonu ya da resmî tatil); görev o gün "
                                    + "gelmez. Bir iş günü seçin.",
                            "The chosen day is not a workday for the team (weekend or public holiday), so the task would never "
                                    + "appear. Choose a workday.");
                }
                if (!holidaysKnown && s.skipHolidays()) unchecked.add(f);
            }
        }
        return unchecked;
    }

    /** Tatil takvimi okunamadığı için tatil denetimi yapılmayan tek seferlik görevler (kodlar kalıcı). */
    static List<Map<String, Object>> onceHolidayWarnings(List<String> fields) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String f : fields) {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("code", OnCallRoutineCodes.WARN_ONCE_HOLIDAY_UNCHECKED);
            w.put("field", f);
            out.add(w);
        }
        return out;
    }

    private static com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException templateConflict(int v, String by, String at) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("current_version", v);
        extra.put("updated_by_name", by);
        extra.put("updated_at", OnCallRoutineWire.z(at));
        return OnCallRoutineErrors.concurrent(extra);
    }

    /**
     * Yeniden etkinleştirmede (false→true, {@code enabled_since} bugüne geçer) gün sonu rutini ETKİN bulmuş ama henüz
     * kapanmamış günler borç aralığı olarak saklanır (2026-12-11): [eski etkinleşme ya da kapanış işaretinin ertesi,
     * duraklatma gününden bir önceki gün / dün], en çok {@link OnCallRoutineJob#MAX_CATCHUP_DAYS} gün geriye. İş onları
     * normal kuralla kapatır. Çağıran takım satırını kilitlemiştir.
     */
    void recordOwedDays(Long teamId, TeamRow row, boolean enabled, LocalDate today) {
        if (row == null || row.enabled() || !enabled) return;
        LocalDate oldSince = OnCallRoutineJob.day(row.enabledSince());
        if (oldSince == null) return;
        LocalDate last = today.minusDays(1);
        LocalDate paused = OnCallRoutineJob.day(row.pausedSince());
        if (paused != null && !paused.isBefore(oldSince) && paused.minusDays(1).isBefore(last)) last = paused.minusDays(1);
        OnCallRoutineStore.DayCloseState st = store.dayCloseState(teamId);
        LocalDate from = oldSince;
        LocalDate marker = OnCallRoutineJob.day(st.closedThrough());
        if (marker != null && !marker.isBefore(from)) from = marker.plusDays(1);
        LocalDate floor = today.minusDays(OnCallRoutineJob.MAX_CATCHUP_DAYS);
        if (from.isBefore(floor)) from = floor;
        if (last.isBefore(from)) return;
        List<OnCallRoutineDeletion.Range> ranges = new ArrayList<>(st.owed());
        ranges.add(new OnCallRoutineDeletion.Range(from, last));
        store.setDayCloseOwed(teamId, st.owedJson(), OnCallRoutineStore.owedJson(ranges));
    }

    /** {@code enabled} geçişi: false→true {@code enabled_since} = bugün, true→false {@code paused_since} = bugün. */
    static String[] transitions(TeamRow row, boolean enabled, String today) {
        String enabledSince = row.enabledSince();
        String pausedSince = row.pausedSince();
        if (!row.enabled() && enabled) enabledSince = today;
        if (row.enabled() && !enabled) pausedSince = today;
        return new String[] {enabledSince, pausedSince};
    }

    public SaveResult saveSettings(Long teamId, Integer expectedVersion, Map<?, ?> patch, Actor actor) {
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        String today = today().toString();
        return tx.execute(st -> {
            store.ensureTeamRow(teamId, now);
            TeamRow row = store.lockTeam(teamId);
            if (row.deleted()) throw OnCallRoutineErrors.routineDeleted();
            Settings stored = OnCallRoutineSettings.read(row.settingsJson());
            Settings next = OnCallRoutineSettings.apply(stored, patch);
            if (next.equals(stored)) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("settings", OnCallRoutineSettings.toWire(stored));
                d.put("settings_version", row.settingsVersion());
                d.put("settings_updated_by_name", row.settingsUpdatedByName());
                d.put("settings_updated_at", OnCallRoutineWire.z(row.settingsUpdatedAt()));
                d.put("changed", false);
                return new SaveResult(false, d, null);
            }
            if (expectedVersion == null || row.settingsVersion() != expectedVersion) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("current_version", row.settingsVersion());
                extra.put("updated_by_name", row.settingsUpdatedByName());
                extra.put("updated_at", OnCallRoutineWire.z(row.settingsUpdatedAt()));
                throw OnCallRoutineErrors.concurrent(extra);
            }
            boolean enabled = next.enabled() && row.tasksActive() > 0;
            String[] since = transitions(row, enabled, today);
            recordOwedDays(teamId, row, enabled, today());
            if (row.enabled() && !enabled) recordOwedPeriods(teamId, row, today().minusDays(1), today());
            int n = store.saveSettings(teamId, row.settingsVersion(), OnCallRoutineSettings.toJson(next), at, actor.name(),
                    enabled, since[0], since[1]);
            if (n != 1) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("current_version", row.settingsVersion());
                throw OnCallRoutineErrors.concurrent(extra);
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("settings", OnCallRoutineSettings.toWire(next));
            d.put("settings_version", row.settingsVersion() + 1);
            d.put("settings_updated_by_name", actor.name());
            d.put("settings_updated_at", OnCallRoutineWire.z(at));
            d.put("changed", true);
            Map<String, Object> audit = new LinkedHashMap<>();
            audit.put("before", OnCallRoutineSettings.toWire(stored));
            audit.put("after", OnCallRoutineSettings.toWire(next));
            return new SaveResult(true, d, audit);
        });
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yumuşak silme / geri getirme / sıfırdan başlama (2026-12-02)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Silme / geri getirme sonucu: {@code changed} false = zaten o durumdaydı (yazma ve denetim yok). */
    public record DeleteResult(boolean changed, Map<String, Object> data, Map<String, Object> audit) { }

    /** Silinme durumunun tel biçimi ({@code deleted: null} = silinmemiş). */
    public static Map<String, Object> deletedWire(TeamRow row, boolean canRestore) {
        if (row == null || !row.deleted()) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", OnCallRoutineWire.z(row.deletedAt()));
        m.put("by_name", row.deletedByName());
        m.put("can_restore", canRestore);
        return m;
    }

    private Map<String, Object> stateWire(TeamRow row, boolean changed) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("changed", changed);
        d.put("deleted", row != null && row.deleted());
        d.put("deleted_at", row == null ? null : OnCallRoutineWire.z(row.deletedAt()));
        d.put("deleted_by_name", row == null ? null : row.deletedByName());
        d.put("restored_at", row == null ? null : OnCallRoutineWire.z(row.restoredAt()));
        d.put("restored_by_name", row == null ? null : row.restoredByName());
        d.put("template_version", row == null ? 0 : row.templateVersion());
        d.put("tasks_active", row == null ? 0 : row.tasksActive());
        d.put("enabled", row != null && row.enabled() && !row.deleted());
        return d;
    }

    /**
     * Rutini siler (yumuşak): takım satırı kilitli, tek işlem. Şablonu hiç kaydedilmemiş takım → 409 ROUTINE_NOT_CONFIGURED;
     * zaten silinmiş → değişiklik yok. Koşullu UPDATE ({@code deleted_at IS NULL}): iki pod → tek değişiklik, tek olay.
     */
    public DeleteResult deleteRoutine(Long teamId, Actor actor) {
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        String today = today().toString();
        return tx.execute(st -> {
            TeamRow row = store.lockTeam(teamId);
            if (row == null || row.templateVersion() <= 0) throw OnCallRoutineErrors.notConfigured();
            if (row.deleted()) return new DeleteResult(false, stateWire(row, false), null);
            recordOwedPeriods(teamId, row, today().minusDays(1), today());
            if (store.markDeleted(teamId, at, actor.id(), actor.name()) != 1) {
                return new DeleteResult(false, stateWire(store.team(teamId), false), null);
            }
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("template_version", row.templateVersion());
            det.put("tasks_active", row.tasksActive());
            det.put("was_enabled", row.enabled());
            event(teamId, today, OnCallRoutineCodes.EV_ROUTINE_DELETE, null, null, actor, at, det);
            TeamRow after = store.team(teamId);
            return new DeleteResult(true, stateWire(after, true), det);
        });
    }

    /**
     * Rutini geri getirir: silinme günü ile bugünden önceki gün arası kapanmış silinme aralığı olur (aynı gün silip geri
     * getirmek aralık bırakmaz). {@code enabled} ayardan ve etkin görev sayısından yeniden hesaplanır; {@code enabled_since}
     * korunur (silinen günler aralıkla dışlanır, istatistik geçmişi kaybolmaz). Silinmemiş → değişiklik yok.
     */
    public DeleteResult restoreRoutine(Long teamId, Actor actor) {
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        LocalDate today = today();
        return tx.execute(st -> {
            TeamRow row = store.lockTeam(teamId);
            if (row == null || row.templateVersion() <= 0) throw OnCallRoutineErrors.notConfigured();
            if (!row.deleted()) return new DeleteResult(false, stateWire(row, false), null);
            String ranges = closedRanges(row, today);
            Settings s = OnCallRoutineSettings.read(row.settingsJson());
            boolean enabled = s.enabled() && row.tasksActive() > 0;
            String since = enabled && row.enabledSince() == null ? today.toString() : row.enabledSince();
            if (store.markRestored(teamId, row.deletedAt(), ranges, at, actor.name(), enabled, since) != 1) {
                return new DeleteResult(false, stateWire(store.team(teamId), false), null);
            }
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("deleted_at", OnCallRoutineWire.z(row.deletedAt()));
            det.put("deleted_by_name", row.deletedByName());
            det.put("enabled", enabled);
            event(teamId, today.toString(), OnCallRoutineCodes.EV_ROUTINE_RESTORE, null, null, actor, at, det);
            return new DeleteResult(true, stateWire(store.team(teamId), true), det);
        });
    }

    /**
     * Sıfırdan başlar: yalnız silinmiş rutin (değilse 409 ROUTINE_NOT_DELETED). Silinme kalkar, şablon BOŞ yeni sürüm olur
     * (eski şablon sürüm geçmişinde kalır, kaynak {@code FRESH}), rutin etkin değil (etkin görev yok); ayarlar ve gün kayıtları
     * korunur. Koşullu UPDATE (okunan silinme anı + şablon sürümü).
     */
    public DeleteResult startFresh(Long teamId, Actor actor) {
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        LocalDate today = today();
        Template empty = Template.empty();
        String json = OnCallRoutineTemplate.toJson(empty);
        return tx.execute(st -> {
            TeamRow row = store.lockTeam(teamId);
            if (row == null || !row.deleted()) throw OnCallRoutineErrors.notDeleted();
            String ranges = closedRanges(row, today);
            if (store.startFresh(teamId, row.deletedAt(), row.templateVersion(), json, ranges, at, actor.id(), actor.name()) != 1) {
                throw OnCallRoutineErrors.concurrent(new LinkedHashMap<>(Map.of("current_version", row.templateVersion())));
            }
            int version = row.templateVersion() + 1;
            OnCallRoutineTemplate.Read old = OnCallRoutineTemplate.readStored(row.templateJson());
            OnCallRoutineTemplateDiff.Summary sum = OnCallRoutineTemplateDiff.summary(old.template(), empty);
            store.insertTemplateVersion(teamId, version, json, OnCallRoutineWire.json(sum.toMap()), OnCallRoutineCodes.SOURCE_FRESH,
                    at, actor.name());
            store.pruneTemplateVersions(teamId, OnCallRoutineCodes.MAX_TEMPLATE_VERSIONS);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("previous_version", row.templateVersion());
            det.put("version", version);
            det.put("deleted_at", OnCallRoutineWire.z(row.deletedAt()));
            event(teamId, today.toString(), OnCallRoutineCodes.EV_ROUTINE_START_FRESH, null, null, actor, at, det);
            return new DeleteResult(true, stateWire(store.team(teamId), true), det);
        });
    }

    /** Kalıcı silme sonucu: tel verisi + denetim ayrıntısı (yalnız sayılar — içerik yok). */
    public record PurgeResult(Map<String, Object> data, Map<String, Object> audit) { }

    /**
     * Rutini KALICI siler (2026-12-12): yalnız yumuşak silinmiş rutin (değilse 409 ROUTINE_NOT_DELETED); yazılan takım adı
     * takımın güncel adıyla eşleşmeli ({@link #purgeNameMatches}; değilse 400 alan {@code confirm_name}). Takım satırı önce
     * kilitlenir (kilit sırası takım → …), tek işlemde rutinin TÜM satırları silinir ({@link OnCallRoutineStore#purgeForTeam});
     * takımın kendisine dokunulmaz — sonra takımda rutin yoktur (hiç tanımlanmamış gibi), sıfırdan kurulabilir. Olay yazılmaz
     * (olaylar da silinir); iz denetim kaydıdır.
     */
    public PurgeResult purgeRoutine(Long teamId, String teamName, Object confirmName, Actor actor) {
        return tx.execute(st -> {
            TeamRow row = store.lockTeam(teamId);
            if (row == null) throw OnCallRoutineErrors.notConfigured();
            if (!row.deleted()) throw OnCallRoutineErrors.notDeletedForPurge();
            if (!purgeNameMatches(confirmName, teamName)) throw OnCallRoutineErrors.purgeNameMismatch();
            Map<String, Integer> counts = store.purgeForTeam(teamId);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("deleted_at", OnCallRoutineWire.z(row.deletedAt()));
            det.put("deleted_by_name", row.deletedByName());
            det.put("template_version", row.templateVersion());
            int total = 0;
            for (Map.Entry<String, Integer> e : counts.entrySet()) {
                det.put("rows_" + e.getKey(), e.getValue());
                total += e.getValue() == null ? 0 : e.getValue();
            }
            det.put("rows_total", total);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("purged", true);
            data.put("deleted", false);
            data.put("rows_total", total);
            data.put("rows", new LinkedHashMap<>(counts));
            return new PurgeResult(data, det);
        });
    }

    /**
     * Kalıcı silme onayı: yazılan ad ile takımın güncel adı, baş / son boşluk atılıp Türkçe harf katlamasıyla
     * ({@link com.sitemonitor.service.keyword.KeywordFold}: İ / I / ı / i → i, büyük / küçük harf duyarsız) eşit olmalı. Ön
     * yüz eşi {@code routinePurgeModel.purgeNameMatches} (aynı kural, {@code utils/keywordFold.js}).
     */
    public static boolean purgeNameMatches(Object raw, String teamName) {
        if (!(raw instanceof String s) || teamName == null) return false;
        String typed = com.sitemonitor.service.keyword.KeywordFold.fold(s.strip());
        String name = com.sitemonitor.service.keyword.KeywordFold.fold(teamName.strip());
        return !typed.isEmpty() && typed.equals(name);
    }

    /** Silinme günü → dünü kapanmış aralık olarak ekler (aynı gün → değişmez). */
    static String closedRanges(TeamRow row, LocalDate today) {
        LocalDate from = row.deletedDay();
        if (from == null) return row.deletedRangesJson();
        return OnCallRoutineDeletion.append(row.deletedRangesJson(), from, today.minusDays(1));
    }

    /** Silinmiş rutinler (yönetici listesi; görünür takımlarla sınırlı — çağıran süzer). */
    public List<TeamRow> deletedRoutines(int limit) {
        return store.deletedTeams(limit);
    }

    /** Silinmiş rutinler, kapsam SQL'de ({@code teamIds} null = hepsi) — sınır kapsamdan sonra. */
    public List<TeamRow> deletedRoutines(Collection<Long> teamIds, int limit) {
        return store.deletedTeams(teamIds, limit);
    }

    public List<Map<String, Object>> versions(Long teamId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (OnCallRoutineStore.VersionRow v : store.versions(teamId, OnCallRoutineCodes.MAX_TEMPLATE_VERSIONS)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", v.version());
            m.put("saved_at", OnCallRoutineWire.z(v.savedAt()));
            m.put("saved_by_name", v.savedByName());
            m.put("source", v.source());
            m.put("summary", OnCallRoutineWire.readMap(v.summaryJson()));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> version(Long teamId, int v) {
        OnCallRoutineStore.VersionRow row = store.version(teamId, v);
        if (row == null) throw OnCallRoutineErrors.versionNotFound();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", row.version());
        m.put("template", OnCallRoutineTemplate.toWire(OnCallRoutineTemplate.readStored(row.templateJson()).template()));
        m.put("saved_at", OnCallRoutineWire.z(row.savedAt()));
        m.put("saved_by_name", row.savedByName());
        m.put("source", row.source());
        return m;
    }

    /** Takımın etkin üyeleri (devralma seçicisi) — ad sırası (Türkçe). */
    public List<Map<String, Object>> people(Long teamId, Long me) {
        Map<Long, Object[]> byId = new LinkedHashMap<>();
        for (Object[] r : users.findActiveMemberRowsOfTeams(List.of(teamId))) {
            if (r == null || !(r[0] instanceof Number id)) continue;
            byId.putIfAbsent(id.longValue(), r);
        }
        java.text.Collator coll = java.text.Collator.getInstance(java.util.Locale.forLanguageTag("tr"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] r : byId.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            Long id = ((Number) r[0]).longValue();
            String username = (String) r[1];
            m.put("user_id", id);
            m.put("name", displayNameOf(username, (String) r[2], (String) r[3], (String) r[4]));
            m.put("username", username);
            m.put("is_me", id.equals(me));
            out.add(m);
        }
        out.sort(Comparator.comparing(m -> String.valueOf(m.get("name")), coll));
        return out.size() > MAX_PEOPLE ? new ArrayList<>(out.subList(0, MAX_PEOPLE)) : out;
    }

    /**
     * Şablon görevlerindeki "ilgili kişiler"in (Z2, 2026-12-02) ad / durum listesi — TEK toplu okuma (≤ görev × 10 kimlik).
     * Silinmiş kişi {@code deleted: true} (kimlik telde opak çevrilemez → null olur; arayüz "silinmiş hesap" der).
     */
    public List<Map<String, Object>> contactPeople(Template t) {
        Set<Long> ids = new LinkedHashSet<>();
        if (t != null) {
            for (OnCallRoutineTemplate.Section s : t.sections()) {
                for (OnCallRoutineTemplate.Task task : s.tasks()) {
                    ids.addAll(task.contactUserIds());
                    if (task.assigneeUserId() != null) ids.add(task.assigneeUserId());   // N-C: varsayılan atanan
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        if (ids.isEmpty()) return out;
        Map<Long, Person> found;
        try {
            found = persons(ids);
        } catch (RuntimeException e) {
            log.debug("İlgili kişiler okunamadı: {}", e.toString());
            return out;
        }
        for (Long id : ids) {
            Person p = found.get(id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user_id", id);
            m.put("name", p == null ? null : p.name());
            m.put("active", p != null && p.active());
            m.put("deleted", p == null);
            out.add(m);
        }
        return out;
    }

    public boolean activeMember(Long teamId, Long userId) {
        if (userId == null) return false;
        for (Object[] r : users.findActiveMemberRowsOfTeams(List.of(teamId))) {
            if (r != null && r[0] instanceof Number id && id.longValue() == userId) return true;
        }
        return false;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yazma kuralları — ortak
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public static LocalDate parseDate(Object raw, String field) {
        if (raw instanceof String s && s.length() == 10) {
            try {
                return LocalDate.parse(s);
            } catch (RuntimeException ignored) {
                // aşağıda alan hatası
            }
        }
        throw OnCallRoutineErrors.field(field, "Tarih yyyy-AA-gg biçiminde olmalı (ör. 2026-11-26).",
                "The date must be yyyy-MM-dd (e.g. 2026-11-26).");
    }

    /**
     * Gün yazımı ön koşulları: yapılandırılmış, silinmemiş, gelecekte değil, pencere içinde, rutinin silinmiş olduğu bir gün
     * değil, duraklatılmamış.
     */
    public void checkDayWrite(TeamCtx c, LocalDate d, LocalDate today) {
        if (!c.configured()) throw OnCallRoutineErrors.notConfigured();
        if (c.deleted()) throw OnCallRoutineErrors.routineDeleted();
        if (d.isAfter(today)) throw OnCallRoutineErrors.dayInFuture();
        if (d.isBefore(today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS))) throw OnCallRoutineErrors.dayLocked();
        if (c.inDeletedSpan(d)) throw OnCallRoutineErrors.deletedDay();
        if (c.paused(d)) throw OnCallRoutineErrors.paused();
    }

    /**
     * Yazma işleminin İLK adımı (hata avı 2026-12-10): takım satırını kilitler ve rutinin bu arada silinmediğini yeniden
     * denetler. Bağlam ({@link TeamCtx}) işlemden önce okunur; silme aynı anda gelirse yazım silinmiş rutine düşerdi. Kilit
     * sırası her yerde takım → gün → görev / sorun (silme / geri getirme de takım satırını kilitler).
     */
    void lockLiveTeam(Long teamId) {
        // Dar kilit (inceleme 2026-12-24): yalnız deleted_at — şablon / ayar JSON'u her yazımda okunmaz
        OnCallRoutineStore.TeamLock row = store.lockTeamState(teamId);
        if (row != null && row.deleted()) throw OnCallRoutineErrors.routineDeleted();
    }

    /**
     * Görevin bu günde planlanan örneği (sanal; eklenecek) — maddeleşmiş satır varsa null (satır kullanılır). Kapanmış /
     * tamamlanmış günün sayfası donmuştur: o güne ait olmayan yeni günlük görev eklenmez. Kural dışıysa kodlu hata.
     */
    Item plannedItem(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey, Row existing) {
        if (existing != null) {
            if (!OnCallRoutinePlan.rowVisibleOn(existing, d)) throw OnCallRoutineErrors.periodMismatch();
            return null;
        }
        DayRow pre = store.day(c.teamId(), d.toString());
        if (OnCallRoutineCodes.KIND_DAY.equals(kind) && pre != null && !OnCallRoutineCodes.DAY_OPEN.equals(pre.status())) {
            throw OnCallRoutineErrors.taskNotFound();
        }
        OnCallRoutineTemplate.Located loc = c.template().find(taskId);
        if (loc != null && loc.task().active()) {
            if (!c.workday(d)) throw OnCallRoutineErrors.notWorkday();
            Sheet s = c.sheetOn(c.template(), d, pre, List.of(), false);
            Item i = s.find(kind, periodKey, taskId);
            if (i == null) throw OnCallRoutineErrors.periodMismatch();
            return i;
        }
        throw OnCallRoutineErrors.taskNotFound();
    }

    /**
     * Gün satırı yoksa sorumlu anlık görüntüsüyle ekler (sorumlu yalnız satır yokken hesaplanır). İş günü OLMAYAN güne satır
     * eklenmez (inceleme 2026-11-26 #5: hafta sonu haftalık / aylık görev işareti ya da genel sorun boş bir OPEN gün
     * satırı bırakıyordu — istatistiğe ve kapanışa girmesin); o yazımlar gün satırı olmadan yürür (görev / sorun satırı
     * kendi kilidiyle yazılır).
     */
    DayRow ensureDayRow(TeamCtx c, LocalDate d, Instant now) {
        if (!c.workday(d)) return null;
        DayRow day = store.day(c.teamId(), d.toString());
        if (day == null) {
            Responsible r = responsible(c, d);
            store.ensureDay(c.teamId(), d.toString(), OnCallRoutineCalendar.weekKey(d), c.period(d).key().toString(),
                    r.userId(), r.name(), r.source(), now);
            day = store.day(c.teamId(), d.toString());
        }
        // N-A: her yazımda eksik kesin kararlar eklenir (gün sürerken sonradan eklenen bakım "bakım günü" EVET olarak kalıcılaşır);
        // şablonda koşullu görev yoksa ya da görüntü tamsa okuma da yazma da yapılmaz
        if (day != null && !c.facts().equals(OnCallRoutinePlan.Facts.UNKNOWN)) settleConditions(c, c.template(), d, day, false);
        return day;
    }

    /**
     * İşlemden ÖNCE (inceleme 2026-12-24 #1): şablonun kullandığı ve gün satırında henüz kararı olmayan koşulları bağlamın
     * belleğine okur. İşlem içindeki kesinleştirme ({@link #settleConditions} {@code finalize}) kararları bellekten alır;
     * bir veritabanı işlemi açıkken koşul kaynağı (alarm blokları, bakım pencereleri, tatil takvimi) okunmaz — PostgreSQL'de
     * düşen bir okuma işlemi bozmaz (25P02) ve uzak sorgu kilit tutulurken beklemez.
     */
    void prewarmConditions(TeamCtx c, Template tpl, LocalDate d, DayRow day) {
        if (c.facts().equals(OnCallRoutinePlan.Facts.UNKNOWN)) return;
        Set<String> used = OnCallRoutineConditionSnapshot.usedConditions(tpl);
        if (used.isEmpty()) return;
        Map<String, String> snap = OnCallRoutineConditionSnapshot.parse(day == null ? null : day.conditionsJson());
        for (String cond : used) {
            if (!snap.containsKey(cond)) OnCallRoutinePlan.conditionState(c.facts(), cond, d);
        }
    }

    /**
     * Gün satırına koşul kararlarını yazar (2026-12-24, N-A) ve bu kararlarla koşul girdisini döner. {@code finalize} false
     * (gün maddeleşiyor): yalnız kesin geçmiş kararlar; true (kapanış / tamamlama, gün satırı kilitli): kullanılan her koşul
     * (U dahil). Var olan karar korunur; yarışı kaybeden yazım satırdaki kararı kullanır. Şablonda koşullu görev yoksa yazmaz.
     */
    OnCallRoutinePlan.Facts settleConditions(TeamCtx c, Template tpl, LocalDate d, DayRow day, boolean finalize) {
        Map<String, String> existing = OnCallRoutineConditionSnapshot.parse(day == null ? null : day.conditionsJson());
        Set<String> used = OnCallRoutineConditionSnapshot.usedConditions(tpl);
        if (day == null || used.isEmpty()) return OnCallRoutineConditionSnapshot.overlay(c.facts(), existing, d);
        Map<String, String> merged = OnCallRoutineConditionSnapshot.merge(existing, c.facts(), used, d,
                finalize || d.isBefore(today()), finalize);
        if (!merged.equals(existing)) {
            String json = OnCallRoutineConditionSnapshot.write(merged);
            if (json != null && store.updateDayConditions(c.teamId(), d.toString(), day.conditionsJson(), json) != 1) {
                DayRow fresh = store.day(c.teamId(), d.toString());
                return OnCallRoutineConditionSnapshot.overlay(c.facts(),
                        OnCallRoutineConditionSnapshot.parse(fresh == null ? null : fresh.conditionsJson()), d);
            }
        }
        return OnCallRoutineConditionSnapshot.overlay(c.facts(), merged, d);
    }

    public static Map<String, Object> dayBrief(DayRow row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", row == null ? OnCallRoutineCodes.DAY_NONE : row.status());
        m.put("version", row == null ? 0 : row.version());
        m.put("completed_by_name", row == null ? null : row.completedByName());
        m.put("completed_at", row == null ? null : OnCallRoutineWire.z(row.completedAt()));
        return m;
    }

    /** Alan geçmişi satırı — değişikliğin KENDİ işleminde (geri alınan değişiklik iz bırakmaz). */
    void event(Long teamId, String day, String kind, String taskId, Long problemId, Actor a, String at, Map<String, ?> detail) {
        store.insertEvent(teamId, day, kind, taskId, problemId, a == null ? null : a.id(), a == null ? null : a.name(), at,
                OnCallRoutineWire.detail(detail));
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // İşaretleme
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record StateResult(String status, Row row) { }

    /**
     * Görevin durumunu değiştirir (tek işlem; kilit sırası gün → görev). {@code writeEvent} false → olay yazılmaz (toplu işaret
     * tek bir {@code SECTION_DONE} yazar). Aynı durum → {@code unchanged}; beklenen durum tutmazsa {@code ITEM_CHANGED}.
     */
    public StateResult applyState(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey, String state,
                                  String expected, String skipReason, Actor a, boolean writeEvent) {
        return applyState(c, d, taskId, kind, periodKey, state, expected, skipReason, a, writeEvent, TickInput.NONE);
    }

    /**
     * "Yapıldı" tikiyle gelen paket A girdileri (2026-12-11). {@code measureRaw}: ölçüm değeri (yoksa null). {@code verify}:
     * kullanıcı "Sistem doğruladı — onayla" ile işaretledi; {@code verifyValue} sinyalin SUNUCUDA okunan değeri,
     * {@code verifyReadable} false = sinyal gizli / okunamadı / kısmi (doğrulama yapılmaz, öneri hiç yeşil değildir).
     * {@code signalsJson} (2026-12-25, N-B): görevin bağlı sinyallerinin tik anındaki değerleri (denetleyici işlemin
     * DIŞINDA okur — {@link OnCallRoutineEvidence#signalsSnapshot}); yalnız "yapıldı" ile yazılır.
     */
    public record TickInput(Object measureRaw, boolean verify, Long verifyValue, boolean verifyReadable, String signalsJson) {
        public static final TickInput NONE = new TickInput(null, false, null, false, null);

        /** N-B öncesi biçim (tik anı sinyalleri yok). */
        public TickInput(Object measureRaw, boolean verify, Long verifyValue, boolean verifyReadable) {
            this(measureRaw, verify, verifyValue, verifyReadable, null);
        }
    }

    /**
     * Satırın sayfadaki görünümü (açık gün = güncel şablon, donmuş = satır anlık görüntüsü). {@code facts} koşul girdisi:
     * yalnız kalite tanımı (ölçüm / kanıt / adım / dört göz) okunan yerlerde {@link #qualityItem} — koşul kalite tanımını
     * değiştirmez, işlem içinde koşul kaynağı okunmaz (inceleme 2026-12-24 #1).
     */
    Item sheetItem(TeamCtx c, LocalDate d, Row row, OnCallRoutinePlan.Facts facts) {
        Sheet s = OnCallRoutinePlan.sheet(c.template(), c.settings(), c.holidays(), d, List.of(row), false, facts);
        Item i = s.find(row.periodKind(), row.periodKey(), row.taskId());
        if (i != null) return i;
        Sheet frozen = OnCallRoutinePlan.sheet(c.template(), c.settings(), c.holidays(), d, List.of(row), true, facts);
        return frozen.find(row.periodKind(), row.periodKey(), row.taskId());
    }

    /** Yalnız kalite tanımı için satır görünümü (koşul girdisi kullanılmaz — bilinmeyen koşullu görev de görünür). */
    Item qualityItem(TeamCtx c, LocalDate d, Row row) {
        return sheetItem(c, d, row, OnCallRoutinePlan.Facts.UNKNOWN);
    }

    /**
     * "Yapıldı" tikinin kalite denetimi (satır kilitliyken): ölçüm (zorunluysa boş olamaz; aralık dışı yalnız UYARI), kanıt
     * (not / görsel; yoksa {@code EVIDENCE_REQUIRED}), sistem doğrulaması (koşul sunucuda yeniden sınanır). Kalite tanımı
     * olmayan görevde null (eski davranış).
     */
    OnCallRoutineStore.TickQuality tickQuality(TeamCtx c, LocalDate d, Row row, TickInput in) {
        Item cur = qualityItem(c, d, row);
        OnCallRoutineQuality.Quality q = cur == null ? null : cur.quality();
        if (q == null) {
            if (in.verify()) throw OnCallRoutineErrors.verifyUnavailable();
            return null;
        }
        OnCallRoutineQuality.MeasureValue mv = null;
        if (q.measure() != null) {
            mv = OnCallRoutineQuality.value(q.measure(), in.measureRaw());
            if (mv == null && q.measure().required()) throw OnCallRoutineErrors.measureRequired();
        }
        if (q.needsEvidence()) {
            boolean note = q.acceptsNote() && row.note() != null && !row.note().isBlank();
            boolean img = !note && q.acceptsImage() && store.countItemImages(row.id()) > 0;
            if (!note && !img) throw OnCallRoutineErrors.evidenceRequired(q.evidence());
        }
        String vs = null;
        Long vv = null;
        if (in.verify()) {
            if (q.verify() == null || !in.verifyReadable() || in.verifyValue() == null) {
                throw OnCallRoutineErrors.verifyUnavailable();
            }
            if (!q.verify().test(in.verifyValue())) throw OnCallRoutineErrors.verifyNotMet(in.verifyValue());
            vs = q.verify().signal();
            vv = in.verifyValue();
        }
        if (mv == null && vs == null) return null;
        return new OnCallRoutineStore.TickQuality(mv == null ? null : mv.value(), mv == null ? null : mv.alert(), vs, vv);
    }

    public StateResult applyState(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey, String state,
                                  String expected, String skipReason, Actor a, boolean writeEvent, TickInput input) {
        TickInput in = input == null ? TickInput.NONE : input;
        checkDayWrite(c, d, today());
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        Row existing = store.item(c.teamId(), kind, periodKey, taskId);
        Item planned = plannedItem(c, d, taskId, kind, periodKey, existing);
        ensureDayRow(c, d, now);
        return tx.execute(st -> {
            lockLiveTeam(c.teamId());
            DayRow day = store.lockDay(c.teamId(), d.toString());
            if (OnCallRoutineCodes.KIND_DAY.equals(kind) && day != null && OnCallRoutineCodes.completed(day.status())) {
                throw OnCallRoutineErrors.dayCompleted(dayBrief(day));
            }
            if (planned != null) {
                store.insertItemIfAbsent(c.teamId(), planned, OnCallRoutineCodes.PENDING, OnCallRoutineCodes.SRC_TOUCH,
                        c.templateVersion(), now);
            }
            Row row = store.lockItem(c.teamId(), kind, periodKey, taskId);
            if (row == null) throw OnCallRoutineErrors.taskNotFound();
            if (row.state().equals(state)) return new StateResult("unchanged", row);
            if (expected != null && !expected.equals(row.state())) {
                throw OnCallRoutineErrors.itemChanged(itemWireOf(c, d, row));
            }
            String reason = OnCallRoutineCodes.SKIPPED.equals(state) ? skipReason : null;
            OnCallRoutineStore.TickQuality tq = OnCallRoutineCodes.DONE.equals(state) ? tickQuality(c, d, row, in) : null;
            if (OnCallRoutineCodes.DONE.equals(state) && in.signalsJson() != null) {
                tq = tq == null ? new OnCallRoutineStore.TickQuality(null, null, null, null, in.signalsJson())
                        : new OnCallRoutineStore.TickQuality(tq.measureValue(), tq.measureAlert(), tq.verifiedSignal(),
                        tq.verifiedValue(), in.signalsJson());
            }
            int n = store.setItemState(row.id(), row.version(), state, a.id(), a.name(), at, reason, tq);
            if (n != 1) throw OnCallRoutineErrors.itemChanged(itemWireOf(c, d, row));
            if (writeEvent) {
                Map<String, Object> det = new LinkedHashMap<>();
                det.put("title", row.title());
                det.put("period_kind", kind);
                det.put("from", row.state());
                if (reason != null) det.put("reason", reason);
                if (tq != null && tq.measureValue() != null) {
                    det.put("measure_value", tq.measureValue());
                    if (Boolean.TRUE.equals(tq.measureAlert())) det.put("measure_alert", true);
                }
                if (tq != null && tq.verifiedSignal() != null) {
                    det.put("verified_signal", tq.verifiedSignal());
                    det.put("verified_value", tq.verifiedValue());
                }
                event(c.teamId(), d.toString(), switch (state) {
                    case OnCallRoutineCodes.DONE -> OnCallRoutineCodes.EV_ITEM_DONE;
                    case OnCallRoutineCodes.SKIPPED -> OnCallRoutineCodes.EV_ITEM_SKIPPED;
                    default -> OnCallRoutineCodes.EV_ITEM_PENDING;
                }, taskId, null, a, at, det);
            }
            return new StateResult("done", store.lockItem(c.teamId(), kind, periodKey, taskId));
        });
    }

    /** Tek satırın tel biçimi (çakışma yanıtı ve işaret yanıtı için). */
    Map<String, Object> itemWireOf(TeamCtx c, LocalDate d, Row row) {
        LocalDate today = today();
        LocalTime nowLocal = nowLocal();
        // Gün satırının kararları + bağlamın belleği (işlem içinde kaynak okunmaz; bellekte olmayan karar bilinmiyor)
        Item i = sheetItem(c, d, row, c.factsOn(d, store.day(c.teamId(), d.toString())));
        if (i == null) return Map.of("task_id", row.taskId(), "state", row.state(), "version", row.version());
        Map<Long, Integer> byItem = new HashMap<>();
        return OnCallRoutineWire.item(i, d, today, nowLocal, null, byItem, imagesFor(List.of(i)));
    }

    /**
     * Kanıt görseli kabul eden maddeleşmiş görevlerin görselleri — TEK sorgu; böyle görev yoksa sorgu da yok (kalite tanımı
     * olmayan takımın sayfası eski sorgu sayısıyla kalır).
     */
    Map<Long, List<OnCallRoutineStore.ItemImageMeta>> imagesFor(List<Item> items) {
        List<Long> ids = new ArrayList<>();
        for (Item i : items) {
            if (i.row() != null && i.quality() != null && i.quality().acceptsImage()) ids.add(i.row().id());
        }
        if (ids.isEmpty()) return Map.of();
        return store.itemImagesOf(ids);
    }

    /** İşaret sonrası yanıt parçaları: güncel görev (sayfadan), ilerleme, gün özeti. */
    public Map<String, Object> afterWrite(TeamCtx c, Perms p, LocalDate d, String kind, String periodKey, String taskId) {
        LocalDate today = today();
        LocalTime nowLocal = nowLocal();
        DayRow row = store.day(c.teamId(), d.toString());
        List<Row> rows = store.items(c.teamId(), OnCallRoutinePlan.periodsSeenFrom(d));
        Sheet s = sheet(c, d, row, rows, today);
        Map<Long, Integer> byItem = store.openProblemsByItem(c.teamId());
        Map<String, Object> m = new LinkedHashMap<>();
        if (taskId != null) {
            Item i = s.find(kind, periodKey, taskId);
            m.put("item", i == null ? null : annotatedItem(c, i, OnCallRoutineWire.item(i, d, today, nowLocal, p.me(), byItem,
                    imagesFor(List.of(i))), p, d, today, row));
        }
        m.put("progress", OnCallRoutineWire.progress(OnCallRoutinePlan.progress(s, today, nowLocal),
                store.countProblems(c.teamId(), OnCallRoutineCodes.PROBLEM_OPEN)));
        Map<String, Object> dm = new LinkedHashMap<>();
        dm.put("status", wireStatus(c, d, row, today));
        dm.put("version", row == null ? 0 : row.version());
        m.put("day", dm);
        return m;
    }

    /** Sayfadan bir görevin tel biçimi (toplu sonuç satırları için). */
    public Map<String, Object> itemOnSheet(TeamCtx c, Perms p, LocalDate d, String kind, String periodKey, String taskId) {
        LocalDate today = today();
        DayRow row = store.day(c.teamId(), d.toString());
        Sheet s = sheet(c, d, row, store.items(c.teamId(), OnCallRoutinePlan.periodsSeenFrom(d)), today);
        Item i = s.find(kind, periodKey, taskId);
        return i == null ? null : annotatedItem(c, i, OnCallRoutineWire.item(i, d, today, nowLocal(), p.me(),
                store.openProblemsByItem(c.teamId()), imagesFor(List.of(i))), p, d, today, row);
    }

    // ── Paket A (2026-12-11): adımlar, dört göz onayı, kanıt görselleri ──────────────────────────

    /** Kilitli bir görev satırını getirir (planlanıp maddeleşmemişse ekler); gün yazımı kuralları {@link #applyState} ile aynı. */
    Row lockedRowForWrite(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey, Instant now) {
        DayRow day = store.lockDay(c.teamId(), d.toString());
        if (OnCallRoutineCodes.KIND_DAY.equals(kind) && day != null && OnCallRoutineCodes.completed(day.status())) {
            throw OnCallRoutineErrors.dayCompleted(dayBrief(day));
        }
        Row existing = store.item(c.teamId(), kind, periodKey, taskId);
        Item planned = plannedItem(c, d, taskId, kind, periodKey, existing);
        if (planned != null) {
            store.insertItemIfAbsent(c.teamId(), planned, OnCallRoutineCodes.PENDING, OnCallRoutineCodes.SRC_TOUCH,
                    c.templateVersion(), now);
        }
        Row row = store.lockItem(c.teamId(), kind, periodKey, taskId);
        if (row == null) throw OnCallRoutineErrors.taskNotFound();
        return row;
    }

    /**
     * Alt adımı işaretler / kaldırır. {@code expected}: istemcinin gördüğü durum (true = işaretli); tutmazsa
     * {@code ITEM_CHANGED}. Aynı duruma istek değişiklik yazmaz. Adımlar "yapıldı" için ZORUNLU değildir.
     */
    public boolean setStep(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey, String stepId, boolean checked,
                           Boolean expected, Actor a) {
        checkDayWrite(c, d, today());
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        if (store.item(c.teamId(), kind, periodKey, taskId) == null) {
            plannedItem(c, d, taskId, kind, periodKey, null);
        }
        ensureDayRow(c, d, now);
        Boolean res = tx.execute(st -> {
            lockLiveTeam(c.teamId());
            Row row = lockedRowForWrite(c, d, taskId, kind, periodKey, now);
            Item cur = qualityItem(c, d, row);
            OnCallRoutineQuality.Quality q = cur == null ? null : cur.quality();
            if (q == null || q.step(stepId) == null) throw OnCallRoutineErrors.stepNotFound();
            Map<String, Object> stored = new LinkedHashMap<>();
            Map<String, Object> old = OnCallRoutineWire.readMap(row.ex().stepsJson());
            if (old != null) {
                // Şablonda artık olmayan adımlar atılır (JSON büyümesin)
                for (OnCallRoutineQuality.Step stp : q.steps()) if (old.containsKey(stp.id())) stored.put(stp.id(), old.get(stp.id()));
            }
            boolean now0 = stored.containsKey(stepId);
            if (expected != null && expected != now0) throw OnCallRoutineErrors.itemChanged(itemWireOf(c, d, row));
            if (now0 == checked) return false;
            if (checked) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("by", a.name());
                e.put("at", at);
                stored.put(stepId, e);
            } else {
                stored.remove(stepId);
            }
            String json = stored.isEmpty() ? null : OnCallRoutineWire.json(stored);
            if (store.setSteps(row.id(), row.version(), json, at) != 1) {
                throw OnCallRoutineErrors.itemChanged(itemWireOf(c, d, row));
            }
            return true;
        });
        return Boolean.TRUE.equals(res);
    }

    // ── N-B (2026-12-25): izleme kanıtı ve otomatik tamamlama ─────────────────────────────────────

    /** Otomatik tamamlamanın işaretleyen adı (kimlik yok — sistem). */
    public static final String AUTO_ACTOR_NAME = "SiteMonitor (otomatik)";

    /** Şablondaki görevin izleme bağı (yoksa null) — kontrol ucu ve otomatik tamamlama için. */
    public OnCallRoutineMonitorRef.Ref monitorRefOf(TeamCtx c, String taskId) {
        return c == null ? null : OnCallRoutineMonitorWire.refOf(c.template(), taskId);
    }

    /**
     * "Şimdi kontrol et" izlemeyi TETİKLEMEDEN ÖNCE (N-B): görevin bu günde kanıt alabileceğini denetler — gün yazım kuralları
     * {@link #lockedRowForWrite} ile aynı (yapılandırılmış, silinmemiş, pencere içinde, duraklatılmamış; tamamlanmış günün
     * günlük görevi yazılmaz; planlanmamış / kaldırılmış görev reddedilir). Tetiklemeden sonra kilit altında yeniden denetlenir.
     */
    public void checkEvidenceWritable(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey) {
        checkDayWrite(c, d, today());
        DayRow day = store.day(c.teamId(), d.toString());
        if (OnCallRoutineCodes.KIND_DAY.equals(kind) && day != null && OnCallRoutineCodes.completed(day.status())) {
            throw OnCallRoutineErrors.dayCompleted(dayBrief(day));
        }
        plannedItem(c, d, taskId, kind, periodKey, store.item(c.teamId(), kind, periodKey, taskId));
    }

    /**
     * "Şimdi kontrol et" sonucunu görevin kanıtı olarak yazar (kilit sırası takım → gün → görev; hedefli UPDATE, sürüm
     * artmaz). Gün yazım kuralları {@link #applyState} ile aynı (tamamlanmış günün günlük görevine yazılmaz). Dönen: yazıldı mı.
     */
    public boolean attachEvidence(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey,
                                  Map<String, Object> evidence, Actor a) {
        checkDayWrite(c, d, today());
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        if (store.item(c.teamId(), kind, periodKey, taskId) == null) {
            plannedItem(c, d, taskId, kind, periodKey, null);
        }
        ensureDayRow(c, d, now);
        Boolean res = tx.execute(st -> {
            lockLiveTeam(c.teamId());
            Row row = lockedRowForWrite(c, d, taskId, kind, periodKey, now);
            Map<String, Object> ev = new LinkedHashMap<>(evidence);
            ev.remove("auto");
            ev.put("by_name", a == null ? null : a.name());
            ev.put("at", at);
            if (store.setItemEvidence(row.id(), OnCallRoutineEvidence.json(ev), at) != 1) {
                throw OnCallRoutineErrors.itemChanged(itemWireOf(c, d, row));
            }
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("title", row.title());
            det.put("period_kind", kind);
            if (ev.get("monitor_type") != null) det.put("monitor_type", ev.get("monitor_type"));
            if (ev.get("status") != null) det.put("status", ev.get("status"));
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_ITEM_EVIDENCE, taskId, null, a, at, det);
            return true;
        });
        return Boolean.TRUE.equals(res);
    }

    /**
     * Otomatik tamamlamaya uygun satır: hâlâ bekliyor VE hiç kimse durumunu değiştirmedi (bir kişi geri aldıysa ya da
     * kaçırıldı / atlandı işaretliyse dokunulmaz — insanın durumu ezilmez, satır başına en çok bir kez).
     */
    static boolean autoEligible(Row r) {
        return r != null && OnCallRoutineCodes.PENDING.equals(r.state()) && r.stateAt() == null && r.stateById() == null;
    }

    /**
     * İzlemenin sağlıklı sonucuyla görevi "yapıldı" işaretler (otomatik tamamlama). Yalnız BEKLEYEN ve hiç dokunulmamış satır,
     * yalnız AÇIK gün (tamamlanmış / kapanmış gün değil); durum CAS'ı ile — iki pod aynı anda koşsa da bir kez. Dönen:
     * işaretlendi mi (kural dışı / yarış kaybı = false, hata değil).
     */
    public boolean autoComplete(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey,
                                Map<String, Object> evidence) {
        checkDayWrite(c, d, today());
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        Row existing = store.item(c.teamId(), kind, periodKey, taskId);
        if (existing != null && !autoEligible(existing)) return false;
        DayRow pre = store.day(c.teamId(), d.toString());
        if (pre != null && !OnCallRoutineCodes.DAY_OPEN.equals(pre.status())) return false;
        Item planned = plannedItem(c, d, taskId, kind, periodKey, existing);
        ensureDayRow(c, d, now);
        Actor a = new Actor(null, AUTO_ACTOR_NAME, null);
        Boolean res = tx.execute(st -> {
            lockLiveTeam(c.teamId());
            DayRow day = store.lockDay(c.teamId(), d.toString());
            if (day != null && !OnCallRoutineCodes.DAY_OPEN.equals(day.status())) return false;
            if (planned != null) {
                store.insertItemIfAbsent(c.teamId(), planned, OnCallRoutineCodes.PENDING, OnCallRoutineCodes.SRC_TOUCH,
                        c.templateVersion(), now);
            }
            Row row = store.lockItem(c.teamId(), kind, periodKey, taskId);
            if (!autoEligible(row)) return false;
            if (store.setItemState(row.id(), row.version(), OnCallRoutineCodes.DONE, null, a.name(), at, null, null) != 1) {
                return false;
            }
            Map<String, Object> ev = new LinkedHashMap<>(evidence);
            ev.put("by_name", a.name());
            ev.put("at", at);
            ev.put("auto", true);
            store.setItemEvidence(row.id(), OnCallRoutineEvidence.json(ev), at);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("title", row.title());
            det.put("period_kind", kind);
            det.put("from", OnCallRoutineCodes.PENDING);
            if (ev.get("monitor_type") != null) det.put("monitor_type", ev.get("monitor_type"));
            if (ev.get("status") != null) det.put("status", ev.get("status"));
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_ITEM_AUTO_DONE, taskId, null, a, at, det);
            return true;
        });
        return Boolean.TRUE.equals(res);
    }

    /** İki hesap aynı kişi mi (kimlik eşit; ya da e-posta eşit VE adlar aynı kişi / biri boş) — push aynı kişi kuralı. */
    boolean samePerson(Long a, Long b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        // Dar satır (perf 2026-12-11): iki tam AppUser (AD fotoğrafı dahil) yerine tek dar okuma
        Map<Long, AppUser> pair = OnCallRoutineShareUsers.load(users, List.of(a, b));
        AppUser ua = pair.get(a);
        AppUser ub = pair.get(b);
        if (ua == null || ub == null) return false;
        String ea = com.sitemonitor.service.PushSamePersonGuard.emailKey(ua.getEmail());
        String eb = com.sitemonitor.service.PushSamePersonGuard.emailKey(ub.getEmail());
        if (ea == null || !ea.equals(eb)) return false;
        String na = com.sitemonitor.service.PushSamePersonGuard.personName(ua.getDisplayName());
        String nb = com.sitemonitor.service.PushSamePersonGuard.personName(ub.getDisplayName());
        return na == null || nb == null || na.equals(nb);
    }

    /**
     * Dört göz onayı (paket A). {@code approve} true: görev DÖRT GÖZ kurallı ve DONE olmalı; onaylayan takım üyesi ya da takım
     * yöneticisi, işaretleyen değil (aynı kişinin başka hesabı da değil). false: onayı yalnız onaylayan ya da takım yöneticisi
     * geri alır. {@code expectedVersion} satırın sürüm CAS'ı.
     */
    public boolean setApproval(TeamCtx c, Perms p, LocalDate d, String taskId, String kind, String periodKey, boolean approve,
                               Integer expectedVersion, Actor a) {
        checkDayWrite(c, d, today());
        if (!p.isMember() && !p.canManage()) throw OnCallRoutineErrors.approvalNotAllowed();
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        Boolean res = tx.execute(st -> {
            lockLiveTeam(c.teamId());
            DayRow day = store.lockDay(c.teamId(), d.toString());
            if (OnCallRoutineCodes.KIND_DAY.equals(kind) && day != null && OnCallRoutineCodes.completed(day.status())) {
                throw OnCallRoutineErrors.dayCompleted(dayBrief(day));
            }
            Row row = store.lockItem(c.teamId(), kind, periodKey, taskId);
            if (row == null) throw OnCallRoutineErrors.approvalNotNeeded();
            // Satır istekteki güne / döneme ait olmalı (inceleme 2026-12-11 #2): gün yazım kuralları {@code d}'ye göre
            // uygulandığı için başka (kapanmış / tamamlanmış) bir günün görevi bugünün tarihiyle onaylanamaz / geri alınamaz
            if (!OnCallRoutinePlan.rowVisibleOn(row, d)) throw OnCallRoutineErrors.periodMismatch();
            if (expectedVersion != null && expectedVersion != row.version()) {
                throw OnCallRoutineErrors.itemChanged(itemWireOf(c, d, row));
            }
            Item cur = qualityItem(c, d, row);
            OnCallRoutineQuality.Quality q = cur == null ? null : cur.quality();
            boolean approved = row.ex().approvedAt() != null;
            if (approve) {
                if (q == null || !q.fourEyes() || !OnCallRoutineCodes.DONE.equals(row.state())) {
                    throw OnCallRoutineErrors.approvalNotNeeded();
                }
                if (approved) return false;
                if (samePerson(row.stateById(), a.id())) throw OnCallRoutineErrors.approvalSamePerson();
                if (store.setApproval(row.id(), row.version(), a.id(), a.name(), at, at) != 1) {
                    throw OnCallRoutineErrors.itemChanged(itemWireOf(c, d, row));
                }
            } else {
                if (!approved) return false;
                boolean own = a.id() != null && a.id().equals(row.ex().approvedById());
                if (!own && !p.canManage()) throw OnCallRoutineErrors.approvalNotAllowed();
                if (store.setApproval(row.id(), row.version(), null, null, null, at) != 1) {
                    throw OnCallRoutineErrors.itemChanged(itemWireOf(c, d, row));
                }
            }
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("title", row.title());
            det.put("period_kind", kind);
            det.put("ticked_by", row.stateByName());
            event(c.teamId(), d.toString(), approve ? OnCallRoutineCodes.EV_ITEM_APPROVED : OnCallRoutineCodes.EV_ITEM_UNAPPROVED,
                    taskId, null, a, at, det);
            return true;
        });
        return Boolean.TRUE.equals(res);
    }

    /** Göreve kanıt görseli ekler (görev kanıt olarak görsel kabul etmeli). Takımın görsel sınırı sorun görselleriyle ortak. */
    public OnCallRoutineStore.ItemImageMeta uploadItemImage(TeamCtx c, LocalDate d, String taskId, String kind,
                                                           String periodKey, byte[] data, String fileName, Actor a) {
        checkDayWrite(c, d, today());
        TechErrorImageValidator.Checked chk = TechErrorImageValidator.check(data);
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        // Ön denetim (inceleme 2026-12-11 #7): reddedilecek bir yükleme gün satırı bırakmasın — kabul / sayı / toplam sınırı
        // gün satırı yazılmadan önce sınanır; işlem içinde kilit altında yeniden sınanır (yarış)
        Row ex = store.item(c.teamId(), kind, periodKey, taskId);
        Item pre = plannedItem(c, d, taskId, kind, periodKey, ex);
        Item preCur = ex != null ? qualityItem(c, d, ex) : pre;
        if (preCur == null || preCur.quality() == null || !preCur.quality().acceptsImage()) {
            throw OnCallRoutineErrors.field("file", "Bu görev kanıt görseli kabul etmiyor.",
                    "This task doesn't take evidence images.");
        }
        if (ex != null && store.countItemImages(ex.id()) >= OnCallRoutineCodes.MAX_ITEM_IMAGES) {
            throw OnCallRoutineErrors.itemImageLimit();
        }
        if (store.teamImageBytes(c.teamId()) + store.teamItemImageBytes(c.teamId()) + data.length
                > OnCallRoutineCodes.MAX_TEAM_IMAGE_BYTES) {
            throw OnCallRoutineErrors.imageLimit();
        }
        ensureDayRow(c, d, now);
        return tx.execute(st -> {
            lockLiveTeam(c.teamId());
            Row row = lockedRowForWrite(c, d, taskId, kind, periodKey, now);
            Item cur = qualityItem(c, d, row);
            if (cur == null || cur.quality() == null || !cur.quality().acceptsImage()) {
                throw OnCallRoutineErrors.field("file", "Bu görev kanıt görseli kabul etmiyor.",
                        "This task doesn't take evidence images.");
            }
            if (store.countItemImages(row.id()) >= OnCallRoutineCodes.MAX_ITEM_IMAGES) throw OnCallRoutineErrors.itemImageLimit();
            if (store.teamImageBytes(c.teamId()) + store.teamItemImageBytes(c.teamId()) + data.length
                    > OnCallRoutineCodes.MAX_TEAM_IMAGE_BYTES) {
                throw OnCallRoutineErrors.imageLimit();
            }
            Long id = store.insertItemImage(c.teamId(), row.id(), chk.contentType(), safeName(fileName), data.length,
                    chk.width(), chk.height(), data, a.name(), at);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("title", row.title());
            det.put("size_bytes", data.length);
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_ITEM_IMAGE, taskId, null, a, at, det);
            return store.itemImageMeta(id);
        });
    }

    /** Kanıt görselini siler. Görev DONE iken ve kanıtın tek dayanağıysa da silinebilir (tik geri alınmaz; geçmiş kalır). */
    public void deleteItemImage(TeamCtx c, LocalDate d, Row row, Long imageId, Actor a) {
        checkDayWrite(c, d, today());
        String at = stamp();
        tx.executeWithoutResult(st -> {
            lockLiveTeam(c.teamId());
            DayRow day = store.lockDay(c.teamId(), d.toString());
            if (OnCallRoutineCodes.KIND_DAY.equals(row.periodKind()) && day != null
                    && OnCallRoutineCodes.completed(day.status())) {
                throw OnCallRoutineErrors.dayCompleted(dayBrief(day));
            }
            Row locked = store.lockItem(c.teamId(), row.periodKind(), row.periodKey(), row.taskId());
            if (locked == null) throw OnCallRoutineErrors.imageNotFound();
            // Satır istekteki güne / döneme ait olmalı (inceleme 2026-12-11 #1): yazım kuralları (7 gün, tamamlanmış gün)
            // {@code d}'ye uygulanır; başka bir günün kanıtı bugünün tarihiyle silinemez
            if (!OnCallRoutinePlan.rowVisibleOn(locked, d)) throw OnCallRoutineErrors.periodMismatch();
            if (store.deleteItemImage(imageId, locked.id()) != 1) throw OnCallRoutineErrors.imageNotFound();
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("title", locked.title());
            det.put("removed", true);
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_ITEM_IMAGE, locked.taskId(), null, a, at, det);
        });
    }

    public OnCallRoutineStore.ItemImageMeta itemImageMeta(Long imageId) {
        return store.itemImageMeta(imageId);
    }

    public byte[] itemImageBytes(Long imageId) {
        return store.itemImageBytes(imageId);
    }

    public Row itemById(Long id) {
        return store.itemById(id);
    }

    public Long itemTeamOf(Long id) {
        return store.itemTeam(id);
    }

    public void sectionEvent(Long teamId, LocalDate d, String state, int count, Actor a) {
        Map<String, Object> det = new LinkedHashMap<>();
        det.put("state", state);
        det.put("count", count);
        event(teamId, d.toString(), OnCallRoutineCodes.EV_SECTION_DONE, null, null, a, stamp(), det);
    }

    // ── Görev notu ───────────────────────────────────────────────────────────────────────────────

    public record NoteResult(boolean changed, Map<String, Object> current) { }

    public NoteResult saveItemNote(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey, String note,
                                   int noteVersion, Actor a) {
        checkDayWrite(c, d, today());
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        Row existing = store.item(c.teamId(), kind, periodKey, taskId);
        Item planned = plannedItem(c, d, taskId, kind, periodKey, existing);
        ensureDayRow(c, d, now);
        String value = note == null || note.isEmpty() ? null : note;
        return tx.execute(st -> {
            lockLiveTeam(c.teamId());
            DayRow day = store.lockDay(c.teamId(), d.toString());
            if (OnCallRoutineCodes.KIND_DAY.equals(kind) && day != null && OnCallRoutineCodes.completed(day.status())) {
                throw OnCallRoutineErrors.dayCompleted(dayBrief(day));
            }
            if (planned != null) {
                store.insertItemIfAbsent(c.teamId(), planned, OnCallRoutineCodes.PENDING, OnCallRoutineCodes.SRC_TOUCH,
                        c.templateVersion(), now);
            }
            Row row = store.lockItem(c.teamId(), kind, periodKey, taskId);
            if (row == null) throw OnCallRoutineErrors.taskNotFound();
            if (Objects.equals(row.note(), value)) return new NoteResult(false, noteWire(row));
            if (row.noteVersion() != noteVersion) throw OnCallRoutineErrors.noteChanged(noteWire(row));
            int n = store.setItemNote(row.id(), row.noteVersion(), value, a.name(), at);
            if (n != 1) throw OnCallRoutineErrors.noteChanged(noteWire(store.item(c.teamId(), kind, periodKey, taskId)));
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("title", row.title());
            det.put("length", value == null ? 0 : value.length());
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_ITEM_NOTE, taskId, null, a, at, det);
            return new NoteResult(true, noteWire(store.lockItem(c.teamId(), kind, periodKey, taskId)));
        });
    }

    static Map<String, Object> noteWire(Row row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("note", row == null || row.note() == null ? "" : row.note());
        m.put("note_version", row == null ? 0 : row.noteVersion());
        m.put("note_by_name", row == null ? null : row.noteByName());
        m.put("note_at", row == null ? null : OnCallRoutineWire.z(row.noteAt()));
        return m;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Sorunlar
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record ProblemCreated(ProblemRow problem, boolean itemTouched) { }

    public ProblemCreated createProblem(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey, String severity,
                                        String note, boolean markDone, Actor a) {
        checkDayWrite(c, d, today());
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        Row existing = taskId == null ? null : store.item(c.teamId(), kind, periodKey, taskId);
        Item planned = taskId == null ? null : plannedItem(c, d, taskId, kind, periodKey, existing);
        ensureDayRow(c, d, now);
        return tx.execute(st -> {
            lockLiveTeam(c.teamId());
            DayRow day = store.lockDay(c.teamId(), d.toString());
            Long itemId = null;
            String taskTitle = null, sectionTitle = null;
            boolean touched = false;
            if (taskId != null) {
                if (planned != null) {
                    store.insertItemIfAbsent(c.teamId(), planned, OnCallRoutineCodes.PENDING, OnCallRoutineCodes.SRC_TOUCH,
                            c.templateVersion(), now);
                }
                Row row = store.lockItem(c.teamId(), kind, periodKey, taskId);
                if (row == null) throw OnCallRoutineErrors.taskNotFound();
                itemId = row.id();
                taskTitle = row.title();
                sectionTitle = row.sectionTitle();
                // "Sorun var" = işaretli + sorun. Tamamlanmış günün günlük görevi değiştirilmez (sorun yine kaydedilir).
                boolean dayLocked = OnCallRoutineCodes.KIND_DAY.equals(kind) && day != null
                        && OnCallRoutineCodes.completed(day.status());
                if (markDone && !dayLocked && OnCallRoutineCodes.PENDING.equals(row.state())) {
                    store.setItemState(row.id(), row.version(), OnCallRoutineCodes.DONE, a.id(), a.name(), at, null);
                    touched = true;
                }
            }
            Long id = store.insertProblem(c.teamId(), d.toString(), itemId, taskId, taskTitle, sectionTitle, severity, note,
                    a.id(), a.name(), at);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("severity", severity);
            if (taskTitle != null) det.put("title", taskTitle);
            if (touched) det.put("marked_done", true);
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_PROBLEM_OPEN, taskId, id, a, at, det);
            return new ProblemCreated(store.problem(id), touched);
        });
    }

    public ProblemRow problemOrThrow(Long id) {
        ProblemRow p = id == null ? null : store.problem(id);
        if (p == null) throw OnCallRoutineErrors.problemNotFound();
        return p;
    }

    public Map<String, Object> problemWire(TeamCtx c, Perms p, ProblemRow pr) {
        return problemsWire(c, p, List.of(pr), today()).get(0);
    }

    public ProblemRow updateProblem(ProblemRow current, int version, Map<?, ?> body, Actor a, TeamCtx c, Perms p) {
        String at = stamp();
        String today = today().toString();
        return tx.execute(st -> {
            lockLiveTeam(current.teamId());
            ProblemRow pr = store.lockProblem(current.id());
            if (pr == null) throw OnCallRoutineErrors.problemNotFound();
            if (pr.version() != version) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("current", problemsWire(c, p, List.of(pr), today()).get(0));
                throw OnCallRoutineErrors.concurrent(extra);
            }
            String severity = body.containsKey("severity") ? severityOf(body.get("severity"), pr.severity()) : pr.severity();
            String note = body.containsKey("note") ? problemNote(body.get("note")) : pr.note();
            String status = pr.status();
            if (body.containsKey("status")) {
                Object s = body.get("status");
                if (!(s instanceof String ss) || !OnCallRoutineCodes.PROBLEM_STATUSES.contains(ss)) {
                    throw OnCallRoutineErrors.field("status", "Durum OPEN ya da RESOLVED olmalı.", "The status must be OPEN or RESOLVED.");
                }
                status = ss;
            }
            String resolution = pr.resolutionNote();
            if (body.containsKey("resolution_note")) resolution = resolutionNote(body.get("resolution_note"));
            Long rById = pr.resolvedById();
            String rByName = pr.resolvedByName(), rAt = pr.resolvedAt(), rDay = pr.resolvedDay();
            String kind = OnCallRoutineCodes.EV_PROBLEM_UPDATE;
            String reopenedAt = null;
            if (!status.equals(pr.status())) {
                if (OnCallRoutineCodes.PROBLEM_RESOLVED.equals(status)) {
                    rById = a.id();
                    rByName = a.name();
                    rAt = at;
                    rDay = today;
                    kind = OnCallRoutineCodes.EV_PROBLEM_RESOLVE;
                } else {
                    rById = null;
                    rByName = null;
                    rAt = null;
                    rDay = null;
                    resolution = body.containsKey("resolution_note") ? resolution : null;
                    kind = OnCallRoutineCodes.EV_PROBLEM_REOPEN;
                    // Çözüm süresi (paket B) yeniden açılıştan baştan sayılır — eski süre kapanmış sayılır
                    reopenedAt = at;
                }
            }
            if (Objects.equals(severity, pr.severity()) && Objects.equals(note, pr.note()) && status.equals(pr.status())
                    && Objects.equals(resolution, pr.resolutionNote())) {
                return pr;
            }
            int n = store.updateProblem(pr.id(), pr.version(), severity, note, status, resolution, a.name(), at, rById, rByName,
                    rAt, rDay, reopenedAt);
            if (n != 1) throw OnCallRoutineErrors.concurrent(new LinkedHashMap<>());
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("severity", severity);
            if (pr.taskTitle() != null) det.put("title", pr.taskTitle());
            event(pr.teamId(), pr.day(), kind, pr.taskId(), pr.id(), a, at, det);
            return store.problem(pr.id());
        });
    }

    public void deleteProblem(ProblemRow pr, Actor a) {
        String at = stamp();
        tx.executeWithoutResult(st -> {
            lockLiveTeam(pr.teamId());
            ProblemRow locked = store.lockProblem(pr.id());
            if (locked == null) throw OnCallRoutineErrors.problemNotFound();
            store.deleteProblem(pr.id());
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("severity", pr.severity());
            if (pr.taskTitle() != null) det.put("title", pr.taskTitle());
            event(pr.teamId(), pr.day(), OnCallRoutineCodes.EV_PROBLEM_DELETE, pr.taskId(), pr.id(), a, at, det);
        });
    }

    public ImageMeta uploadImage(ProblemRow pr, byte[] data, String fileName, Actor a) {
        TechErrorImageValidator.Checked chk = TechErrorImageValidator.check(data);
        String at = stamp();
        return tx.execute(st -> {
            // Takımın toplam görsel sınırı takım satırı kilidiyle (aynı takımın iki sorununa eşzamanlı yükleme sınırı aşamaz);
            // sıra takım → sorun — sorun kilidini tutup takımı kilitleyen yol yok
            lockLiveTeam(pr.teamId());
            ProblemRow locked = store.lockProblem(pr.id());
            if (locked == null) throw OnCallRoutineErrors.problemNotFound();
            if (store.countImages(pr.id()) >= OnCallRoutineCodes.MAX_IMAGES_PER_PROBLEM
                    || store.teamImageBytes(pr.teamId()) + store.teamItemImageBytes(pr.teamId()) + data.length
                    > OnCallRoutineCodes.MAX_TEAM_IMAGE_BYTES) {
                throw OnCallRoutineErrors.imageLimit();
            }
            Long id = store.insertImage(pr.teamId(), pr.id(), chk.contentType(), safeName(fileName), data.length, chk.width(),
                    chk.height(), data, a.name(), at);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("size_bytes", data.length);
            event(pr.teamId(), pr.day(), OnCallRoutineCodes.EV_PROBLEM_IMAGE, pr.taskId(), pr.id(), a, at, det);
            return store.imageMeta(id);
        });
    }

    /** Görseli siler (sorun satırı önce kilitlenir); alan geçmişine {@code PROBLEM_IMAGE} + {@code removed: true}. */
    public void deleteImage(ProblemRow pr, Long imageId, Actor a) {
        String at = stamp();
        tx.executeWithoutResult(st -> {
            lockLiveTeam(pr.teamId());
            ProblemRow locked = store.lockProblem(pr.id());
            if (locked == null) throw OnCallRoutineErrors.problemNotFound();
            int n = store.deleteImage(imageId, pr.id());
            if (n != 1) throw OnCallRoutineErrors.imageNotFound();
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("removed", true);
            event(pr.teamId(), pr.day(), OnCallRoutineCodes.EV_PROBLEM_IMAGE, pr.taskId(), pr.id(), a, at, det);
        });
    }

    public ImageMeta imageMeta(Long imageId) {
        return store.imageMeta(imageId);
    }

    public byte[] imageBytes(Long imageId) {
        return store.imageBytes(imageId);
    }

    public ProblemRow linkIncident(ProblemRow current, int version, Long incidentId, Actor a, TeamCtx c, Perms p) {
        String at = stamp();
        return tx.execute(st -> {
            lockLiveTeam(current.teamId());
            ProblemRow pr = store.lockProblem(current.id());
            if (pr == null) throw OnCallRoutineErrors.problemNotFound();
            if (pr.version() != version) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("current", problemsWire(c, p, List.of(pr), today()).get(0));
                throw OnCallRoutineErrors.concurrent(extra);
            }
            if (Objects.equals(pr.incidentRecordId(), incidentId)) return pr;
            store.linkIncident(pr.id(), pr.version(), incidentId, a.name(), at);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("incident_id", incidentId);
            event(pr.teamId(), pr.day(), OnCallRoutineCodes.EV_INCIDENT_LINK, pr.taskId(), pr.id(), a, at, det);
            return store.problem(pr.id());
        });
    }

    /**
     * Sorunu bir izlemeye / alarma bağla ya da bağı kaldır (2026-12-11, paket B). {@code target} null = kaldır; değilse
     * {@code [kind, type, id]} (doğrulamayı çağıran yaptı: kayıt var VE okuyan görebiliyor). Sürüm CAS'ı; aynı bağ → yazılmaz.
     */
    public ProblemRow linkTarget(ProblemRow current, int version, String kind, String type, Long refId, Actor a, TeamCtx c,
                                 Perms p) {
        return linkTargetOutcome(current, version, kind, type, refId, a, c, p).problem();
    }

    /** {@link #linkTarget} sonucu + bağın gerçekten değişip değişmediği (denetim satırı yalnız değişince — inceleme B11). */
    public record LinkOutcome(ProblemRow problem, boolean changed) { }

    /**
     * {@link #linkTarget}'in değişti bilgisi taşıyan hâli. Sürüm çakışmasında 409'un {@code current} kartı kilit BIRAKILDIKTAN
     * sonra üretilir (inceleme P5: kart bağ okumaları — tür başına 5 sn'ye dek — ve paylaşım alanlarıyla gelir; takım + sorun
     * kilidi bu sürede tutulmaz).
     */
    public LinkOutcome linkTargetOutcome(ProblemRow current, int version, String kind, String type, Long refId, Actor a,
                                         TeamCtx c, Perms p) {
        String at = stamp();
        boolean[] conflict = {false};
        LinkOutcome out = tx.execute(st -> {
            lockLiveTeam(current.teamId());
            ProblemRow pr = store.lockProblem(current.id());
            if (pr == null) throw OnCallRoutineErrors.problemNotFound();
            if (pr.version() != version) {
                conflict[0] = true;
                return new LinkOutcome(pr, false);
            }
            if (Objects.equals(pr.linkKind(), kind) && Objects.equals(pr.linkType(), type)
                    && Objects.equals(pr.linkRefId(), refId)) {
                return new LinkOutcome(pr, false);
            }
            store.linkTarget(pr.id(), pr.version(), kind, type, refId, a.name(), at);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("link_kind", kind);
            if (type != null) det.put("link_type", type.toLowerCase(java.util.Locale.ROOT));
            // bağlı kaydın kimliği / adı olayda TUTULMAZ — olay geçmişini okuyan herkes kaydı göremeyebilir
            if (pr.taskTitle() != null) det.put("title", pr.taskTitle());
            event(pr.teamId(), pr.day(), OnCallRoutineCodes.EV_PROBLEM_LINK, pr.taskId(), pr.id(), a, at, det);
            return new LinkOutcome(store.problem(pr.id()), true);
        });
        if (conflict[0]) {
            ProblemRow fresh = store.problem(current.id());
            if (fresh == null) throw OnCallRoutineErrors.problemNotFound();
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("current", problemsWire(c, p, List.of(fresh), today()).get(0));
            throw OnCallRoutineErrors.concurrent(extra);
        }
        return out;
    }

    public IncidentRecord incident(Long id) {
        return id == null || incidents == null ? null : incidents.findById(id).orElse(null);
    }

    public static String severityOf(Object raw, String def) {
        if (raw == null) return def;
        if (raw instanceof String s && OnCallRoutineCodes.SEVERITIES.contains(s)) return s;
        throw OnCallRoutineErrors.field("severity", "Önem LOW, MEDIUM ya da HIGH olmalı.", "The severity must be LOW, MEDIUM or HIGH.");
    }

    public static String problemNote(Object raw) {
        String s = raw instanceof String str ? OnCallRoutineTemplate.multiLine(str) : null;
        if (s == null || s.length() < 3 || s.length() > 4000) {
            throw OnCallRoutineErrors.field("note", "Sorun notu 3–4000 karakter olmalı. Ne gördüğünüzü kısaca yazın.",
                    "The problem note must be 3–4000 characters. Briefly write what you saw.");
        }
        return s;
    }

    static String resolutionNote(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof String str)) throw OnCallRoutineErrors.field("resolution_note", "Çözüm notu metin olmalı.",
                "The resolution note must be text.");
        String s = OnCallRoutineTemplate.multiLine(str);
        if (s == null || s.isEmpty()) return null;
        if (s.length() > 2000) throw OnCallRoutineErrors.field("resolution_note", "Çözüm notu en çok 2000 karakter olabilir.",
                "The resolution note can be at most 2000 characters.");
        return s;
    }

    /**
     * Serbest not (görev / gün / devir): CRLF / CR → LF, NUL atılır, kenar boşlukları kırpılır; {@code null} / boş = temizle
     * ({@code ""}). Metin değilse ya da {@code max} karakteri aşarsa alan hatası.
     */
    public static String freeNote(Object raw, int max, String field) {
        if (raw == null) return "";
        if (!(raw instanceof String str)) throw OnCallRoutineErrors.field(field, "Not metin olmalı.", "The note must be text.");
        if (str.length() > max * 2 + 16) {
            throw OnCallRoutineErrors.field(field, "Not en çok " + max + " karakter olabilir.",
                    "The note can be at most " + max + " characters.");
        }
        String s = OnCallRoutineTemplate.multiLine(str);
        if (s == null) return "";
        if (s.length() > max) {
            throw OnCallRoutineErrors.field(field, "Not en çok " + max + " karakter olabilir. Kısaltıp yeniden kaydedin.",
                    "The note can be at most " + max + " characters. Shorten it and save again.");
        }
        return s;
    }

    /** Atlama nedeni: 3–300 karakter, tek satıra indirgenmez (çok satır kabul). */
    public static String skipReason(Object raw, String field) {
        String s = raw instanceof String str && str.length() <= 1000 ? OnCallRoutineTemplate.multiLine(str) : null;
        if (s == null || s.length() < 3 || s.length() > 300) {
            throw OnCallRoutineErrors.field(field, "Atlama nedeni 3–300 karakter olmalı. Neden yapılmadığını kısaca yazın.",
                    "The skip reason must be 3–300 characters. Briefly write why it wasn't done.");
        }
        return s;
    }

    static String safeName(String raw) {
        if (raw == null) return null;
        String s = raw.replaceAll("[\\\\/\\r\\n\\t\\u0000]", "_").trim();
        return s.isEmpty() ? null : (s.length() > 200 ? s.substring(0, 200) : s);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Gün tamamla / yeniden aç / not
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record Completion(DayRow day, Progress progress, int seq, String status, Map<String, Object> audit) { }

    /**
     * Günü tamamlar. Zorunlu küme bekliyorsa ve atlama nedeni yoksa {@code DAY_NOT_READY}; nedenle kalan zorunlular SKIPPED
     * olur (COMPLETED_PARTIAL). Sayfanın tüm görevleri maddeleşir; sayaçlar, sorumlu ve {@code completion_seq + 1} yazılır.
     */
    public Completion completeDay(TeamCtx c, LocalDate d, Integer version, String skipReason, String note, Actor a) {
        LocalDate today = today();
        checkDayWrite(c, d, today);
        if (!c.workday(d)) throw OnCallRoutineErrors.notWorkday();
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        Responsible resp = responsible(c, d);
        DayRow pre = ensureDayRow(c, d, now);
        prewarmConditions(c, c.template(), d, pre);
        return tx.execute(st -> {
            lockLiveTeam(c.teamId());
            DayRow day = store.lockDay(c.teamId(), d.toString());
            if (OnCallRoutineCodes.completed(day.status())) throw OnCallRoutineErrors.dayCompleted(dayBrief(day));
            if (version == null || day.version() != version) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("current_version", day.version());
                extra.put("completed_by_name", day.completedByName());
                extra.put("completed_at", OnCallRoutineWire.z(day.completedAt()));
                throw OnCallRoutineErrors.concurrent(extra);
            }
            // Açık gün: sayfanın görevlerini maddeleştir (açık görünüm kuralıyla). Kapanmış gün (INCOMPLETE / MISSED, geç
            // tamamlama): sayfa donmuştur — kapanışın maddeleştirdiği satırlar kullanılır, yeni görev eklenmez.
            boolean fz = !OnCallRoutineCodes.DAY_OPEN.equals(day.status());
            // N-A: açık günde koşul kararları KESİNLEŞİR (inceleme 2026-12-24 #6 — tamamlanan günün rozeti sonradan değişmez;
            // yeniden açılan gün ilk kararları korur, kararlar işlemden önce belleğe okundu); donmuş gün görüntüyle çizilir
            OnCallRoutinePlan.Facts facts;
            if (fz) {
                facts = c.factsOn(d, day);
            } else {
                facts = settleConditions(c, c.template(), d, day, true);
                settleConditionalRequired(c, c.template(), d, facts);
            }
            List<Row> rows = store.items(c.teamId(), OnCallRoutinePlan.periodsSeenFrom(d));
            Sheet sheet = OnCallRoutinePlan.sheet(c.template(), c.settings(), c.holidays(), d, rows, fz, facts);
            if (!fz) {
                List<Item> toInsert = new ArrayList<>(sheet.items().stream().filter(i -> i.row() == null && !i.removed()).toList());
                toInsert.sort(Comparator.comparing(Item::key));
                for (Item i : toInsert) {
                    store.insertItemIfAbsent(c.teamId(), i, OnCallRoutineCodes.PENDING, OnCallRoutineCodes.SRC_COMPLETE,
                            c.templateVersion(), now);
                }
                rows = store.items(c.teamId(), OnCallRoutinePlan.periodsSeenFrom(d));
            }
            Set<Long> ids = new java.util.TreeSet<>();
            for (Row r : rows) if (OnCallRoutinePlan.rowVisibleOn(r, d)) ids.add(r.id());
            rows = store.lockItemsById(ids);
            sheet = OnCallRoutinePlan.sheet(c.template(), c.settings(), c.holidays(), d, rows, fz, facts);
            List<Item> pending = sheet.pendingRequired();
            // Paket A: dört göz onayı bekleyen zorunlu görev de günü bekletir ("onay bekliyor"); "eksiklerle tamamla" nedeni
            // ile gün tamamlanır ama görev ATLANMAZ (yapıldı kalır), onaysız olarak kaydedilir
            List<Item> awaiting = sheet.awaitingRequired();
            if ((!pending.isEmpty() || !awaiting.isEmpty()) && skipReason == null) {
                List<Map<String, Object>> list = new ArrayList<>();
                for (Item i : pending) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("task_id", i.taskId());
                    m.put("period_kind", i.periodKind());
                    m.put("period_key", i.periodKey());
                    m.put("title", i.title());
                    m.put("section_title", i.sectionTitle());
                    list.add(m);
                }
                for (Item i : awaiting) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("task_id", i.taskId());
                    m.put("period_kind", i.periodKind());
                    m.put("period_key", i.periodKey());
                    m.put("title", i.title());
                    m.put("section_title", i.sectionTitle());
                    m.put("awaiting_approval", true);
                    list.add(m);
                }
                throw OnCallRoutineErrors.dayNotReady(list);
            }
            for (Item i : pending) {
                Row r = i.row();
                if (r == null) continue;
                store.setItemState(r.id(), r.version(), OnCallRoutineCodes.SKIPPED, a.id(), a.name(), at, skipReason);
            }
            if (note != null) store.replaceDayNote(day.id(), note.isEmpty() ? null : note, a.name(), at);
            rows = store.items(c.teamId(), OnCallRoutinePlan.periodsSeenFrom(d));
            sheet = OnCallRoutinePlan.sheet(c.template(), c.settings(), c.holidays(), d, rows, fz, facts);
            Progress pg = OnCallRoutinePlan.progress(sheet, today, nowLocal());
            boolean partial = pg.skipped() > 0 || pg.awaitingApproval() > 0;
            String status = partial ? OnCallRoutineCodes.DAY_COMPLETED_PARTIAL : OnCallRoutineCodes.DAY_COMPLETED;
            int probs = store.countProblemsOnDay(c.teamId(), d.toString());
            // Geç = günün bittiği an geçti (vardiyasız: ertesi gün 00:00 — önceki "geçmiş gün" kuralı; gece yarısını geçen son
            // vardiyada o vardiyanın bitişi, 2026-12-25 inceleme) ya da gün kapanmıştı
            boolean late = !now.isBefore(dayEndAt(c.template(), d)) || OnCallRoutineCodes.DAY_INCOMPLETE.equals(day.status())
                    || OnCallRoutineCodes.DAY_MISSED.equals(day.status());
            DayRow fresh = store.lockDay(c.teamId(), d.toString());
            // Geçmiş gün: satırdaki sorumlu anlık görüntüsü korunur (bugünün çözümlemesiyle ezilmez — inceleme #11); bugün
            // tamamlama anında yeniden çözülür (§1.4).
            boolean keepSnapshot = d.isBefore(today) && fresh.responsibleUserId() != null;
            Long respId = keepSnapshot ? fresh.responsibleUserId() : resp.userId();
            String respName = keepSnapshot ? fresh.responsibleName() : resp.name();
            String respSource = keepSnapshot ? fresh.responsibleSource() : resp.source();
            int n = store.completeDay(fresh.id(), fresh.version(), status,
                    new OnCallRoutineStore.Counts(pg.required(), pg.done(), pg.skipped(), pg.pending(), probs),
                    respId, respName, respSource, a.id(), a.name(), at, late, c.templateVersion());
            if (n != 1) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("current_version", fresh.version());
                throw OnCallRoutineErrors.concurrent(extra);
            }
            DayRow done = store.day(c.teamId(), d.toString());
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("status", status);
            det.put("required", pg.required());
            det.put("done", pg.done());
            det.put("skipped", pg.skipped());
            det.put("late", late);
            det.put("seq", done.completionSeq());
            if (!pending.isEmpty()) det.put("skipped_now", pending.size());
            if (pg.awaitingApproval() > 0) det.put("unapproved", pg.awaitingApproval());
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_DAY_COMPLETE, null, null, a, at, det);
            Map<String, Object> audit = new LinkedHashMap<>();
            audit.put("date", d.toString());
            audit.put("status", status);
            audit.put("required", pg.required());
            audit.put("done", pg.done());
            audit.put("skipped", pg.skipped());
            audit.put("problems_open", store.countProblems(c.teamId(), OnCallRoutineCodes.PROBLEM_OPEN));
            audit.put("late", late);
            audit.put("seq", done.completionSeq());
            if (pg.awaitingApproval() > 0) audit.put("unapproved", pg.awaitingApproval());
            return new Completion(done, pg, done.completionSeq(), status, audit);
        });
    }

    /** Tamamlama kaydı commit edildikten sonra bildirimi hemen dener (kilitsiz yan iş; yoksa sonraki tur ≤ 60 sn). */
    public void kickNotices() {
        try {
            OnCallRoutineJob j = job == null ? null : job.getIfAvailable();
            if (j != null) j.kick();
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini bildirimi hemen tetiklenemedi (sonraki tur gönderir): {}", e.toString());
        }
    }

    public DayRow reopenDay(TeamCtx c, LocalDate d, Integer version, Actor a) {
        LocalDate today = today();
        if (!c.configured()) throw OnCallRoutineErrors.notConfigured();
        if (c.deleted()) throw OnCallRoutineErrors.routineDeleted();
        if (d.isAfter(today)) throw OnCallRoutineErrors.dayInFuture();
        if (d.isBefore(today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS))) throw OnCallRoutineErrors.dayLocked();
        // Silinmiş dönemdeki gün yeniden açılmaz: açılırsa kapanış onu işlemez (silinen gün) ve hep açık kalırdı
        if (c.inDeletedSpan(d)) throw OnCallRoutineErrors.deletedDay();
        String at = stamp();
        return tx.execute(st -> {
            lockLiveTeam(c.teamId());
            DayRow day = store.lockDay(c.teamId(), d.toString());
            if (day == null || !OnCallRoutineCodes.completed(day.status())) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("current_version", day == null ? 0 : day.version());
                throw OnCallRoutineErrors.concurrent(extra);
            }
            if (version == null || day.version() != version) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("current_version", day.version());
                extra.put("completed_by_name", day.completedByName());
                extra.put("completed_at", OnCallRoutineWire.z(day.completedAt()));
                throw OnCallRoutineErrors.concurrent(extra);
            }
            if (store.reopenDay(day.id(), day.version(), at) != 1) {
                throw OnCallRoutineErrors.concurrent(new LinkedHashMap<>(Map.of("current_version", day.version())));
            }
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("from", day.status());
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_DAY_REOPEN, null, null, a, at, det);
            return store.day(c.teamId(), d.toString());
        });
    }

    public DayRow dayRow(Long teamId, LocalDate d) {
        return store.day(teamId, d.toString());
    }

    public NoteResult saveDayNote(TeamCtx c, LocalDate d, String note, int noteVersion, Actor a) {
        LocalDate today = today();
        checkDayWrite(c, d, today);
        // Gün notu gün sayfasına aittir; iş günü olmayan günün sayfası yok (satır da açılmaz — #5).
        if (!c.workday(d)) throw OnCallRoutineErrors.notWorkday();
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        ensureDayRow(c, d, now);
        String value = note == null || note.isEmpty() ? null : note;
        return tx.execute(st -> {
            lockLiveTeam(c.teamId());
            DayRow day = store.lockDay(c.teamId(), d.toString());
            if (Objects.equals(day.note(), value)) return new NoteResult(false, dayNoteWire(day));
            if (day.noteVersion() != noteVersion) throw OnCallRoutineErrors.noteChanged(dayNoteWire(day));
            if (store.saveDayNote(day.id(), day.noteVersion(), value, a.name(), at) != 1) {
                throw OnCallRoutineErrors.noteChanged(dayNoteWire(store.day(c.teamId(), d.toString())));
            }
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("length", value == null ? 0 : value.length());
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_DAY_NOTE, null, null, a, at, det);
            return new NoteResult(true, dayNoteWire(store.day(c.teamId(), d.toString())));
        });
    }

    static Map<String, Object> dayNoteWire(DayRow d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("note", d == null || d.note() == null ? "" : d.note());
        m.put("note_version", d == null ? 0 : d.noteVersion());
        m.put("note_by_name", d == null ? null : d.noteByName());
        m.put("note_at", d == null ? null : OnCallRoutineWire.z(d.noteAt()));
        return m;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Devir notu / onayı
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Anahtarın geçerli ya da önceki dönem olması gerekir; değilse alan hatası. */
    public Period periodForKey(TeamCtx c, String key, boolean allowCurrent) {
        Period p = writablePeriod(c, key, allowCurrent);
        if (p != null) return p;
        throw OnCallRoutineErrors.field("period_key", "Devir dönemi geçerli ya da bir önceki dönem olmalı. Sayfayı yenileyin.",
                "The handover period must be the current or the previous one. Reload the page.");
    }

    /**
     * Devir yazma yollarının (not, onay) dönem kuralı — tek kaynak: BUGÜNÜN dönemi ({@code allowCurrent}) ya da bir önceki
     * dönem; daha eski ya da gelecek dönem null.
     */
    Period writablePeriod(TeamCtx c, String key, boolean allowCurrent) {
        if (key == null) return null;
        Period cur = c.period(today());
        if (allowCurrent && cur.key().toString().equals(key)) return cur;
        Period prev = OnCallRoutineCalendar.previous(c.rotation(), c.dayStart(), cur);
        if (prev.key().toString().equals(key)) return prev;
        return null;
    }

    /**
     * Devir notu yazılabilir mi — {@code PUT /handovers/{key}/note} yolunun denediği kuralın aynısı: işlem yetkisi
     * ({@link Perms#canWork()}: modül görünür + kendi takımı + izin), rutin kurulu ve dönem {@link #writablePeriod}.
     */
    boolean handoverNoteWritable(TeamCtx c, Perms p, String key) {
        return p.canWork() && c.configured() && writablePeriod(c, key, true) != null;
    }

    public NoteResult saveHandoverNote(TeamCtx c, Period period, String note, int noteVersion, Actor a) {
        if (!c.configured()) throw OnCallRoutineErrors.notConfigured();
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        String key = period.key().toString();
        String value = note == null || note.isEmpty() ? null : note;
        return tx.execute(st -> {
            lockLiveTeam(c.teamId());
            store.ensureHandover(c.teamId(), key, OnCallRoutineStore.ts(period.start()), OnCallRoutineStore.ts(period.end()), now);
            HandoverRow h = store.handover(c.teamId(), key);
            if (Objects.equals(h.note(), value)) return new NoteResult(false, handoverNoteWire(h));
            if (h.noteVersion() != noteVersion) throw OnCallRoutineErrors.noteChanged(handoverNoteWire(h));
            if (store.saveHandoverNote(c.teamId(), key, h.noteVersion(), value, a.name(), at) != 1) {
                throw OnCallRoutineErrors.noteChanged(handoverNoteWire(store.handover(c.teamId(), key)));
            }
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("period_key", key);
            det.put("length", value == null ? 0 : value.length());
            event(c.teamId(), today().toString(), OnCallRoutineCodes.EV_HANDOVER_NOTE, null, null, a, at, det);
            return new NoteResult(true, handoverNoteWire(store.handover(c.teamId(), key)));
        });
    }

    static Map<String, Object> handoverNoteWire(HandoverRow h) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("note", h == null || h.note() == null ? "" : h.note());
        m.put("note_version", h == null ? 0 : h.noteVersion());
        m.put("note_by_name", h == null ? null : h.noteByName());
        m.put("note_at", h == null ? null : OnCallRoutineWire.z(h.noteAt()));
        return m;
    }

    public record AckResult(boolean changed, HandoverRow row) { }

    public AckResult ackHandover(TeamCtx c, Period period, Actor a) {
        if (!c.configured()) throw OnCallRoutineErrors.notConfigured();
        Instant now = now();
        if (period.end().isAfter(now)) throw OnCallRoutineErrors.handoverNotDue();
        String at = OnCallRoutineStore.ts(now);
        String key = period.key().toString();
        return tx.execute(st -> {
            lockLiveTeam(c.teamId());
            store.ensureHandover(c.teamId(), key, OnCallRoutineStore.ts(period.start()), OnCallRoutineStore.ts(period.end()), now);
            int n = store.ackHandover(c.teamId(), key, a.id(), a.name(), at);
            HandoverRow h = store.handover(c.teamId(), key);
            if (n == 1) {
                Map<String, Object> det = new LinkedHashMap<>();
                det.put("period_key", key);
                event(c.teamId(), today().toString(), OnCallRoutineCodes.EV_HANDOVER_ACK, null, null, a, at, det);
            }
            return new AckResult(n == 1, h);
        });
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Devralma
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * Anahtar doğrulaması: DAY = tarih, WEEK = devir dönemi anahtarı, SHIFT = {@code <tarih>~<vardiya>} (vardiya şablonda
     * olmalı); [bugün − 7, bugün + 56]. İlk günü döner.
     */
    public LocalDate assignmentFirstDay(TeamCtx c, String scope, String key) {
        return assignmentFirstDay(c, scope, key, true);
    }

    /**
     * {@code requireShift} false = SHIFT anahtarındaki vardiyanın şablonda olması aranmaz (2026-12-25 inceleme): vardiyası
     * sonradan kaldırılmış devralma da SİLİNEBİLSİN (DELETE yolu); kaydetme yolu vardiyayı her zaman arar.
     */
    public LocalDate assignmentFirstDay(TeamCtx c, String scope, String key, boolean requireShift) {
        String dateKey = key;
        if (OnCallRoutineCodes.SCOPE_SHIFT.equals(scope)) {
            if (key == null || key.length() < 12 || key.length() > 60 || key.indexOf('~') != 10) {
                throw OnCallRoutineErrors.field("key", "Vardiya devralmasında anahtar yyyy-AA-gg~vardiya biçiminde olmalı.",
                        "For a shift take-over the key must be yyyy-MM-dd~shift.");
            }
            dateKey = key.substring(0, 10);
            if (requireShift && c.template().shift(key.substring(11)) == null) throw OnCallRoutineErrors.shiftNotFound();
        }
        LocalDate d;
        try {
            d = LocalDate.parse(dateKey == null ? "" : dateKey);
        } catch (RuntimeException e) {
            throw OnCallRoutineErrors.field("key", "Anahtar yyyy-AA-gg biçiminde bir tarih olmalı.", "The key must be a yyyy-MM-dd date.");
        }
        LocalDate today = today();
        if (d.isBefore(today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS))
                || d.isAfter(today.plusDays(OnCallRoutineCodes.ASSIGN_AHEAD_DAYS))) {
            throw OnCallRoutineErrors.field("key", "Devralma en çok 7 gün öncesi ile 56 gün sonrası arasında yapılabilir.",
                    "A take-over can be made between 7 days back and 56 days ahead.");
        }
        if ("WEEK".equals(scope)) {
            Period p = c.period(d);
            if (!p.key().equals(d)) {
                throw OnCallRoutineErrors.field("key", "Haftalık devralmada anahtar devir döneminin ilk günü olmalı ("
                        + p.key() + ").", "For a week take-over the key must be the first day of the handover period ("
                        + p.key() + ").");
            }
        } else if (!"DAY".equals(scope) && !OnCallRoutineCodes.SCOPE_SHIFT.equals(scope)) {
            throw OnCallRoutineErrors.field("scope", "Kapsam DAY, WEEK ya da SHIFT olmalı.", "The scope must be DAY, WEEK or SHIFT.");
        }
        return d;
    }

    public AssignmentRow assignment(Long teamId, String scope, String key) {
        return store.assignment(teamId, scope, key);
    }

    public Responsible assign(TeamCtx c, String scope, String key, LocalDate firstDay, Long userId, String userName,
                              String note, Actor a) {
        String at = stamp();
        tx.executeWithoutResult(st -> {
            lockLiveTeam(c.teamId());
            store.upsertAssignment(c.teamId(), scope, key, userId, userName, note, a.id(), a.name(), at);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("scope", scope);
            det.put("key", key);
            det.put("assignee_name", userName);
            event(c.teamId(), today().toString(), OnCallRoutineCodes.EV_TAKEOVER, null, null, a, at, det);
        });
        return responsible(c, firstDay);
    }

    public boolean clearAssignment(TeamCtx c, String scope, String key, Actor a) {
        String at = stamp();
        Boolean done = tx.execute(st -> {
            lockLiveTeam(c.teamId());
            int n = store.deleteAssignment(c.teamId(), scope, key);
            if (n > 0) {
                Map<String, Object> det = new LinkedHashMap<>();
                det.put("scope", scope);
                det.put("key", key);
                event(c.teamId(), today().toString(), OnCallRoutineCodes.EV_TAKEOVER_CLEAR, null, null, a, at, det);
            }
            return n > 0;
        });
        return Boolean.TRUE.equals(done);
    }

    public String personName(Long userId) {
        Person p = persons(List.of(userId)).get(userId);
        return p == null ? null : p.name();
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Vardiyalar ve görev ataması (N-C, 2026-12-24)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * Vardiyaların sorumluları (şablon sırasında); şablonda vardiya yoksa boş. Öncelik: GÜN devralması (bütün vardiyalar)
     * &gt; VARDİYA devralması &gt; HAFTA devralması &gt; vardiya BAŞINDAKİ nöbetçi (çizelge / değişiklik; {@code slotsOfTeamAt}
     * kuralı) &gt; yok. Takımdan ayrılmış devralan yok sayılır, bir alt kaynağa düşülür. Sabit sorgu: devralmalar, kişiler,
     * üyelik (yalnız devralma varsa), nöbet dilimleri.
     */
    public Map<String, Responsible> shiftResponsibles(TeamCtx c, LocalDate d) {
        return shiftResponsibles(c, d, c.template().shifts());
    }

    /** {@link #shiftResponsibles(TeamCtx, LocalDate)} — verilen vardiyalarla (ör. günün kapandığı andaki şablon sürümünden). */
    public Map<String, Responsible> shiftResponsibles(TeamCtx c, LocalDate d, List<OnCallRoutineTemplate.Shift> shifts) {
        Map<String, Responsible> out = new LinkedHashMap<>();
        if (shifts == null || shifts.isEmpty()) return out;
        String dayKey = d.toString();
        String periodKey = c.period(d).key().toString();
        Set<String> keys = new LinkedHashSet<>(List.of(dayKey, periodKey));
        for (OnCallRoutineTemplate.Shift sh : shifts) keys.add(OnCallRoutineCodes.shiftKey(d, sh.id()));
        AssignmentRow day = null;
        AssignmentRow week = null;
        Map<String, AssignmentRow> byShift = new HashMap<>();
        for (AssignmentRow a : store.assignmentsOf(List.of(c.teamId()), keys)) {
            if (OnCallRoutineCodes.SCOPE_DAY.equals(a.scope()) && dayKey.equals(a.scopeKey())) day = a;
            else if (OnCallRoutineCodes.SCOPE_WEEK.equals(a.scope()) && periodKey.equals(a.scopeKey())) week = a;
            else if (OnCallRoutineCodes.SCOPE_SHIFT.equals(a.scope())) byShift.put(a.scopeKey(), a);
        }
        Set<Long> userIds = new HashSet<>();
        if (day != null) userIds.add(day.userId());
        if (week != null) userIds.add(week.userId());
        for (AssignmentRow a : byShift.values()) userIds.add(a.userId());
        Map<Long, Person> people = persons(userIds);
        Map<Long, Set<Long>> memberOf = userIds.isEmpty() ? new HashMap<>() : memberships(Set.of(c.teamId()));
        Map<String, AssignmentRow> ignored = new HashMap<>();
        Map<String, Instant> needSlot = new LinkedHashMap<>();
        for (OnCallRoutineTemplate.Shift sh : shifts) {
            String sid = sh.id();
            Responsible r = takeover(day, people, memberOf, OnCallRoutineCodes.RESP_TAKEOVER_DAY, sid, ignored);
            if (r == null) {
                r = takeover(byShift.get(OnCallRoutineCodes.shiftKey(d, sid)), people, memberOf,
                        OnCallRoutineCodes.RESP_TAKEOVER_SHIFT, sid, ignored);
            }
            if (r == null) r = takeover(week, people, memberOf, OnCallRoutineCodes.RESP_TAKEOVER_WEEK, sid, ignored);
            if (r != null) {
                out.put(sid, r.withIgnored(ignored.get(sid)));
                continue;
            }
            if (c.scheduleEnabled()) needSlot.put(sid, OnCallRoutineCalendar.at(d, LocalTime.parse(sh.start())));
        }
        if (!needSlot.isEmpty() && onCall != null) {
            try {
                Map<Instant, OnCallService.OnCallPerson> slots = onCall.slotsOfTeamAt(c.teamId(), needSlot.values());
                for (Map.Entry<String, Instant> e : needSlot.entrySet()) {
                    OnCallService.OnCallPerson p = slots.get(e.getValue());
                    if (p == null) continue;
                    String name = p.displayName() == null || p.displayName().isBlank() ? p.username() : p.displayName();
                    out.put(e.getKey(), new Responsible(p.userId(), name, p.username(), p.active(),
                            p.override() ? OnCallRoutineCodes.RESP_OVERRIDE : OnCallRoutineCodes.RESP_SCHEDULE, null));
                }
            } catch (RuntimeException ex) {
                log.debug("Vardiya nöbet dilimleri okunamadı (sorumlu atanmamış görünür): {}", ex.toString());
            }
        }
        for (OnCallRoutineTemplate.Shift sh : shifts) {
            out.putIfAbsent(sh.id(), Responsible.none());
            AssignmentRow ig = ignored.get(sh.id());
            if (ig != null) out.computeIfPresent(sh.id(), (k, r) -> r.withIgnored(ig));
        }
        return out;
    }

    /** Geçerli devralmadan sorumlu; geçersizse (takımdan ayrılmış) {@code ignored}'a yazar ve null döner. */
    private static Responsible takeover(AssignmentRow a, Map<Long, Person> people, Map<Long, Set<Long>> memberOf,
                                        String source, String slot, Map<String, AssignmentRow> ignored) {
        if (a == null) return null;
        if (takeoverValid(a, people, memberOf)) return fromPerson(people.get(a.userId()), source, a);
        ignored.putIfAbsent(slot, a);
        return null;
    }

    /** Vardiyanın {@code d} günündeki başlangıç / bitiş anları (son vardiya gece yarısını geçebilir → bitiş ertesi gün). */
    static Instant shiftStart(LocalDate d, OnCallRoutineTemplate.Shift sh) {
        return OnCallRoutineCalendar.at(d, LocalTime.parse(sh.start()));
    }

    static Instant shiftEnd(LocalDate d, OnCallRoutineTemplate.Shift sh) {
        return OnCallRoutineCalendar.at(sh.crossesMidnight() ? d.plusDays(1) : d, LocalTime.parse(sh.end()));
    }

    /** Görevin bağlı olduğu vardiya (yalnız günlük görev ve şablonda var olan vardiya; yoksa null = bütün gün). */
    static String shiftOf(Template t, Item i) {
        if (t == null || i == null || !OnCallRoutineCodes.KIND_DAY.equals(i.periodKind())) return null;
        OnCallRoutineTemplate.Located loc = t.find(i.taskId());
        if (loc == null || loc.task().shiftId() == null) return null;
        return t.shift(loc.task().shiftId()) == null ? null : loc.task().shiftId();
    }

    /**
     * Görevin geçerli atananı: günlük atama (satırda; 0 = kimse) ya da şablonun varsayılanı. {@code source} = "day" /
     * "template"; atanmamışsa null.
     */
    record Assignee(Long userId, String source) { }

    static Assignee assigneeOf(Template t, Item i) {
        Long day = i.row() == null ? null : i.row().ex().assigneeId();
        if (day != null) {
            return day == OnCallRoutineCodes.ASSIGNEE_NOBODY ? null : new Assignee(day, OnCallRoutineCodes.ASSIGNEE_DAY);
        }
        OnCallRoutineTemplate.Located loc = t == null ? null : t.find(i.taskId());
        Long def = loc == null ? null : loc.task().assigneeUserId();
        return def == null ? null : new Assignee(def, OnCallRoutineCodes.ASSIGNEE_TEMPLATE);
    }

    /**
     * Görev tel biçimlerine vardiya ({@code shift_id}) ve atanan ({@code assignee}) alanlarını ekler — SABİT sorgu: atananı
     * olan görev varsa bir kişi + bir üyelik okuması (yoksa hiç). Üyelik okunamazsa {@code member: null} (bilinmiyor).
     * Anahtarlar yalnız gerektiğinde yazılır (2026-12-25 inceleme): {@code shift_id} şablonda vardiya varsa, {@code assignee}
     * şablonda varsayılan atanan ya da sayfada gün ataması varsa — vardiyasız / atamasız takımın tel biçimi eskisiyle aynıdır
     * (arayüz eksik anahtarı {@code null} okur).
     */
    void annotateItems(TeamCtx c, List<Item> items, List<Map<String, Object>> wires, Long me) {
        Template t = c.template();
        Map<Item, Assignee> who = new HashMap<>();
        Set<Long> ids = new HashSet<>();
        for (Item i : items) {
            Assignee a = assigneeOf(t, i);
            if (a != null) {
                who.put(i, a);
                ids.add(a.userId());
            }
        }
        Map<Long, Person> people = ids.isEmpty() ? Map.of() : safePersons(ids);
        Map<Long, Set<Long>> memberOf = ids.isEmpty() ? Map.of() : memberships(Set.of(c.teamId()));
        boolean shifted = t != null && !t.shifts().isEmpty();
        boolean assigning = !who.isEmpty() || templateAssigns(t) || anyDayAssignment(items);
        for (int k = 0; k < items.size() && k < wires.size(); k++) {
            Item i = items.get(k);
            Map<String, Object> w = wires.get(k);
            if (w == null) continue;
            if (shifted) w.put("shift_id", shiftOf(t, i));
            Assignee a = who.get(i);
            if (a == null) {
                if (assigning) w.put("assignee", null);
                // Gün için "kimseye atanmasın" seçildiyse (şablon varsayılanı bastırıldı) arayüz "varsayılana dön" sunabilsin
                if (i.row() != null && Objects.equals(i.row().ex().assigneeId(), OnCallRoutineCodes.ASSIGNEE_NOBODY)) {
                    w.put("assignee_cleared", true);
                }
                continue;
            }
            Person per = people == null ? null : people.get(a.userId());
            Map<String, Object> am = new LinkedHashMap<>();
            am.put("user_id", a.userId());
            am.put("name", per == null ? null : per.name());
            am.put("active", per != null && per.active());
            am.put("deleted", people != null && per == null);
            Boolean member = memberOf == null ? null
                    : memberOf.getOrDefault(a.userId(), Set.of()).contains(c.teamId());
            am.put("member", member);
            am.put("is_me", me != null && me.equals(a.userId()));
            am.put("source", a.source());
            w.put("assignee", am);
        }
    }

    /** Şablonda varsayılan atananı olan görev var mı. */
    static boolean templateAssigns(Template t) {
        if (t == null) return false;
        for (OnCallRoutineTemplate.Section s : t.sections()) {
            for (OnCallRoutineTemplate.Task k : s.tasks()) {
                if (k.assigneeUserId() != null) return true;
            }
        }
        return false;
    }

    /** Sayfada gün ataması (kişi ya da "kimseye") yapılmış görev var mı. */
    private static boolean anyDayAssignment(List<Item> items) {
        for (Item i : items) {
            if (i.row() != null && i.row().ex().assigneeId() != null) return true;
        }
        return false;
    }

    /** Kişi okuması; hata → null (ad bilinmiyor; görev yine çizilir). */
    private Map<Long, Person> safePersons(Collection<Long> ids) {
        try {
            return persons(ids);
        } catch (RuntimeException e) {
            log.debug("Atanan kişiler okunamadı: {}", e.toString());
            return null;
        }
    }

    /** Tek görevin tel biçimi + vardiya / atanan alanları. */
    Map<String, Object> annotatedItem(TeamCtx c, Item i, Map<String, Object> w, Long me) {
        if (i == null || w == null) return w;
        List<Map<String, Object>> one = new ArrayList<>();
        one.add(w);
        annotateItems(c, List.of(i), one, me);
        return w;
    }

    /**
     * Yeni ya da değişen görev izleme bağlarını doğrular (N-B, 2026-12-25): izleme var, takımın (SY ya da UG) ve — okuyan
     * verildiyse — kaydedenin görebildiği bir izleme. Saklı şablonla aynı bağ yeniden denetlenmez (izleme sonradan başka
     * takıma geçse de alakasız düzenleme kilitlenmez). Tek toplu dizin okuması; okunamayan tür → alan hatası (yeniden dene).
     */
    void checkMonitorRefs(Long teamId, Template t, OnCallRoutineProblemLinks.Viewer viewer) {
        if (problemLinks == null || t == null) return;
        TeamRow cur = store.team(teamId);
        Template old = null;
        if (cur != null && cur.templateJson() != null) {
            OnCallRoutineTemplate.Read r = OnCallRoutineTemplate.readStored(cur.templateJson());
            if (!r.unreadable()) old = r.template();
        }
        Map<String, OnCallRoutineMonitorRef.Ref> oldRefs = OnCallRoutineMonitorWire.refs(old);
        Map<String, String> fieldOf = new LinkedHashMap<>();
        Map<String, OnCallRoutineMonitorRef.Ref> changed = new LinkedHashMap<>();
        Map<com.sitemonitor.service.noc.NocType, Set<Long>> wanted =
                new java.util.EnumMap<>(com.sitemonitor.service.noc.NocType.class);
        for (OnCallRoutineTemplate.Section s : t.sections()) {
            for (OnCallRoutineTemplate.Task k : s.tasks()) {
                OnCallRoutineMonitorRef.Ref r = k.monitor();
                if (r == null || r.nocType() == null) continue;
                OnCallRoutineMonitorRef.Ref o = oldRefs.get(k.id());
                if (o != null && o.sameMonitor(r)) continue;
                changed.put(k.id(), r);
                fieldOf.put(k.id(), "template." + s.id() + "." + k.id() + ".monitor");
                wanted.computeIfAbsent(r.nocType(), x -> new LinkedHashSet<>()).add(r.id());
            }
        }
        if (changed.isEmpty()) return;
        Set<com.sitemonitor.service.noc.NocType> failed = java.util.EnumSet.noneOf(com.sitemonitor.service.noc.NocType.class);
        Map<String, com.sitemonitor.service.noc.NocMonitorDirectory.Row> dir = new HashMap<>();
        for (com.sitemonitor.service.noc.NocMonitorDirectory.Row row : problemLinks.monitorRows(wanted, failed)) {
            dir.put(row.key(), row);
        }
        for (Map.Entry<String, OnCallRoutineMonitorRef.Ref> e : changed.entrySet()) {
            OnCallRoutineMonitorRef.Ref r = e.getValue();
            String f = fieldOf.get(e.getKey());
            if (failed.contains(r.nocType())) {
                throw OnCallRoutineErrors.field(f, "İzleme şu an doğrulanamadı; birkaç saniye sonra yeniden kaydedin.",
                        "The monitor couldn't be checked right now; save again in a few seconds.");
            }
            com.sitemonitor.service.noc.NocMonitorDirectory.Row row = dir.get(r.nocType().name() + ":" + r.id());
            boolean own = row != null && (teamId.equals(row.teamId()) || teamId.equals(row.ugTeamId()));
            boolean visible = row != null && (viewer == null || (OnCallRoutineEvidence.mayRead(r.type(), viewer::allows)
                    && viewer.monitor(r.nocType(), row.teamId(), row.ugTeamId())));
            if (!own || !visible) {
                throw OnCallRoutineErrors.field(f, "Seçilen izleme bulunamadı ya da bu takımın değil. Takımın görebildiğiniz bir izlemesini seçin.",
                        "The selected monitor wasn't found or doesn't belong to this team. Pick a monitor of this team that you can see.");
            }
        }
    }

    /**
     * Şablon ekranı için görev izleme bağlarının adları (N-B): {@code "tür:kimlik"} → ad / hedef / etkin / takımın mı, ya da
     * missing / hidden / unavailable. Bağ yoksa null (tel eskisiyle aynı). Tek toplu dizin okuması.
     */
    public Map<String, Object> monitorRefsWire(TeamCtx c, Perms p) {
        return OnCallRoutineMonitorWire.templateRefs(problemLinks, c.template(), p.links(), c.teamId());
    }

    /** Tek görevin tel biçimi + vardiya / atanan + izleme bağı / kanıt alanları (N-B). */
    Map<String, Object> annotatedItem(TeamCtx c, Item i, Map<String, Object> w, Perms p, LocalDate d, LocalDate today,
                                      DayRow row) {
        if (i == null || w == null) return w;
        annotatedItem(c, i, w, p.me());
        annotateMonitors(c, p, d, today, row != null && OnCallRoutineCodes.completed(row.status()), List.of(i), List.of(w));
        return w;
    }

    /**
     * İzleme bağı + "Şimdi kontrol et" bayrağı + kanıt + tik anı sayaçları (N-B, 2026-12-25) —
     * {@link OnCallRoutineMonitorWire#annotate}. Gün yazımı açık mı burada hesaplanır (kontrol ucu aynı kuralı yeniden uygular).
     */
    void annotateMonitors(TeamCtx c, Perms p, LocalDate d, LocalDate today, boolean dayCompleted, List<Item> items,
                          List<Map<String, Object>> wires) {
        boolean open = c.configured() && !c.deleted() && p.canWork() && inWindow(d, today) && !c.inDeletedSpan(d)
                && !c.paused(d);
        boolean dayOpen = open && c.workday(d) && !dayCompleted;
        OnCallRoutineMonitorWire.annotate(problemLinks, c.template(), p.links(), c.teamId(), open, dayOpen, items, wires);
    }

    /**
     * Gün sayfasının vardiya bloğu (yalnız şablonda vardiya varsa; yoksa null — tel alanı yazılmaz). Her vardiya: kimlik,
     * ad, saat, sorumlu, kendi devir notu, önceki vardiyanın notu (ilk vardiya için önceki günün son vardiyası), bekleyen
     * görev sayısı, şu an sürüyor mu. Sabit sorgu: sorumlular + notlar (iki gün) birer kez.
     */
    List<Map<String, Object>> shiftsBlock(TeamCtx c, Perms p, Sheet sheet, LocalDate d, LocalDate today, Instant now) {
        List<OnCallRoutineTemplate.Shift> shifts = c.template().shifts();
        if (shifts.isEmpty()) return null;
        Map<String, Responsible> resp = shiftResponsibles(c, d);
        Map<String, OnCallRoutineStore.ShiftNoteRow> notes = new HashMap<>();
        for (OnCallRoutineStore.ShiftNoteRow r : store.shiftNotes(c.teamId(), List.of(d.toString(), d.minusDays(1).toString()))) {
            notes.put(r.day() + "|" + r.shiftId(), r);
        }
        Map<String, Integer> pending = new HashMap<>();
        Map<String, Integer> total = new HashMap<>();
        for (Item i : sheet.items()) {
            String sid = shiftOf(c.template(), i);
            if (sid == null || i.removed()) continue;
            total.merge(sid, 1, Integer::sum);
            if (!i.resolved()) pending.merge(sid, 1, Integer::sum);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        OnCallRoutineTemplate.Shift prev = null;
        for (OnCallRoutineTemplate.Shift sh : shifts) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", sh.id());
            m.put("name", sh.name());
            m.put("start", sh.start());
            m.put("end", sh.end());
            m.put("crosses_midnight", sh.crossesMidnight());
            Responsible r = resp.getOrDefault(sh.id(), Responsible.none());
            m.put("responsible", responsibleWire(c, r, p.me()));
            m.put("current", !now.isBefore(shiftStart(d, sh)) && now.isBefore(shiftEnd(d, sh)));
            m.put("total", total.getOrDefault(sh.id(), 0));
            m.put("pending", pending.getOrDefault(sh.id(), 0));
            m.put("note", shiftNoteWire(notes.get(d + "|" + sh.id())));
            boolean mineOrManager = p.canWork() && (p.canManage() || (p.me() != null && p.me().equals(r.userId())));
            m.put("can_write_note", mineOrManager && c.workday(d) && inWindow(d, today) && !c.deleted());
            Map<String, Object> pv = null;
            OnCallRoutineStore.ShiftNoteRow pr = null;
            String prevName = null;
            String prevId = null;
            if (prev != null) {
                pr = notes.get(d + "|" + prev.id());
                prevName = prev.name();
                prevId = prev.id();
            } else {
                OnCallRoutineTemplate.Shift last = shifts.get(shifts.size() - 1);
                pr = notes.get(d.minusDays(1) + "|" + last.id());
                prevName = last.name();
                prevId = last.id();
            }
            if (pr != null && pr.note() != null && !pr.note().isBlank()) {
                pv = new LinkedHashMap<>(shiftNoteWire(pr));
                pv.put("shift_id", prevId);
                pv.put("shift_name", prevName);
                pv.put("day", pr.day());
            }
            m.put("previous_note", pv);
            out.add(m);
            prev = sh;
        }
        return out;
    }

    static Map<String, Object> shiftNoteWire(OnCallRoutineStore.ShiftNoteRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("note", r == null || r.note() == null ? "" : r.note());
        m.put("note_version", r == null ? 0 : r.noteVersion());
        m.put("note_by_name", r == null ? null : r.noteByName());
        m.put("note_at", r == null ? null : OnCallRoutineWire.z(r.noteAt()));
        return m;
    }

    /**
     * Vardiya devir notu: yalnız o vardiyanın sorumlusu ya da takım yöneticisi; iş günü, düzenleme penceresi; iyimser
     * kilit ({@code note_version}). Kilit sırası takım → not satırı.
     */
    public NoteResult saveShiftNote(TeamCtx c, Perms p, LocalDate d, String shiftId, String note, int noteVersion, Actor a) {
        OnCallRoutineTemplate.Shift sh = c.template().shift(shiftId);
        if (sh == null) throw OnCallRoutineErrors.shiftNotFound();
        checkDayWrite(c, d, today());
        if (!c.workday(d)) throw OnCallRoutineErrors.notWorkday();
        if (!p.canManage()) {
            Responsible r = shiftResponsibles(c, d).getOrDefault(shiftId, Responsible.none());
            if (p.me() == null || !p.me().equals(r.userId())) throw OnCallRoutineErrors.shiftNoteNotAllowed();
        }
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        String value = note == null || note.isEmpty() ? null : note;
        store.ensureShiftNote(c.teamId(), d.toString(), shiftId, now);
        return tx.execute(st -> {
            lockLiveTeam(c.teamId());
            OnCallRoutineStore.ShiftNoteRow row = store.lockShiftNote(c.teamId(), d.toString(), shiftId);
            if (row == null) throw OnCallRoutineErrors.shiftNotFound();
            if (Objects.equals(row.note(), value)) return new NoteResult(false, shiftNoteWire(row));
            if (row.noteVersion() != noteVersion) throw OnCallRoutineErrors.noteChanged(shiftNoteWire(row));
            int n = store.saveShiftNote(row.id(), row.noteVersion(), value, a.id(), a.name(), at);
            if (n != 1) throw OnCallRoutineErrors.noteChanged(shiftNoteWire(store.lockShiftNote(c.teamId(), d.toString(), shiftId)));
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("shift_id", shiftId);
            det.put("shift_name", sh.name());
            det.put("length", value == null ? 0 : value.length());
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_SHIFT_NOTE, null, null, a, at, det);
            return new NoteResult(true, shiftNoteWire(store.lockShiftNote(c.teamId(), d.toString(), shiftId)));
        });
    }

    /**
     * Görevi bu dönem için bir üyeye atar ({@code assigneeId} &gt; 0), kimseye atamaz ({@link OnCallRoutineCodes#ASSIGNEE_NOBODY})
     * ya da şablonun varsayılanına döndürür ({@code null}). Atama işareti ENGELLEMEZ (herkes tikleyebilir). Kapanmış günün
     * günlük görevi değişmez. Değişiklik yoksa {@code false}.
     */
    public boolean assignTask(TeamCtx c, LocalDate d, String taskId, String kind, String periodKey, Long assigneeId,
                              String assigneeName, Actor a) {
        checkDayWrite(c, d, today());
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        Row existing = store.item(c.teamId(), kind, periodKey, taskId);
        Item planned = plannedItem(c, d, taskId, kind, periodKey, existing);
        ensureDayRow(c, d, now);
        Boolean changed = tx.execute(st -> {
            lockLiveTeam(c.teamId());
            DayRow day = store.lockDay(c.teamId(), d.toString());
            if (OnCallRoutineCodes.KIND_DAY.equals(kind) && day != null && OnCallRoutineCodes.completed(day.status())) {
                throw OnCallRoutineErrors.dayCompleted(dayBrief(day));
            }
            if (planned != null) {
                store.insertItemIfAbsent(c.teamId(), planned, OnCallRoutineCodes.PENDING, OnCallRoutineCodes.SRC_TOUCH,
                        c.templateVersion(), now);
            }
            Row row = store.lockItem(c.teamId(), kind, periodKey, taskId);
            if (row == null) throw OnCallRoutineErrors.taskNotFound();
            if (Objects.equals(row.ex().assigneeId(), assigneeId)) return false;
            String name = assigneeId == null || assigneeId == OnCallRoutineCodes.ASSIGNEE_NOBODY ? null
                    : OnCallRoutineStore.fit(assigneeName, 200);
            store.setItemAssignee(row.id(), assigneeId, name, at);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("title", row.title());
            det.put("assignee_name", name);
            det.put("mode", assigneeId == null ? OnCallRoutineCodes.ASSIGNEE_TEMPLATE
                    : assigneeId == OnCallRoutineCodes.ASSIGNEE_NOBODY ? "nobody" : OnCallRoutineCodes.ASSIGNEE_DAY);
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_TASK_ASSIGN, taskId, null, a, at, det);
            return true;
        });
        return Boolean.TRUE.equals(changed);
    }

    /** Şablonun varsayılan atananları (yalnız ETKİN takım üyesi kabul edilir; değişmeyen eski değer yeniden denetlenmez). */
    void checkDefaultAssignees(Long teamId, Template t, Template old) {
        Map<String, Long> before = new HashMap<>();
        if (old != null) {
            for (OnCallRoutineTemplate.Section s : old.sections()) {
                for (OnCallRoutineTemplate.Task k : s.tasks()) {
                    if (k.assigneeUserId() != null) before.put(k.id(), k.assigneeUserId());
                }
            }
        }
        Map<String, String> fields = new LinkedHashMap<>();
        Map<String, Long> wanted = new LinkedHashMap<>();
        for (OnCallRoutineTemplate.Section s : t.sections()) {
            for (OnCallRoutineTemplate.Task k : s.tasks()) {
                Long id = k.assigneeUserId();
                if (id == null || id.equals(before.get(k.id()))) continue;
                String f = "template." + s.id() + "." + k.id() + ".assignee_user_id";
                fields.put(f, k.id());
                wanted.put(f, id);
            }
        }
        if (wanted.isEmpty()) return;
        Set<Long> members = new HashSet<>();
        for (Object[] r : users.findActiveMemberRowsOfTeams(List.of(teamId))) {
            if (r != null && r[0] instanceof Number n) members.add(n.longValue());
        }
        for (Map.Entry<String, Long> e : wanted.entrySet()) {
            if (!members.contains(e.getValue())) {
                throw OnCallRoutineErrors.field(e.getKey(),
                        "Varsayılan sorumlu bu takımın etkin bir üyesi değil. Listeden takım üyesi birini seçin.",
                        "The default assignee isn't an active member of this team. Pick a team member from the list.");
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Geçmiş / sorun listesi
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public Map<String, Object> events(Long teamId, String day, Long before, int limit) {
        List<OnCallRoutineStore.EventRow> rows = store.events(teamId, day, before, limit + 1);
        boolean more = rows.size() > limit;
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, rows.size()); i++) {
            OnCallRoutineStore.EventRow e = rows.get(i);
            Map<String, Object> det = OnCallRoutineWire.parseDetail(e.detailJson());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.id());
            m.put("kind", e.kind());
            m.put("at", OnCallRoutineWire.z(e.at()));
            m.put("actor_name", e.actorName());
            m.put("task_id", e.taskId());
            m.put("task_title", det.get("title") instanceof String s ? s : null);
            m.put("problem_id", e.problemId());
            m.put("detail", det);
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("has_more", more);
        return out;
    }

    /** "Sorunlar ve notlar" paneli: en çok kaç gün (seçili gün ya da son 7 gün). */
    public static final int NOTES_MAX_DAYS = 7;
    static final int NOTES_MAX_ITEMS = 500;
    static final int NOTES_MAX_PROBLEMS = 300;
    static final int NOTES_MAX_HANDOVERS = 20;

    /**
     * "Sorunlar ve notlar" paneli (2026-12-10, kullanıcı isteği: o güne ait sorunları ve notları çok hızlı görmek): aralıktaki
     * (≤ 7 gün) gün notları, görev notları + atlama gerekçeleri, aralıkta açılan / çözülen / hâlâ açık sorunlar ve aralığa
     * değen devir notları. Sabit 5 sorgu (gün, görev, sorun, görsel, devir), hepsi takım önekli dizinlerle ve satır sınırlı;
     * kişi verisi yalnız ad. Salt okunur (silinmiş rutinde de okunur).
     */
    public Map<String, Object> notes(TeamCtx c, LocalDate from, LocalDate to) {
        String f = from.toString();
        String t = to.toString();
        Map<String, DayRow> dayRows = new HashMap<>();
        for (DayRow r : store.days(c.teamId(), f, t)) dayRows.put(r.day(), r);
        List<Row> items = store.notedItems(c.teamId(), f, t, NOTES_MAX_ITEMS + 1);
        boolean itemsCut = items.size() > NOTES_MAX_ITEMS;
        if (itemsCut) items = items.subList(0, NOTES_MAX_ITEMS);
        Map<String, List<Map<String, Object>>> byDay = new HashMap<>();
        for (Row r : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("task_id", r.taskId());
            m.put("title", r.title());
            m.put("section_title", r.sectionTitle());
            m.put("period_kind", r.periodKind());
            m.put("state", r.state());
            m.put("note", r.note());
            m.put("note_by_name", r.noteByName());
            m.put("note_at", OnCallRoutineWire.z(r.noteAt()));
            boolean skipped = OnCallRoutineCodes.SKIPPED.equals(r.state());
            m.put("skip_reason", skipped ? r.skipReason() : null);
            m.put("state_by_name", skipped ? r.stateByName() : null);
            m.put("state_at", skipped ? OnCallRoutineWire.z(r.stateAt()) : null);
            if (r.note() == null && !(skipped && r.skipReason() != null)) continue;
            byDay.computeIfAbsent(r.dueDay(), k -> new ArrayList<>()).add(m);
        }
        List<Map<String, Object>> days = new ArrayList<>();
        for (LocalDate d = to; !d.isBefore(from); d = d.minusDays(1)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", d.toString());
            m.put("workday", c.workday(d));
            m.put("non_workday_reason", c.nonWorkdayReason(d));
            m.put("holiday_name", c.holidayName(d));
            m.put("deleted_span", c.inDeletedSpan(d));
            DayRow dr = dayRows.get(d.toString());
            if (dr != null && dr.note() != null && !dr.note().isBlank()) {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("text", dr.note());
                n.put("by_name", dr.noteByName());
                n.put("at", OnCallRoutineWire.z(dr.noteAt()));
                m.put("day_note", n);
            } else {
                m.put("day_note", null);
            }
            m.put("status", dr == null ? OnCallRoutineCodes.DAY_NONE : dr.status());
            m.put("items", byDay.getOrDefault(d.toString(), List.of()));
            days.add(m);
        }
        List<ProblemRow> probs = store.problemsAround(c.teamId(), f, t, NOTES_MAX_PROBLEMS + 1);
        boolean probsCut = probs.size() > NOTES_MAX_PROBLEMS;
        if (probsCut) probs = probs.subList(0, NOTES_MAX_PROBLEMS);
        Map<Long, List<ImageMeta>> images = store.imagesOf(probs.stream().map(ProblemRow::id).toList());
        List<Map<String, Object>> problems = new ArrayList<>();
        OnCallRoutineSettings.Sla slaRule = c.settings() != null && c.settings().problems().sla().enabled()
                ? c.settings().problems().sla() : null;
        Instant slaNow = now();
        for (ProblemRow pr : probs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", pr.id());
            m.put("day", pr.day());
            m.put("task_title", pr.taskTitle());
            m.put("section_title", pr.sectionTitle());
            m.put("severity", pr.severity());
            m.put("status", pr.status());
            m.put("note", pr.note());
            m.put("resolution_note", pr.resolutionNote());
            m.put("created_by_name", pr.createdByName());
            m.put("created_at", OnCallRoutineWire.z(pr.createdAt()));
            m.put("assignee_name", pr.assigneeName());
            m.put("resolved_by_name", pr.resolvedByName());
            m.put("resolved_at", OnCallRoutineWire.z(pr.resolvedAt()));
            m.put("resolved_day", pr.resolvedDay());
            List<ImageMeta> imgs = images.getOrDefault(pr.id(), List.of());
            m.put("image_count", imgs.size());
            m.put("image_ids", imgs.stream().limit(OnCallRoutineCodes.MAX_IMAGES_PER_PROBLEM).map(ImageMeta::id).toList());
            // Çözüm süresi (paket B): yalnız takım ayarı açık ve sorun açıkken (sorgu yok; ayar kapalıyken tel bugünküyle aynı)
            if (slaRule != null) {
                Map<String, Object> w = OnCallRoutineProblemRules.slaWire(OnCallRoutineProblemRules.sla(slaRule, pr, slaNow));
                if (w != null) m.put("sla", w);
            }
            problems.add(m);
        }
        String fromStamp = OnCallRoutineStore.ts(from.atStartOfDay(OnCallRoutineCodes.TZ).toInstant());
        String toStamp = OnCallRoutineStore.ts(to.plusDays(1).atStartOfDay(OnCallRoutineCodes.TZ).toInstant());
        List<Map<String, Object>> handovers = new ArrayList<>();
        for (HandoverRow h : store.handoversOverlapping(c.teamId(), fromStamp, toStamp, NOTES_MAX_HANDOVERS)) {
            if (h.note() == null || h.note().isBlank()) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("period_key", h.periodKey());
            m.put("period_start", OnCallRoutineWire.z(h.periodStart()));
            m.put("period_end", OnCallRoutineWire.z(h.periodEnd()));
            m.put("note", h.note());
            m.put("note_by_name", h.noteByName());
            m.put("note_at", OnCallRoutineWire.z(h.noteAt()));
            handovers.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("team_id", c.teamId());
        out.put("from", f);
        out.put("to", t);
        out.put("today", today().toString());
        out.put("days", days);
        out.put("problems", problems);
        out.put("handovers", handovers);
        out.put("items_truncated", itemsCut);
        out.put("problems_truncated", probsCut);
        return out;
    }

    public Map<String, Object> problemList(TeamCtx c, Perms p, String status, int page, int size) {
        String st = "open".equals(status) ? OnCallRoutineCodes.PROBLEM_OPEN
                : "resolved".equals(status) ? OnCallRoutineCodes.PROBLEM_RESOLVED : null;
        int total = store.countProblems(c.teamId(), st);
        List<ProblemRow> rows = store.problems(c.teamId(), st, page * size, size);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", problemsWire(c, p, rows, today()));
        out.put("total", total);
        out.put("page", page);
        out.put("size", size);
        return out;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Kapanış (iş — §5.4)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Gün kapanışının sonucu: kapandı, kapatılacak bir şey yok (zorunlu günlük görev yok, satır yok), dokunulmadı. */
    public enum CloseResult { CLOSED, NOTHING_DUE, SKIPPED }

    /** Günü kapatır (iş); kural {@link #closeDayResult}. true = kapandı. */
    public boolean closeDay(TeamCtx c, LocalDate d) {
        return closeDayResult(c, d) == CloseResult.CLOSED;
    }

    /**
     * Zorunlu günlük küme R(D) = GÜN SONUNDAKİ şablonun planladığı + satırı olan DAY görevleri, kaldırılmış / pasif görevler
     * hariç (açık sayfanın kuralı: {@link OnCallRoutinePlan#sheet}). Kural (tasarım §1.6):
     * <ul>
     *   <li>R(D) içinde bekleyen var → hiç yapılmamışsa {@code MISSED}, yoksa {@code INCOMPLETE} (bekleyenler MISSED).</li>
     *   <li>R(D)'nin hepsi DONE / SKIPPED ama gün tamamlanmamış → iş günü kendiliğinden TAMAMLAR ({@code COMPLETED} ya da
     *   atlanan varsa {@code COMPLETED_PARTIAL}; tamamlayan "SiteMonitor" (kimliksiz), bildirim YOK — {@code notified_seq}
     *   aynı güncellemede ilerler). §1.6 bu durumu tanımlamıyor: INCOMPLETE "≥ 1 bekleyen", MISSED "hiç yapılmamış" der;
     *   yapılmış bir günü kırmızı göstermemek için tamamlandı sayılır (geç değil — kapanış ertesi gün 00:30'da, tüm görevler
     *   günün içinde çözülmüş; yeniden açılmış bir günün pencere sonu kapanışı ise geç sayılır).</li>
     *   <li>R(D) boş (yalnız haftalık / aylık ya da yalnız isteğe bağlı günlük görevli şablon): satır yoksa hiçbir şey yazılmaz
     *   ({@link CloseResult#NOTHING_DUE}; gün tel biçiminde NONE kalır, kırmızı değil); satır varsa (isteğe bağlı bir görev
     *   işaretlendi, not yazıldı) yukarıdaki kural gibi kendiliğinden tamamlanır (0 / 0).</li>
     * </ul>
     */
    public CloseResult closeDayResult(TeamCtx c, LocalDate d) {
        String endStamp = OnCallRoutineStore.ts(OnCallRoutineCalendar.at(d, LocalTime.of(23, 59, 59)));
        OnCallRoutineStore.VersionRow v = store.templateAt(c.teamId(), endStamp);
        if (v == null) return CloseResult.SKIPPED;
        Template tpl = OnCallRoutineTemplate.readStored(v.templateJson()).template();
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        DayRow existing = store.day(c.teamId(), d.toString());
        if (existing != null && !OnCallRoutineCodes.DAY_OPEN.equals(existing.status())) return CloseResult.SKIPPED;
        if (existing == null) {
            List<Row> before = store.itemsOfPeriod(c.teamId(), OnCallRoutineCodes.KIND_DAY, d.toString());
            Sheet probe = OnCallRoutinePlan.sheet(tpl, c.settings(), c.holidays(), d, before, false, c.facts());
            if (requiredDay(probe).isEmpty()) return CloseResult.NOTHING_DUE;
        }
        Responsible resp = existing != null && existing.responsibleSource() != null
                ? new Responsible(existing.responsibleUserId(), existing.responsibleName(), null, true,
                existing.responsibleSource(), null)
                : responsible(c, d);
        if (existing == null) {
            store.ensureDay(c.teamId(), d.toString(), OnCallRoutineCalendar.weekKey(d), c.period(d).key().toString(),
                    resp.userId(), resp.name(), resp.source(), now);
        }
        boolean reopened = existing != null && existing.completionSeq() > 0;
        prewarmConditions(c, tpl, d, existing);
        Boolean closed = tx.execute(st -> {
            DayRow day = store.lockDay(c.teamId(), d.toString());
            if (day == null || !OnCallRoutineCodes.DAY_OPEN.equals(day.status())) return false;
            // N-A: koşul kararları kesinleşir (U dahil) — istatistik ve donmuş sayfa bunları okur; okunamayan koşullu görev
            // zorunlu değildir ve kaçırılmış sayılmaz
            OnCallRoutinePlan.Facts facts = settleConditions(c, tpl, d, day, true);
            settleConditionalRequired(c, tpl, d, facts);
            // Gün satırı kilitliyken (tikler gün → görev sırasıyla kilitler) R(D)'nin durumu okunur
            DayCounts open = dayCounts(OnCallRoutinePlan.sheet(tpl, c.settings(), c.holidays(), d,
                    store.itemsOfPeriod(c.teamId(), OnCallRoutineCodes.KIND_DAY, d.toString()), false, facts));
            int probs = store.countProblemsOnDay(c.teamId(), d.toString());
            Map<String, Object> det = new LinkedHashMap<>();
            String status;
            if (open.pending() == 0 && open.awaiting() == 0) {
                // §1.6'da tanımsız durum: zorunluların hepsi çözülmüş ama "Günü tamamla" basılmamış → kendiliğinden tamamlanır
                status = open.skipped() > 0 ? OnCallRoutineCodes.DAY_COMPLETED_PARTIAL : OnCallRoutineCodes.DAY_COMPLETED;
                int n = store.autoCompleteDay(day.id(), day.version(), status,
                        new OnCallRoutineStore.Counts(open.required(), open.done(), open.skipped(), 0, probs), resp.userId(),
                        resp.name(), resp.source(), Actor.system().name(), at, reopened, v.version());
                if (n != 1) return false;
                det.put("auto_completed", true);
                det.put("missed", 0);
            } else {
                List<Item> planned = OnCallRoutinePlan.periodItems(tpl, c.settings(), c.holidays(), OnCallRoutineCodes.KIND_DAY,
                        d.toString(), facts);
                List<Item> sorted = new ArrayList<>(planned);
                sorted.sort(Comparator.comparing(Item::key));
                for (Item i : sorted) {
                    store.insertItemIfAbsent(c.teamId(), i, OnCallRoutineCodes.MISSED, OnCallRoutineCodes.SRC_CLOSE, v.version(), now);
                }
                store.missPending(c.teamId(), OnCallRoutineCodes.KIND_DAY, d.toString(), at, List.of(),
                        notDueTaskIds(tpl, d, facts));
                DayCounts after = dayCounts(OnCallRoutinePlan.sheet(tpl, c.settings(), c.holidays(), d,
                        store.itemsOfPeriod(c.teamId(), OnCallRoutineCodes.KIND_DAY, d.toString()), false, facts));
                // §1.6: hiç zorunlu görev yapılmadıysa MISSED, yoksa INCOMPLETE (≥ 1 yapılmış, ≥ 1 kaçırılmış). Paket A: dört göz
                // onayı bekleyen görev MISSED yapılmaz (yapıldı kalır) ama günü de tamamlatmaz → INCOMPLETE, "onaysız" sayılır
                status = after.done() + after.awaiting() == 0 ? OnCallRoutineCodes.DAY_MISSED : OnCallRoutineCodes.DAY_INCOMPLETE;
                int n = store.closeDay(day.id(), day.version(), status,
                        new OnCallRoutineStore.Counts(after.required(), after.done(), after.skipped(),
                                after.pending() + after.awaiting(), probs),
                        resp.userId(), resp.name(), resp.source(), v.version(), at);
                if (n != 1) return false;
                det.put("missed", after.pending());
                if (after.awaiting() > 0) det.put("unapproved", after.awaiting());
                open = after;
            }
            det.put("status", status);
            det.put("required", open.required());
            det.put("done", open.done());
            event(c.teamId(), d.toString(), OnCallRoutineCodes.EV_DAY_CLOSE, null, null, Actor.system(), at, det);
            return true;
        });
        return Boolean.TRUE.equals(closed) ? CloseResult.CLOSED : CloseResult.SKIPPED;
    }

    /**
     * Bu gün zorunlu olmayan esnek görevler (2026-12-24, N-A): koşulu tutmayan / okunamayan günlük görev ve tarihi bu gün
     * olmayan tek seferlik görev. Kapanış bunların bekleyen satırını MISSED yapmaz (kaçırılmış sayılmaz).
     */
    static Set<String> notDueTaskIds(Template tpl, LocalDate d, OnCallRoutinePlan.Facts facts) {
        Set<String> out = new LinkedHashSet<>();
        if (tpl == null) return out;
        for (OnCallRoutineTemplate.Section sec : tpl.sections()) {
            for (OnCallRoutineTemplate.Task k : sec.tasks()) {
                if (OnCallRoutineCodes.FREQ_ONCE.equals(k.frequency())) {
                    if (!d.equals(k.onceDay())) out.add(k.id());
                } else if (k.condition() != null && OnCallRoutineCodes.KIND_DAY.equals(OnCallRoutineCodes.kindOf(k.frequency()))
                        && !OnCallRoutineCodes.COND_YES.equals(OnCallRoutinePlan.conditionState(facts, k.condition(), d))) {
                    out.add(k.id());
                }
            }
        }
        return out;
    }

    /**
     * Koşullu görevlerin satırdaki zorunluluk bayrağını kapanıştaki karara eşitler (gün satırı kilitliyken): koşul tuttuysa
     * görevin kendi zorunluluğu, tutmadıysa / okunamadıysa zorunlu değil. Koşul okunamadığı sırada işaretlenen satır
     * (zorunsuz yazılmıştı) koşul sonradan TUTTU diye kesinleşirse zorunlu sayılır — donmuş sayfa ve istatistik aynı kalır.
     */
    void settleConditionalRequired(TeamCtx c, Template tpl, LocalDate d, OnCallRoutinePlan.Facts facts) {
        if (tpl == null) return;
        for (OnCallRoutineTemplate.Section sec : tpl.sections()) {
            for (OnCallRoutineTemplate.Task k : sec.tasks()) {
                if (k.condition() == null || !OnCallRoutineCodes.KIND_DAY.equals(OnCallRoutineCodes.kindOf(k.frequency()))) continue;
                boolean req = k.active() && k.required()
                        && OnCallRoutineCodes.COND_YES.equals(OnCallRoutinePlan.conditionState(facts, k.condition(), d));
                store.setItemRequired(c.teamId(), OnCallRoutineCodes.KIND_DAY, d.toString(), k.id(), req);
            }
        }
    }

    /** Sayfanın zorunlu GÜNLÜK kümesi R(D) — kaldırılmış / pasif görevler hariç. */
    static List<Item> requiredDay(Sheet sheet) {
        List<Item> out = new ArrayList<>();
        for (Item i : sheet.items()) {
            if (i.removed() || !i.required() || !OnCallRoutineCodes.KIND_DAY.equals(i.periodKind())) continue;
            out.add(i);
        }
        return out;
    }

    /** R(D) sayıları: DONE, SKIPPED, kalanı (PENDING / MISSED / satırsız) bekleyen. */
    static DayCounts dayCounts(Sheet sheet) {
        int req = 0, done = 0, skipped = 0, pending = 0, awaiting = 0;
        for (Item i : requiredDay(sheet)) {
            req++;
            String st = i.state();
            if (i.awaitingApproval()) awaiting++;
            else if (OnCallRoutineCodes.DONE.equals(st)) done++;
            else if (OnCallRoutineCodes.SKIPPED.equals(st)) skipped++;
            else pending++;
        }
        return new DayCounts(req, done, skipped, pending, awaiting);
    }

    /** {@code done} onaylı (ya da dört göz kuralı olmayan) yapılanlar; {@code awaiting} yapıldı ama onay bekleyen. */
    record DayCounts(int required, int done, int skipped, int pending, int awaiting) {
        DayCounts(int required, int done, int skipped, int pending) {
            this(required, done, skipped, pending, 0);
        }
    }

    /**
     * Hafta / ay kapanışı: dönem sonundaki şablonla planlı görevleri MISSED maddeleştirir, kalan PENDING'leri MISSED yapar.
     * Hedef günü rutinin etkinleştiği günden ({@code enabled_since}) önce kalan ya da duraklatılmış güne düşen görev
     * OLUŞTURULMAZ (ilk dönemde sahte "kaçırıldı" olmasın). Kalıcı işaret ({@code week_closed_through} /
     * {@code month_closed_through}): bu dönem ya da daha yenisi kapatıldıysa hiçbir şey yazılmaz — yeniden başlatma / başka pod
     * kapanıştan sonra PENDING'e çekilen görevi yeniden MISSED yapmaz. Çağıran dönemleri en eskiden yeniye işler.
     */
    public int closePeriod(TeamCtx c, String kind, String key, LocalDate lastDay) {
        return closePeriod(c, kind, key, lastDay, List.of());
    }

    /** {@link #closePeriod} — {@code owed}: takımın dönem kapanışı borç aralıkları ({@link #periodActive}). */
    public int closePeriod(TeamCtx c, String kind, String key, LocalDate lastDay, List<OnCallRoutineDeletion.Range> owed) {
        String endStamp = OnCallRoutineStore.ts(OnCallRoutineCalendar.at(lastDay, LocalTime.of(23, 59, 59)));
        OnCallRoutineStore.VersionRow v = store.templateAt(c.teamId(), endStamp);
        if (v == null) return 0;
        Template tpl = OnCallRoutineTemplate.readStored(v.templateJson()).template();
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        Integer n = tx.execute(st -> {
            String through = store.periodClosedThrough(c.teamId(), kind);
            if (through != null && key.compareTo(through) <= 0) return 0;   // bu dönem kapatılmış
            List<Item> planned = OnCallRoutinePlan.periodItems(tpl, c.settings(), c.holidays(), kind, key);
            List<Item> sorted = new ArrayList<>(planned);
            sorted.sort(Comparator.comparing(Item::key));
            int inserted = 0;
            for (Item i : sorted) {
                if (!periodItemDue(i, c, owed)) continue;
                inserted += store.insertItemIfAbsent(c.teamId(), i, OnCallRoutineCodes.MISSED, OnCallRoutineCodes.SRC_CLOSE,
                        v.version(), now);
            }
            // Hedef günü rutinin silinmiş olduğu güne düşen bekleyen görev MISSED yapılmaz (2026-12-02)
            int missed = store.missPending(c.teamId(), kind, key, at, deletedDaysOf(c, kind, key, lastDay));
            store.markPeriodClosed(c.teamId(), kind, key);
            return inserted + missed;
        });
        return n == null ? 0 : n;
    }

    /**
     * "Gün sonunda etkin" kuralı (inceleme 2026-12-11 #5): hedef gününün sonunda rutin etkindi ({@link #periodActive}) ve gün silinmiş dönemde değil. Duraklatılıp yeniden etkinleştirilen rutinde
     * duraklatmadan ÖNCEKİ hedef günler (borç aralığı) sayılır, duraklatılmış günler sayılmaz.
     */
    static boolean periodItemDue(Item i, TeamCtx c, List<OnCallRoutineDeletion.Range> owed) {
        LocalDate due = i.dueDay();
        if (due == null) return true;
        if (c.inDeletedSpan(due)) return false;
        return periodActive(c, due, owed);
    }

    /**
     * Rutin {@code d} gününün SONUNDA etkin miydi — dönem kapanışı kuralı (inceleme 2026-12-11 #5; gün kapanışının "gün sonunda
     * etkinse kapanır" kuralıyla aynı). Etkin rutin: {@code d >= enabled_since}. Etkin olmayan (duraklatılmış / silinmiş)
     * rutin: {@code enabled_since <= d <} duraklatma / silinme günü. Ayrıca dönem borç aralıklarından birindeki gün (duraklatma
     * / silinme anında kaydedilir; yeniden etkinleştirmede {@code enabled_since} bugüne geçtiği için önceki etkin dönem
     * buradan bilinir). Silinmiş GÜNLER bu kuralda sayılmaz; onları {@link #periodItemDue} ve kapanışın silinmiş gün listesi
     * dışlar (geri getirilen rutinin eski davranışı).
     */
    static boolean periodActive(TeamCtx c, LocalDate d, List<OnCallRoutineDeletion.Range> owed) {
        if (c == null || c.row() == null || d == null) return false;
        String s = c.row().enabledSince();
        if (s == null) return false;
        if (owed != null) {
            for (OnCallRoutineDeletion.Range r : owed) {
                if (!d.isBefore(r.from()) && !d.isAfter(r.to())) return true;
            }
        }
        String k = d.toString();
        if (k.compareTo(s) < 0) return false;
        if (c.row().enabled() && !c.row().deleted()) return true;
        String end = null;
        String p = c.row().pausedSince();
        if (p != null && p.compareTo(s) >= 0) end = p;
        LocalDate del = c.row().deletedDay();
        if (del != null && (end == null || del.toString().compareTo(end) < 0)) end = del.toString();
        return end != null && k.compareTo(end) < 0;
    }

    /** Dönem borcu aralığının geriye bakış sınırı (gün): ay kapanışı en çok 2 ay geriye bakar. */
    static final int PERIOD_OWED_LOOKBACK_DAYS = 75;

    /**
     * Rutin etkinlikten çıkarken (duraklatma / silme) dönem kapanışı borcunu kaydeder (inceleme 2026-12-11 #5): [enabled_since
     * (en çok {@link #PERIOD_OWED_LOOKBACK_DAYS} gün geriye), {@code lastActive}] — son günü bu aralıkta biten hafta / ay,
     * rutin sonra yeniden etkinleştirilse bile kapanır. Çağıran takım satırını kilitlemiştir.
     */
    void recordOwedPeriods(Long teamId, TeamRow row, LocalDate lastActive, LocalDate today) {
        if (row == null || !row.enabled() || row.deleted() || lastActive == null) return;
        LocalDate since = OnCallRoutineJob.day(row.enabledSince());
        if (since == null) return;
        LocalDate from = since;
        LocalDate floor = today.minusDays(PERIOD_OWED_LOOKBACK_DAYS);
        if (from.isBefore(floor)) from = floor;
        if (lastActive.isBefore(from)) return;
        OnCallRoutineStore.PeriodCloseOwed st = store.periodCloseOwed(teamId);
        List<OnCallRoutineDeletion.Range> ranges = new ArrayList<>(st.ranges());
        ranges.add(new OnCallRoutineDeletion.Range(from, lastActive));
        store.setPeriodCloseOwed(teamId, st.json(), OnCallRoutineStore.owedJson(ranges));
    }

    /** Dönemin rutinin silinmiş olduğu günleri ({@code yyyy-MM-dd}; en çok 31). Silinme hiç olmadıysa boş. */
    static List<String> deletedDaysOf(TeamCtx c, String kind, String key, LocalDate lastDay) {
        if (c.row() == null || (!c.deleted() && c.row().deletedRanges().isEmpty())) return List.of();
        LocalDate first;
        try {
            first = OnCallRoutineCodes.KIND_MONTH.equals(kind) ? java.time.YearMonth.parse(key).atDay(1) : LocalDate.parse(key);
        } catch (RuntimeException e) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (LocalDate d = first; !d.isAfter(lastDay) && out.size() < 31; d = d.plusDays(1)) {
            if (c.inDeletedSpan(d)) out.add(d.toString());
        }
        return out;
    }

    /** Devir özetini saklar (bir kez) — dönemin günleri önce kapanmış olmalı (çağıran sağlar). */
    public boolean storeHandover(TeamCtx c, Period prev) {
        Instant now = now();
        String key = prev.key().toString();
        // Önce oku: iş 24 saat boyunca her turda buraya gelir — özet saklandıysa yazma denemesi yok
        HandoverRow h = store.handover(c.teamId(), key);
        if (h != null && h.summaryJson() != null) return false;
        if (h == null) {
            store.ensureHandover(c.teamId(), key, OnCallRoutineStore.ts(prev.start()), OnCallRoutineStore.ts(prev.end()), now);
        }
        HandoverSummary s = handoverSummary(c, prev);
        return store.storeHandoverSummary(c.teamId(), key, OnCallRoutineWire.json(s.toMap()), OnCallRoutineStore.ts(now)) == 1;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yaşam döngüsü
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Takım silinince (AdminController.deleteTeam) — kendi denemesinde; hata WARN (yetim kuralı temizler). */
    public void deleteForTeam(Long teamId) {
        if (teamId == null) return;
        ownTransaction(() -> store.deleteForTeam(teamId),
                "Nöbet rutini satırları takımla silinemedi (takım " + teamId + ") — yetim saklama kuralı temizler");
    }

    /** Kullanıcı silinince devralma satırları (ad anlık görüntüleri kalır). */
    public void deleteUser(Long userId) {
        if (userId == null) return;
        ownTransaction(() -> {
            store.deleteAssignmentsOfUser(userId);
            // "Kişiye bildir" (2026-12-02): silinen kişi sorun sorumlusu olarak kalmaz
            store.clearAssigneeOfUser(userId);
        }, "Nöbet rutini devralmaları / sorun sorumlulukları kullanıcıyla temizlenemedi (kullanıcı " + userId + ")");
    }

    /**
     * Temizliği ÇAĞIRANIN işleminden bağımsız koşar: etkin bir işlem varsa onaylandıktan SONRA (geri alınan silmede hiçbir
     * şey silinmez) kendi işleminde ({@code REQUIRES_NEW} — afterCommit içinde REQUIRED eski, bitmiş işleme katılırdı),
     * yoksa hemen kendi işleminde. Hata yalnız WARN'dır: PostgreSQL'de başarısız bir ifade çağıranın işlemini zehirleyip
     * (25P02) takım / kullanıcı silmesini geri aldırmasın; kalan satırları yetim saklama kuralı temizler.
     */
    private void ownTransaction(Runnable work, String failure) {
        Runnable run = () -> {
            try {
                TransactionTemplate own = new TransactionTemplate(Objects.requireNonNull(tx.getTransactionManager()));
                own.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                own.executeWithoutResult(st -> work.run());
            } catch (RuntimeException e) {
                log.warn("{}: {}", failure, e.getClass().getSimpleName());
            }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                && org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            run.run();
                        }
                    });
        } else {
            run.run();
        }
    }

    public Map<String, Object> impact(Long teamId) {
        return store.impact(teamId);
    }

    public OnCallRoutineStore store() {
        return store;
    }

    /** Yönetici genel bakışı: takım × son 30 gün durum sayıları (tek gruplu sorgu). */
    public Map<Long, Map<String, Integer>> last30(LocalDate today) {
        Map<Long, Map<String, Integer>> out = new HashMap<>();
        for (Object[] r : store.dayStatusCounts(today.minusDays(30).toString(), today.minusDays(1).toString())) {
            Long team = (Long) r[0];
            out.computeIfAbsent(team, k -> new HashMap<>()).merge((String) r[1], (Integer) r[2], Integer::sum);
        }
        return out;
    }

    /** Görünen ad: görünen ad → ad soyad → kullanıcı adı. */
    static String displayNameOf(String username, String display, String first, String last) {
        if (display != null && !display.isBlank()) return display;
        String full = ((first == null ? "" : first) + " " + (last == null ? "" : last)).trim();
        return full.isEmpty() ? username : full;
    }
}
