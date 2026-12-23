package com.sitemonitor.service.oncall;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.OnCallOverride;
import com.sitemonitor.model.OnCallSchedule;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.OnCallOverrideRepository;
import com.sitemonitor.repository.OnCallScheduleRepository;
import com.sitemonitor.repository.OnCallWeeklyNoticeRepository;
import com.sitemonitor.model.OnCallWeeklyNotice;
import com.sitemonitor.service.cache.CacheBus;
import com.sitemonitor.service.cache.CacheBusNames;
import com.sitemonitor.util.Msg;
import com.sitemonitor.util.TtlMemo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Takım nöbet çizelgesi (2026-10-11, kullanıcı kararı: "takım seçerse nöbetçiye de"). Çizelge / üye / yer değiştirme
 * kaydı, o anki nöbetçi ({@link OnCallRotation}) ve bildirim yolu için "bu takımın şu anki nöbetçisi" sorgusu.
 *
 * <p><b>Bildirim yolu ucuz:</b> {@link #notifyTargets(Collection)} yalnız {@code notifyOncall} açık çizelgeleri ve geçerli
 * yer değiştirmeleri okur (2 sorgu + kişiler), sonuç takım kümesi başına {@link #CACHE_MS} bellekte — alarm başına
 * sorgu yok. Kayıt / yer değiştirme belleği temizler; öteki pod'lar önbellek veri yoluyla (2026-10-22, çok pod R2-A,
 * MP-30: {@link CacheBus}, ad {@link CacheBusNames#ONCALL}) en geç bir yoklama aralığında (~2 sn) görür — eskiden
 * {@link #CACHE_MS} boyunca tarama lideri ÖNCEKİ nöbetçiye alarm gönderiyordu.
 */
@Slf4j
@Service
public class OnCallService {

    static final long CACHE_MS = 30_000;
    public static final int MAX_MEMBERS = 50;
    static final int OVERRIDE_RETENTION_DAYS = 180;
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Pattern ANCHOR = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}");

    private final OnCallScheduleRepository schedules;
    private final OnCallOverrideRepository overrides;
    private final AppUserRepository users;
    private final TtlMemo<Map<Long, OnCallPerson>> memo = new TtlMemo<>(256);

    public OnCallService(OnCallScheduleRepository schedules, OnCallOverrideRepository overrides, AppUserRepository users) {
        this.schedules = schedules;
        this.overrides = overrides;
        this.users = users;
    }

    /** Pod'lar arası boşaltma (MP-30) — yoksa (birim testi, tek pod eski kurulum) yalnız bu pod'un belleği. */
    private volatile CacheBus cacheBus;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCacheBus(CacheBus bus) {
        this.cacheBus = bus;
        if (bus != null) bus.register(CacheBusNames.ONCALL, this::memoClearLocal);
    }

    /**
     * Haftalık nöbet bildirimi gönderim kayıtları (2026-11-15) — isteğe bağlı: elle kurulan testlerde yoksa pencere "son
     * sonuç" göstermez ve sıradaki gönderim haftanın gönderildiğini bilmeden hesaplanır; takım silme bu satırlara dokunmaz.
     */
    private volatile OnCallWeeklyNoticeRepository weeklyNotices;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWeeklyNotices(OnCallWeeklyNoticeRepository repo) {
        this.weeklyNotices = repo;
    }

    /** Kuyruktaki (421) haftalık bildirim e-postasının sonucu bu günlükten okunur (2026-11-17) — yoksa "kuyrukta" kalır. */
    private volatile com.sitemonitor.repository.NotificationLogRepository notificationLogs;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNotificationLogs(com.sitemonitor.repository.NotificationLogRepository repo) {
        this.notificationLogs = repo;
    }

    /**
     * Bellek kuşağı (çok pod R2-A inceleme): anahtara girer ve her boşaltmada artar — boşaltmadan ÖNCE başlamış bir hesap
     * eski nöbetçiyi eski kuşağın anahtarına yazar, kimse okumaz ({@code TechErrorAnalyticsService} deseni).
     */
    private final java.util.concurrent.atomic.AtomicLong memoGeneration = new java.util.concurrent.atomic.AtomicLong();

    /** Yalnız bu pod (öteki pod'un yayını da bunu çağırır; yeniden yayın yok). */
    void memoClearLocal() {
        memoGeneration.incrementAndGet();
        memo.clear();
        upcomingMemo.clear();
    }

    /** Çizelge / yer değiştirme değişti: bu pod'un belleği hemen, öteki pod'larınki veri yoluyla. */
    private void memoChanged() {
        memoClearLocal();
        CacheBus b = cacheBus;
        if (b != null) b.bump(CacheBusNames.ONCALL);
    }

    /** O anki nöbetçi (bildirim ve ekran). {@code until} = dilim bitişi (UTC ISO). */
    public record OnCallPerson(Long teamId, Long userId, String username, String displayName, String email, boolean active,
                               boolean override, String until) { }

    // ── Bildirim yolu ────────────────────────────────────────────────────────────────────────

    /**
     * {@code notifyOncall} açık takımların ŞU ANKİ nöbetçileri (etkin hesaplar). Takım kümesi başına 30 sn bellekli; hata
     * olursa boş harita (bildirim davranışı değişmez — nöbetçi eklenmez, WARN).
     */
    public Map<Long, OnCallPerson> notifyTargets(Collection<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) return Map.of();
        Set<Long> ids = new java.util.TreeSet<>();
        for (Long t : teamIds) if (t != null) ids.add(t);
        if (ids.isEmpty()) return Map.of();
        try {
            return memo.get(memoGeneration.get() + "|notify:" + ids, CACHE_MS, false, () -> computeTargets(ids, true, Instant.now()));
        } catch (Exception e) {
            log.warn("Nöbetçi okunamadı (bildirim nöbetçisiz sürer): {}", e.toString());
            return Map.of();
        }
    }

    /** Ekran: takımların şu anki nöbetçisi (bildirim seçeneğinden bağımsız; etkin çizelgeler). */
    public Map<Long, OnCallPerson> currentFor(Collection<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) return Map.of();
        Set<Long> ids = new java.util.TreeSet<>();
        for (Long t : teamIds) if (t != null) ids.add(t);
        if (ids.isEmpty()) return Map.of();
        return memo.get(memoGeneration.get() + "|current:" + ids, CACHE_MS, false, () -> computeTargets(ids, false, Instant.now()));
    }

    Map<Long, OnCallPerson> computeTargets(Set<Long> teamIds, boolean onlyNotify, Instant now) {
        Map<Long, OnCallSchedule> byTeam = new HashMap<>();
        for (OnCallSchedule s : schedules.findByTeamIdIn(teamIds)) {
            if (!Boolean.TRUE.equals(s.getEnabled())) continue;
            if (onlyNotify && !Boolean.TRUE.equals(s.getNotifyOncall())) continue;
            byTeam.put(s.getTeamId(), s);
        }
        if (byTeam.isEmpty()) return Map.of();
        Map<Long, List<OnCallRotation.Override>> ovr = new HashMap<>();
        for (OnCallOverride o : overrides.findByTeamIdInAndEndsAtGreaterThan(byTeam.keySet(), ISO.format(now))) {
            ovr.computeIfAbsent(o.getTeamId(), k -> new ArrayList<>()).add(toOverride(o));
        }
        Map<Long, OnCallRotation.Slot> slots = new LinkedHashMap<>();
        Set<Long> userIds = new LinkedHashSet<>();
        for (OnCallSchedule s : byTeam.values()) {
            OnCallRotation.Slot slot = OnCallRotation.current(config(s), ovr.getOrDefault(s.getTeamId(), List.of()), now);
            if (slot.userId() == null) continue;
            slots.put(s.getTeamId(), slot);
            userIds.add(slot.userId());
        }
        if (slots.isEmpty()) return Map.of();
        Map<Long, Person> byId = peopleById(userIds);
        Map<Long, OnCallPerson> out = new LinkedHashMap<>();
        for (Map.Entry<Long, OnCallRotation.Slot> e : slots.entrySet()) {
            Person u = byId.get(e.getValue().userId());
            if (u == null) continue;
            boolean active = !Boolean.FALSE.equals(u.active());
            if (onlyNotify && !active) continue;   // pasif hesaba bildirim gitmez (InactiveRecipientGuard ile aynı kural)
            out.put(e.getKey(), new OnCallPerson(e.getKey(), u.id(), u.username(), u.displayName(), u.email(), active,
                    e.getValue().override(), e.getValue().end() == null ? null : ISO.format(e.getValue().end())));
        }
        return out;
    }

    // ── Nöbet rutinleri (2026-11-26) ─────────────────────────────────────────────────────────────

    /**
     * Takımın SAKLI çizelgesinin rotasyon yapılandırması — etkin olsun olmasın (satır yoksa boş). Nöbet rutinleri devir
     * dönemini (haftalık rotasyon dilimi) ve "çizelge var mı / etkin mi" bilgisini bundan okur. Bellek YOK (tek PK okuması).
     */
    public java.util.Optional<OnCallRotation.Config> rotationConfig(Long teamId) {
        if (teamId == null) return java.util.Optional.empty();
        return schedules.findByTeamId(teamId).map(OnCallService::config);
    }

    /** {@link #rotationConfig} toplu (tek sorgu) — takım → yapılandırma; çizelgesi olmayan takım haritada yok. */
    public Map<Long, OnCallRotation.Config> rotationConfigs(Collection<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) return Map.of();
        Map<Long, OnCallRotation.Config> out = new HashMap<>();
        for (OnCallSchedule s : schedules.findByTeamIdIn(teamIds)) out.put(s.getTeamId(), config(s));
        return out;
    }

    /**
     * Her takım için verilen ANDAKİ nöbetçi (nöbet rutini "günün sorumlusu" — gün başlangıç saati). Kural
     * {@code computeTargets(…, onlyNotify=false, …)} ile aynı: yalnız ETKİN çizelgeler, yer değiştirme önce (en son eklenen),
     * yoksa rotasyon; pasif hesap {@code active:false} ile döner, silinmiş hesap haritada yer almaz. İki sorgu (çizelgeler +
     * en erken andan sonra biten yer değiştirmeler) + kişi satırları; bellek YOK.
     */
    public Map<Long, OnCallPerson> slotsAt(Map<Long, Instant> teamToInstant) {
        if (teamToInstant == null || teamToInstant.isEmpty()) return Map.of();
        Map<Long, Instant> wanted = new LinkedHashMap<>();
        for (Map.Entry<Long, Instant> e : teamToInstant.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) wanted.put(e.getKey(), e.getValue());
        }
        if (wanted.isEmpty()) return Map.of();
        Map<Long, OnCallSchedule> byTeam = new HashMap<>();
        for (OnCallSchedule s : schedules.findByTeamIdIn(wanted.keySet())) {
            if (Boolean.TRUE.equals(s.getEnabled())) byTeam.put(s.getTeamId(), s);
        }
        if (byTeam.isEmpty()) return Map.of();
        Instant earliest = null;
        for (Long t : byTeam.keySet()) {
            Instant at = wanted.get(t);
            if (earliest == null || at.isBefore(earliest)) earliest = at;
        }
        Map<Long, List<OnCallRotation.Override>> ovr = new HashMap<>();
        for (OnCallOverride o : overrides.findByTeamIdInAndEndsAtGreaterThan(byTeam.keySet(), ISO.format(earliest))) {
            ovr.computeIfAbsent(o.getTeamId(), k -> new ArrayList<>()).add(toOverride(o));
        }
        Map<Long, OnCallRotation.Slot> slots = new LinkedHashMap<>();
        Set<Long> userIds = new LinkedHashSet<>();
        for (OnCallSchedule s : byTeam.values()) {
            OnCallRotation.Slot slot = OnCallRotation.current(config(s), ovr.getOrDefault(s.getTeamId(), List.of()),
                    wanted.get(s.getTeamId()));
            if (slot.userId() == null) continue;
            slots.put(s.getTeamId(), slot);
            userIds.add(slot.userId());
        }
        if (slots.isEmpty()) return Map.of();
        Map<Long, Person> byId = peopleById(userIds);
        Map<Long, OnCallPerson> out = new LinkedHashMap<>();
        for (Map.Entry<Long, OnCallRotation.Slot> e : slots.entrySet()) {
            Person u = byId.get(e.getValue().userId());
            if (u == null) continue;
            out.put(e.getKey(), new OnCallPerson(e.getKey(), u.id(), u.username(), u.displayName(), u.email(),
                    !Boolean.FALSE.equals(u.active()), e.getValue().override(),
                    e.getValue().end() == null ? null : ISO.format(e.getValue().end())));
        }
        return out;
    }

    /**
     * Tek takımın birden çok anındaki nöbetçisi (nöbet rutini hafta görünümü, inceleme 2026-12-24): {@link #slotsAt} kuralı
     * (çizelge etkin, devirler, kişi) ama SABİT sorgu — çizelge, devirler ve kişiler birer kez okunur; gün başına üç sorgu
     * değil. Nöbetçisi olmayan an haritada yoktur.
     */
    public Map<Instant, OnCallPerson> slotsOfTeamAt(Long teamId, java.util.Collection<Instant> instants) {
        if (teamId == null || instants == null || instants.isEmpty()) return Map.of();
        List<Instant> at = new ArrayList<>();
        for (Instant i : instants) if (i != null) at.add(i);
        if (at.isEmpty()) return Map.of();
        OnCallSchedule sched = null;
        for (OnCallSchedule s : schedules.findByTeamIdIn(List.of(teamId))) {
            if (Boolean.TRUE.equals(s.getEnabled())) sched = s;
        }
        if (sched == null) return Map.of();
        Instant earliest = at.stream().min(Instant::compareTo).orElse(null);
        List<OnCallRotation.Override> ovr = new ArrayList<>();
        for (OnCallOverride o : overrides.findByTeamIdInAndEndsAtGreaterThan(List.of(teamId), ISO.format(earliest))) {
            ovr.add(toOverride(o));
        }
        OnCallRotation.Config cfg = config(sched);
        Map<Instant, OnCallRotation.Slot> slots = new LinkedHashMap<>();
        Set<Long> userIds = new LinkedHashSet<>();
        for (Instant i : at) {
            OnCallRotation.Slot slot = OnCallRotation.current(cfg, ovr, i);
            if (slot.userId() == null) continue;
            slots.put(i, slot);
            userIds.add(slot.userId());
        }
        if (slots.isEmpty()) return Map.of();
        Map<Long, Person> byId = peopleById(userIds);
        Map<Instant, OnCallPerson> out = new LinkedHashMap<>();
        for (Map.Entry<Instant, OnCallRotation.Slot> e : slots.entrySet()) {
            Person u = byId.get(e.getValue().userId());
            if (u == null) continue;
            out.put(e.getKey(), new OnCallPerson(teamId, u.id(), u.username(), u.displayName(), u.email(),
                    !Boolean.FALSE.equals(u.active()), e.getValue().override(),
                    e.getValue().end() == null ? null : ISO.format(e.getValue().end())));
        }
        return out;
    }

    // ── Görevlerim (2026-12-03, D1 günlük akış) ──────────────────────────────────────────────

    /** Bildirim kutusu "Görevlerim" yaklaşan nöbet penceresi bellek tavanı (takım kümesi başına). */
    private final TtlMemo<Map<Long, List<OnCallRotation.Slot>>> upcomingMemo = new TtlMemo<>(256);

    /**
     * Takımların {@code [now, now + window)} aralığındaki nöbet dilimleri — {@link OnCallRotation#timelineCounted} ile AYNI
     * kural (yer değiştirme önce, rotasyon devirleri), yalnız ETKİN çizelgeler; takım kümesi başına {@link #CACHE_MS} bellekli
     * (çizelge / yer değiştirme değişince kuşakla düşer). Kişiye göre süzme çağıranda (dilim kimliği). Pencere en çok 7 gün;
     * takım başına en çok {@link OnCallRotation#MAX_TIMELINE} dilim. Hata → boş harita (kutu düşmez).
     */
    public Map<Long, List<OnCallRotation.Slot>> upcomingSlots(Collection<Long> teamIds, Duration window) {
        if (teamIds == null || teamIds.isEmpty() || window == null || window.isNegative() || window.isZero()) return Map.of();
        Duration w = window.compareTo(Duration.ofDays(7)) > 0 ? Duration.ofDays(7) : window;
        Set<Long> ids = new java.util.TreeSet<>();
        for (Long t : teamIds) if (t != null) ids.add(t);
        if (ids.isEmpty()) return Map.of();
        try {
            return upcomingChecked(ids, w);
        } catch (Exception e) {
            log.debug("Yaklaşan nöbet dilimleri okunamadı: {}", e.toString());
            return Map.of();
        }
    }

    /**
     * {@link #upcomingSlots} ile aynı, ancak okuma hatasını YUTMAZ (2026-12-10, D1): "Görevlerim" okunamayan türü
     * "iş yok" diye göstermesin. Hata belleğe yazılmaz (TtlMemo yalnız başarıyı saklar).
     */
    public Map<Long, List<OnCallRotation.Slot>> upcomingSlotsChecked(Collection<Long> teamIds, Duration window) {
        if (teamIds == null || teamIds.isEmpty() || window == null || window.isNegative() || window.isZero()) return Map.of();
        Duration w = window.compareTo(Duration.ofDays(7)) > 0 ? Duration.ofDays(7) : window;
        Set<Long> ids = new java.util.TreeSet<>();
        for (Long t : teamIds) if (t != null) ids.add(t);
        if (ids.isEmpty()) return Map.of();
        return upcomingChecked(ids, w);
    }

    private Map<Long, List<OnCallRotation.Slot>> upcomingChecked(Set<Long> ids, Duration w) {
        return upcomingMemo.get(memoGeneration.get() + "|upcoming:" + w.toMinutes() + ":" + ids, CACHE_MS, false,
                () -> computeUpcoming(ids, Instant.now(), w));
    }

    Map<Long, List<OnCallRotation.Slot>> computeUpcoming(Set<Long> teamIds, Instant now, Duration window) {
        Map<Long, OnCallSchedule> byTeam = new HashMap<>();
        for (OnCallSchedule s : schedules.findByTeamIdIn(teamIds)) {
            if (Boolean.TRUE.equals(s.getEnabled())) byTeam.put(s.getTeamId(), s);
        }
        if (byTeam.isEmpty()) return Map.of();
        Map<Long, List<OnCallRotation.Override>> ovr = new HashMap<>();
        for (OnCallOverride o : overrides.findByTeamIdInAndEndsAtGreaterThan(byTeam.keySet(), ISO.format(now))) {
            ovr.computeIfAbsent(o.getTeamId(), k -> new ArrayList<>()).add(toOverride(o));
        }
        Map<Long, List<OnCallRotation.Slot>> out = new LinkedHashMap<>();
        Instant to = now.plus(window);
        for (OnCallSchedule s : byTeam.values()) {
            List<OnCallRotation.Slot> slots = OnCallRotation.timelineCounted(config(s), ovr.getOrDefault(s.getTeamId(), List.of()),
                    now, to, OnCallRotation.MAX_TIMELINE).slots();
            if (!slots.isEmpty()) out.put(s.getTeamId(), slots);
        }
        return out;
    }

    // ── Kişisel nöbet görünümü (İ3 §12, 2026-12-03) ─────────────────────────────────────────

    /** Kişisel görünümün en geniş aralığı (gün) ve zaman çizelgesinin hesap dilimi (haftalık bildirimle aynı hesap). */
    public static final int PERSONAL_MAX_DAYS = 90;
    static final Duration PERSONAL_CHUNK = Duration.ofDays(7);
    /** Kişinin çizelgesine girebileceği takım tavanı (sınırlı döngü). */
    static final int PERSONAL_MAX_TEAMS = 50;

    /**
     * Kişinin nöbet parçası. {@code start} parçanın GERÇEK başlangıcı (sürmekte olan nöbette pencere başından önce olabilir),
     * {@code inProgress} = pencere başında sürüyordu.
     */
    public record PersonalSlot(Long teamId, Instant start, Instant end, boolean override, boolean inProgress) { }

    public record PersonalTimeline(List<PersonalSlot> slots, boolean truncated) { }

    /**
     * Kişinin {@code [from, to)} aralığındaki KENDİ nöbet parçaları — haftalık nöbet bildirimiyle AYNI hesap
     * ({@link OnCallRotation#timelineCounted}, yer değiştirmeler dahil), 7 günlük dilimlerle (her dilim bildirimin tavanına
     * sığar) ve dilim sınırında aynı kişinin bitişik parçaları birleştirilerek. Takımlar: ETKİN çizelgesinde üye olduğu ya da
     * bitmemiş bir yer değiştirmesi olan takımlar (en çok {@value #PERSONAL_MAX_TEAMS}). Bir dilim tavanı aşarsa
     * {@code truncated}. Sorgu sayısı sabit: etkin çizelgeler + kişinin yer değiştirmeleri + o takımların yer değiştirmeleri.
     */
    public PersonalTimeline personalSlots(Long userId, Instant from, Instant to) {
        if (userId == null || from == null || to == null || !to.isAfter(from)) return new PersonalTimeline(List.of(), false);
        return personalSlots(personalContext(from), userId, from, to);
    }

    /**
     * Bir tur için ETKİN çizelgeler + yer değiştirmeler, TEK okumayla (İ3 bağımsız inceleme #4, 2026-12-03): nöbet başlangıç
     * hatırlatması kişi başına {@link #personalSlots} çağırıp her kişide aynı iki tabloyu yeniden okuyordu (N+1). Yer
     * değiştirmeler {@code from − } {@link #EDGE_WALK_CHUNKS} × 7 günden sonra bitenler — gerçek başlangıç yürüyüşü
     * (aşağıda) pencereden önce biten bir yer değiştirmeyi de görmeli. İki sorgu; bellek tutulmaz.
     */
    public record PersonalContext(Map<Long, OnCallSchedule> byTeam, Map<Long, List<OnCallOverride>> overridesByTeam) {
        /** {@code at} anında takımdaki nöbetçi (yer değiştirme önce) — çizelge etkin değilse / yoksa null. */
        public Long userAt(Long teamId, Instant at) {
            OnCallSchedule s = teamId == null || at == null ? null : byTeam.get(teamId);
            if (s == null) return null;
            List<OnCallRotation.Override> ovs = new ArrayList<>();
            for (OnCallOverride o : overridesByTeam.getOrDefault(teamId, List.of())) ovs.add(toOverride(o));
            return OnCallRotation.current(config(s), ovs, at).userId();
        }
    }

    /** {@link PersonalContext} — etkin çizelgeler ve onların yer değiştirmeleri (iki sorgu). */
    public PersonalContext personalContext(Instant from) {
        Map<Long, OnCallSchedule> byTeam = new LinkedHashMap<>();
        for (OnCallSchedule s : schedules.findByEnabledTrue()) {
            if (s.getTeamId() != null) byTeam.put(s.getTeamId(), s);
        }
        Map<Long, List<OnCallOverride>> ovr = new HashMap<>();
        if (!byTeam.isEmpty() && from != null) {
            Instant since = from.minus(PERSONAL_CHUNK.multipliedBy(EDGE_WALK_CHUNKS));
            for (OnCallOverride o : overrides.findByTeamIdInAndEndsAtGreaterThan(byTeam.keySet(), ISO.format(since))) {
                if (o.getTeamId() != null) ovr.computeIfAbsent(o.getTeamId(), k -> new ArrayList<>()).add(o);
            }
        }
        return new PersonalContext(byTeam, ovr);
    }

    /**
     * Pencere ucunda kesilen parçanın gerçek başlangıcını / bitişini aramak için en çok bu kadar 7 günlük dilim geri / ileri
     * bakılır (İ3 bağımsız inceleme #9). Daha uzun süren tek parça (tek kişilik rotasyon) bu sınırda kesilir.
     */
    static final int EDGE_WALK_CHUNKS = 4;

    /** {@link #personalSlots(Long, Instant, Instant)} — hazır bağlamla (sorgu yok). */
    public PersonalTimeline personalSlots(PersonalContext ctx, Long userId, Instant from, Instant to) {
        if (ctx == null || userId == null || from == null || to == null || !to.isAfter(from)) {
            return new PersonalTimeline(List.of(), false);
        }
        Set<Long> teamIds = new LinkedHashSet<>();
        for (OnCallSchedule s : ctx.byTeam().values()) {
            if (config(s).members().contains(userId)) teamIds.add(s.getTeamId());
        }
        for (Map.Entry<Long, List<OnCallOverride>> e : ctx.overridesByTeam().entrySet()) {
            for (OnCallOverride o : e.getValue()) {
                if (userId.equals(o.getUserId()) && o.getEndsAt() != null && o.getEndsAt().compareTo(ISO.format(from)) > 0) {
                    teamIds.add(e.getKey());
                }
            }
        }
        if (teamIds.isEmpty()) return new PersonalTimeline(List.of(), false);
        boolean truncated = false;
        if (teamIds.size() > PERSONAL_MAX_TEAMS) {
            truncated = true;
            Set<Long> cut = new LinkedHashSet<>();
            for (Long t : teamIds) { if (cut.size() >= PERSONAL_MAX_TEAMS) break; cut.add(t); }
            teamIds = cut;
        }
        List<PersonalSlot> out = new ArrayList<>();
        for (Long teamId : teamIds) {
            OnCallRotation.Config cfg = config(ctx.byTeam().get(teamId));
            List<OnCallRotation.Override> ovs = new ArrayList<>();
            for (OnCallOverride o : ctx.overridesByTeam().getOrDefault(teamId, List.of())) ovs.add(toOverride(o));
            List<OnCallRotation.Slot> mine = new ArrayList<>();
            int chunks = 0;
            for (Instant a = from; a.isBefore(to) && chunks < 20; a = a.plus(PERSONAL_CHUNK), chunks++) {
                Instant b = a.plus(PERSONAL_CHUNK).isBefore(to) ? a.plus(PERSONAL_CHUNK) : to;
                OnCallRotation.Timeline tl = OnCallRotation.timelineCounted(cfg, ovs, a, b, OnCallRotation.MAX_TIMELINE);
                if (tl.omitted() > 0) truncated = true;
                for (OnCallRotation.Slot s : tl.slots()) {
                    if (!userId.equals(s.userId())) continue;
                    OnCallRotation.Slot last = mine.isEmpty() ? null : mine.get(mine.size() - 1);
                    if (last != null && last.end().equals(s.start()) && last.override() == s.override()) {
                        mine.set(mine.size() - 1, new OnCallRotation.Slot(userId, last.start(), s.end(), last.override(), last.overrideId()));
                    } else {
                        mine.add(s);
                    }
                }
            }
            for (OnCallRotation.Slot s : mine) {
                boolean running = !s.start().isAfter(from);
                // Pencere uçlarında kesilen parçanın GERÇEK sınırları (İ3 bağımsız inceleme #9): takvim dosyasının UID'si
                // gerçek başlangıçtan kurulur (pencere kayınca değişmez → yeniden içe aktarma çoğaltmaz), DTEND gerçek bitiş
                // olur. Kural zaman çizelgesinin birleştirme kuralı: aynı kişi + aynı yer değiştirme bayrağı.
                Instant start = running ? realStart(cfg, ovs, userId, s.override(), s.start()) : s.start();
                Instant end = s.end().equals(to) ? realEnd(cfg, ovs, userId, s.override(), s.end()) : s.end();
                out.add(new PersonalSlot(teamId, start, end, s.override(), running));
            }
        }
        out.sort(java.util.Comparator.comparing(PersonalSlot::start).thenComparing(PersonalSlot::teamId));
        return new PersonalTimeline(out, truncated);
    }

    /** Parçanın gerçek başlangıcı: aynı kişi + aynı bayrak sürdükçe 7 günlük dilimlerle geriye (en çok {@link #EDGE_WALK_CHUNKS}). */
    static Instant realStart(OnCallRotation.Config cfg, List<OnCallRotation.Override> ovs, Long userId, boolean override,
                             Instant clipped) {
        Instant start = clipped;
        for (int i = 0; i < EDGE_WALK_CHUNKS; i++) {
            Instant a = start.minus(PERSONAL_CHUNK);
            OnCallRotation.Timeline tl = OnCallRotation.timelineCounted(cfg, ovs, a, start, OnCallRotation.MAX_TIMELINE);
            if (tl.omitted() > 0 || tl.slots().isEmpty()) return start;   // son parça tavanda düştüyse bilinmez → kesik kalır
            OnCallRotation.Slot last = tl.slots().get(tl.slots().size() - 1);
            if (!userId.equals(last.userId()) || last.override() != override || !start.equals(last.end())) return start;
            start = last.start();
            if (start.isAfter(a)) return start;   // parça bu dilimin içinde başladı
        }
        return start;
    }

    /** Parçanın gerçek bitişi: aynı kişi + aynı bayrak sürdükçe 7 günlük dilimlerle ileriye (en çok {@link #EDGE_WALK_CHUNKS}). */
    static Instant realEnd(OnCallRotation.Config cfg, List<OnCallRotation.Override> ovs, Long userId, boolean override,
                           Instant clipped) {
        Instant end = clipped;
        for (int i = 0; i < EDGE_WALK_CHUNKS; i++) {
            Instant b = end.plus(PERSONAL_CHUNK);
            OnCallRotation.Timeline tl = OnCallRotation.timelineCounted(cfg, ovs, end, b, OnCallRotation.MAX_TIMELINE);
            if (tl.slots().isEmpty()) return end;
            OnCallRotation.Slot first = tl.slots().get(0);
            if (!userId.equals(first.userId()) || first.override() != override || !end.equals(first.start())) return end;
            end = first.end();
            if (end.isBefore(b)) return end;   // parça bu dilimin içinde bitti
        }
        return end;
    }

    // ── Ekran / yönetim ──────────────────────────────────────────────────────────────────────

    /** Çizelge görünümü: ayarlar, sıralı üyeler (ad), şu anki nöbetçi, yaklaşan dilimler, gelecekteki yer değiştirmeler. */
    public Map<String, Object> view(Long teamId, Instant now) {
        OnCallSchedule s = schedules.findByTeamId(teamId).orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("team_id", teamId);
        out.put("configured", s != null);
        OnCallRotation.Config cfg = s == null ? null : config(s);
        List<OnCallOverride> ovRows = overrides.findByTeamIdAndEndsAtGreaterThanOrderByStartsAtAscIdAsc(teamId, ISO.format(now));
        List<OnCallRotation.Override> ovs = ovRows.stream().map(OnCallService::toOverride).toList();
        Set<Long> ids = new LinkedHashSet<>();
        if (cfg != null) ids.addAll(cfg.members());
        for (OnCallOverride o : ovRows) ids.add(o.getUserId());
        Map<Long, Person> byId = peopleById(ids);

        out.put("enabled", s != null && Boolean.TRUE.equals(s.getEnabled()));
        out.put("rotation", s == null ? OnCallSchedule.WEEKLY : s.getRotation());
        out.put("anchor", s == null ? null : s.getAnchor());
        out.put("notify_oncall", s != null && Boolean.TRUE.equals(s.getNotifyOncall()));
        out.put("updated_at", s == null ? null : s.getUpdatedAt());
        out.put("updated_by", s == null ? null : s.getUpdatedBy());
        putWeeklyNotice(out, teamId, s, now);
        List<Map<String, Object>> members = new ArrayList<>();
        if (cfg != null) for (Long id : cfg.members()) members.add(person(id, byId.get(id)));
        out.put("members", members);
        OnCallRotation.Slot cur = OnCallRotation.current(cfg, ovs, now);
        out.put("current", cur.userId() == null ? null : slotJson(cur, byId.get(cur.userId())));
        List<Map<String, Object>> next = new ArrayList<>();
        for (OnCallRotation.Slot sl : OnCallRotation.upcoming(cfg, now, 8)) next.add(slotJson(sl, byId.get(sl.userId())));
        out.put("upcoming", next);
        List<Map<String, Object>> ovOut = new ArrayList<>();
        for (OnCallOverride o : ovRows) {
            Map<String, Object> m = new LinkedHashMap<>(person(o.getUserId(), byId.get(o.getUserId())));
            m.put("id", o.getId());
            m.put("starts_at", o.getStartsAt());
            m.put("ends_at", o.getEndsAt());
            m.put("note", o.getNote());
            m.put("created_by", o.getCreatedBy());
            ovOut.add(m);
        }
        out.put("overrides", ovOut);
        return out;
    }

    /**
     * Nöbetçi kişinin okunan alanları (2026-11-17 perf): {@code findAllById} her kişinin AD fotoğrafını ve takım koleksiyonunu
     * yüklüyordu ({@code /api/oncall/current} Kişisel Panom'da dakikada bir). Var olmayan (silinmiş) kişi haritada YOK.
     */
    record Person(Long id, String username, String displayName, String email, Boolean active) { }

    /** Kimlik → kişi (dar satır; fotoğraf okunmaz). Silinmiş hesap haritada yer almaz ({@code missing:true} kuralı aynı). */
    private Map<Long, Person> peopleById(java.util.Collection<Long> ids) {
        Map<Long, Person> byId = new HashMap<>();
        java.util.Set<Long> wanted = new LinkedHashSet<>();
        for (Long id : ids) if (id != null) wanted.add(id);
        if (wanted.isEmpty()) return byId;
        for (Object[] r : users.findOnCallPersonRows(wanted)) {
            if (r == null || r.length < 5 || !(r[0] instanceof Number id)) continue;
            byId.put(id.longValue(), new Person(id.longValue(), (String) r[1], (String) r[2], (String) r[3], (Boolean) r[4]));
        }
        return byId;
    }

    private static Map<String, Object> person(Long id, Person u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("user_id", id);
        m.put("name", u == null ? null : (u.displayName() == null || u.displayName().isBlank() ? u.username() : u.displayName()));
        m.put("username", u == null ? null : u.username());
        m.put("active", u != null && !Boolean.FALSE.equals(u.active()));
        m.put("has_email", u != null && u.email() != null && !u.email().isBlank());
        m.put("missing", u == null);
        return m;
    }

    private static Map<String, Object> slotJson(OnCallRotation.Slot sl, Person u) {
        Map<String, Object> m = new LinkedHashMap<>(person(sl.userId(), u));
        m.put("starts_at", sl.start() == null ? null : ISO.format(sl.start()));
        m.put("ends_at", sl.end() == null ? null : ISO.format(sl.end()));
        m.put("override", sl.override());
        return m;
    }

    /** Çizelgeyi kaydeder (doğrulamalı). {@code memberIds} sıralı, çözülmüş kullanıcı kimlikleri. */
    public OnCallSchedule save(Long teamId, boolean enabled, String rotation, String anchor, List<Long> memberIds,
                               boolean notifyOncall, String actor) {
        return saveImpl(teamId, enabled, rotation, anchor, memberIds, notifyOncall, null, actor);
    }

    /**
     * Çizelge + haftalık bildirim ayarı tek kayıtta (2026-11-15). {@code notice} null / boş = bildirim kolonlarına dokunulmaz.
     * Bildirim doğrulaması HER ŞEYDEN ÖNCE (hatalı istek hiçbir şey yazmaz). Tek işlem: çizelgenin tam kaydı bildirim
     * kolonlarını YAZMAZ (varlıkta {@code updatable = false}); bildirim değişikliği hedefli tek kolonlu UPDATE'lerle gider.
     */
    @org.springframework.transaction.annotation.Transactional
    public OnCallSchedule save(Long teamId, boolean enabled, String rotation, String anchor, List<Long> memberIds,
                               boolean notifyOncall, WeeklyNoticePatch notice, String actor) {
        return saveImpl(teamId, enabled, rotation, anchor, memberIds, notifyOncall, notice, actor);
    }

    private OnCallSchedule saveImpl(Long teamId, boolean enabled, String rotation, String anchor, List<Long> memberIds,
                                    boolean notifyOncall, WeeklyNoticePatch notice, String actor) {
        OnCallSchedule existing = schedules.findByTeamId(teamId).orElse(null);
        OnCallSchedule noticeBefore = existing == null ? null : copyNotice(existing);   // okunan bildirim değerleri
        OnCallSchedule draft = existing == null ? new OnCallSchedule() : copyNotice(existing);
        boolean noticeChanged = notice != null && !notice.isEmpty() && applyNotice(draft, notice, Instant.now());
        String rot = OnCallSchedule.DAILY.equalsIgnoreCase(rotation) ? OnCallSchedule.DAILY : OnCallSchedule.WEEKLY;
        if (rotation != null && !rotation.isBlank() && !OnCallSchedule.DAILY.equalsIgnoreCase(rotation)
                && !OnCallSchedule.WEEKLY.equalsIgnoreCase(rotation)) {
            throw field("rotation", "Rotasyon günlük ya da haftalık olmalı.", "Rotation must be daily or weekly.");
        }
        if (anchor == null || !ANCHOR.matcher(anchor.trim()).matches()) {
            throw field("anchor", "İlk devir anını tarih ve saatiyle girin (yyyy-AA-GG SS:dd).",
                    "Enter the first handover with its date and time (yyyy-MM-dd HH:mm).");
        }
        try {
            LocalDateTime.parse(anchor.trim());
        } catch (Exception e) {
            throw field("anchor", "İlk devir anı geçerli bir tarih değil.", "The first handover is not a valid date.");
        }
        List<Long> members = new ArrayList<>();
        if (memberIds != null) for (Long id : memberIds) if (id != null && !members.contains(id)) members.add(id);
        if (members.size() > MAX_MEMBERS) {
            throw field("members", "Bir çizelgede en çok " + MAX_MEMBERS + " kişi olabilir.", "A schedule can have at most " + MAX_MEMBERS + " people.");
        }
        // Silinmiş hesap listeden DÜŞER (2026-10-22, UIA-A5 / K11): kullanıcı silinince çizelgenin member_ids'inden çıkarılmıyordu;
        // görünüm onu "silinmiş" (missing:true) gösteriyor ama her kayıt "Listedeki bir kişi bulunamadı; sayfayı yenileyin" ile
        // reddediliyordu — sayfayı yenilemek hiçbir şeyi değiştirmiyordu, çizelge hiç kaydedilemiyordu. Var olmayan kişi zaten hiç
        // nöbetçi olamaz; kayıtta sessizce düşer, bir INFO satırı kalır (yalnız adet).
        if (!members.isEmpty()) {
            Set<Long> found = new java.util.HashSet<>();
            for (AppUser u : users.findAllById(members)) found.add(u.getId());
            int before = members.size();
            members.removeIf(id -> !found.contains(id));
            if (members.size() < before) {
                log.info("Nöbet çizelgesi (takım #{}): artık var olmayan {} hesap listeden çıkarıldı", teamId, before - members.size());
            }
        }
        if (enabled && members.isEmpty()) {
            throw field("members", "Çizelgeyi açmak için en az bir nöbetçi ekleyin.", "Add at least one person to turn the schedule on.");
        }
        OnCallSchedule s = existing != null ? existing : new OnCallSchedule();
        if (existing == null) s.setTeamId(teamId);
        if (noticeChanged) {
            s.setWeeklyNoticeEnabled(draft.getWeeklyNoticeEnabled());
            s.setWeeklyNoticeMail(draft.getWeeklyNoticeMail());
            s.setWeeklyNoticePush(draft.getWeeklyNoticePush());
            s.setWeeklyNoticeDay(draft.getWeeklyNoticeDay());
            s.setWeeklyNoticeTime(draft.getWeeklyNoticeTime());
            s.setWeeklyNoticeSince(draft.getWeeklyNoticeSince());
        }
        s.setEnabled(enabled);
        s.setRotation(rot);
        s.setAnchor(anchor.trim());
        s.setMemberIds(members.isEmpty() ? null : String.join(",", members.stream().map(String::valueOf).toList()));
        s.setNotifyOncall(notifyOncall);
        s.setUpdatedAt(ISO.format(Instant.now()));
        s.setUpdatedBy(actor);
        OnCallSchedule saved = schedules.save(s);
        // Var olan çizelgede bildirim kolonları tam kayıtla YAZILMAZ: yalnız isteğin taşıdığı ve değişen kolonlar hedefli
        if (noticeChanged && noticeBefore != null) writeNoticeColumns(teamId, notice, noticeBefore, draft);
        memoChanged();
        return saved;
    }

    /** Yer değiştirme ekler (kişi var olmalı; bitiş başlangıçtan sonra; en çok 90 gün). Eski satırları budar. */
    public OnCallOverride addOverride(Long teamId, Long userId, String startsAt, String endsAt, String note, String actor) {
        Instant start = parse(startsAt, "starts_at");
        Instant end = parse(endsAt, "ends_at");
        if (!end.isAfter(start)) throw field("ends_at", "Bitiş başlangıçtan sonra olmalı.", "The end must be after the start.");
        if (Duration.between(start, end).toDays() > 90) {
            throw field("ends_at", "Bir yer değiştirme en çok 90 gün sürebilir.", "An override can last at most 90 days.");
        }
        if (userId == null || users.findById(userId).isEmpty()) {
            throw field("user_id", "Nöbeti devralacak kişiyi seçin.", "Pick the person taking over the shift.");
        }
        // Çizelgesiz takımda yer değiştirme hiçbir yerde geçerli olmaz (bildirim, takım satırı, 7/24) — sessizce kaydedilmez.
        if (schedules.findByTeamId(teamId).isEmpty()) {
            throw field("user_id", "Yer değiştirme eklemeden önce takımın nöbet çizelgesini kaydedin.",
                    "Save the team's on-call schedule before adding an override.");
        }
        OnCallOverride o = new OnCallOverride();
        o.setTeamId(teamId);
        o.setUserId(userId);
        o.setStartsAt(ISO.format(start));
        o.setEndsAt(ISO.format(end));
        o.setNote(note == null ? null : (note.length() > 200 ? note.substring(0, 200) : note.trim()));
        o.setCreatedAt(ISO.format(Instant.now()));
        o.setCreatedBy(actor);
        OnCallOverride saved = overrides.save(o);
        try {
            overrides.deleteEndedBefore(ISO.format(Instant.now().minus(Duration.ofDays(OVERRIDE_RETENTION_DAYS))));
        } catch (Exception e) {
            log.debug("eski nöbet yer değiştirmeleri budanamadı: {}", e.toString());
        }
        memoChanged();
        return saved;
    }

    /** Takım silinince: çizelge ve yer değiştirmeler (hata takım silmeyi geri almaz). */
    public void deleteForTeam(Long teamId) {
        try {
            schedules.findByTeamId(teamId).ifPresent(schedules::delete);
            overrides.deleteByTeam(teamId);
            OnCallWeeklyNoticeRepository wn = weeklyNotices;
            if (wn != null) wn.deleteByTeam(teamId);      // haftalık bildirim gönderim kayıtları (2026-11-15)
        } catch (Exception e) {
            log.warn("Silinen takımın nöbet çizelgesi temizlenemedi (takım {}): {}", teamId, e.toString());
        }
        memoChanged();
    }

    public OnCallOverride findOverride(Long id) {
        return id == null ? null : overrides.findById(id).orElse(null);
    }

    public void deleteOverride(OnCallOverride o) {
        overrides.delete(o);
        memoChanged();
    }

    // ── Haftalık nöbet bildirimi (2026-11-15) ───────────────────────────────────────────────

    /**
     * Haftalık bildirim ayarı değişikliği — YALNIZ gönderilen alanlar (null = dokunma). Takım kendisi açar (varsayılan
     * kapalı); kanal e-posta (takımın alarm adresi) ve / veya push (takım üyeleri); gün 1–7 (Pazartesi = 1), saat "HH:mm".
     */
    public record WeeklyNoticePatch(Boolean enabled, Boolean mail, Boolean push, Integer day, String time) {
        public boolean isEmpty() {
            return enabled == null && mail == null && push == null && day == null && time == null;
        }
    }

    /** Yalnız bildirim ayarı kaydı sonucu: {@code changed} false = hiçbir şey yazılmadı (denetim de yok). */
    public record WeeklyNoticeSave(OnCallSchedule schedule, boolean changed) { }

    /**
     * Yalnız haftalık bildirim ayarını kaydeder (çizelgenin geri kalanına dokunmayan hedefli UPDATE). Çizelge kaydedilmemişse
     * 400 ({@code weekly_notice.enabled}). Değişiklik yoksa yazmaz.
     */
    @org.springframework.transaction.annotation.Transactional
    public WeeklyNoticeSave saveWeeklyNotice(Long teamId, WeeklyNoticePatch patch, String actor) {
        OnCallSchedule existing = schedules.findByTeamId(teamId).orElse(null);
        if (existing == null) {
            throw field("weekly_notice.enabled", "Haftalık bildirimi açmadan önce takımın nöbet çizelgesini kaydedin.",
                    "Save the team's on-call schedule before turning on the weekly notice.");
        }
        if (patch == null || patch.isEmpty()) return new WeeklyNoticeSave(existing, false);
        Instant now = Instant.now();
        OnCallSchedule draft = copyNotice(existing);
        if (!applyNotice(draft, patch, now)) return new WeeklyNoticeSave(existing, false);
        String stamp = ISO.format(now);
        if (schedules.touchUpdated(teamId, stamp, actor) == 0) throw new java.util.NoSuchElementException("schedule");
        writeNoticeColumns(teamId, patch, existing, draft);
        // YANIT için AYRIK kopya (inceleme 2026-11-17): işlem içinde okunan {@code existing} YÖNETİLEN varlıktır ve
        // {@code @DynamicUpdate} yoktur — üzerinde bir alan (updatedAt / updatedBy) değişirse kesinleşmede Hibernate TÜM satırı
        // okunan (bayat) değerlerle geri yazar: bu arada kaydedilmiş bir çizelge değişikliği (üyeler, ilk devir, rotasyon,
        // açık / kapalı) sessizce geri alınırdı. Yalnız-bildirim yolu satıra yalnız hedefli UPDATE'lerle dokunur.
        OnCallSchedule out = detachedCopy(existing);
        out.setWeeklyNoticeEnabled(draft.getWeeklyNoticeEnabled());
        out.setWeeklyNoticeMail(draft.getWeeklyNoticeMail());
        out.setWeeklyNoticePush(draft.getWeeklyNoticePush());
        out.setWeeklyNoticeDay(draft.getWeeklyNoticeDay());
        out.setWeeklyNoticeTime(draft.getWeeklyNoticeTime());
        out.setWeeklyNoticeSince(draft.getWeeklyNoticeSince());
        out.setUpdatedAt(stamp);
        out.setUpdatedBy(actor);
        return new WeeklyNoticeSave(out, true);
    }

    /**
     * Bildirim kolonlarını YALNIZ isteğin taşıdığı ve okunan değerden farklı olanlar için, kolon başına hedefli UPDATE ile
     * yazar (inceleme 2026-11-15): iki yöneticinin eşzamanlı farklı alan değişikliği (biri gün, öteki saat) birbirini ezmez;
     * isteğin taşımadığı kolon (bayat okunmuş değer) geri yazılmaz. {@code since} yalnız zamanlama değiştiyse.
     */
    private void writeNoticeColumns(Long teamId, WeeklyNoticePatch p, OnCallSchedule before, OnCallSchedule after) {
        OnCallWeeklyNoticeSlots.Settings b = OnCallWeeklyNoticeSlots.Settings.of(before);
        OnCallWeeklyNoticeSlots.Settings a = OnCallWeeklyNoticeSlots.Settings.of(after);
        if (p.enabled() != null && a.enabled() != b.enabled()) schedules.setWeeklyNoticeEnabled(teamId, a.enabled());
        if (p.mail() != null && a.mail() != b.mail()) schedules.setWeeklyNoticeMail(teamId, a.mail());
        if (p.push() != null && a.push() != b.push()) schedules.setWeeklyNoticePush(teamId, a.push());
        if (p.day() != null && a.day() != b.day()) schedules.setWeeklyNoticeDay(teamId, a.day());
        if (p.time() != null && !a.time().equals(b.time())) schedules.setWeeklyNoticeTime(teamId, a.time());
        if (!java.util.Objects.equals(before.getWeeklyNoticeSince(), after.getWeeklyNoticeSince())) {
            schedules.setWeeklyNoticeSince(teamId, after.getWeeklyNoticeSince());
        }
    }

    /** Denetim farkı için ayarın etkin (varsayılanları uygulanmış) hâli; çizelge yoksa boş. */
    public Map<String, Object> weeklyNoticeSnapshot(Long teamId) {
        return noticeSnapshot(schedules.findByTeamId(teamId).orElse(null));
    }

    /** Satırın bildirim ayarı — denetim farkı anahtarları (camelCase). */
    public static Map<String, Object> noticeSnapshot(OnCallSchedule s) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (s == null) return m;
        OnCallWeeklyNoticeSlots.Settings st = OnCallWeeklyNoticeSlots.Settings.of(s);
        m.put("weeklyNoticeEnabled", st.enabled());
        m.put("weeklyNoticeMail", st.mail());
        m.put("weeklyNoticePush", st.push());
        m.put("weeklyNoticeDay", st.day());
        m.put("weeklyNoticeTime", st.time());
        return m;
    }

    /**
     * Değişikliği satıra uygular (doğrulamalı; hatada satır değişmez). Değişen yoksa false. "Açık + hiç kanal yok" reddedilir
     * — yalnız açma / kanal alanlarından biri gönderildiyse (değişmeyen değer yeniden doğrulanmaz). Açma ya da gün / saat
     * değişince {@code weeklyNoticeSince} = şimdi ("zamanı kaçırıldı" izi o andan önceki dilimi saymaz).
     */
    static boolean applyNotice(OnCallSchedule s, WeeklyNoticePatch p, Instant now) {
        if (p.day() != null && !OnCallWeeklyNoticeSlots.validDay(p.day())) {
            throw field("weekly_notice.day", "Gün Pazartesi (1) ile Pazar (7) arasında olmalı.", "The day must be Monday (1) to Sunday (7).");
        }
        String time = p.time() == null ? null : p.time().trim();
        if (time != null && !OnCallWeeklyNoticeSlots.validTime(time)) {
            throw field("weekly_notice.time", "Saati SS:dd biçiminde girin (ör. 08:30).", "Enter the time as HH:mm (e.g. 08:30).");
        }
        OnCallWeeklyNoticeSlots.Settings before = OnCallWeeklyNoticeSlots.Settings.of(s);
        boolean enabled = p.enabled() != null ? p.enabled() : before.enabled();
        boolean mail = p.mail() != null ? p.mail() : before.mail();
        boolean push = p.push() != null ? p.push() : before.push();
        int day = p.day() != null ? p.day() : before.day();
        String t = time != null ? time : before.time();
        boolean channelTouched = p.enabled() != null || p.mail() != null || p.push() != null;
        if (channelTouched && enabled && !mail && !push) {
            throw field("weekly_notice.mail", "Bildirim açıkken en az bir kanal (e-posta ya da push) seçin.",
                    "Pick at least one channel (e-mail or push) while the notice is on.");
        }
        boolean changed = enabled != before.enabled() || mail != before.mail() || push != before.push()
                || day != before.day() || !t.equals(before.time());
        if (!changed) return false;
        boolean timing = enabled && (!before.enabled() || day != before.day() || !t.equals(before.time()));
        s.setWeeklyNoticeEnabled(enabled);
        s.setWeeklyNoticeMail(mail);
        s.setWeeklyNoticePush(push);
        s.setWeeklyNoticeDay(day);
        s.setWeeklyNoticeTime(t);
        if (timing) s.setWeeklyNoticeSince(ISO.format(now));
        return true;
    }

    /** Yönetilmeyen tam kopya (yanıt / denetim farkı için) — kalıcılık bağlamına girmez, kesinleşmede yazılmaz. */
    static OnCallSchedule detachedCopy(OnCallSchedule s) {
        OnCallSchedule c = copyNotice(s);
        c.setId(s.getId());
        c.setTeamId(s.getTeamId());
        c.setEnabled(s.getEnabled());
        c.setRotation(s.getRotation());
        c.setAnchor(s.getAnchor());
        c.setMemberIds(s.getMemberIds());
        c.setNotifyOncall(s.getNotifyOncall());
        c.setUpdatedAt(s.getUpdatedAt());
        c.setUpdatedBy(s.getUpdatedBy());
        return c;
    }

    private static OnCallSchedule copyNotice(OnCallSchedule s) {
        OnCallSchedule c = new OnCallSchedule();
        c.setWeeklyNoticeEnabled(s.getWeeklyNoticeEnabled());
        c.setWeeklyNoticeMail(s.getWeeklyNoticeMail());
        c.setWeeklyNoticePush(s.getWeeklyNoticePush());
        c.setWeeklyNoticeDay(s.getWeeklyNoticeDay());
        c.setWeeklyNoticeTime(s.getWeeklyNoticeTime());
        c.setWeeklyNoticeSince(s.getWeeklyNoticeSince());
        return c;
    }

    /**
     * Görünüme ayar + sıradaki gönderim + son sonuç. Gönderim kayıtları okunamazsa {@code weekly_notice_next} /
     * {@code weekly_notice_last} null ve {@code weekly_notice_unreadable} true (bilinmeyen "gönderilmedi" değildir).
     */
    private void putWeeklyNotice(Map<String, Object> out, Long teamId, OnCallSchedule s, Instant now) {
        OnCallWeeklyNoticeSlots.Settings st = OnCallWeeklyNoticeSlots.Settings.of(s);
        Map<String, Object> wn = new LinkedHashMap<>();
        wn.put("enabled", st.enabled());
        wn.put("mail", st.mail());
        wn.put("push", st.push());
        wn.put("day", st.day());
        wn.put("time", st.time());
        out.put("weekly_notice", wn);
        OnCallWeeklyNoticeRepository repo = weeklyNotices;
        try {
            // Hafta "bitti" = satırı var ve yeniden denenmeyecek (yeniden denenecek FAILED / e-postası iletilemeyen PARTIAL
            // bitmiş sayılmaz — inceleme 2026-11-15). Aday haftaların (önceki … 2 hafta sonrası) satırları TEK sorguda okunur
            // (inceleme 2026-11-17: hafta başına bir sorgu — görünüm başına en çok 4); bildirim kapalıyken hiç okunmaz.
            // Kuyruktaki (421) e-postanın sonucu geldiyse satır önce uzlaştırılır (2026-11-17): "gönderildi (e-posta kuyrukta)"
            // sonsuza dek kalmaz; iletilemediyse "sıradaki gönderim" yeniden denemeyi gösterir
            OnCallWeeklyNotice last = repo == null ? null
                    : OnCallWeeklyNoticeService.settleQueuedMail(repo, notificationLogs,
                            repo.findTopByTeamIdOrderByWeekKeyDescIdDesc(teamId).orElse(null));
            java.util.function.Predicate<String> weekDone = null;
            if (repo != null && st.enabled()) {
                Map<String, OnCallWeeklyNotice> byWeek = new HashMap<>();
                for (OnCallWeeklyNotice r : repo.findByTeamIdAndWeekKeyIn(teamId, OnCallWeeklyNoticeSlots.nextWeekKeys(now))) {
                    if (r == null || r.getWeekKey() == null) continue;
                    OnCallWeeklyNotice row = last != null && last.getId() != null && last.getId().equals(r.getId()) ? last
                            : OnCallWeeklyNoticeService.settleQueuedMail(repo, notificationLogs, r);
                    byWeek.putIfAbsent(row.getWeekKey(), row);
                }
                weekDone = key -> {
                    OnCallWeeklyNotice r = byWeek.get(key);
                    return r != null && !OnCallWeeklyNoticeService.willRetry(r);
                };
            }
            Instant next = OnCallWeeklyNoticeSlots.next(st, now, weekDone);
            out.put("weekly_notice_next", next == null ? null : ISO.format(next));
            out.put("weekly_notice_last", last == null ? null : lastJson(last, now));
        } catch (RuntimeException e) {
            log.debug("Haftalık nöbet bildirimi kayıtları okunamadı (takım {}): {}", teamId, e.toString());
            out.put("weekly_notice_next", null);
            out.put("weekly_notice_last", null);
            out.put("weekly_notice_unreadable", true);
        }
    }

    /**
     * Son satır: hafta, durum, neden, an, posta / push sınıfı (ham metin yok), deneme sayısı, {@code retry} (pencere içinde
     * yeniden denenecek mi — yoksa sonuç kesin) ve {@code stale} (bayat SENDING: sonuç bilinmiyor).
     */
    private static Map<String, Object> lastJson(OnCallWeeklyNotice n, Instant now) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("week", n.getWeekKey());
        m.put("status", n.getStatus());
        m.put("reason", n.getReason());
        m.put("at", n.getFinishedAt() != null ? n.getFinishedAt() : n.getClaimedAt());
        m.put("slot_at", n.getSlotAt());
        m.put("mail", mailOutcome(n.getMailStatus()));
        m.put("push", n.getPushStatus());
        m.put("push_count", n.getPushCount());
        m.put("attempts", n.getAttempts());
        m.put("max_attempts", OnCallWeeklyNoticeService.MAX_ATTEMPTS);
        Instant slot = OnCallWeeklyNoticeSlots.parseIso(n.getSlotAt());
        boolean retry = OnCallWeeklyNoticeService.willRetry(n) && slot != null
                && now.isBefore(OnCallWeeklyNoticeSlots.catchUpEnd(slot));
        m.put("retry", retry);
        Instant claimed = OnCallWeeklyNoticeSlots.parseIso(n.getClaimedAt());
        m.put("stale", OnCallWeeklyNotice.SENDING.equals(n.getStatus()) && claimed != null
                && claimed.isBefore(now.minus(OnCallWeeklyNoticeService.STALE_SENDING)));
        return m;
    }

    /**
     * Posta durumu → sınıf (ham SMTP metni istemciye gitmez): delivered | queued (posta sunucusu yeniden deneyecek) |
     * skipped | failed | off | null.
     */
    static String mailOutcome(String mailStatus) {
        if (mailStatus == null || mailStatus.isBlank()) return null;
        if (mailStatus.startsWith(OnCallWeeklyNoticeService.MAIL_OFF)) return "off";
        if (mailStatus.startsWith("SENT")) return "delivered";
        if (mailStatus.startsWith("QUEUED")) return "queued";
        if (mailStatus.startsWith("SKIPPED")) return "skipped";
        return "failed";
    }

    // ── yardımcılar ──────────────────────────────────────────────────────────────────────────

    static OnCallRotation.Config config(OnCallSchedule s) {

        List<Long> members = new ArrayList<>();
        if (s.getMemberIds() != null) for (String p : s.getMemberIds().split(",")) {
            String v = p.trim();
            if (v.isEmpty()) continue;
            try { members.add(Long.parseLong(v)); } catch (NumberFormatException ignored) { /* bozuk satır atlanır */ }
            if (members.size() >= MAX_MEMBERS) break;
        }
        LocalDateTime anchor = null;
        try { anchor = s.getAnchor() == null ? null : LocalDateTime.parse(s.getAnchor()); } catch (Exception ignored) { /* null */ }
        return new OnCallRotation.Config(Boolean.TRUE.equals(s.getEnabled()), OnCallSchedule.DAILY.equals(s.getRotation()) ? 1 : 7,
                anchor, members);
    }

    static OnCallRotation.Override toOverride(OnCallOverride o) {
        return new OnCallRotation.Override(o.getId() == null ? 0 : o.getId(), o.getUserId(),
                parseIso(o.getStartsAt()), parseIso(o.getEndsAt()));
    }

    private static Instant parseIso(String s) {
        try {
            return LocalDateTime.parse(s.length() > 19 ? s.substring(0, 19) : s).toInstant(ZoneOffset.UTC);
        } catch (Exception e) {
            return Instant.EPOCH;
        }
    }

    /** İstemci zamanı: UTC ISO ("…Z" ya da eksiz). */
    private static Instant parse(String v, String fieldName) {
        if (v == null || v.isBlank() || v.length() > 40) throw field(fieldName, "Tarih ve saati girin.", "Enter the date and time.");
        try {
            String t = v.trim();
            return t.endsWith("Z") ? Instant.parse(t) : LocalDateTime.parse(t.length() > 19 ? t.substring(0, 19) : t).toInstant(ZoneOffset.UTC);
        } catch (Exception e) {
            throw field(fieldName, "Tarih ve saat geçerli değil.", "The date and time are not valid.");
        }
    }

    private static RuntimeException field(String name, String tr, String en) {
        return new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(name, Msg.t(tr, en));
    }
}
