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

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * bakım: tek pencere okuması, oluşumlar bellekte), sonuçlar bağlam ömrünce bellekte tutulur.
 */
@Component
public class OnCallRoutineConditions {

    private static final Logger log = LoggerFactory.getLogger(OnCallRoutineConditions.class);

    /** Alarm okuma bloğu (gün). */
    static final int BLOCK_DAYS = 32;
    /** Bir bağlamın en çok alarm sorgusu; ötesi bilinmiyor. */
    static final int MAX_ALERT_BLOCKS = 6;
    /** Blok başına alarm tavanı (kesilirse en eski görülen günden önceki günler bilinmiyor). */
    static final int ALERT_ROWS_MAX = 500;
    /** Pencere tavanı (takım + sahipsiz "tüm izlemeler"). */
    static final int WINDOWS_MAX = 200;
    /** Bir aralıkta en çok oluşum. */
    static final int OCCURRENCES_MAX = 200;
    /** Önceki iş gününü ararken en çok geriye bakılan gün. */
    static final int MAX_LOOKBACK_DAYS = 31;

    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Takımın alarm günleri: {@code days} kesin; {@code knownFrom} doluysa ondan ÖNCEKİ günler bilinmiyor (tavan kesti). */
    public record AlertDays(Set<LocalDate> days, LocalDate knownFrom) { }

    /** Bakım oluşumları (pencereler bir kez okunmuş; {@code between} bellekte hesaplar). */
    public interface Occurrences {
        /** {@code [from, to)} ile kesişen {@code [start, end]} çiftleri. */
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

    /** Bağlamın koşul girdisi (tembel; bağlam ömrünce önbellekli). */
    public LazyFacts forTeam(long teamId, OnCallRoutineSettings.Settings settings, Set<LocalDate> holidaySet) {
        return new LazyFacts(teamId, settings, holidaySet, sources != null ? sources : new RepoSources());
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
            List<MaintenanceWindow> ws = windows.findActiveForTeamOrOrg(teamId, PageRequest.of(0, WINDOWS_MAX));
            List<MaintenanceWindow> list = List.copyOf(ws);
            return (from, to) -> {
                List<Instant[]> out = new ArrayList<>();
                for (MaintenanceWindow w : list) {
                    out.addAll(maintenance.occurrencesBetween(w, from, to, OCCURRENCES_MAX));
                    if (out.size() >= OCCURRENCES_MAX) break;
                }
                return out;
            };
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

    // ── Bağlam başına tembel girdi ───────────────────────────────────────────────────────────────

    /**
     * Bir takım bağlamının koşul girdisi. Durumlar {@code (koşul, gün)} başına bellekte; kaynak okuması yalnız sorulunca.
     * İş parçacığı güvenli (eşzamanlı istekler aynı bağlamı paylaşmaz ama iş zamanlayıcısı paylaşabilir).
     */
    public static final class LazyFacts implements OnCallRoutinePlan.Facts {
        private final long teamId;
        private final Predicate<LocalDate> workday;
        private final Set<LocalDate> holidaySet;
        private final Sources src;
        private final Map<String, String> memo = new HashMap<>();
        private final Map<Long, AlertDays> alertBlocks = new HashMap<>();
        private final Set<Long> failedBlocks = new HashSet<>();
        private int alertReads;
        private Boolean holidaysKnown;
        private Occurrences occurrences;
        private boolean maintenanceFailed;

        LazyFacts(long teamId, OnCallRoutineSettings.Settings settings, Set<LocalDate> holidaySet, Sources src) {
            this.teamId = teamId;
            this.holidaySet = holidaySet == null ? Set.of() : holidaySet;
            this.workday = OnCallRoutineCalendar.workdayTest(settings, this.holidaySet);
            this.src = src;
        }

        @Override
        public synchronized String state(String condition, LocalDate day) {
            if (condition == null || day == null) return OnCallRoutineCodes.COND_UNKNOWN;
            String key = condition + "|" + day;
            String v = memo.get(key);
            if (v != null) return v;
            String st;
            try {
                st = switch (condition) {
                    case OnCallRoutineCodes.COND_AFTER_HOLIDAY -> afterHoliday(day);
                    case OnCallRoutineCodes.COND_AFTER_CRITICAL_ALERT -> afterCriticalAlert(day);
                    case OnCallRoutineCodes.COND_AFTER_MAINTENANCE -> afterMaintenance(day);
                    case OnCallRoutineCodes.COND_MAINTENANCE_DAY -> maintenanceDay(day);
                    default -> OnCallRoutineCodes.COND_UNKNOWN;
                };
            } catch (RuntimeException e) {
                log.debug("Nöbet rutini koşulu okunamadı ({} {}): {}", condition, day, e.getClass().getSimpleName());
                st = OnCallRoutineCodes.COND_UNKNOWN;
            }
            if (memo.size() < 4_000) memo.put(key, st);
            return st;
        }

        /** Önceki gün(ler)de — iş günü olmayan ya da tatil olan ardışık günlerde — en az bir resmî tatil var mı. */
        private String afterHoliday(LocalDate day) {
            if (holidaysKnown == null) {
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
            for (Instant[] o : occ.between(from, dayStart)) {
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
            for (Instant[] o : occ.between(from, to)) {
                if (o != null && o.length >= 2 && o[0] != null && o[1] != null && o[0].isBefore(to) && o[1].isAfter(from)) {
                    return OnCallRoutineCodes.COND_YES;
                }
            }
            return OnCallRoutineCodes.COND_NO;
        }

        private Occurrences occurrences() {
            if (maintenanceFailed) return null;
            if (occurrences == null) {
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
