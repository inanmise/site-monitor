package com.sitemonitor.service.crypto;

import com.sitemonitor.repository.LatestCheckRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.schedule.SideJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Derin PQ ölçümü — günlük iş ve ortak ölçüm gövdesi (2026-12-24, kuantum geçişi paket K-A).
 *
 * <p>Saatlik sertifika kontrolü yalnız varsayılan hibrit grubu sorar ({@link PqKeyExchangeProbe}). Bu iş her etkin ağ
 * ucunu GÜNDE EN ÇOK BİR KEZ derin ölçer: grup matrisi ({@link PqGroupMatrix}: hibrit / saf ML-KEM grupları, eski Kyber
 * taslağı, HelloRetryRequest) ve — ayar açıksa — yük dengeleyicinin arkasındaki her adres ({@link PqDeepProbe#measureNodes}).
 * Sonuç {@code latest_checks.pq_groups / pq_nodes / pq_deep_at} sütunlarına HEDEFLİ güncellemeyle yazılır (saatlik kontrolün
 * tüm-varlık kaydı bu sütunlara dokunmaz).
 *
 * <p>Küme güvenliği: yan iş + {@code scheduler_lock} {@value #LOCK}; her uç ayrıca AYRI bir sahiplenme damgası
 * ({@code pq_deep_claim_at}) üzerinde koşullu sahiplenilir (iki pod / iki tur aynı ucu aynı gün iki kez ölçmez). Ölçüm
 * zamanı {@code pq_deep_at} yalnız sonuçla yazılır: ölçüm sürerken ya da başarısız olunca eski veri eski kalır (8 günden
 * eskisi hükme girmez). Tur başına en çok {@link #MAX_PER_TICK} uç ve
 * {@link #TICK_BUDGET_MS} süre; kapanış başlayınca yeni uç başlatılmaz. Hiçbir şey bildirmez, alarm açmaz.
 */
@Service
public class PqDeepMeasureJob {

    private static final Logger log = LoggerFactory.getLogger(PqDeepMeasureJob.class);

    /** Ayarlar (GLOBAL_ONLY, canlı). */
    public static final String KEY_ENABLED = "site.monitor.pqc.deep.enabled";
    public static final String KEY_NODES = "site.monitor.pqc.deep.nodes";
    /** Kilit ve yan iş adı — yayından sonra DEĞİŞTİRİLMEZ. */
    static final String LOCK = "pq-deep-measure";
    /** Aynı uç en erken bu kadar sonra yeniden ölçülür. */
    static final Duration INTERVAL = Duration.ofHours(24);
    /** Tur başına en çok uç. */
    static final int MAX_PER_TICK = 20;
    /** Tur başına süre bütçesi. */
    static final long TICK_BUDGET_MS = 8L * 60 * 1000;
    /** Uç başına grup matrisi bütçesi. */
    static final long GROUPS_BUDGET_MS = 30_000L;
    /** Uç başına düğüm bütçesi. */
    static final long NODES_BUDGET_MS = 30_000L;
    static final int QUERY_TIMEOUT_SECONDS = 15;

    static final String SQL_DUE =
            "SELECT i.domain, i.port, i.use_proxy, l.via, l.tls13_supported FROM certificate_inventory i "
            + "JOIN latest_checks l ON l.domain = i.domain "
            + "WHERE i.active = TRUE AND (i.cert_source IS NULL OR i.cert_source <> 'MANUAL') "
            + "AND (l.status IS NULL OR l.status <> 'error') "
            + "AND (l.pq_deep_at IS NULL OR l.pq_deep_at < ?) "
            + "AND (l.pq_deep_claim_at IS NULL OR l.pq_deep_claim_at < ?) ORDER BY l.domain LIMIT ?";

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final JdbcTemplate jdbc;
    private final LatestCheckRepository latestRepo;
    private final PqDeepProbe probe;
    private final AppSettingsService appSettings;
    private final ObjectProvider<SchedulerService> scheduler;

    @Autowired(required = false) private CacheManager cacheManager;

    /** Deneme başına zaman aşımı (sn) — toplu tarama ile aynı anahtar. */
    @Value("${site.monitor.pqc.scan.timeout-seconds:8}")
    int timeoutSeconds = 8;

    @Value("${site.monitor.pqc.deep.tick-ms:600000}")
    private long tickMs = 600_000L;

    private volatile boolean closing;
    /** Tur başına uç tavanı (test kancası). */
    int maxPerTick = MAX_PER_TICK;

    public PqDeepMeasureJob(JdbcTemplate jdbc, LatestCheckRepository latestRepo, PqDeepProbe probe,
                            AppSettingsService appSettings, ObjectProvider<SchedulerService> scheduler) {
        JdbcTemplate t = new JdbcTemplate(Objects.requireNonNull(jdbc.getDataSource()));
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.jdbc = t;
        this.latestRepo = latestRepo;
        this.probe = probe;
        this.appSettings = appSettings;
        this.scheduler = scheduler;
    }

    void setCacheManager(CacheManager m) { this.cacheManager = m; }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        closing = true;
    }

    /** Ölçülecek uç. */
    public record Target(String domain, int port, boolean useProxy, String via, Boolean tls13) {}

    /** Tek ucun derin ölçüm sonucu. */
    public record Measured(PqGroupMatrix.Result groups, PqDeepFacts.Nodes nodes, String measuredAt) {}

    /** Tur sonucu (testler ve günlük için). */
    public record Result(int due, int measured, int alreadyClaimed, boolean skipped, boolean evicted) {
        static Result off() { return new Result(0, 0, 0, true, false); }
    }

    @Scheduled(initialDelayString = "${site.monitor.pqc.deep.initial-delay-ms:540000}",
            fixedDelayString = "${site.monitor.pqc.deep.tick-ms:600000}")
    public void scheduledRun() {
        if (closing || !enabled()) return;   // kapalı: tek bellek okuması, sorgu yok
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null || s.sideJobsStopping()) return;
        Runnable body = () -> runLocked(s);
        if (!s.offloadSideJob(SideJob.fixedDelay(LOCK, Math.max(60_000L, tickMs), body))) body.run();
    }

    void runLocked(SchedulerService s) {
        try {
            s.callWithSchedulerLock(LOCK, () -> runOnce(Instant.now(), s));
        } catch (RuntimeException e) {
            log.warn("Derin PQ ölçüm turu tamamlanamadı: {}", e.getClass().getSimpleName());
        }
    }

    /** Bir tur: vadesi gelen uçları sahiplenip ölçer. */
    Result runOnce(Instant now, SchedulerService s) {
        if (!enabled()) return Result.off();
        String cutoff = ISO.format(now.minus(INTERVAL));
        List<Target> due = new ArrayList<>();
        jdbc.query(SQL_DUE, rs -> {
            Object tls = rs.getObject(5);
            due.add(new Target(rs.getString(1), rs.getInt(2) > 0 ? rs.getInt(2) : 443, rs.getBoolean(3),
                    rs.getString(4), tls instanceof Boolean b ? b : null));
        }, cutoff, cutoff, Math.max(1, maxPerTick));
        long deadline = System.currentTimeMillis() + TICK_BUDGET_MS;
        boolean nodes = nodesEnabled();
        int measured = 0;
        int claimedElsewhere = 0;
        boolean changed = false;
        for (Target t : due) {
            if (closing || (s != null && s.sideJobsStopping())) break;
            if (System.currentTimeMillis() > deadline - GROUPS_BUDGET_MS) break;
            // Önceki hüküm sahiplenmeden ÖNCE okunur (kart listesinin şu an gösterdiği; değişim → önbellek düşürülür).
            PqcReadiness.Deep before = deepOf(t.domain(), now);
            String stamp = ISO.format(Instant.now());
            if (latestRepo.claimPqDeep(t.domain(), stamp, cutoff) != 1) {
                claimedElsewhere++;
                continue;
            }
            try {
                Measured m = measure(t, nodes);
                store(t.domain(), m);
                measured++;
                if (!before.equals(PqDeepFacts.deep(m.groups().json(), m.nodes() == null ? null : m.nodes().json(),
                        m.measuredAt(), Instant.now()))) changed = true;
            } catch (RuntimeException e) {
                // Sahiplenme damgası kalır: bu uç bugün yeniden denenmez (sonraki gün tekrar); ölçüm zamanı değişmez, eski
                // veri eski kalır. Sınıf adı yalnız günlükte.
                log.debug("Derin PQ ölçümü başarısız ({}): {}", SecretMask.logUrl(t.domain()), e.getClass().getSimpleName());
            }
        }
        boolean evicted = changed && evictLatestList();
        if (measured > 0) log.info("Derin PQ ölçümü: {} uç ölçüldü ({} başka pod / tur tarafından alınmıştı).", measured, claimedElsewhere);
        return new Result(due.size(), measured, claimedElsewhere, false, evicted);
    }

    /**
     * Ortak ölçüm gövdesi (iş + elle "grupları ölç"). Yazmaz.
     *
     * @param nodes düğümleri de ölç
     */
    public Measured measure(Target t, boolean nodes) {
        int to = Math.max(1, Math.min(timeoutSeconds, 60)) * 1000;
        boolean viaProxy = "proxy".equalsIgnoreCase(t.via());
        PqGroupMatrix.Result g = probe.measureGroups(t.domain(), t.port(), viaProxy, null, to, GROUPS_BUDGET_MS, t.tls13());
        PqDeepFacts.Nodes n = nodes ? probe.measureNodes(t.domain(), t.port(), t.useProxy(), to, NODES_BUDGET_MS) : null;
        return new Measured(g, n, ISO.format(Instant.now()));
    }

    /** Sonucu yazar (yalnız üç derin sütun). */
    public void store(String domain, Measured m) {
        String nodesJson = m.nodes() == null ? null : m.nodes().json();
        if (nodesJson != null && nodesJson.length() > 8000) nodesJson = null;   // ayrıştırıcı tavanı — asla kesik JSON
        String groupsJson = m.groups().json();
        latestRepo.writePqDeep(domain, groupsJson.length() <= PqGroupMatrix.MAX_JSON_CHARS ? groupsJson : null,
                nodesJson, m.measuredAt());
    }

    /** Saklanan derin ölçümün hazırlık gerçekleri (okunamaz → yok). */
    public PqcReadiness.Deep deepOf(String domain, Instant now) {
        try {
            for (Object[] r : latestRepo.findPqDeepRows(List.of(domain))) {
                return PqDeepFacts.deep((String) r[1], (String) r[2], (String) r[3], now);
            }
        } catch (RuntimeException e) {
            log.debug("Derin PQ önceki ölçüm okunamadı: {}", e.getClass().getSimpleName());
        }
        return PqcReadiness.Deep.NONE;
    }

    /**
     * Kart listesi önbelleğini düşürür (hazırlık hükmü değiştiyse). Ağır tam düşürme değil: yalnız {@code cert-latest}
     * (TLS profil işiyle aynı desen).
     */
    public boolean evictLatestList() {
        try {
            Cache c = cacheManager == null ? null : cacheManager.getCache("cert-latest");
            if (c == null) return false;
            c.clear();
            return true;
        } catch (RuntimeException e) {
            log.debug("Derin PQ: kart önbelleği düşürülemedi: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    public boolean enabled() {
        try {
            return appSettings.getBoolean(KEY_ENABLED, true);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public boolean nodesEnabled() {
        try {
            return appSettings.getBoolean(KEY_NODES, false);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
