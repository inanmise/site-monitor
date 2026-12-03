package com.sitemonitor.service.certexpiry;

import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.StandaloneMonitorDeletionBackfill;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TEK SEFERLİK doldurma (2026-12-03, S1 madde 1 "son bilinen bitiş"): {@code latest_checks.last_ok_*} kolonları bu
 * sürümle geldi; o ana kadarki satırlarda boştur. Başarılı son kontrolü olan satır kendi değerlerinden (tek toplu UPDATE),
 * son kontrolü HATALI olan satır {@code certificate_checks}'teki en yeni başarılı satırdan (alan adı başına indeksli tek
 * okuma, {@code idx_cc_domain_ts}) doldurulur. Sonraki her başarılı kontrol zaten yazar — iş yalnız geçmişi taşır.
 *
 * <p><b>Ne zaman:</b> açılış yolunda değil — açılıştan 4 dk sonra, 10 dk'da bir, kendi {@code scheduler_lock} kilidi altında;
 * nişan kilit İÇİNDE yeniden okunur ve yalnız iş hatasız bitince yazılır. Yazımlar koşulludur ({@code last_ok_not_after IS
 * NULL}): arada başarılı kontrolün yazdığı değer ezilmez. Bir tur en çok {@link #BATCH} hatalı satıra bakar; fazlası varsa
 * nişan yazılmaz, sonraki tur sürdürür (alan adı imleci). Pod başına en çok {@link #MAX_ATTEMPTS} başarısız tur.
 *
 * <p>Bilinen dar pencere: hatalı bir kontrolün {@code saveResult}'ı satırı okuyup yazdığı milisaniyelerde bu iş aynı satırı
 * doldurursa kontrolün tam varlık yazımı kolonları yeniden boşaltabilir; satır sonraki başarılı kontrolde dolar.
 */
@Slf4j
@Service
public class CertLastKnownBackfill {

    /** Nişan anahtarı — yayından sonra DEĞİŞTİRİLMEZ. */
    public static final String KEY = "2026-12-03-cert-last-known-backfill";
    static final String LOCK = "cert-last-known-backfill";
    static final int MAX_ATTEMPTS = 24;
    /** Tek turda en çok bu kadar hatalı satır (her biri tek indeksli okuma). */
    static final int BATCH = 500;
    /** Her ifadenin sorgu zaman aşımı (sn). */
    static final int QUERY_TIMEOUT_SECONDS = 15;

    /**
     * Elle yüklenen sertifika (via=upload) ağ ucu değildir — "son bilinen bitiş" ona yazılmaz (S1 inceleme L10; kaydetme
     * yolu da yazmaz). {@code via} NULL = ağ satırı.
     */
    static final String NOT_UPLOAD = "(via IS NULL OR via <> 'upload')";

    /** Başarılı son kontrolü olan satırlar: kendi bitiş / parmak izi / anı (koşullu, tek ifade). */
    static final String SQL_FILL_FROM_SELF =
            "UPDATE latest_checks SET last_ok_not_after = not_after, last_ok_fingerprint = fingerprint, "
            + "last_ok_checked_at = checked_at "
            + "WHERE last_ok_not_after IS NULL AND not_after IS NOT NULL AND (status IS NULL OR status <> 'error') AND "
            + NOT_UPLOAD;

    /** Hatalı son kontrollü, henüz doldurulmamış satırlar — alan adı imleciyle sayfalı. */
    static final String SQL_ERROR_ROWS =
            "SELECT domain FROM latest_checks WHERE last_ok_not_after IS NULL AND status = 'error' AND " + NOT_UPLOAD
            + " AND domain > ? ORDER BY domain FETCH FIRST " + (BATCH + 1) + " ROWS ONLY";

    /**
     * Alan adının en yeni başarılı geçmiş satırı — "Performance rules" MAX biçimi (S1 inceleme M2): iç sorgu en yeni başarılı
     * anı {@code domain IN (?, ?)} + {@code ORDER BY domain DESC, checked_at DESC} ile bulur (genel / generic planda da
     * {@code idx_cc_domain_ts} sırası; {@code idx_cc_checked_at} üzerinde geriye tarama + {@code domain} süzgeci DEĞİL), dış
     * sorgu o an + alan adı eşitliğiyle tek satırı alır, aynı saniyedeki eşitlikte büyük {@code id}. Parametreler: alan adı ×3.
     */
    static final String SQL_LAST_OK =
            "SELECT c.not_after, c.fingerprint, c.checked_at FROM certificate_checks c "
            + "WHERE c.domain = ? AND c.not_after IS NOT NULL AND (c.status IS NULL OR c.status <> 'error') "
            + "AND c.checked_at = (SELECT x.checked_at FROM certificate_checks x WHERE x.domain IN (?, ?) "
            + "AND x.not_after IS NOT NULL AND (x.status IS NULL OR x.status <> 'error') "
            + "ORDER BY x.domain DESC, x.checked_at DESC FETCH FIRST 1 ROWS ONLY) "
            + "ORDER BY c.id DESC FETCH FIRST 1 ROWS ONLY";

    /** Bir turun en uzun süresi (ms) — aşılırsa kalan alan adları sonraki tura (imleç). */
    static final long ROUND_BUDGET_MS = 240_000L;

    static final String SQL_FILL_ONE =
            "UPDATE latest_checks SET last_ok_not_after = ?, last_ok_fingerprint = ?, last_ok_checked_at = ? "
            + "WHERE domain = ? AND last_ok_not_after IS NULL";

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final JdbcTemplate jdbc;
    private final ObjectProvider<SchedulerService> scheduler;
    private final AtomicInteger failures = new AtomicInteger();
    private volatile boolean markerSeen;
    /** Bu pod'daki imleç (bir sonraki tur buradan sürdürür). */
    private volatile String cursor = "";

    public CertLastKnownBackfill(JdbcTemplate jdbc, ObjectProvider<SchedulerService> scheduler) {
        JdbcTemplate t = new JdbcTemplate(jdbc.getDataSource());
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.jdbc = t;
        this.scheduler = scheduler;
    }

    @Scheduled(initialDelayString = "${site.monitor.cert.last-known-backfill.initial-delay-ms:240000}", fixedDelay = TICK_MS)
    public void run() {
        if (failures.get() >= MAX_ATTEMPTS) return;
        if (done()) return;
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null) return;
        // Uzun gövde paylaşılan 8 iş parçacıklı zamanlayıcı havuzunda değil, pod'un yan iş koşucusunda (S1 inceleme L6);
        // kilit ve nişan kuralı aynı. Koşucu yoksa (elle kurulan testler) gövde burada koşar.
        Runnable body = () -> runLocked(s);
        if (!s.offloadSideJob(com.sitemonitor.service.schedule.SideJob.fixedDelay(LOCK, TICK_MS, body))) body.run();
    }

    /** Tur aralığı (ms). */
    static final long TICK_MS = 600_000L;

    /** Kilit altında bir tur + başarısızlık sayımı. */
    void runLocked(SchedulerService s) {
        if (failures.get() >= MAX_ATTEMPTS || done()) return;
        try {
            if (s.callWithSchedulerLock(LOCK, this::fillLocked).isPresent()) failures.set(0);
        } catch (RuntimeException e) {
            int n = failures.incrementAndGet();
            if (n >= MAX_ATTEMPTS) {
                log.error("Son bilinen bitiş doldurması {} denemede tamamlanamadı — bu pod denemeyi bırakıyor (nişan yazılmadı)", n, e);
            } else {
                log.warn("Son bilinen bitiş doldurması başarısız (10 dk sonra yeniden denenecek): {}", e.toString());
            }
        }
    }

    /** Nişan yazılmış mı; okunamazsa "evet" (bu tur koşmaz, sonraki tur yeniden bakar). */
    boolean done() {
        if (markerSeen) return true;
        try {
            jdbc.execute(StandaloneMonitorDeletionBackfill.MARKERS_DDL);
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM schema_patch_markers WHERE patch_key = ?", Integer.class, KEY);
            boolean seen = n != null && n > 0;
            if (seen) markerSeen = true;
            return seen;
        } catch (RuntimeException e) {
            log.debug("Son bilinen bitiş doldurma nişanı okunamadı: {}", e.getMessage());
            return true;
        }
    }

    /** Kilit altında bir tur; dönüş: doldurulan satır sayısı. Hata satırları bitince nişan yazılır. */
    Integer fillLocked() {
        if (done()) return 0;
        int filled = jdbc.update(SQL_FILL_FROM_SELF);
        List<String> rows = jdbc.queryForList(SQL_ERROR_ROWS, String.class, cursor == null ? "" : cursor);
        boolean more = rows.size() > BATCH;
        List<String> batch = more ? rows.subList(0, BATCH) : rows;
        long deadline = System.currentTimeMillis() + ROUND_BUDGET_MS;
        int skipped = 0;
        for (String domain : batch) {
            if (domain == null) continue;
            if (System.currentTimeMillis() > deadline) { more = true; break; }   // süre doldu: kalanlar sonraki turda
            // Alan adı başına yakalama (S1 inceleme M2): tek bir alan adının okunamaması (zaman aşımı, bozuk veri) turu
            // düşürüp imleci aynı yerde bırakıyor, 24 denemeden sonra nişanı hiç yazdırmıyordu. Atlanan satır sonraki başarılı
            // kontrolde zaten dolar.
            try {
                List<Map<String, Object>> ok = jdbc.queryForList(SQL_LAST_OK, domain, domain, domain);
                if (!ok.isEmpty()) {
                    Map<String, Object> r = ok.get(0);
                    filled += jdbc.update(SQL_FILL_ONE, str(r.get("not_after")), str(r.get("fingerprint")), str(r.get("checked_at")), domain);
                }
            } catch (RuntimeException e) {
                skipped++;
                log.warn("Son bilinen bitiş doldurması bir alan adını atladı ({}): {}", domain, e.getClass().getSimpleName());
            }
            cursor = domain;
        }
        if (skipped > 0) log.warn("Son bilinen bitiş doldurması: bu turda {} alan adı okunamadı ve atlandı", skipped);
        if (more) {
            log.info("Son bilinen bitiş doldurması: bu turda {} satır, kalanlar sonraki turda", filled);
            return filled;
        }
        jdbc.update("INSERT INTO schema_patch_markers (patch_key, applied_at, rows_affected) VALUES (?, ?, ?)",
                KEY, ISO.format(Instant.now()), filled);
        markerSeen = true;
        log.info("Son bilinen bitiş doldurması tamamlandı — {} satır", filled);
        return filled;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
