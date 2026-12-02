package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.DnsMonitor;
import com.sitemonitor.model.DomainCheck;
import com.sitemonitor.model.DomainMonitor;
import com.sitemonitor.model.HttpCheck;
import com.sitemonitor.model.HttpMonitor;
import com.sitemonitor.model.KeywordMonitor;
import com.sitemonitor.model.KeywordResult;
import com.sitemonitor.model.PageCheck;
import com.sitemonitor.model.PageMonitor;
import com.sitemonitor.model.PageSpeedCheck;
import com.sitemonitor.model.PageSpeedMonitor;
import com.sitemonitor.model.PingCheck;
import com.sitemonitor.model.PingMonitor;
import com.sitemonitor.model.PortCheck;
import com.sitemonitor.model.PortMonitor;
import com.sitemonitor.model.ScriptedCheck;
import com.sitemonitor.model.ScriptedMonitor;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * İZLEME PANOSU (2026-09-30, kullanıcı isteği): İzleme menüsündeki 9 izleme türünün TEK ekranda durumu — tür başına
 * izleme sayıları (toplam / aktif / duraklatılmış / silinmiş), şu an düşük / eski (kontrolü gecikmiş) / hiç kontrol
 * edilmemiş izlemeler, son kontrol zamanı, pencere içi (varsayılan 24 sa) koşum ve başarı sayıları, açık ve pencerede
 * çözülen alarmlar; ayrıca izleme başına satır (ad, hedef, takım, durum, son kontrol, açık alarm) — sayfa süzer/sıralar.
 *
 * <p>Kapsam: {@code canViewTeam} yüklemi (İzleme sayfalarının kendi listeleriyle AYNI: satırın takımı görüş
 * kapsamında olmalı); alarmlar hedef anahtarıyla izlemelere BAĞLANIR (alarm olayının {@code domain}'i sweep anahtarıdır:
 * HTTP/İçerik/Sayfa/Sayfa Hızı → url, Ping/Port → host, DNS/Alan adı → domain, Sentetik → ad) — kapsam izlemelerden
 * miras kalır. Yalnızca okuma; mevcut sorgular (son kontrol haritası + gruplu pencere sayımı) — tür başına 3 sorgu.
 *
 * <p><b>Performans (2026-10-01):</b> sayfa dakikada bir yoklanır. Aktif envanter host'ları tek sütunluk projeksiyondan
 * ({@code findActiveDomains}), pencerede çözülen alarmlar (tip, damgalı takım) başına gruplu sayımdan
 * ({@code countRecoveredSinceByTypeAndTeam}) gelir — tam entity yüklenmez. Denetleyici girişi {@link #build(String,
 * Predicate, boolean, int)} sonucu (görüş kapsamı anahtarı, pencere) başına {@code site.monitor.monitoring-overview.cache-ms}
 * (varsayılan 30 sn) paylaşır.
 *
 * <p><b>Zenginleştirme (2026-10-01, sayfa yeniden tasarımı) — YENİ SORGU YOK:</b> satıra pencere başarı oranı
 * ({@code success_rate_window}), pencere ortalama yanıt/süre ({@code avg_response_ms_window} — HTTP/Ping/Sayfa/Sayfa Hızı
 * sorgusunun zaten döndürdüğü {@code AVG(responseMs)}, Sentetik'te {@code AVG(durationMs)}; DNS'te 4. sütun değişim sayısı
 * olduğu için okunmaz), açık alarmın başlangıcı ({@code open_since} — en eski açık alarmın {@code createdAt}'i) ve
 * sahiplenme ({@code open_acknowledged} — açık alarmların HEPSİ sahiplenilmiş) eklenir; tür özetine ağırlıklı ortalama
 * yanıt, toplamlara filo başarı oranı. Sayfanın Yenile düğmesi {@code fresh=true} ile belleği en fazla
 * {@link #FRESH_MIN_MS}'de bir atlar (düğmeye art arda basmak DB'ye art arda binmesin).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MonitoringOverviewService {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    /** "Eski" (kontrolü gecikmiş) eşiği: aralığın bu katı geçtiyse. */
    static final int STALE_FACTOR = 3;
    /** Aralığı olmayan izlemede eski eşiği (sn). */
    static final long STALE_FALLBACK_SECONDS = 3 * 3600;
    /** Taze istek ({@code fresh=true}) belleği ancak kayıt bu yaştan eskiyse atlar (ms) — Yenile düğmesi sel koruması. */
    static final long FRESH_MIN_MS = 5_000;
    /** Pencere sorgusunun 4. sütunu ORTALAMA yanıt/süre olan türler (DNS'te aynı sütun değişim sayısıdır — okunmaz). */
    static final Set<String> AVG_RESPONSE_TYPES = Set.of("http", "ping", "page", "pagespeed", "scripted", "dbquery");

    private final HttpMonitorRepository httpMonitorRepo;
    private final PingMonitorRepository pingMonitorRepo;
    private final PortMonitorRepository portMonitorRepo;
    private final DnsMonitorRepository dnsMonitorRepo;
    private final KeywordMonitorRepository keywordMonitorRepo;
    private final PageMonitorRepository pageMonitorRepo;
    private final PageSpeedMonitorRepository pageSpeedMonitorRepo;
    private final ScriptedMonitorRepository scriptedMonitorRepo;
    private final DomainMonitorRepository domainMonitorRepo;

    private final HttpCheckRepository httpCheckRepo;
    private final PingCheckRepository pingCheckRepo;
    private final PortCheckRepository portCheckRepo;
    private final DnsRecordRepository dnsRecordRepo;
    private final KeywordResultRepository keywordResultRepo;
    private final PageCheckRepository pageCheckRepo;
    private final PageSpeedCheckRepository pageSpeedCheckRepo;
    private final ScriptedCheckRepository scriptedCheckRepo;
    private final DomainCheckRepository domainCheckRepo;

    private final AlertEventRepository alertEventRepo;
    private final TeamRepository teamRepo;

    /**
     * Envanter türevi Port/DNS izlemeleri (2026-09-30, kullanıcı bildirimi): host'u artık AKTİF envanterde olmayan
     * satırı tarama atlar ({@code SchedulerService} "not in active inventory") ve tür sayfası listelemez; pano ise onu
     * "aktif ama kontrol edilmemiş" sayıp GECİKMİŞ gösteriyordu — kullanıcı sayfada bulamıyordu. Aynı kural burada:
     * böyle satır "duraklatılmış" sayılır ({@code inventory_inactive} bayrağıyla). Alan enjeksiyonu, null-güvenli.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.CertificateInventoryRepository inventoryRepo;

    /** Veritabanı sorgu izlemesi (11. tür, 2026-10-31) — alan enjeksiyonu, isteğe bağlı (yapıcıyla kurulan testler bozulmasın;
     *  yoksa tür panoda görünmez). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DbQueryMonitorRepository dbQueryMonitorRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DbQueryCheckRepository dbQueryCheckRepo;

    /**
     * Nabız izleme (12. tür, 2026-11-26) — alan enjeksiyonu, isteğe bağlı (yoksa tür panoda görünmez). Durum alarmla AYNI
     * kuraldan ({@link com.sitemonitor.service.heartbeat.HeartbeatEvaluator}) türetilir; saat veritabanına çapalı
     * ({@link com.sitemonitor.service.heartbeat.HeartbeatClock}) ve YALNIZ etkin bir nabız satırı varken okunur.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.HeartbeatMonitorRepository heartbeatMonitorRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.HeartbeatEventRepository heartbeatEventRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.heartbeat.HeartbeatClock heartbeatClock;

    /** Tatil takvimi — zamanlamalı sentetik izlemenin "kaçırılan planlı koşum" kuralı için (k6r inceleme #3). İsteğe bağlı:
     *  yoksa (yapıcıyla kurulan testler) tatil yok sayılır. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.dbquery.HolidayCalendarService holidayCalendar;

    /** Bellekli girişin hesaplamayı PROXY üzerinden çağırması için (salt-okunur işlem korunur) — CertificateService deseni.
     *  Birim testinde null → doğrudan {@code this}. */
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private MonitoringOverviewService self;

    /** Sunucu tarafı bellek penceresi (ms); 0 → kapalı (birim testlerinde {@code new} ile kurulunca varsayılan). */
    @org.springframework.beans.factory.annotation.Value("${site.monitor.monitoring-overview.cache-ms:30000}")
    long cacheMs;

    /** Bellek anahtar tavanı (kapsam × pencere kombinasyonu). */
    static final int MEMO_MAX_KEYS = 500;
    /** Final değil: birim testi saat enjekte edilmiş bir bellekle değiştirir (fresh sel koruması testi). */
    private com.sitemonitor.util.TtlMemo<Map<String, Object>> memo = new com.sitemonitor.util.TtlMemo<>(MEMO_MAX_KEYS);

    /**
     * Bir izleme türünün panodaki tanımı — satır ve son-kontrol okuyucuları. {@code unmonitored}: tarama bu satırı atlar;
     * {@code standalone}: Port/DNS'te kullanıcının eklediği (envanterden bağımsız) satır, diğer türlerde null.
     */
    private record TypeSpec<M, C>(String type,
                                 java.util.function.Supplier<List<M>> monitors,
                                 Function<M, Long> id, Function<M, String> name, Function<M, String> target,
                                 Function<M, Long> team, Function<M, Boolean> active, Function<M, Boolean> deleted,
                                 Function<M, Integer> interval,
                                 java.util.function.Supplier<List<C>> latest, Function<C, Long> checkMonitorId,
                                 Function<C, Boolean> ok, Function<C, String> checkedAt, Function<C, Object> responseMs,
                                 Function<C, String> error,
                                 StatsQuery stats,
                                 Function<M, Boolean> unmonitored,
                                 Function<M, Boolean> standalone,
                                 Function<M, Boolean> orphan) {
        TypeSpec(String type, java.util.function.Supplier<List<M>> monitors,
                 Function<M, Long> id, Function<M, String> name, Function<M, String> target,
                 Function<M, Long> team, Function<M, Boolean> active, Function<M, Boolean> deleted,
                 Function<M, Integer> interval,
                 java.util.function.Supplier<List<C>> latest, Function<C, Long> checkMonitorId,
                 Function<C, Boolean> ok, Function<C, String> checkedAt, Function<C, Object> responseMs,
                 Function<C, String> error, StatsQuery stats) {
            this(type, monitors, id, name, target, team, active, deleted, interval, latest, checkMonitorId, ok, checkedAt,
                 responseMs, error, stats, m -> false, m -> null, m -> false);
        }
    }

    /**
     * Aktif envanterin alan adları — HAM (normalizasyon YOK). Tarama ({@code SchedulerService} port/DNS sweep'i)
     * {@code activeDomains.contains(m.getHost()/getDomain())} ile BİREBİR, büyük/küçük harf duyarlı karşılaştırır; pano da
     * aynısını yapmalı. 2026-10-01 prod hatası: küçük harfe çevrilmiş karşılaştırma, envanterde yalnız harf büyüklüğü
     * farklı kalan (ya da envanterden çıkarılıp aynı host için bağımsız izlemesi açılan) eski envanter-türevi satırları
     * "aktif ama kontrolü gecikmiş" sayıyordu — tarama onları hiç kontrol etmediği için DNS kartı 3 "gecikmiş" gösteriyor,
     * DNS sayfası onları listelemiyordu. Depo yoksa null = "bilinmiyor, hiçbirini atlama".
     */
    private java.util.Set<String> activeInventoryHosts() {
        if (inventoryRepo == null) return null;
        try {
            return new java.util.HashSet<>(inventoryRepo.findActiveDomains());
        } catch (Exception e) { log.debug("aktif envanter okunamadı: {}", e.toString()); return null; }
    }

    /**
     * Envanter türevi satır (standalone değil) ve host'u aktif envanterde BİREBİR yok → tarama atlar. Taramayla aynı:
     * host null ise de atlanır ({@code contains(null)} — envanterde alan adı boş aktif satır olmaz).
     */
    static boolean inventoryInactive(java.util.Set<String> activeHosts, Boolean standalone, String host) {
        if (activeHosts == null || Boolean.TRUE.equals(standalone)) return false;
        return host == null || !activeHosts.contains(host);
    }

    /**
     * Envanterdeki tüm ağ kayıtlarının alan adları (etkin + duraklatılmış; MANUAL hariç) — HAM. Okunamazsa null = "bilinmiyor":
     * hiçbir satır kalıntı sayılmaz (bugünkü "duraklatılmış · envanter dışı" görünümü korunur).
     */
    private java.util.Set<String> networkInventoryHosts() {
        if (inventoryRepo == null) return null;
        try {
            return new java.util.HashSet<>(inventoryRepo.findNetworkDomains());
        } catch (Exception e) { log.debug("envanter ağ kayıtları okunamadı: {}", e.toString()); return null; }
    }

    /**
     * Sahipsiz kalıntı (2026-11-19, kullanıcı onayı): envanter türevi satır (standalone değil) ve host'u envanterde HİÇBİR
     * ağ kaydında (etkin ya da duraklatılmış) yok — envanter yeniden adlandırılmış, silinmiş ya da harf farkıyla kalmış.
     * Böyle satır "duraklatılmış" SAYILMAZ, toplamlara girmez; pano ayrı listeler (sayfada açılacak bir izleme yoktur).
     * Bilinmiyorsa (envanter okunamadı) false.
     */
    static boolean orphanDerived(java.util.Set<String> networkHosts, Boolean standalone, String host) {
        if (networkHosts == null || Boolean.TRUE.equals(standalone)) return false;
        return host == null || !networkHosts.contains(host);
    }

    @FunctionalInterface
    private interface StatsQuery { List<Object[]> run(Collection<Long> ids, String from, String to); }

    /**
     * Denetleyici girişi — bellekli: sonuç {@code (scopeKey, pencere, seesAllAlerts)} başına {@link #cacheMs} boyunca
     * paylaşılır. {@code scopeKey} yüklemi TAM belirlemelidir (global görüntüleyici {@code "ALL"}, aksi halde sıralı görüş
     * takımları — {@link com.sitemonitor.util.TtlMemo#scopeKey}); null anahtar belleği atlar. Dönen harita PAYLAŞILIR —
     * çağıran değiştirmez.
     */
    public Map<String, Object> build(String scopeKey, Predicate<Long> canViewTeam, boolean seesAllAlerts, int hours) {
        return build(scopeKey, canViewTeam, seesAllAlerts, hours, false);
    }

    /**
     * {@code fresh=true} (sayfanın Yenile düğmesi): bellekteki kayıt {@link #FRESH_MIN_MS}'den eskiyse yeniden hesaplanır
     * ve bellek TAZELENİR (sonraki yoklamalar da taze veriyi görür); daha yeniyse o kayıt döner — düğmeye art arda basmak
     * kapsam başına 5 sn'de birden sık hesaplama yaptırmaz. Bellek kapalıysa ({@code cacheMs ≤ 0}) her çağrı hesaplar.
     */
    public Map<String, Object> build(String scopeKey, Predicate<Long> canViewTeam, boolean seesAllAlerts, int hours, boolean fresh) {
        int h = Math.max(1, Math.min(hours, 24 * 30));
        MonitoringOverviewService target = self != null ? self : this;
        String key = scopeKey == null ? null : memoKey(scopeKey, h, seesAllAlerts);
        long ttl = fresh && cacheMs > 0 ? Math.min(cacheMs, FRESH_MIN_MS) : cacheMs;
        return memo.get(key, ttl, false, () -> target.build(canViewTeam, seesAllAlerts, h));
    }

    /** Bellek anahtarı (kapsam + pencere + tüm alarmlar) — denetleyici girişi ve kuruluş geneli okuyucular AYNI anahtarı kurar. */
    static String memoKey(String scopeKey, int hours, boolean seesAllAlerts) {
        return scopeKey + "|h=" + hours + "|all=" + seesAllAlerts;
    }

    /** Kuruluş geneli özetin penceresi (sa) — İzleme Panosu'nun varsayılan penceresi; anahtar onunla AYNI olsun diye. */
    public static final int ORG_SUMMARY_WINDOW_HOURS = 24;

    /**
     * Kuruluş geneli (KAPSAMSIZ) özet — giriş sayfası "Kullanım istatistikleri" (2026-10-04, kullanıcı bildirimi: pano
     * 688 sağlıklı izleme gösterirken giriş sayfası fırtına paydasından 621 "izleme" gösteriyordu). Hesap ve bellek
     * global görüntüleyicinin İzleme Panosu ile BİREBİR aynıdır: anahtar {@code TtlMemo.scopeKey(true, null)} +
     * {@link #ORG_SUMMARY_WINDOW_HOURS} + tüm alarmlar ({@code StatusPageService} de bu anahtarı kullanır) — iki ekran
     * aynı anda aynı sayıyı görür, ek hesap yapılmaz. Yalnız SAYILAR döner (satır, ad, hedef yok):
     * {@code total, active, healthy, down, stale, unknown, paused, checks_window, failed_window, window_hours,
     * generated_at}. {@code healthy} = {@link #healthyOf} (pano "Sağlıklı" kutusu ile aynı formül). Toplamlar
     * okunamazsa {@code null}.
     */
    /**
     * Kuruluş geneli tür başına sayımlar (2026-10-11, kendi kendini izleme): {@link #orgSummary} ile AYNI bellekli hesap
     * (ek sorgu yok). Her öğe {@code type, active, stale, down, …} (bkz. build'in "types" listesi); okunamazsa null.
     * Dönen haritalar paylaşılır — çağıran değiştirmez.
     */
    public List<Map<String, Object>> orgTypes() {
        return orgTypes(0L);
    }

    /**
     * {@link #orgTypes()} — kabul edilen en eski kayıt yaşı {@code maxAgeMs} ile (performans 2026-11-06, PF3 #1): kendi
     * kendini izleme her dakika koşuyor, bellek penceresi ({@link #cacheMs}, 30 sn) bundan kısa olduğu için HER turda tam pano
     * hesabı yapılıyordu (ölçüm aktarıcısı da öyle). Arka plan okuyucuları kendi turlarından KISA bir yaşı kabul eder
     * ({@code aralık − 5 sn}): böylece ardışık iki tur asla aynı hesabı okumaz (doğrulama sayımı bağımsız kalır) ama aynı
     * dakikadaki pano / aktarıcı / bekçi hesapları paylaşılır. Arayüzün penceresi ({@code cacheMs}) DEĞİŞMEZ; bellek
     * kapalıyken ({@code cacheMs ≤ 0}) her çağrı yine hesaplar.
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> orgTypes(long maxAgeMs) {
        Map<String, Object> built = orgOverview(maxAgeMs);
        if (built == null || !(built.get("types") instanceof List<?> list)) return null;
        return (List<Map<String, Object>>) list;
    }

    /**
     * Kuruluş geneli (kapsamsız, tüm alarmlar, {@link #ORG_SUMMARY_WINDOW_HOURS}) pano hesabı — global görüntüleyicinin
     * İzleme Panosu ile AYNI bellek anahtarı. {@code maxAgeMs}: {@link #orgTypes(long)}'daki arka plan kuralı (0 → yalnız
     * {@code cacheMs}). Dönen harita PAYLAŞILIR — çağıran değiştirmez.
     */
    /** Arka plan okuyucusunun kabul ettiği en eski yaşın üst sınırı (son inceleme 2026-11-06): büyük bir bekçi / aktarıcı aralığı
     *  (ör. 600 sn) pano verisini aralığın iki katı kadar eskitmesin. */
    static final long BACKGROUND_MAX_AGE_MS = 60_000;

    public Map<String, Object> orgOverview(long maxAgeMs) {
        MonitoringOverviewService target = self != null ? self : this;
        String key = memoKey(com.sitemonitor.util.TtlMemo.scopeKey(true, null), ORG_SUMMARY_WINDOW_HOURS, true);
        long ttl = cacheMs <= 0 ? cacheMs : Math.max(cacheMs, Math.min(maxAgeMs, BACKGROUND_MAX_AGE_MS));
        return memo.get(key, ttl, false, () -> target.build(team -> true, true, ORG_SUMMARY_WINDOW_HOURS));
    }

    public Map<String, Object> orgSummary() {
        // Proxy (self) üzerinden — bellekli build zaten @Transactional asıl hesabı self ile çağırıyor; çağrının da proxy'den
        // geçmesi TransactionalSelfInvocationGuardTest'in aşırı yükleri ayırt edemeyen taramasını da netleştirir.
        MonitoringOverviewService target = self != null ? self : this;
        Map<String, Object> built = target.build(com.sitemonitor.util.TtlMemo.scopeKey(true, null), team -> true, true,
                ORG_SUMMARY_WINDOW_HOURS);
        if (built == null || !(built.get("totals") instanceof Map<?, ?> totals)) return null;
        long active = num(totals.get("active"));
        long down = num(totals.get("down"));
        long stale = num(totals.get("stale"));
        long unknown = num(totals.get("unknown"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", num(totals.get("total")));
        out.put("active", active);
        out.put("healthy", healthyOf(active, down, stale, unknown));
        out.put("down", down);
        out.put("stale", stale);
        out.put("unknown", unknown);
        out.put("paused", num(totals.get("paused")));
        out.put("checks_window", num(totals.get("checks_window")));
        out.put("failed_window", num(totals.get("failed_window")));
        out.put("window_hours", built.get("window_hours"));
        out.put("generated_at", built.get("generated_at"));
        return out;
    }

    /**
     * "Sağlıklı" izleme sayısı — İzleme Panosu KPI'ı ile AYNI formül ({@code MonitoringOverviewPage.jsx} "up" kutusu):
     * aktif − düşük − gecikmiş − hiç kontrol edilmemiş. Üçü de aktif kümesinin alt kümesidir (duraklatılmış/silinmiş
     * satır bu durumları almaz), sonuç durum "up" olan satır sayısıdır; savunma için tabanı 0.
     */
    public static long healthyOf(long active, long down, long stale, long unknown) {
        return Math.max(0L, active - down - stale - unknown);
    }

    private static long num(Object v) { return v instanceof Number n ? n.longValue() : 0L; }

    /** Sayfa satırı ve tür özeti — {@code Map} olarak (Jackson snake_case ile doğrudan yanıt). Belleksiz hesaplama. */
    @Transactional(readOnly = true)
    public Map<String, Object> build(Predicate<Long> canViewTeam, boolean seesAllAlerts, int hours) {
        int h = Math.max(1, Math.min(hours, 24 * 30));
        Instant nowI = Instant.now();
        String now = ISO.format(nowI);
        String from = ISO.format(nowI.minus(h, ChronoUnit.HOURS));

        Map<Long, String> teamNames = new HashMap<>();
        try { for (Team t : teamRepo.findAll()) if (t.getId() != null) teamNames.put(t.getId(), t.getName()); }
        catch (Exception e) { log.debug("takım adları okunamadı: {}", e.toString()); }

        // Açık alarmlar — hedef anahtarına göre (izlemeye bağlanır; kapsam izlemeden miras). Tür süzgeci katalogdan.
        // Anahtar takımsızdır: veritabanı sorgu izlemesinde hedef = izleme ADI ve ad TÜM takımlarda tekildir (2026-10-31
        // karar K1) — iki takımın aynı adlı izlemesi aynı açık alarmı paylaşamaz (inceleme D6; kod değişikliği gerekmez).
        Map<String, List<AlertEvent>> openByKey = new HashMap<>();
        boolean alertsUnavailable = false;
        try {
            for (AlertEvent e : alertEventRepo.findAllOpenOrderBySeverity()) {
                if (e.getDomain() == null) continue;
                String family = MonitorTypeCatalog.typeOfAlert(e.getAlertType());
                if (family == null || "cert".equals(family)) continue;
                openByKey.computeIfAbsent(family + "|" + e.getDomain().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(e);
            }
        } catch (Exception e) { log.debug("açık alarmlar okunamadı: {}", e.toString()); alertsUnavailable = true; }

        List<Map<String, Object>> types = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        types.add(summarize(httpSpec(), canViewTeam, teamNames, openByKey, from, now, nowI, rows));
        types.add(summarize(pingSpec(), canViewTeam, teamNames, openByKey, from, now, nowI, rows));
        java.util.Set<String> activeHosts = activeInventoryHosts();
        // Sahipsiz kalıntı ayrımı (2026-11-19): yalnız envanter dışı satır varsa gerekir, ama tek sütunluk okuma ucuz.
        java.util.Set<String> networkHosts = activeHosts == null ? null : networkInventoryHosts();
        List<Map<String, Object>> orphans = new ArrayList<>();
        types.add(summarize(portSpec(activeHosts, networkHosts), canViewTeam, teamNames, openByKey, from, now, nowI, rows, orphans));
        types.add(summarize(dnsSpec(activeHosts, networkHosts), canViewTeam, teamNames, openByKey, from, now, nowI, rows, orphans));
        types.add(summarize(domainSpec(), canViewTeam, teamNames, openByKey, from, now, nowI, rows));
        types.add(summarize(keywordSpec(), canViewTeam, teamNames, openByKey, from, now, nowI, rows));
        types.add(summarize(pageSpec(), canViewTeam, teamNames, openByKey, from, now, nowI, rows));
        types.add(summarize(pageSpeedSpec(), canViewTeam, teamNames, openByKey, from, now, nowI, rows));
        types.add(summarize(scriptedSpec(), canViewTeam, teamNames, openByKey, from, now, nowI, rows));
        if (dbQueryMonitorRepo != null && dbQueryCheckRepo != null)
            types.add(summarize(dbQuerySpec(), canViewTeam, teamNames, openByKey, from, now, nowI, rows));
        if (heartbeatMonitorRepo != null && heartbeatEventRepo != null)
            types.add(summarize(heartbeatSpec(), canViewTeam, teamNames, openByKey, from, now, nowI, rows));

        // Pencerede çözülen alarmlar (tür başına) — kapsam: alarm satırının takımı görüş kapsamında (global → hepsi).
        // Gruplu sayım (tip, damgalı takım): sessiz kapanış sorguda elenir, kapsam takım sütunu üzerinden burada.
        Map<String, Long> resolvedByType = new HashMap<>();
        try {
            for (Object[] r : alertEventRepo.countRecoveredSinceByTypeAndTeam(from)) {
                if (r == null || r.length < 3 || r[0] == null) continue;
                Long teamId = r[1] instanceof Number tid ? tid.longValue() : null;
                long n = r[2] instanceof Number c ? c.longValue() : 0L;
                if (n <= 0) continue;
                if (!seesAllAlerts && !(teamId != null && canViewTeam.test(teamId))) continue;
                String family = MonitorTypeCatalog.typeOfAlert(String.valueOf(r[0]));
                if (family == null) continue;
                resolvedByType.merge(family, n, Long::sum);
            }
        } catch (Exception e) { log.debug("çözülen alarmlar okunamadı: {}", e.toString()); }
        for (Map<String, Object> t : types) t.put("resolved_window", resolvedByType.getOrDefault(String.valueOf(t.get("type")), 0L));

        linkStandaloneTwins(rows);

        Map<String, Object> totals = new LinkedHashMap<>();
        for (String k : List.of("total", "active", "paused", "inventory_inactive", "orphans", "deleted", "down", "stale", "unknown",
                "checks_window", "failed_window", "open_alerts", "open_critical", "resolved_window")) {
            long sum = 0;
            for (Map<String, Object> t : types) sum += ((Number) t.getOrDefault(k, 0L)).longValue();
            totals.put(k, sum);
        }
        totals.put("success_rate_window", successRate(((Number) totals.get("checks_window")).longValue(),
                ((Number) totals.get("failed_window")).longValue()));
        String lastChecked = null;
        for (Map<String, Object> t : types) {
            Object v = t.get("last_checked_at");
            if (v instanceof String s && (lastChecked == null || s.compareTo(lastChecked) > 0)) lastChecked = s;
        }
        totals.put("last_checked_at", lastChecked);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generated_at", now);
        out.put("window_hours", h);
        out.put("totals", totals);
        out.put("types", types);
        out.put("monitors", rows);
        // Envanter kaydı olmayan türev Port / DNS kalıntıları (2026-11-19) — sayılara girmez; pano ayrı gösterir.
        out.put("orphans", orphans);
        // Okuma hatası işareti (2026-10-18, Grafana aktarıcısı): açık alarmlar okunamadıysa durumlar alarmsız hesaplandı —
        // "düşük" bir izleme "sağlıklı" görünebilir. Alan YALNIZ hata varken yazılır (normal yanıt bayt bayt aynı);
        // MonitoringMetricsExporter bu durumda izleme durumlarını dışa vermez (sahte "up" yok).
        if (alertsUnavailable) out.put("alerts_unavailable", true);
        return out;
    }

    private <M, C> Map<String, Object> summarize(TypeSpec<M, C> spec, Predicate<Long> canViewTeam, Map<Long, String> teamNames,
                                                 Map<String, List<AlertEvent>> openByKey, String from, String now, Instant nowI,
                                                 List<Map<String, Object>> rows) {
        return summarize(spec, canViewTeam, teamNames, openByKey, from, now, nowI, rows, null);
    }

    /** {@code orphans}: sahipsiz kalıntı satırlarının toplandığı liste (yalnız Port / DNS); null → toplanmaz, yalnız sayılır. */
    private <M, C> Map<String, Object> summarize(TypeSpec<M, C> spec, Predicate<Long> canViewTeam, Map<Long, String> teamNames,
                                                 Map<String, List<AlertEvent>> openByKey, String from, String now, Instant nowI,
                                                 List<Map<String, Object>> rows, List<Map<String, Object>> orphans) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("type", spec.type());
        long total = 0, active = 0, paused = 0, deleted = 0, down = 0, stale = 0, unknown = 0, openAlerts = 0, openCritical = 0;
        long checks = 0, failed = 0, inventoryInactive = 0, orphanCount = 0;
        String lastChecked = null;

        List<M> monitors;
        // Okuma hatası işaretleri (2026-10-18): yalnız hata varken yazılır — türün sayıları "0 izleme / bilinmiyor" diye
        // okunmasın (Grafana aktarıcısı o türü dışa VERMEZ; ekran yanıtı hatasız durumda bayt bayt aynı).
        boolean monitorsUnavailable = false, checksUnavailable = false, statsUnavailable = false;
        try { monitors = spec.monitors().get(); } catch (Exception e) { log.warn("{} izlemeleri okunamadı: {}", spec.type(), e.toString()); monitors = List.of(); monitorsUnavailable = true; }
        List<M> visible = new ArrayList<>();
        for (M m : monitors) {
            if (m == null) continue;
            Long team = spec.team().apply(m);
            if (!canViewTeam.test(team)) continue;
            visible.add(m);
        }
        Map<Long, C> latest = new HashMap<>();
        try {
            for (C c : spec.latest().get()) { Long id = spec.checkMonitorId().apply(c); if (id != null) latest.putIfAbsent(id, c); }
        } catch (Exception e) { log.debug("{} son kontrolleri okunamadı: {}", spec.type(), e.toString()); checksUnavailable = true; }

        List<Long> ids = new ArrayList<>();
        for (M m : visible) if (!Boolean.TRUE.equals(spec.deleted().apply(m))) ids.add(spec.id().apply(m));
        // [toplam, başarılı, ortalama yanıt (ms, yoksa -1), ortalamanın ağırlığı (ölçümlü kontrol sayısı)]
        Map<Long, long[]> stats = new HashMap<>();
        boolean hasAvg = AVG_RESPONSE_TYPES.contains(spec.type());
        if (!ids.isEmpty()) {
            try {
                for (Object[] r : spec.stats().run(ids, from, now)) {
                    if (r == null || r.length < 3 || r[0] == null) continue;
                    long tot = r[1] instanceof Number n ? n.longValue() : 0L;
                    long ok = r[2] instanceof Number n ? n.longValue() : 0L;
                    long avg = hasAvg && r.length > 3 && r[3] instanceof Number a ? Math.round(a.doubleValue()) : -1L;
                    // Ağırlık: ölçümü olan kontrol sayısı (5. sütun); Sentetik sorgusunda yok → toplam koşum.
                    long weight = avg < 0 ? 0L : r.length > 4 && r[4] instanceof Number w ? w.longValue() : tot;
                    stats.put(((Number) r[0]).longValue(), new long[]{ tot, ok, avg, weight });
                }
            } catch (Exception e) { log.debug("{} pencere sayımı okunamadı: {}", spec.type(), e.toString()); statsUnavailable = true; }
        }
        double avgSum = 0; long avgWeight = 0;
        // Nabız (12. tür): veritabanı saati ve tatil takvimi türde ETKİN satır varken bir kez okunur (saat başka türde hiç
        // çapalanmaz — nabız izlemesi olmayan kurulumda tek bir saat deyimi çalışmaz).
        long hbNowMs = Long.MIN_VALUE;
        Set<java.time.LocalDate> hbHolidays = Set.of();

        for (M m : visible) {
            Long id = spec.id().apply(m);
            boolean isDeleted = Boolean.TRUE.equals(spec.deleted().apply(m));
            boolean unmonitored = Boolean.TRUE.equals(spec.unmonitored().apply(m));   // envanter pasif → tarama atlar
            // Sahipsiz kalıntı (envanterde kaydı hiç yok): sayılmaz, satırlara girmez — ayrı listede (2026-11-19)
            if (unmonitored && !isDeleted && Boolean.TRUE.equals(spec.orphan().apply(m))) {
                orphanCount++;
                if (orphans != null) {
                    Map<String, Object> o = new LinkedHashMap<>();
                    o.put("type", spec.type());
                    o.put("id", id);
                    o.put("name", spec.name().apply(m));
                    o.put("target", spec.target().apply(m));
                    Long oTeam = spec.team().apply(m);
                    o.put("team_id", oTeam);
                    o.put("team_name", oTeam != null ? teamNames.get(oTeam) : null);
                    C oc = latest.get(id);
                    o.put("last_checked_at", oc != null ? spec.checkedAt().apply(oc) : null);
                    orphans.add(o);
                }
                continue;
            }
            boolean isActive = Boolean.TRUE.equals(spec.active().apply(m)) && !unmonitored;
            String target = spec.target().apply(m);
            C c = latest.get(id);
            String checkedAt = c != null ? spec.checkedAt().apply(c) : null;
            Boolean ok = c != null ? spec.ok().apply(c) : null;
            // Taramanın atladığı (envanterden çıkmış) satıra açık alarm BAĞLANMAZ: alarm hedef anahtarıyla eşleşir ve
            // aynı host'un taranan bağımsız izlemesine aittir — iki satıra bağlanırsa açık alarm iki kez sayılır, eski
            // satır "sorunlu" görünürdü (2026-10-01 prod: outboundivrtahprod'un eski Port satırı).
            List<AlertEvent> open = target == null || unmonitored ? List.of()
                    : openByKey.getOrDefault(spec.type() + "|" + target.toLowerCase(Locale.ROOT), List.of());
            String openLevel = null;
            String openSince = null;
            boolean allAcked = !open.isEmpty();
            for (AlertEvent e : open) {
                if (rank(e.getAlertLevel()) > rank(openLevel)) openLevel = e.getAlertLevel();
                String created = e.getCreatedAt();
                if (created != null && (openSince == null || created.compareTo(openSince) < 0)) openSince = created;
                if (!Boolean.TRUE.equals(e.getAcknowledged())) allAcked = false;
            }

            // Nabız: karar değerlendiriciden (alarmla aynı kural — son olayın "ok"u değil: geç gelen bir başarı ok=false
            // taşır ama sorun bitmiştir).
            com.sitemonitor.service.heartbeat.HeartbeatEvaluator.Verdict hbv = null;
            if (m instanceof com.sitemonitor.model.HeartbeatMonitor hm && isActive && !isDeleted) {
                if (hbNowMs == Long.MIN_VALUE) { hbNowMs = heartbeatNowMs(nowI); hbHolidays = holidays(); }
                hbv = heartbeatVerdict(hm, hbNowMs, hbHolidays);
            }

            String status;
            if (isDeleted) status = "deleted";
            else if (!isActive) status = "paused";
            // Nabız ASLA "gecikmiş" (stale) olmaz: gecikme ZATEN alarmdır (LATE); bekleme / anahtarsız → "bilinmiyor"
            else if (m instanceof com.sitemonitor.model.HeartbeatMonitor) status = heartbeatStatus(hbv, !open.isEmpty());
            else if (c == null) status = "unknown";
            else if (!open.isEmpty() || Boolean.FALSE.equals(ok)) status = "down";
            else if (m instanceof com.sitemonitor.model.DbQueryMonitor dq ? isDbQueryStale(dq, nowI)
                    // Zamanlamalı sentetik izleme (k6r D2) ve Sayfa Hızı (2026-11-15, madde 14): planlı çalışma kuralı
                    : m instanceof com.sitemonitor.model.PlannedSchedule sm && ScriptedSchedule.hasPlan(sm)
                            ? isScriptedStale(sm, checkedAt, nowI, holidays())
                    : isStale(checkedAt, spec.interval().apply(m), nowI)) status = "stale";
            // Veritabanı sorgusu (r177, H-2): sorgu çalıştı ama kural değerlendirilemedi — yeşil SAYILMAZ (nötr "değerlendirilemedi")
            else if (c instanceof com.sitemonitor.model.DbQueryCheck dc && dbQueryUnevaluable(dc)) status = "unknown";
            else status = "up";

            total++;
            if (isDeleted) deleted++;
            else if (!isActive) { paused++; if (unmonitored) inventoryInactive++; }
            else active++;
            if ("down".equals(status)) down++;
            if ("stale".equals(status)) stale++;
            if ("unknown".equals(status)) unknown++;
            if (!isDeleted) { openAlerts += open.size(); for (AlertEvent e : open) if ("CRITICAL".equalsIgnoreCase(e.getAlertLevel())) openCritical++; }
            long[] st = stats.get(id);
            long rowChecks = st != null ? st[0] : 0L, rowFailed = st != null ? Math.max(0, st[0] - st[1]) : 0L;
            checks += rowChecks; failed += rowFailed;
            Long rowAvg = st != null && st[2] >= 0 ? st[2] : null;
            if (rowAvg != null && st[3] > 0) { avgSum += (double) rowAvg * st[3]; avgWeight += st[3]; }
            if (checkedAt != null && (lastChecked == null || checkedAt.compareTo(lastChecked) > 0)) lastChecked = checkedAt;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("type", spec.type());
            row.put("id", id);
            row.put("name", spec.name().apply(m));
            row.put("target", target);
            Long team = spec.team().apply(m);
            row.put("team_id", team);
            row.put("team_name", team != null ? teamNames.get(team) : null);
            row.put("active", isActive);
            row.put("deleted", isDeleted);
            row.put("standalone", spec.standalone().apply(m));
            row.put("inventory_inactive", unmonitored);
            row.put("status", status);
            row.put("last_checked_at", checkedAt);
            row.put("last_ok", ok);
            row.put("response_ms", c != null ? spec.responseMs().apply(c) : null);
            row.put("last_error", c != null ? spec.error().apply(c) : null);
            row.put("interval_seconds", spec.interval().apply(m));
            row.put("open_alerts", open.size());
            row.put("open_alert_level", openLevel);
            row.put("open_since", openSince);
            row.put("open_acknowledged", allAcked);
            row.put("checks_window", rowChecks);
            row.put("failed_window", rowFailed);
            row.put("success_rate_window", successRate(rowChecks, rowFailed));
            row.put("avg_response_ms_window", rowAvg);
            // İzleme grubu (2026-10-01, Durum Sayfası): hizmet = takım + grup adı. Yüklenmiş entity'den — ek sorgu YOK.
            row.put("group_name", groupNameOf(m));
            // Veritabanı sorgusu (2026-10-31 inceleme O4 / O5): açık alarmlardan biri SORGU HATASI mı (durum sayfası yalnız
            // bunu kesinti sayar; kural ihlali / yavaşlık en fazla "degraded") ve art arda atlanan çalıştırma.
            // Anahtar kelime (kw son inceleme O-6): açık alarmların HEPSİ içerik değişimi (KEYWORD_CHANGED) mi — durum sayfası bunu
            // kesinti saymaz (sayfa ayakta, içerik farklı; en fazla "degraded"). Pano satır durumu değişmez (dbquery emsali).
            if (m instanceof com.sitemonitor.model.KeywordMonitor) {
                row.put("open_change_only", !open.isEmpty() && open.stream().allMatch(e ->
                        com.sitemonitor.service.EscalationService.TYPE_KEYWORD_CHANGED.equals(e.getAlertType())));
            }
            if (m instanceof com.sitemonitor.model.DbQueryMonitor dq) {
                row.put("open_query_failure", open.stream().anyMatch(e ->
                        com.sitemonitor.service.EscalationService.TYPE_DBQUERY_FAIL.equals(e.getAlertType())));
                row.put("skipped_runs", dq.getSkippedRuns() == null ? 0 : dq.getSkippedRuns());
                row.put("skipped_since", dq.getSkippedSince());
                // r177: son çalıştırma "değerlendirilemedi" (status unknown'ın nedeni — "henüz çalışmadı"dan ayrılsın)
                row.put("rule_unevaluable", c instanceof com.sitemonitor.model.DbQueryCheck dc && dbQueryUnevaluable(dc));
                row.put("unknown_runs", dq.getUnknownRuns() == null ? 0 : dq.getUnknownRuns());
            }
            // Nabız (12. tür): değerlendiricinin durumu + sonraki beklenen an (UTC ISO). İşin mesajı kurum geneline çıkmaz.
            if (m instanceof com.sitemonitor.model.HeartbeatMonitor) {
                row.put("hb_state", hbv != null ? hbv.state()
                        : !isActive ? com.sitemonitor.service.heartbeat.HeartbeatEvaluator.STATE_PAUSED : null);
                row.put("next_expected_at", hbv != null ? com.sitemonitor.service.heartbeat.HeartbeatAlarmText.iso(hbv.dueMs()) : null);
            }
            rows.add(row);
        }

        t.put("total", total); t.put("active", active); t.put("paused", paused); t.put("deleted", deleted);
        // paused'un alt kümesi: envanterden çıkmış (taramanın atladığı) eski envanter-türevi satırlar — tür sayfası
        // bunları listelemez; kart "aktif + duraklatılmış" sayısını sayfayla eşlemek için bunu düşer.
        t.put("inventory_inactive", inventoryInactive);
        // Sahipsiz kalıntı (2026-11-19): total / paused'a DAHİL DEĞİL; yalnız bilgi.
        t.put("orphans", orphanCount);
        t.put("down", down); t.put("stale", stale); t.put("unknown", unknown);
        t.put("checks_window", checks); t.put("failed_window", failed);
        t.put("success_rate_window", successRate(checks, failed));
        t.put("avg_response_ms_window", avgWeight > 0 ? Math.round(avgSum / avgWeight) : null);
        t.put("open_alerts", openAlerts); t.put("open_critical", openCritical);
        t.put("last_checked_at", lastChecked);
        if (monitorsUnavailable) t.put("unavailable", true);
        if (checksUnavailable) t.put("checks_unavailable", true);
        if (statsUnavailable) t.put("stats_unavailable", true);
        return t;
    }

    /** Sorgu çalıştı, kural değerlendirilemedi (r177 {@code status = UNKNOWN}) — sağlıklı sayılmaz. */
    static boolean dbQueryUnevaluable(com.sitemonitor.model.DbQueryCheck c) {
        return c != null && Boolean.TRUE.equals(c.getOk())
                && com.sitemonitor.model.DbQueryCheck.STATUS_UNKNOWN.equals(c.getStatus());
    }

    /**
     * Nabız satırının pano durumu (2026-11-26, 12. tür): açık alarm ya da değerlendiricinin sorunu (LATE / FAIL / OVERRUN)
     * → "down"; henüz hiç sonuç sinyali gelmedi (WAITING) ya da anahtar üretilmedi (NO_KEY) → "unknown" (yeşil SAYILMAZ);
     * karar hesaplanamadı → "unknown"; aksi halde "up". "stale" ASLA üretilmez: beklenen sinyalin gelmemesi zaten LATE
     * alarmıdır (aralığın katı kuralı burada yanlış olurdu — günlük cron her gece "gecikmiş" görünürdü).
     */
    static String heartbeatStatus(com.sitemonitor.service.heartbeat.HeartbeatEvaluator.Verdict v, boolean hasOpenAlarm) {
        if (hasOpenAlarm) return "down";
        if (v == null) return "unknown";
        if (v.hasProblem()) return "down";
        String s = v.state();
        if (com.sitemonitor.service.heartbeat.HeartbeatEvaluator.STATE_WAITING.equals(s)
                || com.sitemonitor.service.heartbeat.HeartbeatEvaluator.STATE_NO_KEY.equals(s)) return "unknown";
        return "up";
    }

    /** Nabız kararı (saf değerlendirici); bozuk satırda null — çağıran "bilinmiyor" gösterir. */
    static com.sitemonitor.service.heartbeat.HeartbeatEvaluator.Verdict heartbeatVerdict(
            com.sitemonitor.model.HeartbeatMonitor m, long nowMs, Set<java.time.LocalDate> holidays) {
        try {
            return com.sitemonitor.service.heartbeat.HeartbeatEvaluator.evaluate(
                    com.sitemonitor.service.heartbeat.HeartbeatEvaluator.of(m), nowMs, holidays == null ? Set.of() : holidays);
        } catch (Exception e) {
            log.debug("nabız kararı hesaplanamadı (#{}): {}", m.getId(), e.toString());
            return null;
        }
    }

    /** Nabzın "şimdi"si: veritabanına çapalı saat (alarmla aynı); saat yok / okunamaz → uygulama saati. */
    private long heartbeatNowMs(Instant nowI) {
        com.sitemonitor.service.heartbeat.HeartbeatClock clock = heartbeatClock;
        if (clock != null) {
            try { return clock.nowMs(); } catch (Exception e) { log.debug("nabız saati okunamadı: {}", e.toString()); }
        }
        return nowI.toEpochMilli();
    }

    /** Veritabanı sorgusunun planlı çalışmasından sonra "gecikmiş" sayılmadan önce tanınan pay: max(2 × tarama tıkı, 5 dk). */
    static final long DBQUERY_STALE_GRACE_SECONDS = 300;
    /**
     * Art arda atlanan (eşzamanlılık izni yok / iç hata) çalıştırma bu kadar süredir sürüyorsa izleme "gecikmiş" (2026-10-31
     * inceleme O5): zamanlayıcı yeniden denemeyi ~10 dk sürdürür (20 × 30 sn tık), sonra bir sonraki planlı çalışmayı bekler.
     */
    static final long DBQUERY_SKIP_STALE_SECONDS = 600;

    /**
     * Veritabanı sorgu izlemesi "gecikmiş" mi — planlı çalışma kuralı ({@link #isDbQueryStale(String, Instant)}) YA DA
     * çalıştırmalar {@link #DBQUERY_SKIP_STALE_SECONDS}'tan uzun süredir art arda ATLANIYOR (2026-10-31 inceleme O5: plan
     * her dönem ileri yazıldığı için sürekli atlanan izleme son eski sonuçla sessizce "güncel" görünüyordu). Genel bakış ve
     * "bugün" paneli bu kuralı kullanır.
     */
    public static boolean isDbQueryStale(com.sitemonitor.model.DbQueryMonitor m, Instant now) {
        if (m == null) return false;
        return isDbQueryStale(m.getNextRunAt(), now) || skippedTooLong(m.getSkippedSince(), now);
    }

    /**
     * Zamanlamalı (pencere / yasak / tatil / cron) sentetik izleme "gecikmiş" mi (k6r D2, 2026-10-31) — veritabanı sorgu
     * izlemesinin planlı çalışma kuralı ({@link #isDbQueryStale(String, Instant)}): pencere dışında beklemek gecikme DEĞİL,
     * planlı koşum ({@code next_run_at}) + pay geçtiyse gecikmiş. Düz aralıktaki izleme bu kurala girmez (çağıran
     * {@code ScriptedSchedule.hasPlan} ile ayırır; bugünkü aralık kuralı).
     */
    public static boolean isScriptedStale(com.sitemonitor.model.PlannedSchedule m, Instant now) {
        return m != null && isDbQueryStale(m.getNextRunAt(), now);
    }

    /**
     * Zamanlamalı sentetik izlemenin planlı koşumu yapılmadan geçti mi (k6r inceleme #3): son kontrolden SONRAKİ ilk planlı
     * koşum + bu pay geçtiyse ve daha yeni kontrol yoksa gecikmiş. Pay, tarama tıkı (60 sn) + k6 izni beklemesi + süreç tavanı
     * (180 sn) sığsın diye {@value} sn — uzun süren normal bir koşum gecikmiş görünmesin.
     */
    static final long SCRIPTED_MISSED_RUN_GRACE_SECONDS = 600;

    /**
     * Zamanlamalı sentetik izleme gecikmiş mi (k6r inceleme #3, 2026-10-31): planlı çalışma kuralı
     * ({@link #isScriptedStale(com.sitemonitor.model.PlannedSchedule, Instant)}) YA DA son kontrolden sonraki ilk planlı koşum
     * + {@link #SCRIPTED_MISSED_RUN_GRACE_SECONDS} geçti ve yeni kontrol yok. İkinci kural şarttır: geçici atlamada (havuz dolu,
     * k6 yok, dosya okuma engeli) plan ({@code next_run_at}) her dönem ileri yazıldığından birinci kural tek başına koşmayan
     * izlemeyi son eski sonuçla "güncel" (yeşil) gösterirdi. Son kontrol okunamazsa / yoksa yalnız birinci kural (çağıran
     * kontrolü hiç olmayan izlemeyi zaten "bilinmiyor" gösterir).
     *
     * @param lastCheckedAt son kontrol anı (UTC, "yyyy-MM-ddTHH:mm:ss"; "Z" / kesir / boşluk da okunur)
     */
    public static boolean isScriptedStale(com.sitemonitor.model.PlannedSchedule m, String lastCheckedAt, Instant now,
                                          Set<java.time.LocalDate> holidays) {
        if (m == null || now == null) return false;
        if (isDbQueryStale(m.getNextRunAt(), now)) return true;
        return missedPlannedRun(ScriptedSchedule.specOf(m), parseUtc(lastCheckedAt), now, holidays);
    }

    /** Son kontrolden sonraki ilk planlı koşum + {@link #SCRIPTED_MISSED_RUN_GRACE_SECONDS} şimdiden önce mi (saf). */
    static boolean missedPlannedRun(com.sitemonitor.service.dbquery.DbQuerySchedule.Spec spec, Instant lastCheck, Instant now,
                                    Set<java.time.LocalDate> holidays) {
        if (spec == null || lastCheck == null || now == null) return false;
        try {
            Instant next = com.sitemonitor.service.dbquery.DbQuerySchedule.nextAfter(spec, lastCheck,
                    holidays == null ? Set.of() : holidays);
            return next != null && next.plusSeconds(SCRIPTED_MISSED_RUN_GRACE_SECONDS).isBefore(now);
        } catch (Exception e) {
            return false;
        }
    }

    /** UTC zaman metni → an ("yyyy-MM-ddTHH:mm:ss"; "Z" / boşluk / kesir de okunur); okunamazsa null. */
    static Instant parseUtc(String at) {
        if (at == null || at.isBlank()) return null;
        try {
            return java.time.LocalDateTime.parse(at.trim().replace(' ', 'T').replace("Z", ""),
                    DateTimeFormatter.ISO_LOCAL_DATE_TIME).toInstant(ZoneOffset.UTC);
        } catch (Exception e) {
            return null;
        }
    }

    /** Tatil günleri (60 sn bellekli servis); okunamaz / servis yok → boş küme (tatil yok sayılır — en kötü gecikmiş görünür). */
    private Set<java.time.LocalDate> holidays() {
        com.sitemonitor.service.dbquery.HolidayCalendarService h = holidayCalendar;
        if (h == null) return Set.of();
        try {
            Set<java.time.LocalDate> d = h.days();
            return d == null ? Set.of() : d;
        } catch (Exception e) {
            return Set.of();
        }
    }

    static boolean skippedTooLong(String skippedSince, Instant now) {
        if (skippedSince == null || skippedSince.isBlank() || now == null) return false;
        try {
            Instant since = java.time.LocalDateTime.parse(skippedSince.trim().replace(' ', 'T').replace("Z", ""),
                    DateTimeFormatter.ISO_LOCAL_DATE_TIME).toInstant(ZoneOffset.UTC);
            return since.plusSeconds(DBQUERY_SKIP_STALE_SECONDS).isBefore(now);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Veritabanı sorgu izlemesi "gecikmiş" mi (2026-10-31): vade izlemenin KENDİ zamanlamasından gelir (cron, izinli / yasak
     * pencereler, tatil) — aralığın katı kuralı burada YANLIŞ olurdu (günlük cron'u ya da mesai dışı penceresi olan izleme
     * her gece "gecikmiş" görünürdü). Kural: planlı çalışma ({@code next_run_at}) + {@link #DBQUERY_STALE_GRACE_SECONDS}
     * geçtiyse gecikmiş; pencere dışında beklemek gecikme DEĞİL (plan bir sonraki uygun ana yazılır). Plan yoksa (henüz
     * hesaplanmadı / uygun an yok) gecikme yok.
     */
    static boolean isDbQueryStale(String nextRunAt, Instant now) {
        if (nextRunAt == null || nextRunAt.isBlank()) return false;
        try {
            // "yyyy-MM-ddTHH:mm:ss" (UTC) yazılır; "Z" son eki ya da kesirli saniye de okunur (yazan katmandan bağımsız).
            Instant next = java.time.LocalDateTime.parse(nextRunAt.trim().replace(' ', 'T').replace("Z", ""),
                    DateTimeFormatter.ISO_LOCAL_DATE_TIME).toInstant(ZoneOffset.UTC);
            return next.plusSeconds(DBQUERY_STALE_GRACE_SECONDS).isBefore(now);
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isStale(String checkedAt, Integer intervalSeconds, Instant now) {
        if (checkedAt == null) return false;
        try {
            Instant at = java.time.LocalDateTime.parse(checkedAt, DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")).toInstant(ZoneOffset.UTC);
            long limit = intervalSeconds != null && intervalSeconds > 0 ? (long) intervalSeconds * STALE_FACTOR : STALE_FALLBACK_SECONDS;
            return at.plusSeconds(Math.max(limit, 600)).isBefore(now);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Envanterden çıkmış eski envanter-türevi satıra (taramanın atladığı, {@code inventory_inactive}) aynı türde, aynı
     * hedefte (büyük/küçük harf duyarsız — bağımsız izleme küçük harfle kaydedilir) AKTİF ve silinmemiş bağımsız
     * (standalone) izleme varsa onu {@code standalone_twin} olarak bağlar: host'un ASIL kontrolü odur, arayüz
     * "duraklatılmış" açıklamasında ona yönlendirir. Yalnız yüklenmiş satırlardan — ek sorgu yok.
     */
    static void linkStandaloneTwins(List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> live = new HashMap<>();
        for (Map<String, Object> r : rows) {
            if (!Boolean.TRUE.equals(r.get("standalone")) || !Boolean.TRUE.equals(r.get("active"))
                    || Boolean.TRUE.equals(r.get("deleted")) || !(r.get("target") instanceof String tg)) continue;
            live.putIfAbsent(r.get("type") + "|" + tg.trim().toLowerCase(Locale.ROOT), r);
        }
        for (Map<String, Object> r : rows) {
            if (!Boolean.TRUE.equals(r.get("inventory_inactive")) || !(r.get("target") instanceof String tg)) continue;
            Map<String, Object> twin = live.get(r.get("type") + "|" + tg.trim().toLowerCase(Locale.ROOT));
            if (twin == null) continue;
            Map<String, Object> link = new LinkedHashMap<>();
            link.put("id", twin.get("id"));
            link.put("name", twin.get("name"));
            link.put("target", twin.get("target"));
            link.put("status", twin.get("status"));
            r.put("standalone_twin", link);
        }
    }

    /**
     * Başarı oranı (%, tek ondalık) — koşum yoksa null. Tür, satır ve toplam AYNI yuvarlamayı kullanır. Hata varken ASLA
     * 100 ({@link com.sitemonitor.util.AvailabilityMath}; kapı incelemesi 2026-11-15: 2 000 koşumda 1 hata "%100,0").
     */
    static Double successRate(long checks, long failed) {
        return checks > 0 ? com.sitemonitor.util.AvailabilityMath.pct(checks, Math.max(0L, checks - failed), 1) : null;
    }

    private static int rank(String level) {
        if (level == null) return 0;
        return switch (level.toUpperCase(Locale.ROOT)) { case "CRITICAL" -> 3; case "HIGH" -> 2; case "WARNING" -> 1; default -> 0; };
    }

    private static Long asLong(Object v) { return v instanceof Number n ? n.longValue() : null; }

    // ── Tür tanımları ─────────────────────────────────────────────────────────

    private TypeSpec<HttpMonitor, HttpCheck> httpSpec() {
        return new TypeSpec<>("http", httpMonitorRepo::findAllByOrderByNameAsc,
                HttpMonitor::getId, m -> nz(m.getName(), m.getUrl()), HttpMonitor::getUrl, HttpMonitor::getTeamId,
                HttpMonitor::getActive, m -> false, HttpMonitor::getIntervalSeconds,
                httpCheckRepo::findLatestPerMonitor, HttpCheck::getMonitorId,
                c -> c.getError() == null && Boolean.TRUE.equals(c.getOk()), HttpCheck::getCheckedAt, HttpCheck::getResponseMs, HttpCheck::getError,
                httpCheckRepo::weeklyStatsByMonitor);
    }

    private TypeSpec<PingMonitor, PingCheck> pingSpec() {
        return new TypeSpec<>("ping", pingMonitorRepo::findAllByOrderByNameAsc,
                PingMonitor::getId, m -> nz(m.getName(), m.getHost()), PingMonitor::getHost, PingMonitor::getTeamId,
                PingMonitor::getActive, m -> false, PingMonitor::getIntervalSeconds,
                pingCheckRepo::findLatestPerMonitor, PingCheck::getMonitorId,
                c -> Boolean.TRUE.equals(c.getUp()), PingCheck::getCheckedAt, PingCheck::getRttMs, PingCheck::getError,
                pingCheckRepo::weeklyStatsByMonitor);
    }

    private TypeSpec<PortMonitor, PortCheck> portSpec(java.util.Set<String> activeHosts, java.util.Set<String> networkHosts) {
        return new TypeSpec<>("port", portMonitorRepo::findAllByOrderByNameAsc,
                PortMonitor::getId, m -> nz(m.getName(), m.getHost() + ":" + m.getPort()), PortMonitor::getHost, PortMonitor::getTeamId,
                PortMonitor::getActive, m -> m.getDeletedAt() != null, PortMonitor::getIntervalSeconds,
                portCheckRepo::findLatestPerMonitor, PortCheck::getMonitorId,
                c -> Boolean.TRUE.equals(c.getOpen()), PortCheck::getCheckedAt, PortCheck::getResponseMs, PortCheck::getError,
                portCheckRepo::weeklyStatsByMonitor,
                m -> inventoryInactive(activeHosts, m.getStandalone(), m.getHost()), m -> Boolean.TRUE.equals(m.getStandalone()),
                m -> orphanDerived(networkHosts, m.getStandalone(), m.getHost()));
    }

    private TypeSpec<DnsMonitor, com.sitemonitor.model.DnsRecord> dnsSpec(java.util.Set<String> activeHosts, java.util.Set<String> networkHosts) {
        return new TypeSpec<>("dns", dnsMonitorRepo::findAllByOrderByNameAsc,
                DnsMonitor::getId, m -> nz(m.getName(), m.getDomain()), DnsMonitor::getDomain, DnsMonitor::getTeamId,
                DnsMonitor::getActive, m -> m.getDeletedAt() != null, DnsMonitor::getIntervalSeconds,
                dnsRecordRepo::findLatestPerMonitor, com.sitemonitor.model.DnsRecord::getMonitorId,
                c -> c.getValue() != null && !c.getValue().isBlank(), com.sitemonitor.model.DnsRecord::getCheckedAt,
                com.sitemonitor.model.DnsRecord::getResponseMs, c -> null,
                dnsRecordRepo::weeklyStatsByMonitor,
                m -> inventoryInactive(activeHosts, m.getStandalone(), m.getDomain()), m -> Boolean.TRUE.equals(m.getStandalone()),
                m -> orphanDerived(networkHosts, m.getStandalone(), m.getDomain()));
    }

    private TypeSpec<DomainMonitor, DomainCheck> domainSpec() {
        return new TypeSpec<>("domain", domainMonitorRepo::findAllByOrderByNameAsc,
                DomainMonitor::getId, m -> nz(m.getName(), m.getDomain()), DomainMonitor::getDomain, DomainMonitor::getTeamId,
                DomainMonitor::getActive, m -> false, DomainMonitor::getIntervalSeconds,
                domainCheckRepo::findLatestPerMonitor, DomainCheck::getMonitorId,
                c -> c.getError() == null && !"UNKNOWN".equalsIgnoreCase(c.getStatus()), DomainCheck::getCheckedAt, c -> null, DomainCheck::getError,
                domainCheckRepo::weeklyStatsByMonitor);
    }

    private TypeSpec<KeywordMonitor, KeywordResult> keywordSpec() {
        return new TypeSpec<>("keyword", keywordMonitorRepo::findAllByOrderByNameAsc,
                KeywordMonitor::getId, m -> nz(m.getName(), m.getUrl()), KeywordMonitor::getUrl, KeywordMonitor::getTeamId,
                KeywordMonitor::getActive, m -> false, KeywordMonitor::getIntervalSeconds,
                keywordResultRepo::findLatestPerMonitor, KeywordResult::getMonitorId,
                c -> c.getError() == null && Boolean.TRUE.equals(c.getOk()), KeywordResult::getCheckedAt, KeywordResult::getResponseMs, KeywordResult::getError,
                keywordResultRepo::weeklyStatsByMonitor);
    }

    private TypeSpec<PageMonitor, PageCheck> pageSpec() {
        return new TypeSpec<>("page", pageMonitorRepo::findAllByOrderByNameAsc,
                PageMonitor::getId, m -> nz(m.getName(), m.getUrl()), PageMonitor::getUrl, PageMonitor::getTeamId,
                PageMonitor::getActive, m -> false, PageMonitor::getIntervalSeconds,
                pageCheckRepo::findLatestPerMonitor, PageCheck::getMonitorId,
                c -> c.getError() == null && Boolean.TRUE.equals(c.getOk()), PageCheck::getCheckedAt, PageCheck::getResponseMs, PageCheck::getError,
                pageCheckRepo::weeklyStatsByMonitor);
    }

    private TypeSpec<PageSpeedMonitor, PageSpeedCheck> pageSpeedSpec() {
        return new TypeSpec<>("pagespeed", pageSpeedMonitorRepo::findAllByOrderByNameAsc,
                PageSpeedMonitor::getId, m -> nz(m.getName(), m.getUrl()), PageSpeedMonitor::getUrl, PageSpeedMonitor::getTeamId,
                PageSpeedMonitor::getActive, m -> false, PageSpeedMonitor::getIntervalSeconds,
                pageSpeedCheckRepo::findLatestPerMonitor, PageSpeedCheck::getMonitorId,
                c -> Boolean.TRUE.equals(c.getOk()), PageSpeedCheck::getCheckedAt, PageSpeedCheck::getResponseMs, c -> null,
                pageSpeedCheckRepo::weeklyStatsByMonitor);
    }

    private TypeSpec<ScriptedMonitor, ScriptedCheck> scriptedSpec() {
        return new TypeSpec<>("scripted", scriptedMonitorRepo::findAllByOrderByNameAsc,
                ScriptedMonitor::getId, ScriptedMonitor::getName, ScriptedMonitor::getName, ScriptedMonitor::getTeamId,
                ScriptedMonitor::getActive, m -> false, ScriptedMonitor::getIntervalSeconds,
                scriptedCheckRepo::findLatestPerMonitor, ScriptedCheck::getMonitorId,
                c -> Boolean.TRUE.equals(c.getOk()), ScriptedCheck::getCheckedAt, ScriptedCheck::getDurationMs, ScriptedCheck::getError,
                scriptedCheckRepo::weeklyStatsByMonitor);
    }

    /** Veritabanı sorgusu: hedef = ad (alarm anahtarı); süre = sorgu süresi; ok = sorgu çalıştı (eşik ihlali kesinti değil). */
    private TypeSpec<com.sitemonitor.model.DbQueryMonitor, com.sitemonitor.model.DbQueryCheck> dbQuerySpec() {
        return new TypeSpec<>("dbquery", dbQueryMonitorRepo::findAllByOrderByNameAsc,
                com.sitemonitor.model.DbQueryMonitor::getId, com.sitemonitor.model.DbQueryMonitor::getName,
                com.sitemonitor.model.DbQueryMonitor::getName, com.sitemonitor.model.DbQueryMonitor::getTeamId,
                com.sitemonitor.model.DbQueryMonitor::getActive, m -> false, com.sitemonitor.model.DbQueryMonitor::getIntervalSeconds,
                dbQueryCheckRepo::findLatestPerMonitor, com.sitemonitor.model.DbQueryCheck::getMonitorId,
                c -> Boolean.TRUE.equals(c.getOk()), com.sitemonitor.model.DbQueryCheck::getCheckedAt,
                com.sitemonitor.model.DbQueryCheck::getDurationMs, com.sitemonitor.model.DbQueryCheck::getErrorMessage,
                dbQueryCheckRepo::weeklyStatsByMonitor);
    }

    /**
     * Nabız izleme (12. tür, 2026-11-26): hedef = ad (alarm anahtarı); "kontrol" = SON SONUÇ olayı (START hariç;
     * {@code findLatestTerminalPerMonitor} MAX biçimi); ok = ZAMANINDA başarı; an = {@code received_at}; süre = çalışma
     * süresi; hata metni YOK (işin mesajı kurum geneline çıkmaz). Pencere sayımı {@code weeklyStatsByMonitor}: sonuç = SUCCESS
     * + FAIL + MISSED, başarı = zamanında başarı. Ortalama yanıt türü DEĞİL ({@link #AVG_RESPONSE_TYPES}).
     */
    private TypeSpec<com.sitemonitor.model.HeartbeatMonitor, com.sitemonitor.model.HeartbeatEvent> heartbeatSpec() {
        return new TypeSpec<>("heartbeat", heartbeatMonitorRepo::findAllByOrderByNameAsc,
                com.sitemonitor.model.HeartbeatMonitor::getId, com.sitemonitor.model.HeartbeatMonitor::getName,
                com.sitemonitor.model.HeartbeatMonitor::getName, com.sitemonitor.model.HeartbeatMonitor::getTeamId,
                com.sitemonitor.model.HeartbeatMonitor::getActive, m -> false, com.sitemonitor.model.HeartbeatMonitor::getIntervalSeconds,
                heartbeatEventRepo::findLatestTerminalPerMonitor, com.sitemonitor.model.HeartbeatEvent::getMonitorId,
                c -> Boolean.TRUE.equals(c.getOk()), com.sitemonitor.model.HeartbeatEvent::getReceivedAt,
                com.sitemonitor.model.HeartbeatEvent::getDurationMs, c -> null,
                heartbeatEventRepo::weeklyStatsByMonitor);
    }

    private static String nz(String a, String b) { return a != null && !a.isBlank() ? a : b; }

    /**
     * İzlemenin grup adı (boş/boşluk → null) — dokuz türün hepsinde {@code group_name} sütunu var. {@link TypeSpec}'e yeni
     * bileşen eklemek yerine tür deseni: tür tanımları (ve onları kuran testler) değişmez.
     */
    static String groupNameOf(Object m) {
        String g = switch (m) {
            case HttpMonitor x -> x.getGroupName();
            case PingMonitor x -> x.getGroupName();
            case PortMonitor x -> x.getGroupName();
            case DnsMonitor x -> x.getGroupName();
            case DomainMonitor x -> x.getGroupName();
            case KeywordMonitor x -> x.getGroupName();
            case PageMonitor x -> x.getGroupName();
            case PageSpeedMonitor x -> x.getGroupName();
            case ScriptedMonitor x -> x.getGroupName();
            case com.sitemonitor.model.DbQueryMonitor x -> x.getGroupName();
            case com.sitemonitor.model.HeartbeatMonitor x -> x.getGroupName();
            case null, default -> null;
        };
        return g == null || g.isBlank() ? null : g.trim();
    }
}
