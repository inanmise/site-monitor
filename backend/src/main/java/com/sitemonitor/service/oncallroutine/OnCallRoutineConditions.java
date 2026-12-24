package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.service.AlertOwnership;
import com.sitemonitor.service.MaintenanceService;
import com.sitemonitor.service.dbquery.HolidayCalendarService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Nöbet rutininin koşullu günlük görevlerinin girdisi (2026-12-24, N-A). Koşullar YALNIZ geçmiş günlere bakar (yalnız
 * "bakım günleri" o günün kendisine): {@code AFTER_HOLIDAY} — bir ya da daha çok resmî tatilden sonraki ilk iş günü
 * ({@link HolidayCalendarService}; düz hafta sonu sayılmaz); {@code AFTER_CRITICAL_ALERT} — takımın (damga ya da alan adının
 * envanter SY / UG'si, {@link AlertOwnership}) ÖNCEKİ takvim gününde açılmış, şu anki seviyesi KRİTİK alarmı;
 * {@code AFTER_MAINTENANCE} — takımın (ya da sahipsiz "tüm izlemeler") bakım penceresinin önceki iş gününün başından bu günün
 * başına dek BAŞLAMIŞ ya da bu günün başında hâlâ süren bir oluşumu (gece 22:00 – 02:00 bakımı ertesi iş gününe bir kez sayılır);
 * {@code MAINTENANCE_DAY} — bir bakım oluşumu o İstanbul gününe değiyor.
 *
 * <p>Okunamayan girdi = BİLİNMİYOR ({@code U}): görev gösterilir ama zorunlu değil, kaçırılmış sayılmaz. Her bağlam için tek
 * {@link LazyFacts}: kaynaklar yalnız sorulunca okunur (alarm: 32 günlük bloklar, en çok {@link #MAX_ALERT_BLOCKS} sorgu;
 * bakım: 32 günlük bloklar, blok başına aralığa değebilecek pencereler en yeni önce {@link #WINDOWS_MAX} + 1 tavanla, en çok
 * {@link #MAX_MAINT_BLOCKS} sorgu — tavan aşılırsa ya da oluşum tavanı dolarsa sonuç {@code U}, asla kesin "hayır"),
 * sonuçlar bağlam ömrünce bellekte tutulur.
 *
 * <p>İnceleme 2026-12-24: (1) kaynak okuması ASLA bir veritabanı işleminin içinde yapılmaz — işlem içinde bellekte olmayan
 * karar sorulursa {@code U} döner ve belleğe yazılmaz (yazma yolları kararları işlemden ÖNCE ısıtır, bkz.
 * {@code OnCallRoutineService.prewarmConditions}); (3) kaynağa dayanan kesin kararlar (Y / N) süreç içinde takım × koşul × gün
 * anahtarıyla {@link #CACHE_TTL_MS} ms paylaşılır ({@code /me} yoklaması ve takvim her istekte kaynağa gitmesin). Hata ve
 * {@code U} önbelleğe girmez. Sonuç: bir gün satırına yazılan karar ({@code conditions_json}) en çok 60 sn eski bir kaynağa
 * dayanabilir (yeni eklenen bakım / alarm, iş günü ayarı ya da tatil takvimi değişikliği en geç 60 sn sonra görünür).
 */
@Component
public class OnCallRoutineConditions {

    private static final Logger log = LoggerFactory.getLogger(OnCallRoutineConditions.class);

    /** Alarm / bakım okuma bloğu (gün). */
    static final int BLOCK_DAYS = 32;
    /** Bir bağlamın en çok alarm sorgusu; ötesi bilinmiyor. */
    static final int MAX_ALERT_BLOCKS = 6;
    /** Blok başına alarm tavanı (kesilirse en eski görülen günden önceki günler bilinmiyor). */
    static final int ALERT_ROWS_MAX = 500;
    /** Blok başına pencere tavanı (takım + sahipsiz "tüm izlemeler"); aşılırsa o blok bilinmiyor. */
    static final int WINDOWS_MAX = 200;
    /** Bir aralıkta en çok oluşum; aşılırsa bilinmiyor. */
    static final int OCCURRENCES_MAX = 200;
    /** Bir bağlamın en çok bakım penceresi sorgusu; ötesi bilinmiyor. */
    static final int MAX_MAINT_BLOCKS = 6;
    /** Tek seferlik pencere için geriye bakış (gün): en uzun oluşum 30 gün ({@code MaintenanceService}) + pay. */
    static final int ONE_OFF_LOOKBACK_DAYS = 33;
    /** Önceki iş gününü ararken en çok geriye bakılan gün. */
    static final int MAX_LOOKBACK_DAYS = 31;
    /** Süreç içi paylaşılan karar önbelleğinin ömrü (ms). */
    static final long CACHE_TTL_MS = 60_000L;
    /** Süreç içi önbelleğin en çok anahtarı. */
    static final int CACHE_MAX = 5_000;

    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Takımın alarm günleri: {@code days} kesin; {@code knownFrom} doluysa ondan ÖNCEKİ günler bilinmiyor (tavan kesti). */
    public record AlertDays(Set<LocalDate> days, LocalDate knownFrom) { }

    /** Bakım oluşumları. */
    public interface Occurrences {
        /** {@code [from, to)} ile kesişen {@code [start, end]} çiftleri; {@code null} = okunamadı ya da tavan aşıldı (bilinmiyor). */
        List<Instant[]> between(Instant from, Instant to);
    }

    /** Girdi kaynakları — testte sahte verilir. Her okuma hatası istisna fırlatır (bilinmiyor). */
    public interface Sources {
        boolean holidaysKnown();

        AlertDays criticalAlertDays(long teamId, LocalDate from, LocalDate toExclusive);

        Occurrences maintenance(long teamId);
    }

    @Autowired(required = false) HolidayCalendarService holidays;
    @Autowired(required = false) AlertEventRepository alerts;
    @Autowired(required = false) CertificateInventoryRepository inventory;
    @Autowired(required = false) MaintenanceWindowRepository windows;
    @Autowired(required = false) MaintenanceService maintenance;

    /** Test kancası; null → depolardan oku. */
    Sources sources;
    /** Test kancası: paylaşılan önbelleğin ömrü (≤ 0 = kapalı). */
    long cacheTtlMs = CACHE_TTL_MS;
    /** Test kancası: önbellek saati. */
    LongSupplier clock = System::currentTimeMillis;

    private record Cached(String state, long expiresAt) { }

    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();

    /** Bağlamın koşul girdisi (tembel; bağlam ömrünce önbellekli). */
    public LazyFacts forTeam(long teamId, OnCallRoutineSettings.Settings settings, Set<LocalDate> holidaySet) {
        return new LazyFacts(teamId, settings, holidaySet, sources != null ? sources : new RepoSources(), this);
    }

    /** Paylaşılan önbellekteki taze karar; yoksa ya da süresi dolduysa null. */
    String cached(String key) {
        if (cacheTtlMs <= 0 || key == null) return null;
        Cached c = cache.get(key);
        if (c == null) return null;
        if (c.expiresAt() <= clock.getAsLong()) {
            cache.remove(key, c);
            return null;
        }
        return c.state();
    }

    /** Yalnız kesin kararlar (Y / N) saklanır; tavanda süresi dolanlar atılır, yine doluysa yazılmaz. */
    void remember(String key, String state) {
        if (cacheTtlMs <= 0 || key == null) return;
        if (!OnCallRoutineCodes.COND_YES.equals(state) && !OnCallRoutineCodes.COND_NO.equals(state)) return;
        long now = clock.getAsLong();
        if (cache.size() >= CACHE_MAX) {
            cache.entrySet().removeIf(e -> e.getValue().expiresAt() <= now);
            if (cache.size() >= CACHE_MAX) return;
        }
        cache.put(key, new Cached(state, now + cacheTtlMs));
    }

    /** Test: paylaşılan önbellekteki anahtar sayısı. */
    int cacheSize() {
        return cache.size();
    }

    /** Okuma bir veritabanı işleminin içinde mi (Spring işlem eşzamanlaması). */
    static boolean inTransaction() {
        return TransactionSynchronizationManager.isActualTransactionActive();
    }

    /** Depo kaynakları. */
    final class RepoSources implements Sources {
        @Override
        public boolean holidaysKnown() {
            return holidays != null && holidays.known();
        }

        @Override
        public AlertDays criticalAlertDays(long teamId, LocalDate from, LocalDate toExclusive) {
            if (alerts == null) throw new IllegalStateException("alerts");
            String start = UTC.format(from.atStartOfDay(OnCallRoutineCodes.TZ).toInstant());
            String end = UTC.format(toExclusive.atStartOfDay(OnCallRoutineCodes.TZ).toInstant());
            List<Object[]> rows = alerts.findCriticalOpenedRowsForTeam(teamId, start, end, PageRequest.of(0, ALERT_ROWS_MAX + 1));
            boolean cut = rows.size() > ALERT_ROWS_MAX;
            if (cut) rows = rows.subList(0, ALERT_ROWS_MAX);
            List<AlertEvent> events = new ArrayList<>(rows.size());
            Set<String> invDomains = new LinkedHashSet<>();
            for (Object[] r : rows) {
                AlertEvent ev = toEvent(r);
                if (ev == null) continue;
                events.add(ev);
                if (ev.getDomain() != null && AlertOwnership.routesLikeInventory(ev)) invDomains.add(ev.getDomain());
            }
            Map<String, Long[]> inv = inventoryOwners(invDomains);
            Set<LocalDate> days = new HashSet<>();
            LocalDate oldest = null;
            for (AlertEvent ev : events) {
                LocalDate d = istanbulDay(ev.getCreatedAt());
                if (d == null) continue;
                if (oldest == null || d.isBefore(oldest)) oldest = d;
                Long[] o = ev.getDomain() == null ? null : inv.get(ev.getDomain());
                if (AlertOwnership.ownerTeamIds(ev, o == null ? null : o[0], o == null ? null : o[1]).contains(teamId)) days.add(d);
            }
            // Tavan kestiyse en eski görülen günden ÖNCEKİ günler eksik okunmuş olabilir (en yeni önce sıralı)
            return new AlertDays(days, cut ? oldest : null);
        }

        @Override
        public Occurrences maintenance(long teamId) {
            if (windows == null || maintenance == null) throw new IllegalStateException("maintenance");
            return new RepoOccurrences(teamId);
        }

        private Map<String, Long[]> inventoryOwners(Set<String> domains) {
            Map<String, Long[]> m = new HashMap<>();
            if (domains.isEmpty() || inventory == null) return m;
            List<String> all = new ArrayList<>(domains);
            for (int i = 0; i < all.size(); i += 500) {
                List<String> slice = all.subList(i, Math.min(i + 500, all.size()));
                for (Object[] r : inventory.findDomainOwnersInBounded(slice)) {
                    if (r == null || r.length < 3 || r[0] == null) continue;
                    m.putIfAbsent(String.valueOf(r[0]), new Long[] {asLong(r[1]), asLong(r[2])});
                }
            }
            return m;
        }
    }

    /**
     * Bir takımın bakım oluşumları — 32 günlük İstanbul blokları başına tek sorgu (aralığa değebilecek pencereler, en yeni
     * önce, {@link #WINDOWS_MAX} + 1 tavanlı). Tavan aşan ya da okunamayan blok bilinmiyor; bir aralık {@link #OCCURRENCES_MAX}
     * oluşumu aşarsa bilinmiyor. Eski pencereler yenilerini tavanın dışına itemez (sorgu aralıkla sınırlı).
     */
    final class RepoOccurrences implements Occurrences {
        private final long teamId;
        private final Map<Long, List<MaintenanceWindow>> blocks = new HashMap<>();
        private final Set<Long> unknownBlocks = new HashSet<>();
        private int reads;

        RepoOccurrences(long teamId) {
            this.teamId = teamId;
        }

        @Override
        public synchronized List<Instant[]> between(Instant from, Instant to) {
            if (from == null || to == null || !to.isAfter(from)) return List.of();
            long b0 = block(from);
            long b1 = block(to.minusNanos(1));
            if (b1 - b0 > 2) return null;   // çağıranlar ≤ 32 gün sorar; daha geniş aralık bilinmiyor
            Map<Long, MaintenanceWindow> ws = new LinkedHashMap<>();
            for (long b = b0; b <= b1; b++) {
                List<MaintenanceWindow> list = windowsOf(b);
                if (list == null) return null;
                for (MaintenanceWindow w : list) {
                    if (w != null) ws.putIfAbsent(w.getId() == null ? -1L - ws.size() : w.getId(), w);
                }
            }
            List<Instant[]> out = new ArrayList<>();
            for (MaintenanceWindow w : ws.values()) {
                out.addAll(maintenance.occurrencesBetween(w, from, to, OCCURRENCES_MAX + 1));
                if (out.size() > OCCURRENCES_MAX) {
                    log.debug("Bakım oluşum tavanı aşıldı (takım {}) — koşul bilinmiyor", teamId);
                    return null;
                }
            }
            return out;
        }

        private List<MaintenanceWindow> windowsOf(long b) {
            if (unknownBlocks.contains(b)) return null;
            List<MaintenanceWindow> cachedList = blocks.get(b);
            if (cachedList != null) return cachedList;
            if (reads >= MAX_MAINT_BLOCKS) return null;
            reads++;
            LocalDate start = LocalDate.ofEpochDay(b * BLOCK_DAYS);
            String since = start.minusDays(ONE_OFF_LOOKBACK_DAYS).toString();
            String until = start.plusDays(BLOCK_DAYS + 2L).toString();
            List<MaintenanceWindow> rows;
            try {
                rows = windows.findActiveForTeamOrOrgTouching(teamId, since, until, PageRequest.of(0, WINDOWS_MAX + 1));
            } catch (RuntimeException e) {
                unknownBlocks.add(b);
                log.debug("Bakım pencereleri okunamadı (takım {}): {}", teamId, e.getClass().getSimpleName());
                return null;
            }
            if (rows == null || rows.size() > WINDOWS_MAX) {
                unknownBlocks.add(b);
                log.debug("Bakım penceresi tavanı aşıldı (takım {}, {} – {}) — koşul bilinmiyor", teamId, since, until);
                return null;
            }
            List<MaintenanceWindow> copy = List.copyOf(rows);
            blocks.put(b, copy);
            return copy;
        }

        private long block(Instant t) {
            return Math.floorDiv(t.atZone(OnCallRoutineCodes.TZ).toLocalDate().toEpochDay(), BLOCK_DAYS);
        }
    }

    // ── Bağlam başına tembel girdi ───────────────────────────────────────────────────────────────

    /** İşlem içinde bellekte olmayan karar soruldu (kaynak okunmaz; karar bilinmiyor, belleğe yazılmaz). */
    private static final class InTransaction extends RuntimeException {
        InTransaction() {
            super("in-transaction", null, false, false);
        }
    }

    private static final InTransaction IN_TX = new InTransaction();

    /**
     * Bir takım bağlamının koşul girdisi. Durumlar {@code (koşul, gün)} başına bellekte; kaynak okuması yalnız sorulunca ve
     * yalnız bir veritabanı işleminin DIŞINDA. İş parçacığı güvenli (eşzamanlı istekler aynı bağlamı paylaşmaz ama iş
     * zamanlayıcısı paylaşabilir).
     */
    public static final class LazyFacts implements OnCallRoutinePlan.Facts {
        private final long teamId;
        private final Predicate<LocalDate> workday;
        private final String workdaySig;
        private final Set<LocalDate> holidaySet;
        private final Sources src;
        private final OnCallRoutineConditions owner;
        private final Map<String, String> memo = new HashMap<>();
        private final Map<Long, AlertDays> alertBlocks = new HashMap<>();
        private final Set<Long> failedBlocks = new HashSet<>();
        private int alertReads;
        private Boolean holidaysKnown;
        private Occurrences occurrences;
        private boolean maintenanceFailed;

        LazyFacts(long teamId, OnCallRoutineSettings.Settings settings, Set<LocalDate> holidaySet, Sources src) {
            this(teamId, settings, holidaySet, src, null);
        }

        LazyFacts(long teamId, OnCallRoutineSettings.Settings settings, Set<LocalDate> holidaySet, Sources src,
                  OnCallRoutineConditions owner) {
            this.teamId = teamId;
            this.holidaySet = holidaySet == null ? Set.of() : holidaySet;
            this.workday = OnCallRoutineCalendar.workdayTest(settings, this.holidaySet);
            this.workdaySig = settings == null ? "-" : settings.workdays() + ":" + settings.skipHolidays();
            this.src = src;
            this.owner = owner;
        }

        @Override
        public synchronized String state(String condition, LocalDate day) {
            if (condition == null || day == null) return OnCallRoutineCodes.COND_UNKNOWN;
            String key = condition + "|" + day;
            String v = memo.get(key);
            if (v != null) return v;
            String shared = sharedKey(condition, day);
            if (shared != null) {
                String hit = owner.cached(shared);
                if (hit != null) {
                    memoPut(key, hit);
                    return hit;
                }
            }
            String st;
            try {
                st = switch (condition) {
                    case OnCallRoutineCodes.COND_AFTER_HOLIDAY -> afterHoliday(day);
                    case OnCallRoutineCodes.COND_AFTER_CRITICAL_ALERT -> afterCriticalAlert(day);
                    case OnCallRoutineCodes.COND_AFTER_MAINTENANCE -> afterMaintenance(day);
                    case OnCallRoutineCodes.COND_MAINTENANCE_DAY -> maintenanceDay(day);
                    default -> OnCallRoutineCodes.COND_UNKNOWN;
                };
            } catch (InTransaction e) {
                // Belleğe yazılmaz: işlem dışındaki ilk soru kaynağı okur
                log.debug("Nöbet rutini koşulu işlem içinde okunmadı ({} {}) — bilinmiyor", condition, day);
                return OnCallRoutineCodes.COND_UNKNOWN;
            } catch (RuntimeException e) {
                log.debug("Nöbet rutini koşulu okunamadı ({} {}): {}", condition, day, e.getClass().getSimpleName());
                st = OnCallRoutineCodes.COND_UNKNOWN;
            }
            memoPut(key, st);
            if (shared != null) owner.remember(shared, st);
            return st;
        }

        private void memoPut(String key, String st) {
            if (memo.size() < 4_000) memo.put(key, st);
        }

        /** Kaynağa dayanan koşulların süreç içi önbellek anahtarı; {@code AFTER_HOLIDAY} bellekten hesaplanır (anahtarsız). */
        private String sharedKey(String condition, LocalDate day) {
            if (owner == null) return null;
            return switch (condition) {
                case OnCallRoutineCodes.COND_AFTER_CRITICAL_ALERT, OnCallRoutineCodes.COND_MAINTENANCE_DAY ->
                        teamId + "|" + condition + "|" + day;
                // Önceki iş günü iş günü ayarına bağlı
                case OnCallRoutineCodes.COND_AFTER_MAINTENANCE -> teamId + "|" + condition + "|" + day + "|" + workdaySig;
                default -> null;
            };
        }

        private static void outsideTransaction() {
            if (inTransaction()) throw IN_TX;
        }

        /** Önceki gün(ler)de — iş günü olmayan ya da tatil olan ardışık günlerde — en az bir resmî tatil var mı. */
        private String afterHoliday(LocalDate day) {
            if (holidaysKnown == null) {
                outsideTransaction();
                try {
                    holidaysKnown = src.holidaysKnown();
                } catch (RuntimeException e) {
                    holidaysKnown = false;
                }
            }
            if (!holidaysKnown) return OnCallRoutineCodes.COND_UNKNOWN;
            LocalDate x = day.minusDays(1);
            for (int i = 0; i < MAX_LOOKBACK_DAYS; i++, x = x.minusDays(1)) {
                boolean holiday = holidaySet.contains(x);
                if (holiday) return OnCallRoutineCodes.COND_YES;
                if (workday.test(x)) return OnCallRoutineCodes.COND_NO;
            }
            return OnCallRoutineCodes.COND_NO;
        }

        private String afterCriticalAlert(LocalDate day) {
            LocalDate prev = day.minusDays(1);
            long block = Math.floorDiv(prev.toEpochDay(), BLOCK_DAYS);
            if (failedBlocks.contains(block)) return OnCallRoutineCodes.COND_UNKNOWN;
            AlertDays ad = alertBlocks.get(block);
            if (ad == null) {
                if (alertReads >= MAX_ALERT_BLOCKS) return OnCallRoutineCodes.COND_UNKNOWN;
                outsideTransaction();
                alertReads++;
                LocalDate from = LocalDate.ofEpochDay(block * BLOCK_DAYS);
                try {
                    ad = src.criticalAlertDays(teamId, from, from.plusDays(BLOCK_DAYS));
                } catch (RuntimeException e) {
                    failedBlocks.add(block);
                    log.debug("Kritik alarm günleri okunamadı (takım {}): {}", teamId, e.getClass().getSimpleName());
                    return OnCallRoutineCodes.COND_UNKNOWN;
                }
                if (ad == null) {
                    failedBlocks.add(block);
                    return OnCallRoutineCodes.COND_UNKNOWN;
                }
                alertBlocks.put(block, ad);
            }
            if (ad.days() != null && ad.days().contains(prev)) return OnCallRoutineCodes.COND_YES;
            if (ad.knownFrom() != null && prev.isBefore(ad.knownFrom())) return OnCallRoutineCodes.COND_UNKNOWN;
            return OnCallRoutineCodes.COND_NO;
        }

        private String afterMaintenance(LocalDate day) {
            Occurrences occ = occurrences();
            if (occ == null) return OnCallRoutineCodes.COND_UNKNOWN;
            LocalDate prev = previousWorkday(day);
            Instant from = prev.atStartOfDay(OnCallRoutineCodes.TZ).toInstant();
            Instant dayStart = day.atStartOfDay(OnCallRoutineCodes.TZ).toInstant();
            outsideTransaction();
            List<Instant[]> list = occ.between(from, dayStart);
            if (list == null) return OnCallRoutineCodes.COND_UNKNOWN;
            for (Instant[] o : list) {
                if (o == null || o.length < 2 || o[0] == null || o[1] == null) continue;
                // Bu günden önce başladı VE (önceki iş gününün başından beri başladı YA DA bu günün başında hâlâ sürüyor)
                if (o[0].isBefore(dayStart) && (!o[0].isBefore(from) || !o[1].isBefore(dayStart))) return OnCallRoutineCodes.COND_YES;
            }
            return OnCallRoutineCodes.COND_NO;
        }

        private String maintenanceDay(LocalDate day) {
            Occurrences occ = occurrences();
            if (occ == null) return OnCallRoutineCodes.COND_UNKNOWN;
            Instant from = day.atStartOfDay(OnCallRoutineCodes.TZ).toInstant();
            Instant to = day.plusDays(1).atStartOfDay(OnCallRoutineCodes.TZ).toInstant();
            outsideTransaction();
            List<Instant[]> list = occ.between(from, to);
            if (list == null) return OnCallRoutineCodes.COND_UNKNOWN;
            for (Instant[] o : list) {
                if (o != null && o.length >= 2 && o[0] != null && o[1] != null && o[0].isBefore(to) && o[1].isAfter(from)) {
                    return OnCallRoutineCodes.COND_YES;
                }
            }
            return OnCallRoutineCodes.COND_NO;
        }

        private Occurrences occurrences() {
            if (maintenanceFailed) return null;
            if (occurrences == null) {
                outsideTransaction();
                try {
                    occurrences = src.maintenance(teamId);
                } catch (RuntimeException e) {
                    log.debug("Bakım pencereleri okunamadı (takım {}): {}", teamId, e.getClass().getSimpleName());
                }
                if (occurrences == null) maintenanceFailed = true;
            }
            return occurrences;
        }

        /** Bu günden önceki ilk iş günü (en çok {@link #MAX_LOOKBACK_DAYS} gün geriye; bulunamazsa o kadar öncesi). */
        LocalDate previousWorkday(LocalDate day) {
            LocalDate x = day.minusDays(1);
            for (int i = 0; i < MAX_LOOKBACK_DAYS; i++, x = x.minusDays(1)) {
                if (workday.test(x)) return x;
            }
            return day.minusDays(MAX_LOOKBACK_DAYS);
        }
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────────────────────────

    static LocalDate istanbulDay(String utcTs) {
        if (utcTs == null || utcTs.length() < 19) return null;
        try {
            return java.time.LocalDateTime.parse(utcTs.substring(0, 19)).atZone(ZoneOffset.UTC)
                    .withZoneSameInstant(OnCallRoutineCodes.TZ).toLocalDate();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static AlertEvent toEvent(Object[] r) {
        if (r == null || r.length < 9) return null;
        AlertEvent ev = new AlertEvent();
        ev.setId(asLong(r[0]));
        ev.setDomain(r[1] instanceof String s ? s : null);
        ev.setAlertType(r[2] instanceof String s ? s : null);
        ev.setAlertLevel(r[3] instanceof String s ? s : null);
        ev.setTeamId(asLong(r[4]));
        ev.setCreatedAt(r[5] instanceof String s ? s : null);
        ev.setResolvedAt(r[6] instanceof String s ? s : null);
        ev.setResolved(r[7] instanceof Boolean b ? b : Boolean.FALSE);
        ev.setContextJson(r[8] instanceof String s ? s : null);
        return ev;
    }

    private static Long asLong(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }
}
