package com.sitemonitor.service.techerror;

import com.sitemonitor.model.TechErrorChannel;
import com.sitemonitor.model.TechErrorTeamTemplate;
import com.sitemonitor.repository.TechErrorChannelRepository;
import com.sitemonitor.repository.TechErrorTeamTemplateRepository;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.StandaloneMonitorDeletionBackfill;
import com.sitemonitor.service.techerror.TechErrorTemplate.Field;
import com.sitemonitor.service.techerror.TechErrorTemplate.Section;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TEK SEFERLİK şablon göçü (2026-12-25; kullanıcı isteği: "kesinti kaynaklı teknik hata adedi de anormal artış gösteren
 * hatalar üzerinden otomatik olarak beslenmeli"). MEVCUT kanal şablonlarında ve takım şablon kütüphanesi kayıtlarında
 * {@code outage-errors} alanı hâlâ BİREBİR varsayılansa (sayı, formülsüz, varsayılan TR / EN etiket, {@code skip_if_no} =
 * {@code had-outage}, açıklama / hedef / yön yok) ve şablonda kesinti sorusunu soran bir anomali bölümü varsa alana
 * {@link TechErrorTemplate#ISSUE_SUM} hesabı eklenir: değer, kesinti kaynaklı işaretlenen konuların teknik hata adetlerinin
 * toplamıdır ({@link TechErrorCalc#issueSum}).
 *
 * <p>Dokunulmaz: ekibin değiştirdiği alan (etiket, açıklama, tür, bağlı soru, hedef), kesinti sorusu sormayan şablon.
 * Açılmış / gönderilmiş raporlar DEĞİŞMEZ (şablonun kopyasını taşırlar; taslak "şablonun son hâlini uygula" ile alır — elle
 * girilen değer hesaplanan toplamla değişir ve onayda "yeniden hesaplanan" sayısında söylenir). Kesinti cümlesi göçü
 * ({@link TechErrorOutageSentenceMigration}) tamamlanmadan koşmaz — zincir: oran → özet gömme → SLA → adetler → anomali
 * soruları → kesinti cümlesi → bu. Açılış yolunda değil: açılıştan 13 dk sonra, saatte bir, kendi kilidi altında; nişan kilit
 * İÇİNDE yeniden okunur ve yalnız TÜM kanallar ve kütüphane kayıtları işlendiyse yazılır (dönüşüm tekrar uygulanınca değişiklik
 * üretmez). Kanal {@code saveTemplate(…, null, "SiteMonitor")} (koşullu, sürüm geçmişinde yeni sürüm), kütüphane kaydı kesinti
 * cümlesi göçüyle AYNI yolla ({@link #migrateLibrary}) yazılır. Eski bir pod {@code issue_sum} hesabını bilmez (hoşgörülü okuma
 * düşürür) — alan orada elle girilen sayı olur; veri kaybı yok.
 */
@Slf4j
@Service
public class TechErrorOutageErrorsSumMigration {

    /** Nişan anahtarı — yayından sonra DEĞİŞTİRİLMEZ. */
    static final String KEY = "2026-12-25-tech-error-outage-errors-sum";
    static final String ACTOR = "SiteMonitor";
    static final String LOCK = "tech-error-outage-errors-sum-migration";
    static final int MAX_ATTEMPTS = 24;
    static final String FIELD = "outage-errors";
    static final String OUTAGE_FIELD = "had-outage";
    /** Bu sürüm öncesi varsayılan etiketler — birebir kopya (kehanet: bugünkü varsayılandan TÜRETİLMEZ). */
    static final String OLD_LABEL_TR = "Kesinti kaynaklı teknik hata adedi";
    static final String OLD_LABEL_EN = "Technical errors caused by outages";

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final TechErrorChannelRepository channels;
    private final TechErrorReportService service;
    private final TechErrorTeamTemplateRepository library;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<SchedulerService> scheduler;
    private final AtomicInteger failures = new AtomicInteger();

    public TechErrorOutageErrorsSumMigration(TechErrorChannelRepository channels, TechErrorReportService service,
                                             TechErrorTeamTemplateRepository library, JdbcTemplate jdbc,
                                             ObjectProvider<SchedulerService> scheduler) {
        this.channels = channels;
        this.service = service;
        this.library = library;
        this.jdbc = jdbc;
        this.scheduler = scheduler;
    }

    @Scheduled(initialDelayString = "${site.monitor.tech-error.outage-errors-sum-migration.initial-delay-ms:780000}", fixedDelay = 3_600_000L)
    public void run() {
        if (failures.get() >= MAX_ATTEMPTS) return;
        // Sıra: önce kesinti cümlesi göçü (zincirin son halkası) — nişanı yoksa ya da okunamıyorsa bu tur beklenir
        if (!Boolean.TRUE.equals(marker(TechErrorOutageSentenceMigration.KEY))) return;
        if (done()) return;
        SchedulerService s = scheduler.getIfAvailable();
        if (s == null) return;
        try {
            if (s.callWithSchedulerLock(LOCK, this::migrateLocked).isPresent()) failures.set(0);
        } catch (RuntimeException e) {
            int n = failures.incrementAndGet();
            if (n >= MAX_ATTEMPTS) {
                log.error("Teknik hata raporu kesinti adedi toplamı göçü {} denemede tamamlanamadı — bu pod denemeyi bırakıyor (nişan yazılmadı)", n, e);
            } else {
                log.warn("Teknik hata raporu kesinti adedi toplamı göçü başarısız (bir saat sonra yeniden denenecek): {}", e.toString());
            }
        }
    }

    /** Nişan var mı: true / false; okunamazsa null. */
    Boolean marker(String key) {
        try {
            jdbc.execute(StandaloneMonitorDeletionBackfill.MARKERS_DDL);
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM schema_patch_markers WHERE patch_key = ?", Integer.class, key);
            return n != null && n > 0;
        } catch (RuntimeException e) {
            log.debug("Kesinti adedi toplamı göçü nişanı okunamadı ({}): {}", key, e.getMessage());
            return null;
        }
    }

    boolean done() {
        return !Boolean.FALSE.equals(marker(KEY));
    }

    Integer migrateLocked() {
        if (done()) return 0;
        int changed = 0;
        for (TechErrorChannel ch : channels.findAll()) {
            for (int attempt = 1; ; attempt++) {
                TechErrorChannel cur = channels.findById(ch.getId()).orElse(null);
                if (cur == null) break;
                Optional<Template> next = migrate(TechErrorTemplate.fromStored(cur.getTemplateJson()));
                if (next.isEmpty()) break;
                try {
                    service.saveTemplate(cur.getId(), cur.getTemplateVersion(), next.get(), null, ACTOR);
                    changed++;
                    break;
                } catch (NoSuchElementException e) {
                    break;                                                // okuma ile kayıt arasında silindi
                } catch (OptimisticLockingFailureException e) {
                    if (attempt >= 3) throw e;
                }
            }
        }
        int entries = migrateLibrary();
        jdbc.update("INSERT INTO schema_patch_markers (patch_key, applied_at, rows_affected) VALUES (?, ?, ?)",
                KEY, ISO.format(Instant.now()), changed + entries);
        log.info("Teknik hata raporu kesinti adedi toplamı göçü tamamlandı: {} kanal şablonu, {} kütüphane kaydı güncellendi", changed, entries);
        return changed + entries;
    }

    /**
     * Takım şablon kütüphanesi — kesinti cümlesi göçüyle ({@link TechErrorOutageSentenceMigration#migrateLibrary}) AYNI yol:
     * okunamayan kayıt atlanır (sistem şablonuna düşülmez), yazım KOŞULLU (okunan sürümle, sürüm +1, "son güncelleyen"
     * {@value #ACTOR}), arada ekip kaydettiyse yeniden okunur (≤ 3), sonra hata (nişan yazılmaz).
     */
    int migrateLibrary() {
        if (library == null) return 0;
        int changed = 0;
        for (TechErrorTeamTemplateRepository.MigrationRow row : library.findMigrationRows()) {
            for (int attempt = 1; ; attempt++) {
                TechErrorTeamTemplate cur = library.findById(row.getId()).orElse(null);
                if (cur == null) break;                                   // okuma ile yazım arasında silindi
                Optional<Template> stored = TechErrorTemplate.readStored(cur.getTemplateJson());
                if (stored.isEmpty()) {
                    log.warn("Teknik hata raporu kesinti adedi toplamı göçü: kütüphane şablonu #{} okunamadı, atlandı", cur.getId());
                    break;
                }
                Optional<Template> next = migrate(stored.get());
                if (next.isEmpty()) break;
                if (library.migrateTemplate(cur.getId(), cur.getVersion(), TechErrorTemplate.toJson(next.get()),
                        Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS), ACTOR) > 0) {
                    changed++;
                    break;
                }
                if (attempt >= 3) throw new OptimisticLockingFailureException("tech_error_team_template migration race #" + cur.getId());
            }
        }
        return changed;
    }

    // ── Saf dönüşüm ──────────────────────────────────────────────────────────────────────────────────

    /** Alan hâlâ bu sürüm öncesi varsayılan mı (birebir): sayı, formülsüz, varsayılan etiket, kesinti sorusuna bağlı, ek yok. */
    static boolean isOldDefault(Field f) {
        return f != null && FIELD.equals(f.id()) && "number".equals(f.type()) && f.calc() == null
                && (OLD_LABEL_TR.equals(f.label()) || OLD_LABEL_EN.equals(f.label()))
                && OUTAGE_FIELD.equals(f.skipIfNo()) && f.hint() == null && f.target() == null && f.better() == null;
    }

    /** Şablonda kesinti sorusunu soran bir anomali bölümü var mı. */
    static boolean asksOutage(Template t) {
        for (Section s : t.sections()) if ("issues".equals(s.kind()) && s.opts().askOutage()) return true;
        return false;
    }

    /**
     * Şablonu dönüştürür; değişecek bir şey yoksa boş. Saf: sorgu yok, girdi değişmez. Tekrar uygulanınca boş döner (alanın
     * artık hesabı var).
     */
    static Optional<Template> migrate(Template t) {
        if (t == null || !asksOutage(t)) return Optional.empty();
        List<Section> sections = new ArrayList<>(t.sections());
        for (int i = 0; i < sections.size(); i++) {
            Section s = sections.get(i);
            if (!"metrics".equals(s.kind()) || s.fields() == null) continue;
            List<Field> fields = new ArrayList<>(s.fields());
            for (int j = 0; j < fields.size(); j++) {
                if (!FIELD.equals(fields.get(j).id())) continue;
                if (!isOldDefault(fields.get(j))) return Optional.empty();
                fields.set(j, fields.get(j).withCalc(TechErrorTemplate.Calc.issueSum()));
                sections.set(i, s.withFields(List.copyOf(fields)));
                Template next = new Template(t.lang(), t.title(), List.copyOf(sections));
                if (TechErrorTemplate.toJson(next).length() > TechErrorTemplate.MAX_JSON_CHARS) {
                    log.warn("Teknik hata raporu kesinti adedi toplamı göçü: şablon 64 KB sınırını aşacağı için dönüştürülmedi");
                    return Optional.empty();
                }
                return Optional.of(next);
            }
        }
        return Optional.empty();
    }
}
