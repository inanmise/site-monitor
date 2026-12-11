package com.sitemonitor.service.schema;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Filtrelenen alanlara eksik indeksler — AÇILIŞI BEKLETMEDEN kurulur (2026-10-08, ürün sahibi isteği: "filtrelediğim
 * alanlarda eksik index var mı kontrol et"; kural: "yapılan işlemler mevcudu bozmasın").
 *
 * <p><b>Neden {@code applySchemaPatches()} içinde değil:</b> yamalar ApplicationReadyEvent'te SENKRON koşar ve pod bu
 * sürede {@code REFUSING_TRAFFIC}'tir. Startup probe bütçesi ~300 sn (helm values), dağıtım {@code --atomic --wait
 * --timeout 10m}. {@code CREATE INDEX CONCURRENTLY} yazmaları kilitlemez ama tabloyu iki kez tarar ve açık işlemleri
 * bekler; milyonlarca satırlık {@code uptime_checks} / {@code audit_log} / {@code activity_log} üzerinde bir düzine
 * indeks açılışı dakikalarca uzatabilir. Probe pod'u yarıda öldürürse indeks INVALID kalır ve {@code IF NOT EXISTS}
 * onu bir daha KURMAZ (sessiz kayıp); süre aşılırsa {@code --atomic} sürümü geri alır. Bu yüzden:
 * <ul>
 *   <li><b>PostgreSQL:</b> açılışta hiçbir şey kurulmaz. Pod trafiğe HAZIR olduktan SONRA tek bir daemon iş parçacığı
 *       ({@link #startInBackground()}) indeksleri sırayla {@code CONCURRENTLY} kurar. Oturum bağlantı havuzunun DIŞINDA
 *       açılır (dakikalar süren DDL havuzdan bağlantı yemesin, Hikari sızıntı uyarısı — 60 sn — düşmesin).</li>
 *   <li><b>Pod'lar arası tek kurucu:</b> oturum düzeyi advisory lock ({@link #LOCK_KEY}, yama kilidinden AYRI); kilit
 *       doluysa en fazla {@link #LOCK_WAIT_MS} beklenir. Her indeksten önce başka bir pod'un açılış yamalarını koşup
 *       koşmadığına bakılır ({@link SchemaPatchRunner#LOCK_KEY} başkasındaysa beklenir): o pod'un senkron yamaları aynı
 *       tabloda bizim CONCURRENTLY kurulumumuzu beklemesin (SHARE UPDATE EXCLUSIVE kendisiyle çakışır).</li>
 *   <li><b>Kendini onarır:</b> yarıda kalmış (pod öldü, iptal edildi) INVALID indeks bir sonraki açılışta düşürülüp
 *       yeniden kurulur; başka bir oturumun ŞU AN kurduğu indekse ({@code pg_stat_progress_create_index}) dokunulmaz.
 *       Kurulum hata verirse geride kalan INVALID indeks hemen düşürülür (yazımlarda boşuna bakım yükü olmasın) ve
 *       {@link #RETRY_DELAY_MS} sonra bir kez daha denenir (geçici kilitlenme); yine olmazsa sonraki açılış dener.</li>
 *   <li><b>PostgreSQL dışı (testlerdeki H2):</b> taşınabilir yedek DDL açılışta, normal yama gibi senkron koşar
 *       ({@link #applyFallbacks}); PG'ye özgü (fonksiyonel / kısmi) indekslerin yedeği yoktur.</li>
 * </ul>
 * İndeks yalnız okuma planını hızlandırır: kurulana kadar sorgular bugünkü gibi (indekssiz) çalışır, sonuçları değişmez.
 * Mevcut hiçbir indeks düşürülmez ya da yeniden adlandırılmaz.
 *
 * <p><b>Yeni indeks eklemek:</b> {@link #CATALOG}'a {@code CREATE INDEX CONCURRENTLY IF NOT EXISTS <ad> ON <tablo>(…)}
 * dizgesi olarak ekleyin (düz dizge — postgres-it kaynağı tarayıp adı geçen her indeksin kurulduğunu doğrular). Kapı:
 * {@code DeferredIndexBuilderTest}, {@code DeferredIndexFallbackH2Test}, {@code SchemaPatchPostgresTest}.
 */
public final class DeferredIndexBuilder {

    private static final Logger log = LoggerFactory.getLogger(DeferredIndexBuilder.class);

    /**
     * Advisory lock anahtarı — "SMIDXBLD" baytları; yama kilidinden ({@link SchemaPatchRunner#LOCK_KEY}) ayrı. İndeks bakım
     * işleri ({@link RedundantIndexCleanup}, {@link IndexBloatMaintenance}, 2026-11-06) AYNI kilidi alır: indeks DDL'i
     * yapan bu üç iş hiçbir zaman aynı anda koşmaz.
     */
    public static final long LOCK_KEY = 0x534D_4944_5842_4C44L;
    /** Başka bir pod kurarken en fazla bu kadar beklenir (sonra bu açılışta vazgeçilir; sonraki açılış yeniden dener). */
    static final long LOCK_WAIT_MS = 30L * 60_000;
    /** Başka bir pod açılış yamalarını koşarken bir sonraki indekse geçmeden en fazla bu kadar beklenir. */
    static final long PATCH_YIELD_MS = 10L * 60_000;
    static final long POLL_MS = 5_000;
    /**
     * Başarısız kurulumlar bu kadar sonra BİR KEZ daha denenir: geçici nedenler (aynı tabloda eşzamanlı ANALYZE / başka
     * pod'un DDL'i ile kilitlenme, 40P01) pod haftalarca yeniden başlamasa da indeksi kalıcı olarak eksik bırakmasın.
     */
    static final long RETRY_DELAY_MS = 60_000;

    /**
     * Denetim zincirinin yeniden başlatılması (2026-10-23, inceleme F7): en eski {@code AUDIT_CHAIN_RESTART} satırından SONRA
     * (id) ama onun seq'inin ALTINA (hatalı uç sorgusunun seq 1'i) son {@link #OLD_WRITER_QUIET_MS} içinde satır yazıldı mı.
     * Yazıldıysa hatalı kodu taşıyan eski (20.168.0) bir pod hâlâ çalışıyor: {@code ux_audit_seq} kurulursa onun ikinci
     * seq-1 yazımı tekil ihlale düşer ve kaydı (pod'la birlikte silinen) fallback dosyasına gider. Açılış kurulumu bu
     * durumda indeksi ATLAR; {@code AuditChainRestartJob} AYNI sorguyla bekler ve sonra yalnız bu indeksi kurar. Yeniden
     * başlatma satırı yoksa alt sorgular NULL → 0. Tek parametre: şimdi − {@link #OLD_WRITER_QUIET_MS} (ISO, UTC). Seçici
     * koşul {@code event_time >= ?} ({@code idx_audit_event_time}, son 10 dk). {@code 'AUDIT_CHAIN_RESTART'} =
     * {@code AuditService.EVENT_CHAIN_RESTART} (H2 testi sorguyu gerçek satırlarla koşar).
     */
    public static final String SQL_AUDIT_SEQ_OLD_WRITER_RECENT = "SELECT COUNT(*) FROM audit_log a WHERE a.event_time >= ?"
            + " AND a.id > (SELECT r.id FROM audit_log r WHERE r.event_type = 'AUDIT_CHAIN_RESTART' AND r.seq IS NOT NULL"
            + " ORDER BY r.seq FETCH FIRST 1 ROWS ONLY)"
            + " AND a.seq < (SELECT r.seq FROM audit_log r WHERE r.event_type = 'AUDIT_CHAIN_RESTART' AND r.seq IS NOT NULL"
            + " ORDER BY r.seq FETCH FIRST 1 ROWS ONLY)";
    public static final long OLD_WRITER_QUIET_MS = 10 * 60_000L;
    /** Kurulumdan önce sorulan bekçiler: indeks adı → sayım sorgusu (parametre: {@code since}); &gt; 0 → bu koşuda atla. */
    static final java.util.Map<String, String> BUILD_GUARDS = java.util.Map.of("ux_audit_seq", SQL_AUDIT_SEQ_OLD_WRITER_RECENT);
    private static final java.time.format.DateTimeFormatter GUARD_ISO =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(java.time.ZoneOffset.UTC);

    /**
     * Bir ertelenmiş indeks: PostgreSQL DDL'i (CONCURRENTLY + IF NOT EXISTS) ve PostgreSQL dışı için yedek DDL
     * ({@code null} = PG'ye özgü, H2'de kurulmaz).
     */
    public record Spec(String name, String table, String postgresDdl, String fallbackDdl) {

        private static final Pattern PG_DDL = Pattern.compile(
                "(?i)^CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+CONCURRENTLY\\s+IF\\s+NOT\\s+EXISTS\\s+(\\w+)\\s+ON\\s+(\\w+)\\s*\\(.+");

        public Spec {
            if (name == null || table == null || postgresDdl == null) throw new IllegalArgumentException("eksik indeks tanımı");
        }

        /** Her iki veritabanında aynı indeks: yedek = PostgreSQL DDL'inin CONCURRENTLY'siz hâli. */
        static Spec portable(String postgresDdl) {
            return parse(postgresDdl, postgresDdl.replaceFirst("(?i)\\s+CONCURRENTLY\\s+", " "));
        }

        /** Yalnız PostgreSQL (fonksiyonel / kısmi indeks): H2'de kurulmaz. */
        static Spec postgresOnly(String postgresDdl) {
            return parse(postgresDdl, null);
        }

        /** PostgreSQL'e özgü ek (ör. INCLUDE) taşıyan indeks: H2'de verilen sade hâli kurulur. */
        static Spec withFallback(String postgresDdl, String fallbackDdl) {
            return parse(postgresDdl, fallbackDdl);
        }

        static Spec parse(String postgresDdl, String fallbackDdl) {
            Matcher m = PG_DDL.matcher(postgresDdl.trim());
            if (!m.matches()) {
                throw new IllegalArgumentException("Ertelenmiş indeks CREATE INDEX CONCURRENTLY IF NOT EXISTS olmalı: " + postgresDdl);
            }
            return new Spec(m.group(1).toLowerCase(Locale.ROOT), m.group(2).toLowerCase(Locale.ROOT), postgresDdl, fallbackDdl);
        }
    }

    /**
     * 2026-10-08 indeks denetiminin eklediği indeksler (koddan okunan sorgu yollarına göre; EXPLAIN'siz). Sıra = kurulum
     * sırası: önce sıcak yollar. NOC teslim izinin indeksi küçük tabloda olduğu için {@code NocSchemaPatches}'te.
     */
    public static final List<Spec> CATALOG = List.of(
            // ── SICAK ──
            // UptimeCheckRepository.findLatestPerDomainPort: LATERAL (… WHERE u.domain = i.domain ORDER BY u.checked_at
            // DESC LIMIT 1). idx_uc_domain_port_checked(domain, port, checked_at) sorguda port olmadığından sıralamaya
            // hizmet etmez → envanterdeki her alan adı için tüm geçmiş taranıp sıralanıyordu.
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_uc_domain_checked ON uptime_checks(domain, checked_at)"),
            // pagespeed_checks: checked_at tek başına hiç indekslenmemişti (diğer bütün kontrol tablolarında var) — filo
            // sparkline'ları (MonitorSparklineService), saatlik/günlük rollup (WHERE checked_at >= ? AND < ?) ve retention.
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ps_checked_at ON pagespeed_checks(checked_at)"),
            // ActivityLogRepository.findRecentForMonitor (monitor_type = ? AND monitor_id = ? ORDER BY activity_time DESC)
            // ve statusSequence (… AND activity_time >= ?) — idx_act_type_mon zamanı taşımıyordu.
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_act_type_mon_time ON activity_log(monitor_type, monitor_id, activity_time)"),
            // Alarm geçmişi zenginleştirmesi: domain IN (…) + created_at aralığı / sırası, alan adı + tip gruplu
            // (countRecentByDomainAndType, summarizeHistoryByDomainAndType, findSignatureTimeline,
            // findByDomainOrderByCreatedAtDesc). INCLUDE (resolved_at): özet sorgusu (MAX(resolved_at)) yalnız indeksten
            // okunur — INCLUDE PostgreSQL'e özgü, H2'de sade hâli.
            Spec.withFallback(
                    "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ae_domain_type_created ON alert_events(domain, alert_type, created_at) INCLUDE (resolved_at)",
                    "CREATE INDEX IF NOT EXISTS idx_ae_domain_type_created ON alert_events(domain, alert_type, created_at)"),
            // ScriptedCheckRepository.monitorIdsWithSuccess: SELECT DISTINCT monitor_id WHERE ok = true — senaryo listesi
            // her istekte tüm kontrol serisini tarıyordu. Kısmi indeks (yalnız başarılı satırlar) PostgreSQL'e özgü.
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_sc_success_monitor ON scripted_checks(monitor_id) WHERE ok = true"),
            // ── ILIK ──
            // Kişinin kendi denetim kaydı / giriş geçmişi: LOWER(a.actor) = :actor (findOwnFiltered, findOwnLogins,
            // findLatestOwnLogin, findDistinctLoginUserAgents, findLoginStatEventsForActor) — idx_audit_actor ham kolonda
            // olduğu için LOWER(...) ifadesine hizmet etmez. Fonksiyonel indeks PostgreSQL'e özgü.
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_audit_lower_actor_type_time ON audit_log(lower(actor), event_type, event_time)"),
            // PushLogQueryService → findByBatchIdOrderByIdAsc (teslimat günlüğü ayrıntısı, aynı toplu isteğin satırları).
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_push_batch ON user_push_deliveries(batch_id)"),
            // Push geçmişim + teslimat günlüğü süzgeci: LOWER(d.username) = LOWER(:username) [+ created_at >= :since]
            // (myHistory, myStatusCounts, mySummarizedCount, search, findStormNoticeRowsForViewer). PostgreSQL'e özgü.
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_push_lower_user_created ON user_push_deliveries(lower(username), created_at)"),
            // MonitorChangeLogRepository.lastActiveChange: resource_id IN (…) resource_kind'siz — idx_mchg_resource
            // (resource_kind, resource_id) önde resource_kind taşıdığından kullanılamıyordu. Sorgu DEĞİŞMEDİ.
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_mchg_resource_id ON monitor_change_log(resource_id)"),
            // Rollup'lar: durum sayfası 7 günlük kullanılabilirlik (day >= ? AND day < ?, tür süzgeçli, anahtarsız) ve
            // retention (day / hour_bucket < kesim). Birincil anahtar (monitor_type, monitor_key, …) bu aralığa hizmet etmez.
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_mcd_day ON monitor_check_daily(day)"),
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_mch_hour ON monitor_check_hourly(hour_bucket)"),
            // NotificationLogRepository.findByTriggerInOrderBySentAtDesc (haftalık erişilebilirlik giden mail arşivi):
            // trigger IN (…) ORDER BY sent_at DESC — (trigger) yerine (trigger, sent_at): süzgeç + sıra aynı indekste.
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_nl_trigger_sent ON notification_logs(trigger, sent_at)"),
            // pagespeed_resources retention / BREACH temizliği: keep_reason = 'BREACH' AND checked_at < ? — eşitlik önde,
            // aralık arkada (checked_at tek başına yerine; aynı sorguya daha dar hizmet eder).
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_psr_reason_checked ON pagespeed_resources(keep_reason, checked_at)"),
            // 2026-10-09 (performans): oturum kapısı (pasif + süpersede), ping (lastSeen) ve giriş UPPER(username) = UPPER(?)
            // ile arar; düz username indeksi bu ifadeye yaramaz → her istekte tam tablo taraması. İfade indeksi PG'ye özgü.
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_app_users_upper_username ON app_users(UPPER(username))"),
            // 2026-10-18 (R18 / E22 inceleme): kanal teknik hata raporu gönderim günlüğü — tech_error_channel_id = ? AND
            // trigger IN (…) ORDER BY id DESC (NotificationLogRepository.findTechErrorSendLog / countTechErrorSendLog). Kısmi
            // indeks yalnız kanala bağlı satırları taşır (tablonun küçük bir parçası); id DESC = indeksin geriye taranması.
            // H2'de sade hâli (kısmi indeks yok).
            Spec.withFallback(
                    "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_nl_te_channel ON notification_logs(tech_error_channel_id, id) WHERE tech_error_channel_id IS NOT NULL",
                    "CREATE INDEX IF NOT EXISTS idx_nl_te_channel ON notification_logs(tech_error_channel_id, id)"),
            // 2026-10-21 (çok pod — MP-17): OLAYSIZ push satırlarının (takım / doğrudan bildirim, fırtına push'u, karar satırı)
            // tekilliği. ux_push_event_phase_user NULL alert_event_id'yi kapsamaz (PostgreSQL'de NULL'lar farklıdır): iki pod
            // aynı anahtarı "var mı → ekle" ile aynı anda yazıp aynı push'u iki kez kuyruğa koyabiliyordu. Takım dahil
            // (fırtına karar satırı takım başına '-' kişisiyle yazılır). Hariç: TEST (aynı toplu istekte aynı kişi yinelenebilir)
            // ve OVERFLOW_SUMMARY (taşma özeti push-overflow kilidi altında; yarıda kalan özet yeniden yazılabilmeli).
            // created_at kesimi: bu sürümden ÖNCEKİ geçmiş satırlar (olası eski çiftler) indekse girmez — kurulumu
            // düşüremez, geçmiş silinmez. Tekil ihlal ekleme yolunda "zaten var" sayılır (UserPushService.insertEventless).
            // Kısmi + ifade indeksi PostgreSQL'e özgü (H2'de uygulama düzeyindeki ön kontrol).
            Spec.postgresOnly("CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS ux_push_eventless_key_user ON user_push_deliveries"
                    + "(dedupe_key, username, (COALESCE(team_id, 0))) WHERE alert_event_id IS NULL"
                    + " AND push_trigger NOT IN ('TEST', 'OVERFLOW_SUMMARY') AND created_at >= '2026-10-21'"),
            // 2026-10-22 (çok pod R1-B inceleme, CORE-6): karar bekleyen DNS değişiklikleri — tarama lideri her DNS turunun
            // başında change_state = 'PENDING' AND checked_at >= ? ORDER BY checked_at ile okur
            // (SchedulerService.requeuePendingDnsChanges). Kısmi indeks yalnız bekleyen (birkaç) satırı taşır; koşul SQL'de
            // düz metin olduğundan genel plan da kullanabilir. Kurulana dek sorgu checked_at dizininde son 3 saati tarar.
            // PostgreSQL'e özgü (H2'de kısmi indeks yok — aralık sorgusu aynı sonucu verir).
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_dnsr_pending ON dns_records(checked_at)"
                    + " WHERE change_state = 'PENDING'"),
            // 2026-10-23 (çok pod Sürüm 2a — MP-33): oturumsuz sorun bildirimi / istemci hatası uçlarının IP başına saatlik
            // sınırı artık pod belleğinden değil kalıcı satırlardan sayılır — source = ? AND ip_address = ? AND reported_at >= ?
            // (PersistedRowLimits.issueReports). Küçük tablo; kurulana dek idx_lir_reported_at aralığı taranır.
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_lir_ip_reported ON login_issue_reports(ip_address, reported_at)"),
            // 2026-10-23 (çok pod R2a · D2, MP-45): alan adı bitiş hatırlatması eşik başına TEK satır — gönderimden önce
            // eklenen SENDING satırının tekilliği (DomainExpiryReminderService.insertClaim; ihlal = "başka tur gönderiyor /
            // gönderdi"). Yalnız claim_token dolu satırlar (bu sürümün kodu yazar; 20.164 / 20.165.x hiç yazmaz): eski kodun
            // yazdığı satırlar — dağıtım gününden bağımsız, olası eski çiftler dahil — indeksin dışında, kurulum düşmez.
            // Kısmi indeks PostgreSQL'e özgü (H2'de uygulama düzeyindeki ön kontrol + pod içi değerlendirme kilidi).
            Spec.postgresOnly("CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS ux_der_mon_exp_thr ON domain_expiry_reminders"
                    + "(monitor_id, expiry_date, threshold_days) WHERE claim_token IS NOT NULL"),
            // 2026-10-22 (çok pod R2a-D1, MP-38): denetim zincirinin seq tekilliği — işlem içindeki denetim artık COMMIT
            // sonrası zincir kilidiyle yazılır (AuditService.deferToCommit); bu indeks yeni yazıcılar arasında olası bir
            // çatallanmayı veritabanında durdurur. Kapsam yalnız YENİ kodun zincir kilidi altında yazdığı satırlar
            // (seq_locked IS NOT NULL — eski sürüm pod'lar ve geçmiş satırlar bu kolonu hiç yazmaz): eski kodun olası çatalları
            // dağıtım gününden bağımsız olarak indeksin dışında kalır, kurulum düşmez, onarım işi gerekmez (tarih kesimi
            // KULLANILMAZ: dağıtım günü bilinmiyor, eski pod'lar o güne dek çatallı satır yazabilir). İhlal ekleme yolunda bir
            // kez yeniden okunup denenir (AuditService.appendLocked). PostgreSQL'e özgü (H2'de JVM kilidi + COMMIT sonrası yazım).
            Spec.postgresOnly("CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS ux_audit_seq ON audit_log(seq)"
                    + " WHERE seq_locked IS NOT NULL"),
            // dbquery_checks (11. tür, 2026-10-31): saatlik / günlük rollup (WHERE checked_at >= ? AND < ?), filo sparkline'ı
            // ve saklama budaması — entity indeksi (monitor_id, checked_at) zaman aralığına tek başına hizmet etmez.
            // SONA eklendi: katalog sırası testlerde konumla okunur.
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_dbqc_checked_at ON dbquery_checks(checked_at)"),
            // 2026-11-05 (aktivite zenginleştirmesi B): bir alarmın aktivite satırları (ALERT_* + 7/24) — alert_event_id = ?
            // ORDER BY activity_time. Kısmi indeks yalnız alarm / 7/24 satırlarını taşır (kontrol satırları tablonun büyük
            // kısmı, kolonları null). H2'de sade hâli.
            Spec.withFallback(
                    "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_act_alert ON activity_log(alert_event_id, activity_time) WHERE alert_event_id IS NOT NULL",
                    "CREATE INDEX IF NOT EXISTS idx_act_alert ON activity_log(alert_event_id, activity_time)"),
            // 2026-11-05 (aktivite zenginleştirmesi E): Kayıtlar → Aktivite süzgeçleri. Kapsamlı kullanıcının durum süzgeci
            // (team_id IN (…) AND result_status IN (…) AND activity_time aralığı / ORDER BY activity_time DESC) —
            // idx_act_team_time durumu taşımadığından takımın tüm satırları okunup süzülüyordu (ActivityFilter, sayım ve sayfa).
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_act_team_status_time ON activity_log(team_id, result_status, activity_time)"),
            // Hata nedeni süzgeci (failure_reason IN (…) [+ zaman]) — 365 günlük tabloda nedensiz satırlar dizine girmez
            // (kısmi; kolon yalnız başarısız kontrol satırlarında dolu). PostgreSQL'e özgü (H2'de zaman dizini + süzme).
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_act_reason_time ON activity_log(failure_reason, activity_time)"
                    + " WHERE failure_reason IS NOT NULL"),
            // ── 2026-11-06 performans incelemesi (PF1 / PF3; EXPLAIN'le ölçüldü) ──
            // Anahtar kelime "İçerik" sekmesinin son değişim satırı (KeywordContentQueryRepository.latestChangeRow):
            // content_changed IS NOT NULL — değişimi uzun süredir ölçülmeyen izlemede bileşik dizinin bütün eski girdileri
            // okunuyordu (yerel 496 ms). Kısmi indeks yalnız değişim ölçülmüş satırları taşır; BETWEEN biçimli sorguya sırayı da
            // verir. PostgreSQL'e özgü (H2'de bileşik (monitor_id, checked_at) dizini aynı sonucu verir).
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_kwr_change_checked ON keyword_results(monitor_id, checked_at)"
                    + " WHERE content_changed IS NOT NULL"),
            // DNS değişiklik kayıtları: açık DNS_CHANGED yeniden uyarısının son changed kaydı (findChangedByMonitorId,
            // findChangedByDomain — her DNS turunda açık alarm başına; yerel 120–145 ms) ve Kontrol Geçmişi "Değişenler"
            // süzgeci (changed VEYA rotated). Satırların ~%1'i; changed = true sorguları da (OR'un bir kolu) kullanır.
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_dnsr_changed ON dns_records(monitor_id, checked_at)"
                    + " WHERE changed = true OR rotated = true"),
            // Genel Bakış kartı "şu an" şeridi: aktif envanter alanı başına MAX(alert_events.id) (AlertEventRepository
            // .findLatestForActiveInventoryDomains) — (domain) dizini id sırası taşımadığından alanın bütün alarm satırları
            // okunuyordu ya da birincil anahtar geriye taranıp alan adı süzülüyordu. Yalnız-dizin MAX. Taşınabilir.
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ae_domain_id ON alert_events(domain, id)"),
            // Çözüm bildirimi süpürücüsü (EscalationService.deliverPendingResolutions, dakikada bir): resolution_notify =
            // 'PENDING' / 'SENDING' AND resolved_at aralığı ORDER BY id LIMIT — bekleyen satır birkaç tane; kısmi indeks yalnız
            // onları taşır, id sırası LIMIT'i dizinden karşılar. PostgreSQL'e özgü.
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ae_resolution_notify_open ON alert_events(id)"
                    + " WHERE resolution_notify IN ('PENDING', 'SENDING')"),
            // Süreli onay süpürücüsü (AckExpirySweeper, dakikada bir; 2026-11-19): süresi dolan onaylar — yalnız süreli onaylı açık
            // alarmlar (birkaç satır). Sorgudaki koşul (AlertEventRepository.findDueAckExpiries) indeks koşuluyla aynı metin.
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_ae_ack_expires ON alert_events(ack_expires_at)"
                    + " WHERE ack_expires_at IS NOT NULL AND acknowledged = true AND resolved = false"),
            // Kontrol Geçmişi "yalnız hatalar" sayfası + HER geçmiş açılışındaki hata sayacı (countBy…OpenFalse / OkFalse /
            // UpFalse, DNS boş değer): planlayıcı izlemenin hata oranını bilmediğinden tekil checked_at dizinini tarayıp
            // monitor_id + hata bayrağını SÜZGEÇLE eliyordu (yerel port_checks: aktif izlemenin 30 günlük hata sayacı
            // 150–450 ms, 471 bin satır elenir). Kısmi indeksler yalnız hatalı satırları taşır (yazım maliyeti ihmal edilebilir):
            // sayım yalnız-dizin, sayfa BETWEEN biçimiyle sıralı. Sorgulardaki koşul indeks koşuluyla aynı metin. PG'ye özgü.
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_portc_fail ON port_checks(monitor_id, checked_at)"
                    + " WHERE open = false"),
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_kwr_fail ON keyword_results(monitor_id, checked_at)"
                    + " WHERE ok = false"),
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_pingc_fail ON ping_checks(monitor_id, checked_at)"
                    + " WHERE up = false"),
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_hc_fail ON http_checks(monitor_id, checked_at)"
                    + " WHERE ok = false"),
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_pc_fail ON page_checks(monitor_id, checked_at)"
                    + " WHERE ok = false"),
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_dnsr_fail ON dns_records(monitor_id, checked_at)"
                    + " WHERE value IS NULL OR value = ''"),
            // ── 2026-11-17 performans incelemesi (EXPLAIN) ──
            // Sayfa Hızı ihlal anları listesi (PageSpeedResourceRepository.breachSnapshots — her şelale / kaynak okumasında):
            // monitor_id = ? AND keep_reason = 'BREACH' ORDER BY checked_at DESC LIMIT. Yalnız idx_psr_reason_checked
            // (keep_reason, checked_at) varken planlayıcı onu geriye tarıyor, BAŞKA izlemelerin BREACH satırlarını okuyup
            // monitor_id'yi süzgeçle eliyordu. Eşitlikler önde, sıra arkada: yalnız bu izlemenin satırları, sıralı. Mevcut
            // idx_psr_monitor_reason (monitor_id, keep_reason) düşürülmez (entity indeksi). Taşınabilir (H2'de sade hâli).
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_psr_monitor_reason_checked ON pagespeed_resources(monitor_id, keep_reason, checked_at)"),
            // heartbeat_events (12. tür nabız izleme, 2026-11-26): saklama budaması (received_at < kesim), küme geneli son sinyal
            // (MAX(received_at) — alım sessizliği koruması) ve 24 saatlik sinyal sayımı (Grafana). İzleme başına bileşik indeks
            // (monitor_id, received_at) entity'de (yeni, boş tabloyla birlikte kurulur — dbquery_checks emsali); burada yalnız
            // zaman aralığı. SONA eklendi: katalog sırası testlerde konumla okunur.
            Spec.portable("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_hbe_received_at ON heartbeat_events(received_at)"),
            // Nöbet rutini görsel bayt sınırı (inceleme 2026-12-11 perf 3): takımın 200 MB ortak kotası her yüklemede
            // SUM(size_bytes) WHERE team_id = ? ile okunur (sorun + kanıt görselleri) — tabloların team_id dizini yoktu, toplam
            // tüm tabloyu tarıyordu. (team_id, size_bytes): yalnız-dizin toplam. Yalnız PostgreSQL (H2 test şeması BYTEA tablolarını
            // kuramaz; tablolar PostgreSQL'e özgü); SONA eklendi.
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_orpi_team_size ON oncall_routine_problem_images(team_id, size_bytes)"),
            Spec.postgresOnly("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_orii_team_size ON oncall_routine_item_images(team_id, size_bytes)"));

    /** Bir koşunun özeti. {@code locked=false} → kilit alınamadı, hiçbir şey denenmedi. */
    public record Result(int built, int rebuilt, int valid, int skipped, int failed, boolean locked, long millis) {}

    /**
     * Açılışta tür OKUNAMADIYSA (havuz dolu / kısa kesinti) kurulum iş parçacığı türü bu kadar kez, aralıklarla yeniden okur
     * (inceleme 5): tek podlu kurulumda katalog indeksleri haftalarca (sonraki açılışa dek) eksik kalmasın. Sınırlı.
     */
    static final int DIALECT_RETRIES = 5;
    static final long DIALECT_RETRY_MS = 30_000;

    /** Bir indeksin veritabanındaki durumu. */
    enum State { ABSENT, VALID, INVALID, BUILDING }

    /** Veritabanı oturumu — gerçeği {@link JdbcSession}; birim testinde sahte. */
    interface Session extends AutoCloseable {
        boolean tryLock(long key) throws SQLException;
        void unlock(long key);
        boolean tableExists(String table) throws SQLException;
        State state(String index) throws SQLException;
        void execute(String ddl) throws SQLException;
        /** Kurulum bekçisi ({@link #BUILD_GUARDS}): sayım; &gt; 0 → indeks bu koşuda atlanır. */
        default long guardCount(String sql, String sinceIso) throws SQLException { return 0L; }
        @Override void close();
    }

    @FunctionalInterface
    interface SessionFactory { Session open() throws SQLException; }

    @FunctionalInterface
    interface Sleeper { void sleep(long ms) throws InterruptedException; }

    private static final AtomicReference<CompletableFuture<Result>> LAST = new AtomicReference<>();

    /** Son başlatılan arka plan koşusu (postgres-it bekler); hiç başlatılmadıysa null. */
    public static CompletableFuture<Result> lastRun() { return LAST.get(); }

    private final List<Spec> specs;
    /** Üç durumlu tür: TRUE PostgreSQL, FALSE başka (H2), null OKUNAMADI (inceleme 4). */
    private final java.util.function.Supplier<Boolean> postgres;
    private final SessionFactory sessions;
    private final Sleeper sleeper;
    private final long lockWaitMs;
    private final long patchYieldMs;
    private final long pollMs;
    private final long retryDelayMs;
    /** {@link #lastRun()}'a yazılsın mı — yalnız açılıştaki TAM katalog koşusu (postgres-it onu bekler); {@link #only} yazmaz. */
    private final boolean recordLast;

    public DeferredIndexBuilder(JdbcTemplate jdbc) {
        this(CATALOG, memoKnown(() -> postgresOrNull(jdbc.getDataSource())), () -> JdbcSession.open(jdbc.getDataSource()),
                Thread::sleep, LOCK_WAIT_MS, PATCH_YIELD_MS, POLL_MS, RETRY_DELAY_MS);
    }

    DeferredIndexBuilder(List<Spec> specs, java.util.function.Supplier<Boolean> postgres, SessionFactory sessions, Sleeper sleeper,
                         long lockWaitMs, long patchYieldMs, long pollMs, long retryDelayMs) {
        this(specs, postgres, sessions, sleeper, lockWaitMs, patchYieldMs, pollMs, retryDelayMs, true);
    }

    DeferredIndexBuilder(List<Spec> specs, java.util.function.Supplier<Boolean> postgres, SessionFactory sessions, Sleeper sleeper,
                         long lockWaitMs, long patchYieldMs, long pollMs, long retryDelayMs, boolean recordLast) {
        this.recordLast = recordLast;
        this.specs = List.copyOf(specs);
        this.postgres = postgres;
        this.sessions = sessions;
        this.sleeper = sleeper;
        this.lockWaitMs = lockWaitMs;
        this.patchYieldMs = patchYieldMs;
        this.pollMs = Math.max(1, pollMs);
        this.retryDelayMs = Math.max(0, retryDelayMs);
    }

    /**
     * Katalogdan YALNIZ verilen indeksi kuran kurucu (inceleme F6, 2026-10-23): {@code AuditChainRestartJob} {@code ux_audit_seq}'i
     * yeniden denerken tüm kataloğu (ilgisiz başarısız bir indeksi de, CONCURRENTLY taramalarıyla) baştan koşmasın. Aynı kilit
     * ({@link #LOCK_KEY}), aynı onarım / yeniden deneme / bekçi kuralları; {@link #lastRun()}'a yazmaz (o açılış koşusudur).
     */
    public static DeferredIndexBuilder only(JdbcTemplate jdbc, String indexName) {
        return new DeferredIndexBuilder(onlySpecs(indexName), memoKnown(() -> postgresOrNull(jdbc.getDataSource())),
                () -> JdbcSession.open(jdbc.getDataSource()), Thread::sleep, LOCK_WAIT_MS, PATCH_YIELD_MS, POLL_MS,
                RETRY_DELAY_MS, false);
    }

    /** Katalogdaki tek girdi; yoksa hata (yanlış ad sessizce "hiçbir şey kurma"ya dönmesin). */
    static List<Spec> onlySpecs(String indexName) {
        List<Spec> one = CATALOG.stream().filter(s -> s.name().equals(indexName)).toList();
        if (one.size() != 1) throw new IllegalArgumentException("katalogda yok: " + indexName);
        return one;
    }

    /**
     * Açılış (yama kilidi altında, senkron): PostgreSQL DEĞİLSE taşınabilir yedekleri normal yama olarak koşar
     * ({@code patch} = {@code SchemaPatchRunner#patch}); PostgreSQL'de hiçbir şey yapmaz — kurulum hazır olduktan sonra.
     */
    public void applyFallbacks(Consumer<String> patch) {
        Boolean pg = postgres.get();
        if (pg == null) {
            // Tür OKUNAMADI (inceleme 4): taşınabilir yedekler (düz CREATE INDEX) PostgreSQL'de büyük tabloyu kilitler —
            // bilinmeyen türde koşulmaz; sonraki açılış yeniden karar verir.
            log.warn("Ertelenmiş indeksler: veritabanı türü okunamadı — taşınabilir indeks yedekleri bu açılışta atlandı");
            return;
        }
        if (pg) return;
        for (Spec s : specs) {
            if (s.fallbackDdl() != null) patch.accept(s.fallbackDdl());
        }
    }

    /**
     * Trafiğe HAZIR olduktan sonra çağrılır: PostgreSQL'de kurulumu bir daemon iş parçacığında başlatır ve hemen döner
     * (çağıranı hiçbir koşulda bekletmez, istisna sızdırmaz). PostgreSQL değilse {@code null}.
     */
    public CompletableFuture<Result> startInBackground() {
        // Bellekte bilinen sonuç yoksa ilk okuma da İŞ PARÇACIĞINDA (inceleme 6): DB sağlıksızken açılış iş parçacığı
        // bağlantı havuzunun zaman aşımını (30 sn) beklemesin — "çağıranı bloklamaz" sözü
        boolean readNow = !(postgres instanceof KnownMemo);
        Boolean pg = readNow ? postgres.get() : ((KnownMemo) postgres).peek();
        if (Boolean.FALSE.equals(pg)) return null;
        CompletableFuture<Result> done = new CompletableFuture<>();
        if (recordLast) LAST.set(done);
        Thread t = new Thread(() -> {
            try {
                Boolean known = pg != null || readNow ? pg : postgres.get();
                for (int i = 0; known == null && i < DIALECT_RETRIES; i++) {
                    sleeper.sleep(DIALECT_RETRY_MS);
                    known = postgres.get();
                }
                if (known == null) {
                    log.warn("Ertelenmiş indeks kurulumu: veritabanı türü {} denemede okunamadı — sonraki açılışta yeniden denenecek",
                            DIALECT_RETRIES + 1);
                    done.complete(new Result(0, 0, 0, 0, 1, false, 0));
                    return;
                }
                if (!known) { done.complete(new Result(0, 0, 0, 0, 0, false, 0)); return; }
                done.complete(runBlocking());
            } catch (Throwable e) {
                log.warn("Ertelenmiş indeks kurulumu yarıda kaldı (sonraki açılışta yeniden denenecek): {}", firstLine(e));
                done.complete(new Result(0, 0, 0, 0, 1, false, 0));
            }
        }, "schema-deferred-indexes");
        t.setDaemon(true);
        t.start();
        return done;
    }

    /** Oturum açar, kilit altında katalogdaki her indeksi kurar/onarır ve özeti döner (iş parçacığı + postgres-it). */
    Result runBlocking() throws SQLException, InterruptedException {
        try (Session s = sessions.open()) {
            return run(s);
        }
    }

    Result run(Session s) throws InterruptedException {
        long t0 = System.nanoTime();
        if (!acquire(s)) {
            log.warn("Ertelenmiş indeks kilidi {} dk içinde alınamadı — başka bir pod hâlâ kuruyor olabilir; bu açılışta"
                    + " atlandı (sonraki açılış yeniden dener)", lockWaitMs / 60_000);
            return new Result(0, 0, 0, specs.size(), 0, false, elapsedMs(t0));
        }
        int[] n = new int[Outcome.values().length];
        try {
            List<Spec> failedOnce = new ArrayList<>();
            for (Spec spec : specs) {
                Outcome o = buildOne(s, spec, false);
                if (o == Outcome.FAILED) failedOnce.add(spec);
                else n[o.ordinal()]++;
            }
            if (!failedOnce.isEmpty()) {
                sleeper.sleep(retryDelayMs);
                for (Spec spec : failedOnce) n[buildOne(s, spec, true).ordinal()]++;
            }
        } finally {
            s.unlock(LOCK_KEY);
        }
        Result r = new Result(n[Outcome.BUILT.ordinal()], n[Outcome.REBUILT.ordinal()], n[Outcome.VALID.ordinal()],
                n[Outcome.SKIPPED.ordinal()], n[Outcome.FAILED.ordinal()], true, elapsedMs(t0));
        if (r.built() + r.rebuilt() + r.failed() > 0) {
            log.info("Ertelenmiş indeksler: {} kuruldu, {} yeniden kuruldu, {} zaten geçerli, {} atlandı, {} başarısız — {} ms",
                    r.built(), r.rebuilt(), r.valid(), r.skipped(), r.failed(), r.millis());
        } else {
            log.debug("Ertelenmiş indeksler: {} zaten geçerli, {} atlandı", r.valid(), r.skipped());
        }
        return r;
    }

    private enum Outcome { BUILT, REBUILT, VALID, SKIPPED, FAILED }

    private Outcome buildOne(Session s, Spec spec, boolean lastAttempt) throws InterruptedException {
        boolean rebuild = false;
        try {
            if (!s.tableExists(spec.table())) {
                log.debug("Ertelenmiş indeks atlandı (tablo yok): {} ON {}", spec.name(), spec.table());
                return Outcome.SKIPPED;
            }
            State st = s.state(spec.name());
            if (st == State.VALID) return Outcome.VALID;
            if (st == State.BUILDING) {
                log.info("Ertelenmiş indeks atlandı: {} şu an başka bir oturumda kuruluyor", spec.name());
                return Outcome.SKIPPED;
            }
            String guard = BUILD_GUARDS.get(spec.name());
            if (guard != null) {
                String since = GUARD_ISO.format(java.time.Instant.now().minusMillis(OLD_WRITER_QUIET_MS));
                long recent = s.guardCount(guard, since);
                if (recent > 0) {
                    log.info("Ertelenmiş indeks atlandı: {} — eski sürüm bir pod son {} dk içinde zincirin bozuk bölümüne yazdı"
                            + " ({} satır); AuditChainRestartJob sessiz 10 dakikadan sonra kurar", spec.name(),
                            OLD_WRITER_QUIET_MS / 60_000, recent);
                    if (st == State.INVALID) dropIfInvalid(s, spec.name());
                    return Outcome.SKIPPED;
                }
            }
            yieldToSchemaPatching(s);
            if (st == State.INVALID) {
                rebuild = true;
                log.warn("Yarıda kalmış INVALID indeks düşürülüp yeniden kuruluyor: {}", spec.name());
                s.execute("DROP INDEX CONCURRENTLY IF EXISTS " + spec.name());
            }
            long t0 = System.nanoTime();
            s.execute(spec.postgresDdl());
            log.info("Schema patch applied (deferred index built): {} ON {} — {} ms", spec.name(), spec.table(), elapsedMs(t0));
            return rebuild ? Outcome.REBUILT : Outcome.BUILT;
        } catch (SQLException | RuntimeException e) {
            if (lastAttempt) {
                log.warn("⚠ Şema yaması BAŞARISIZ (ertelenmiş indeks; sonraki açılış yeniden dener): {} — {}",
                        spec.name(), firstLine(e));
            } else {
                log.warn("Ertelenmiş indeks kurulamadı, {} sn sonra yeniden denenecek: {} — {}",
                        retryDelayMs / 1000, spec.name(), firstLine(e));
            }
            dropIfInvalid(s, spec.name());
            return Outcome.FAILED;
        }
    }

    /** Kurulum hata verdiyse geride kalan INVALID indeksi düşürür (yazımlar onu boşuna güncellemesin); hata yutulur. */
    private void dropIfInvalid(Session s, String index) {
        try {
            if (s.state(index) == State.INVALID) s.execute("DROP INDEX CONCURRENTLY IF EXISTS " + index);
        } catch (Exception e) {
            log.warn("INVALID indeks düşürülemedi ({}): {} — sonraki açılış yeniden dener", index, firstLine(e));
        }
    }

    /**
     * Başka bir pod açılış yamalarını koşuyorsa (yama kilidi onda) bitmesini bekler — onun senkron yamaları aynı tabloda
     * bizim CONCURRENTLY kurulumumuzu beklemesin (readiness'ı gecikmesin). Kilit yalnız yoklanır, hemen bırakılır.
     */
    private void yieldToSchemaPatching(Session s) throws InterruptedException {
        long deadline = System.currentTimeMillis() + patchYieldMs;
        boolean logged = false;
        while (true) {
            try {
                if (s.tryLock(SchemaPatchRunner.LOCK_KEY)) {
                    s.unlock(SchemaPatchRunner.LOCK_KEY);
                    return;
                }
            } catch (SQLException e) {
                return;   // yoklanamadı → beklemeden devam (en kötü ihtimalle bugünkü davranış)
            }
            if (System.currentTimeMillis() >= deadline) return;
            if (!logged) { log.info("Başka bir pod şema yamalarını koşuyor; ertelenmiş indeks kurulumu bekliyor…"); logged = true; }
            sleeper.sleep(pollMs);
        }
    }

    private boolean acquire(Session s) throws InterruptedException {
        long deadline = System.currentTimeMillis() + lockWaitMs;
        boolean logged = false;
        while (true) {
            try {
                if (s.tryLock(LOCK_KEY)) return true;
            } catch (SQLException e) {
                log.warn("Ertelenmiş indeks kilidi denenemedi: {}", firstLine(e));
                return false;
            }
            if (System.currentTimeMillis() >= deadline) return false;
            if (!logged) { log.info("Başka bir pod ertelenmiş indeksleri kuruyor; bekleniyor…"); logged = true; }
            sleeper.sleep(pollMs);
        }
    }

    private static long elapsedMs(long t0) { return (System.nanoTime() - t0) / 1_000_000; }

    /** İstisnanın kök nedeninin ilk satırı (≤ 200 karakter) — indeks bakım işleri de kullanır. */
    static String firstLine(Throwable e) {
        Throwable t = e;
        int causeDepth = 0;   // neden zinciri tavanı: A→B→A döngüsü sonsuza dek dönmesin
        while (t.getCause() != null && t.getCause() != t && causeDepth++ < com.sitemonitor.util.CauseChain.MAX_DEPTH) t = t.getCause();
        String m = t.getMessage() != null ? t.getMessage() : e.getClass().getSimpleName();
        int i = m.indexOf('\n');
        String line = i >= 0 ? m.substring(0, i) : m;
        return line.length() > 200 ? line.substring(0, 200) + "…" : line;
    }

    /**
     * Türü BİLİNEN sonuçla bellekler (inceleme 4, 2026-10-12): eskiden ilk okumadaki geçici bağlantı hatası "PostgreSQL
     * değil" diye kalıcı belleğe giriyordu — o pod ömrü boyunca indeks kurulumu yapılmıyor, açılışta PostgreSQL'e düz
     * (kilitleyen) yedek DDL'ler koşabiliyordu. {@code null} (okunamadı) belleklenmez, sonraki çağrı yeniden okur.
     */
    static java.util.function.Supplier<Boolean> memoKnown(java.util.function.Supplier<Boolean> s) {
        return new KnownMemo(s);
    }

    /** {@link #memoKnown}'un belleği; {@link #peek} veri tabanına GİTMEDEN bilinen sonucu (yoksa null) verir. */
    static final class KnownMemo implements java.util.function.Supplier<Boolean> {
        private final AtomicReference<Boolean> v = new AtomicReference<>();
        private final java.util.function.Supplier<Boolean> source;

        KnownMemo(java.util.function.Supplier<Boolean> source) { this.source = source; }

        Boolean peek() { return v.get(); }

        @Override public Boolean get() {
            Boolean b = v.get();
            if (b != null) return b;
            b = source.get();
            if (b != null) v.set(b);
            return b;
        }
    }

    public static boolean isPostgres(DataSource ds) {
        return Boolean.TRUE.equals(postgresOrNull(ds));
    }

    /**
     * Üç durumlu tür: {@code TRUE} PostgreSQL, {@code FALSE} başka (H2), {@code null} OKUNAMADI (bağlantı hatası / veri
     * kaynağı yok). Tek seferlik işler "PostgreSQL değil → iş yok, nişan yaz" kararını yalnız {@code FALSE}'ta vermeli —
     * geçici bir bağlantı hatası işi kalıcı olarak atlatmasın (2026-10-12).
     */
    public static Boolean postgresOrNull(DataSource ds) {
        if (ds == null) return null;
        try (Connection c = ds.getConnection()) {
            String p = c.getMetaData().getDatabaseProductName();
            return p != null && p.toLowerCase(Locale.ROOT).contains("postgres");
        } catch (Exception e) {
            return null;
        }
    }

    /** Gerçek PostgreSQL oturumu — mümkünse havuz dışı, otomatik commit (CONCURRENTLY işlem bloğunda koşamaz). */
    static final class JdbcSession implements Session {

        private static final String STATE_SQL = """
                SELECT i.indisvalid FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                JOIN pg_index i ON i.indexrelid = c.oid
                WHERE n.nspname = current_schema() AND c.relname = ?
                """;
        /** PostgreSQL 12+; yoksa (eski sürüm) INVALID indeks "yarıda kalmış" sayılır. */
        private static final String BUILDING_SQL = """
                SELECT EXISTS (SELECT 1 FROM pg_stat_progress_create_index p
                JOIN pg_class c ON c.oid = p.index_relid
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = current_schema() AND c.relname = ?)
                """;

        private final Connection conn;
        private final boolean pooled;

        private JdbcSession(Connection conn, boolean pooled) {
            this.conn = conn;
            this.pooled = pooled;
        }

        /** Oturumun bağlantısı — indeks bakım işleri ({@link JdbcIndexCatalog}) aynı havuz dışı oturumu kullanır. */
        Connection connection() {
            return conn;
        }

        /** Birim testleri: hazır (sahte) bağlantıyı oturum olarak sarar — açılış ayarları koşulmaz. */
        static JdbcSession wrap(Connection conn, boolean pooled) {
            return new JdbcSession(conn, pooled);
        }

        /** Havuz dışı oturumun giriş / bağlanma sınırı (sn) — veri kaynağı kendi değerini taşıyorsa o geçerli. */
        static final String OFF_POOL_LOGIN_TIMEOUT_S = "10";
        static final String OFF_POOL_CONNECT_TIMEOUT_S = "10";

        /**
         * Havuz dışı bağlantının özellikleri: veri kaynağınınkiler (Helm {@code socketTimeout} dahil) + kullanıcı / parola +
         * uygulama adı + giriş ve bağlanma sınırı (arka uç inceleme 2026-11-15). Hikari kendi bağlantılarında giriş süresini
         * {@code connectionTimeout} ile sınırlar; bu yol {@code DriverManager}'a gider ve pgjdbc'nin varsayılanı
         * {@code loginTimeout=0} (sınırsız) — yarı ölü ağda kimlik doğrulama {@code socketTimeout} (1800 sn) kadar bekleyebilirdi.
         * Veri kaynağı (ya da JDBC adresi) değer verdiyse dokunulmaz.
         */
        static Properties offPoolProperties(Properties dsProps, String user, String password) {
            Properties p = new Properties();
            if (dsProps != null) p.putAll(dsProps);
            if (user != null) p.setProperty("user", user);
            if (password != null) p.setProperty("password", password);
            p.putIfAbsent("ApplicationName", "sitemonitor-deferred-index");
            p.putIfAbsent("loginTimeout", OFF_POOL_LOGIN_TIMEOUT_S);
            p.putIfAbsent("connectTimeout", OFF_POOL_CONNECT_TIMEOUT_S);
            return p;
        }

        static JdbcSession open(DataSource ds) throws SQLException {
            if (ds == null) throw new SQLException("DataSource yok");
            Connection c = null;
            try {
                if (ds.isWrapperFor(HikariDataSource.class)) {
                    HikariDataSource h = ds.unwrap(HikariDataSource.class);
                    if (h.getJdbcUrl() != null) {
                        c = DriverManager.getConnection(h.getJdbcUrl(),
                                offPoolProperties(h.getDataSourceProperties(), h.getUsername(), h.getPassword()));
                    }
                }
            } catch (Exception e) {
                log.debug("Havuz dışı oturum açılamadı, havuzdan alınıyor: {}", firstLine(e));
            }
            boolean pooled = c == null;
            if (pooled) c = ds.getConnection();
            try {
                c.setAutoCommit(true);
                // Rol düzeyinde bir statement_timeout büyük tabloda kurulumu her açılışta yarıda kesip INVALID bırakmasın.
                try (Statement st = c.createStatement()) { st.execute("SET statement_timeout = 0"); }
            } catch (SQLException e) {
                try { c.close(); } catch (SQLException ignore) { /* zaten düşüyor */ }
                throw e;
            }
            return new JdbcSession(c, pooled);
        }

        @Override
        public boolean tryLock(long key) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                ps.setLong(1, key);
                try (ResultSet rs = ps.executeQuery()) { return rs.next() && rs.getBoolean(1); }
            }
        }

        @Override
        public void unlock(long key) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                ps.setLong(1, key);
                ps.execute();
            } catch (SQLException e) {
                log.debug("Advisory lock bırakılamadı (oturum kapanınca zaten bırakılır): {}", firstLine(e));
            }
        }

        @Override
        public boolean tableExists(String table) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
                ps.setString(1, table);
                try (ResultSet rs = ps.executeQuery()) { return rs.next() && rs.getBoolean(1); }
            }
        }

        @Override
        public State state(String index) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement(STATE_SQL)) {
                ps.setString(1, index);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return State.ABSENT;
                    if (rs.getBoolean(1)) return State.VALID;
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(BUILDING_SQL)) {
                ps.setString(1, index);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() && rs.getBoolean(1) ? State.BUILDING : State.INVALID;
                }
            } catch (SQLException e) {
                return State.INVALID;
            }
        }

        @Override
        public long guardCount(String sql, String sinceIso) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sinceIso);
                try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : 0L; }
            }
        }

        @Override
        public void execute(String ddl) throws SQLException {
            try (Statement st = conn.createStatement()) { st.execute(ddl); }
        }

        @Override
        public void close() {
            try {
                if (pooled) {
                    try (Statement st = conn.createStatement()) { st.execute("RESET statement_timeout"); }
                }
            } catch (SQLException ignore) {
                // havuza dönüşte bağlantı zaten doğrulanır
            } finally {
                try { conn.close(); } catch (SQLException ignore) { /* kapanış */ }
            }
        }
    }
}
