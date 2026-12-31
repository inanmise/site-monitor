package com.sitemonitor.service.yearreview;

import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.evalstate.EvalStateSql;
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code page_usage_daily} → {@code page_usage_monthly} özeti (Yıl Özeti, 2026-12-31). Kişisel veri taşımaz: ay × sekme başına
 * kişi-gün, ping, tekil kişi ve tekil takım SAYISI yazılır.
 *
 * <ul>
 *   <li>Günde bir kez (saatlik tik; bugün yazılmışsa ucuz ön denetimle döner), yan iş koşucusunda {@code scheduler_lock}
 *       {@value #LOCK_NAME} altında.</li>
 *   <li>Her koşu içinde bulunulan ve önceki ayı yeniden hesaplar; aylık tablo BOŞSA (ilk koşu) günlük tablodaki tüm
 *       ayları (en çok {@value #MAX_MONTHS}) özetler.</li>
 *   <li>Bir ay tek işlemde silinip yeniden yazılır (H2 / PostgreSQL taşınabilir; aynı koşu iki kez yazsa da sonuç aynı).</li>
 *   <li>Günlük tablo saklama süresi kısaldığı için bir ayın eski günleri silinmişse (eski {@code first_day} yeni en küçük
 *       günden önce) o ay YENİDEN YAZILMAZ — var olan özet korunur.</li>
 * </ul>
 */
@Slf4j
@Component
public class PageUsageMonthlyJob {

    public static final String LOCK_NAME = "page-usage-monthly";
    static final String CRON = "${site.monitor.page-usage.monthly-cron:0 5 * * * *}";
    static final String ZONE_ID = "Europe/Istanbul";
    static final ZoneId ZONE = ZoneId.of(ZONE_ID);
    /** İlk koşuda geriye en çok kaç ay özetlenir (döngü sınırı). */
    static final int MAX_MONTHS = 36;
    /** Toplama sorgularının üst süresi (sn) — ilk koşu 90 günlük tabloyu bir kez tarar. */
    static final int QUERY_TIMEOUT_SECONDS = 120;
    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Kullanıcı adı → birincil takım (küçük harfli ad başına tek satır; çift kayıt kişi-günü ikiye katlamasın). */
    static final String USERS = "(SELECT LOWER(username) AS uname, MIN(team_id) AS team_id FROM app_users GROUP BY LOWER(username)) u";

    static final String SQL_INSERT_TABS = "INSERT INTO page_usage_monthly(usage_month, tab, person_days, pings, unique_users, "
            + "unique_teams, first_day, last_day, updated_at) "
            + "SELECT ?, d.tab, COUNT(*), COALESCE(SUM(d.pings), 0), COUNT(DISTINCT d.username), COUNT(DISTINCT u.team_id), "
            + "MIN(d.day), MAX(d.day), ? FROM page_usage_daily d LEFT JOIN " + USERS + " ON u.uname = d.username "
            + "WHERE d.day >= ? AND d.day <= ? GROUP BY d.tab";

    static final String SQL_INSERT_ALL = "INSERT INTO page_usage_monthly(usage_month, tab, person_days, pings, unique_users, "
            + "unique_teams, first_day, last_day, updated_at) "
            + "SELECT ?, '*', COUNT(*), COALESCE(SUM(x.pings), 0), COUNT(DISTINCT x.username), COUNT(DISTINCT u.team_id), "
            + "MIN(x.day), MAX(x.day), ? FROM (SELECT day, username, SUM(pings) AS pings FROM page_usage_daily "
            + "WHERE day >= ? AND day <= ? GROUP BY day, username) x LEFT JOIN " + USERS + " ON u.uname = x.username";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final SchedulerService schedulerService;
    private final boolean enabled;
    private final Clock clock;

    @Autowired
    public PageUsageMonthlyJob(JdbcTemplate base, PlatformTransactionManager txManager,
                               SchedulerService schedulerService,
                               @Value("${site.monitor.page-usage.monthly-enabled:true}") boolean enabled) {
        this(base, txManager, schedulerService, enabled, Clock.systemUTC());
    }

    PageUsageMonthlyJob(JdbcTemplate base, PlatformTransactionManager txManager, SchedulerService schedulerService,
                        boolean enabled, Clock clock) {
        this.jdbc = EvalStateSql.withQueryTimeout(base, QUERY_TIMEOUT_SECONDS);
        this.tx = new TransactionTemplate(txManager);
        this.tx.setTimeout(QUERY_TIMEOUT_SECONDS * 3);
        this.schedulerService = schedulerService;
        this.enabled = enabled;
        this.clock = clock;
    }

    @Scheduled(cron = CRON, zone = ZONE_ID)
    public void tick() {
        if (!enabled || schedulerService == null) return;
        try {
            if (doneToday()) return;
        } catch (Exception e) {
            log.debug("Aylık ekran özeti ön denetimi okunamadı: {}", e.toString());
            return;
        }
        Runnable body = () -> schedulerService.runWithSchedulerLock(LOCK_NAME, () -> {
            if (!doneToday()) runOnce();
        });
        SideJob job = SideJob.cron(LOCK_NAME, true, null, CRON, ZONE_ID, this::doneTodayQuiet, body);
        if (!schedulerService.offloadSideJob(job)) body.run();
    }

    /** Bugün (İstanbul) bir özet yazıldı mı. */
    public boolean doneToday() {
        String last = jdbc.queryForObject("SELECT MAX(updated_at) FROM page_usage_monthly", String.class);
        if (last == null || last.isBlank()) return false;
        LocalDate today = LocalDate.now(clock.withZone(ZONE));
        try {
            Instant at = java.time.LocalDateTime.parse(last.length() > 19 ? last.substring(0, 19) : last)
                    .toInstant(ZoneOffset.UTC);
            return !at.atZone(ZONE).toLocalDate().isBefore(today);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean doneTodayQuiet() {
        try {
            return doneToday();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Bir koşu: içinde bulunulan + önceki ay; aylık tablo boşsa günlük tablonun en eski ayından bu yana tüm aylar.
     *
     * @return yazılan (yeniden hesaplanan) ay sayısı
     */
    public int runOnce() {
        YearMonth current = YearMonth.now(clock.withZone(ZONE));
        List<YearMonth> months = new ArrayList<>();
        Integer existing = jdbc.queryForObject("SELECT COUNT(*) FROM page_usage_monthly", Integer.class);
        if (existing == null || existing == 0) {
            String min = jdbc.queryForObject("SELECT MIN(day) FROM page_usage_daily", String.class);
            YearMonth from = parseMonth(min);
            if (from == null) return 0;
            if (from.isBefore(current.minusMonths(MAX_MONTHS - 1L))) from = current.minusMonths(MAX_MONTHS - 1L);
            for (YearMonth m = from; !m.isAfter(current) && months.size() < MAX_MONTHS; m = m.plusMonths(1)) months.add(m);
        } else {
            months.add(current.minusMonths(1));
            months.add(current);
        }
        int written = 0;
        for (YearMonth m : months) {
            try {
                if (summarize(m)) written++;
            } catch (Exception e) {
                log.warn("Aylık ekran özeti {} yazılamadı — sonraki koşuda yeniden denenecek: {}", m, e.getClass().getSimpleName());
            }
        }
        if (written > 0) log.info("Aylık ekran özeti güncellendi: {} ay", written);
        return written;
    }

    /** Biten yılın son ayını (Aralık) yeniden yazar — dondurmadan hemen önce, kendi kilidi altında (en iyi çaba). */
    public void refreshYearEnd(int year) {
        if (schedulerService == null) {
            summarize(YearMonth.of(year, 12));
            return;
        }
        schedulerService.runWithSchedulerLock(LOCK_NAME, () -> summarize(YearMonth.of(year, 12)));
    }

    /**
     * Bir ayı tek işlemde siler ve yeniden yazar.
     *
     * @return yazıldıysa true; o ayın günlük verisi yoksa ya da saklama süresi eski günleri sildiyse false
     */
    boolean summarize(YearMonth month) {
        String key = month.toString();
        String fromDay = month.atDay(1).toString();
        String toDay = month.atEndOfMonth().toString();
        String now = ISO.format(clock.instant());
        Boolean done = tx.execute(status -> {
            String newMin = jdbc.queryForObject("SELECT MIN(day) FROM page_usage_daily WHERE day >= ? AND day <= ?",
                    String.class, fromDay, toDay);
            List<String> oldFirst = jdbc.queryForList(
                    "SELECT first_day FROM page_usage_monthly WHERE usage_month = ? AND tab = '*'", String.class, key);
            String old = oldFirst.isEmpty() ? null : oldFirst.get(0);
            if (newMin == null) return false;
            if (old != null && old.compareTo(newMin) < 0) {
                log.debug("Aylık ekran özeti {} korunuyor: eski kapsam {} günü artık günlük tabloda yok", key, old);
                return false;
            }
            jdbc.update("DELETE FROM page_usage_monthly WHERE usage_month = ?", key);
            jdbc.update(SQL_INSERT_TABS, key, now, fromDay, toDay);
            jdbc.update(SQL_INSERT_ALL, key, now, fromDay, toDay);
            return true;
        });
        return Boolean.TRUE.equals(done);
    }

    static YearMonth parseMonth(String day) {
        if (day == null || day.length() < 7) return null;
        try {
            return YearMonth.parse(day.substring(0, 7));
        } catch (Exception e) {
            return null;
        }
    }
}
