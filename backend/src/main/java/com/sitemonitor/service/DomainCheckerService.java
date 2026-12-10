package com.sitemonitor.service;

import com.sitemonitor.model.DomainCheck;
import com.sitemonitor.model.DomainMonitor;
import com.sitemonitor.repository.DomainCheckRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Alan adı süre-bitişi orkestratörü: kayıtlı domain'i (PSL) çözer → RDAP (birincil) → gerekirse WHOIS
 * (env-gated) → 4-seviyeli durum (OK/WARNING/CRITICAL/UNKNOWN) + EPP status sınıflaması + DNS çapraz
 * doğrulama (NS çözülüyor mu) + değişiklik tespiti (registrar/NS/status vs son başarılı kontrol) hesaplar,
 * geçmişe ({@link DomainCheck}) yazar. UNKNOWN "veri yok" = kendi başına bir durumdur (alarma dönüşür).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DomainCheckerService {

    private final PublicSuffixService psl;
    private final RdapDomainClient rdap;
    private final WhoisDomainClient whois;
    private final DnsCheckerService dns;
    private final DomainCheckRepository checkRepo;
    private final ActivityLogService activityLog;   // birleşik aktivite akışı (best-effort)
    private final DnsblCheckerService dnsbl;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** EPP kritik: anında CRITICAL (redemption/silme/hold). Normalleştirilmiş (harf-dışı atılmış, küçük). */
    static final Set<String> EPP_CRITICAL = Set.of("redemptionperiod", "pendingdelete", "serverhold", "clienthold");
    /** EPP uyarı: WARNING. */
    static final Set<String> EPP_WARN = Set.of("autorenewperiod", "pendingrenew");

    /** ZAMANLANMIŞ tur kontrolü — kontrol + persist + değişiklik tespiti (taban: son zamanlanmış veri satırı). */
    public Map<String, Object> check(DomainMonitor m) {
        return check(m, false, false);
    }

    /**
     * ELLE kontrol ("Şimdi kontrol et") ve Kayıt sekmesinin canlı sorgusu (2026-09-29). Sonuç kaydedilir ve geçmişte
     * görünür ({@code manual=true}); ama zamanlanmış DOMAINMON_CHANGED tabanı OLMAZ — elle kontrol alarm açmadığı için
     * gördüğü değişikliği sonraki zamanlanmış tur yine "değişti" olarak algılar ve alarmı o açar.
     */
    public Map<String, Object> checkManual(DomainMonitor m) {
        return check(m, true, true);
    }

    /**
     * Teyit / kurtarma YENİDEN KONTROLÜ ({@code SchedulerService.recheckDomainFor}, 2026-09-29). Otomatiktir (etkinlik
     * günlüğünde zamanlanmış görünür) ama zamanlanmış TUR gözlemi değildir: satır {@code manual=true} (taban dışı) yazılır.
     * Eskiden bu satırlar değişiklik tabanını ilerletiyordu — UNKNOWN teyidi sırasında (30 sn arayla) veri geri gelip bir
     * nameserver/registrar/DNSSEC değişikliği görülürse sonraki tur onu "zaten bilinen" sayıyor, DOMAINMON_CHANGED hiç
     * açılmıyordu (K-1'in ikizi). Geçmiş ve gösterim etkilenmez.
     */
    public Map<String, Object> checkRecheck(DomainMonitor m) {
        return check(m, true, false);
    }

    /**
     * @param outOfBand satır zamanlanmış değişiklik TABANI olmasın mı ({@code domain_checks.manual=true})
     * @param userManual etkinlik günlüğüne "elle" olarak mı yazılsın (yalnız kullanıcı tetiği)
     */
    private Map<String, Object> check(DomainMonitor m, boolean outOfBand, boolean userManual) {
        LAST_PERSISTED.remove();
        Map<String, Object> r;
        DomainCheck written;
        try {
            r = evaluate(m.getDomain(), m.getWarningDays() != null ? m.getWarningDays() : 30,
                    m.getCriticalDays() != null ? m.getCriticalDays() : 7, m.getId(), m.getCheckTimeoutMs(), m, outOfBand);
        } finally {
            written = LAST_PERSISTED.get();
            LAST_PERSISTED.remove();
        }
        activityLog.recordCheck(ActivityLogService.DOMAIN, m.getId(), m.getName(),
                m.getDomain(), m.getTeamId(), userManual, userManual ? "manual" : "scheduler", r,
                ActivityLogService.refs(written));
        return r;
    }

    /**
     * Bu iş parçacığında {@link #check} sırasında yazılan geçmiş satırı (2026-11-05, aktivite satırının {@code check_id}'si):
     * sonuç haritasına anahtar eklenmez (elle değerlendirme kutusuna ve bağlam anlık görüntüsüne sızmasın).
     */
    private static final ThreadLocal<DomainCheck> LAST_PERSISTED = new ThreadLocal<>();

    /** Sorgu adresinin sütun sınırı (domain_checks.query_url) — maskeden SONRA da denetlenir. */
    static final int QUERY_URL_MAX = 500;
    /** Sorgu sunucusu sütun sınırı (domain_checks.query_server). */
    static final int QUERY_SERVER_MAX = 255;
    /** Sorgu adresinde değeri AÇIK kalan parametreler (alan adını taşıyanlar + dil); diğer her değer maskelenir. */
    private static final java.util.Set<String> QUERY_URL_OPEN_PARAMS = java.util.Set.of("domainname", "domain", "name", "q", "query", "lang", "hl");

    /**
     * Sorgu adresi yalnız http(s) ve ≤ 500 karakter ise saklanır / gösterilir (bağlantı olarak açılır); başka şema, bilgi
     * (userinfo) içeren ya da okunamayan adres null. Yapılandırılmış adres (RDAP yedeği, isimtescil) bir erişim anahtarı
     * taşıyabilir ve izlemeyi okuyan herkes görür: alan adını taşıyan parametreler dışındaki HER sorgu değeri maskelenir
     * (ad listesi yaklaşımı `key=` / `sig=` / `code=`'u kaçırıyordu — 2026-11-19, yayın sonrası düzeltme), parça (#) atılır;
     * maske adresi uzatabilir → uzunluk maskeden sonra yeniden denetlenir (sütuna sığmayan değer satırı düşürmesin).
     */
    public static String safeQueryUrl(Object raw) {
        if (!(raw instanceof String s) || s.isBlank() || s.length() > QUERY_URL_MAX) return null;
        try {
            java.net.URI u = java.net.URI.create(s.trim());
            String scheme = u.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))) return null;
            if (u.getRawUserInfo() != null || u.getHost() == null) return null;
            String base = u.getScheme() + "://" + u.getRawAuthority() + (u.getRawPath() == null ? "" : u.getRawPath());
            String q = u.getRawQuery();
            String out = q == null || q.isEmpty() ? base : base + "?" + maskQueryValues(q);
            return out.length() > QUERY_URL_MAX ? null : out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** {@code a=1&b=2} — açık listede olmayan parametrenin değeri {@code *****}; doğrusal, sınırlı (adres ≤ 500). */
    private static String maskQueryValues(String rawQuery) {
        StringBuilder sb = new StringBuilder(rawQuery.length());
        for (String part : rawQuery.split("&", -1)) {
            if (sb.length() > 0) sb.append('&');
            int eq = part.indexOf('=');
            String name = eq < 0 ? part : part.substring(0, eq);
            if (eq < 0 || QUERY_URL_OPEN_PARAMS.contains(name.toLowerCase(java.util.Locale.ROOT))) sb.append(part);
            else sb.append(name).append("=*****");
        }
        return sb.toString();
    }

    /** Port-43 sunucusu metni (sütuna sığmayan değer null — satır düşmesin). */
    static String safeQueryServer(Object raw) {
        return raw instanceof String qs && !qs.isBlank() && qs.length() <= QUERY_SERVER_MAX ? qs : null;
    }

    /** Test (kaydetmeden) — persist yok, değişiklik tespiti yok. */
    public Map<String, Object> test(String domainInput, int warningDays, int criticalDays) {
        return evaluate(domainInput, warningDays, criticalDays, null, null, null, false);
    }

    /** @param m kayıtlı izleme (koruma anahtarları için); {@code null} = kaydetmeden deneme */
    private Map<String, Object> evaluate(String input, int warningDays, int criticalDays, Long monitorId,
                                         Integer timeoutMs, DomainMonitor m, boolean manual) {
        String checkedAt = ISO.format(Instant.now());
        String reg = psl.registrableDomain(input);
        if (reg == null || reg.isBlank()) {
            Map<String, Object> out = unknownResult(input, "geçersiz/çözümlenemeyen domain", checkedAt);
            classifyUnknown(out, "geçersiz/çözümlenemeyen domain", null, false, null, "NONE", timeoutMs);
            persist(monitorId, out, false, manual);
            return out;
        }

        // RDAP birincil → gerekirse WHOIS fallback (monitör başına timeout override'ı ile).
        // Gate anySourceEnabled: yalnız enabled() (port-43) kullanmak .tr web-whois'i de kapatıyordu —
        // whois-enabled=false + tr-web-whois=true iken .tr domainleri UNKNOWN kalıyordu (2026-08 prod).
        // lookup() .tr-dışında socket bayrağını kendi içinde yeniden denetler; port-43 kapalıysa denenmez.
        Map<String, Object> info = rdap.lookup(reg, timeoutMs);
        // Hata teşhisi (2026-10-05): RDAP sonucunun "herkese açık kayıt sunucusu var mı" bayrağı + WHOIS denemesinin
        // hatası — yalnız veri gelmezse neden sınıflandırmasında kullanılır; seçim kuralı DEĞİŞMEDİ.
        Object registryFlag = info.get("rdap_registry");
        boolean whoisTried = false;
        String whoisError = null;
        if ((info.get("error") != null || info.get("expiry_date") == null) && whois.anySourceEnabled()) {
            Map<String, Object> w = whois.lookup(reg);
            whoisTried = true;
            whoisError = w.get("error") instanceof String we ? we : null;
            if (w.get("expiry_date") != null && w.get("error") == null) info = w;
            else if (info.get("expiry_date") == null && w.get("expiry_date") != null) info = w;
        }

        String source = String.valueOf(info.getOrDefault("source", "NONE"));
        String expiry = (String) info.get("expiry_date");
        Integer days = daysUntil(expiry);
        List<String> statusCodes = asList(info.get("status_codes"));
        List<String> nameservers = asList(info.get("nameservers"));
        String registrar = (String) info.get("registrar");
        boolean hasData = !"NONE".equals(source) && expiry != null && days != null;

        Set<String> lc = statusCodes.stream().map(DomainCheckerService::normEpp).collect(Collectors.toSet());
        boolean eppCritical = lc.stream().anyMatch(EPP_CRITICAL::contains);
        boolean eppWarn = lc.stream().anyMatch(EPP_WARN::contains);
        // "Transfer kilidi yok" uyarısı yalnız RDAP kaynağı için (EPP kodları standarttır); WHOIS'te lock formatı
        // TLD'ye göre değişir → yanlış-pozitif önlemek için WHOIS'te bu uyarı üretilmez.
        // Transfer kilidi DÖRT durumlu. UNKNOWN ≠ NONE: EPP statü listesi yalnız RDAP'ta
        // standarttır; WHOIS/.tr yollarında kilit biçimi TLD'ye göre değişir ve "yok" diye
        // okumak yanlış alarm üretirdi. Registrar (client) ve registry (server) kilidi AYRI:
        // ikincisi kurumsal domainlerde çok daha güçlü bir koruma sinyalidir.
        boolean lockKnown = hasData && "RDAP".equals(source);
        boolean clientLock = lc.contains("clienttransferprohibited");
        boolean serverLock = lc.contains("servertransferprohibited");
        String transferLockState = !lockKnown ? "UNKNOWN"
                : (clientLock && serverLock) ? "BOTH"
                : serverLock ? "SERVER"
                : clientLock ? "CLIENT"
                : "NONE";
        boolean noTransferLock = "NONE".equals(transferLockState);
        // Kilit alarmı AYRI bir tipe taşındı; anahtarı kapalıysa kart durumunu da etkilemez
        // ("kapalı" gerçekten kapalı demek olmalı). Kayıtsız denemede varsayılan AÇIK sayılır.
        boolean lockAlert = m == null || !Boolean.FALSE.equals(m.getTransferLockAlert());
        boolean lockProblem = noTransferLock && lockAlert;

        String status;
        if (!hasData) status = "UNKNOWN";
        else if (eppCritical || days < 0 || days <= criticalDays) status = "CRITICAL";
        else if (eppWarn || lockProblem || days <= warningDays) status = "WARNING";
        else status = "OK";

        // DNS çapraz doğrulama — NS kayıtları çözülüyor mu (best-effort)
        Boolean nsResolves = null;
        try { nsResolves = Boolean.TRUE.equals(dns.check(reg, "NS").get("success")); } catch (Exception ignore) {}

        // A/AAAA çözümlenen IP'ler + reverse-DNS (best-effort — Domain Kaydı görünümü)
        List<String> resolvedIps = new ArrayList<>();
        try { resolvedIps.addAll(asList(dns.check(reg, "A").get("values"))); } catch (Exception ignore) {}
        try { resolvedIps.addAll(asList(dns.check(reg, "AAAA").get("values"))); } catch (Exception ignore) {}
        List<String> hostnames = reverseDns(resolvedIps);

        // Kara liste: yalnız AÇIKSA sorgulanır (her kontrolde dış DNS sorgusu üretir).
        DnsblCheckerService.Result bl = (m != null && Boolean.TRUE.equals(m.getBlacklistEnabled()))
                ? dnsbl.check(reg, resolvedIps)
                : DnsblCheckerService.Result.skipped();

        // Değişiklik tespiti (yalnız persisted + veri var)
        boolean changed = false;
        String changeDetail = null;
        String blacklistDelta = null;
        if (monitorId != null && hasData) {
            // Zamanlanmış tur tabanı YALNIZ zamanlanmış satırlardan (2026-09-29): elle satır taban olsaydı elle kontrolün
            // gördüğü değişiklik zamanlanmış turda kaybolurdu (DOMAINMON_CHANGED kalıcı yutulurdu). Elle kontrolün kendi
            // "değişti" gösterimi (yanıt + geçmiş) son veri satırına göredir — alarm üretmez.
            var prevOpt = manual
                    ? checkRepo.findTopByMonitorIdAndSourceNotOrderByCheckedAtDesc(monitorId, "NONE")
                    : checkRepo.findLatestScheduledWithData(monitorId);
            // Taban BAŞKA bir alan adının satırıysa (izlemenin alan adı düzenlendi) karşılaştırma yok (2026-11-15): eski alan
            // adının registrar / ad sunucusu farkı "olası hijack" DOMAINMON_CHANGED alarmı açıyordu (elle kapanır). Sonraki tur
            // bu satırı taban alır. checked_domain NULL = eski satır → bugünkü kural.
            if (prevOpt.isPresent() && prevOpt.get().getCheckedDomain() != null
                    && !prevOpt.get().getCheckedDomain().equalsIgnoreCase(reg)) {
                prevOpt = java.util.Optional.empty();
            }
            if (prevOpt.isPresent()) {
                DomainCheck prev = prevOpt.get();
                StringBuilder ch = new StringBuilder();
                if (registrar != null && prev.getRegistrar() != null && !registrar.equalsIgnoreCase(prev.getRegistrar()))
                    ch.append("registrar: ").append(prev.getRegistrar()).append(" → ").append(registrar).append("; ");
                if (setChanged(prev.getNameservers(), nameservers)) ch.append("nameserver seti değişti; ");
                if (eppSetChanged(prev.getStatusCodes(), statusCodes)) ch.append("EPP status kodları değişti; ");
                // DNSSEC geçişi (imzalıdan imzasıza) ciddi bir ele geçirme sinyali ve buraya
                // hiç bakılmıyordu — sessizce kaçıyordu.
                String prevSec = prev.getDnssec(), nowSec = (String) info.get("dnssec");
                if (prevSec != null && nowSec != null && !prevSec.equalsIgnoreCase(nowSec))
                    ch.append("DNSSEC: ").append(prevSec).append(" → ").append(nowSec).append("; ");
                if (ch.length() > 0) { changed = true; changeDetail = ch.toString().trim(); }
                // Delist takibi: alarm açıkken "ilerliyor mu" sorusunu mailde cevaplar.
                // Kara listeden çıkma süreci günler sürer; operatör her gün elle bakmasın.
                blacklistDelta = blacklistDelta(prev.getBlacklistDetail(), bl.detail());
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("domain", reg);
        out.put("source", source);
        out.put("whois_provider", info.get("whois_provider"));   // .tr web-whois'te hangi kaynak (isimtescil/trabis/trabis43)
        // SiteMonitor'ün sorguladığı adres (2026-11-19): kart bağlantısı — çevrimiçi sorguyla karşılaştırmak için.
        // Yalnız http(s) adres bağlantı olur; port-43 sunucusu metin. Veri gelmese de (UNKNOWN) son denenen adres yazılır.
        out.put("query_url", safeQueryUrl(info.get("query_url")));
        out.put("query_server", safeQueryServer(info.get("query_server")));
        out.put("status", status);
        out.put("days_remaining", days);
        out.put("expiry_date", expiry);
        out.put("registration_date", info.get("registration_date"));
        out.put("last_changed", info.get("last_changed"));
        out.put("registrar", registrar);
        out.put("registrar_iana_id", info.get("registrar_iana_id"));
        out.put("dnssec", info.get("dnssec"));
        out.put("status_codes", statusCodes);
        out.put("nameservers", nameservers);
        out.put("resolved_ips", resolvedIps);
        out.put("hostnames", hostnames);
        out.put("ns_resolves", nsResolves);
        out.put("changed", changed);
        out.put("change_detail", changeDetail);
        out.put("epp_critical", eppCritical);
        // Kilit yokluğu ARTIK epp_warn'a karışmaz: "autoRenewPeriod" ile "transfer kilidi yok"
        // operasyonel olarak farklı işlerdi ve tek alarmda birleşince ayırt edilemiyordu.
        out.put("epp_warn", eppWarn);
        out.put("no_transfer_lock", noTransferLock);
        out.put("transfer_lock", transferLockState);
        out.put("transfer_lock_alert", lockAlert);

        out.put("blacklist_status", bl.status());
        out.put("blacklist_delta", blacklistDelta);
        out.put("blacklist_detail", bl.detail());
        out.put("blacklist_hits", bl.hits());
        out.put("error", info.get("error"));
        out.put("checked_at", checkedAt);
        if (!hasData) {
            classifyUnknown(out, info.get("error") instanceof String ie ? ie : null,
                    registryFlag instanceof Boolean rb ? rb : null, whoisTried, whoisError, source, timeoutMs);
        }
        // Taban dışı (elle / Kayıt sekmesi / yeniden ölçüm) satır "değişti"yi KALICILAŞTIRMAZ (D-b10, DNS D-9 deseni):
        // aynı değişiklik sonraki zamanlanmış turda da "değişti" olur → geçmiş grafiğinde iki gün / iki kayıt görünürdü.
        // Gördüğü fark yalnız yanıtta ({@code changed}/{@code change_detail}) döner.
        // Çok pod R1-B (2026-10-21): zamanlanmış turun değişikliği karar verilene dek KALICI bekler (PENDING) — satır sonraki
        // turun tabanı olduğu için değişiklik bir daha algılanmaz; değerlendirme liderlik devrinde / kapıda düşerse yeni lider
        // bekleyen satırı yeniden kuyruğa alır (SchedulerService.withPendingDomainChanges). İzlemede değişiklik alarmı
        // kapalıysa karar baştan verilmiştir (SUPPRESSED).
        boolean persistedChange = changed && !manual;
        String changeState = !persistedChange ? null
                : (m != null && Boolean.FALSE.equals(m.getChangeAlert()))
                        ? com.sitemonitor.service.monitoring.ChangeStates.SUPPRESSED
                        : com.sitemonitor.service.monitoring.ChangeStates.PENDING;
        persist(monitorId, out, persistedChange, manual, changeState);
        return out;
    }

    private void persist(Long monitorId, Map<String, Object> out, boolean changed, boolean manual) {
        persist(monitorId, out, changed, manual, null);
    }

    private void persist(Long monitorId, Map<String, Object> out, boolean changed, boolean manual, String changeState) {
        if (monitorId == null) return;
        try {
            DomainCheck dc = new DomainCheck();
            dc.setMonitorId(monitorId);
            dc.setCheckedDomain(out.get("domain") instanceof String d ? d : null);   // değişiklik tabanının kimliği (2026-11-15)
            dc.setSource((String) out.get("source"));
            dc.setWhoisProvider((String) out.get("whois_provider"));
            dc.setQueryUrl((String) out.get("query_url"));
            dc.setQueryServer((String) out.get("query_server"));
            dc.setStatus((String) out.get("status"));
            dc.setDaysRemaining((Integer) out.get("days_remaining"));
            dc.setExpiryDate((String) out.get("expiry_date"));
            dc.setRegistrationDate((String) out.get("registration_date"));
            dc.setLastChanged((String) out.get("last_changed"));
            dc.setRegistrar((String) out.get("registrar"));
            dc.setRegistrarIanaId((String) out.get("registrar_iana_id"));
            dc.setDnssec((String) out.get("dnssec"));
            dc.setStatusCodes(join(asList(out.get("status_codes"))));
            dc.setNameservers(join(asList(out.get("nameservers"))));
            dc.setResolvedIps(join(asList(out.get("resolved_ips"))));
            dc.setHostnames(join(asList(out.get("hostnames"))));
            dc.setNsResolves((Boolean) out.get("ns_resolves"));
            dc.setChanged(changed);
            dc.setChangeDetail(changed ? (String) out.get("change_detail") : null);
            dc.setChangeState(changed ? changeState : null);
            dc.setTransferLock((String) out.get("transfer_lock"));
            dc.setBlacklistStatus((String) out.get("blacklist_status"));
            dc.setBlacklistDetail((String) out.get("blacklist_detail"));
            dc.setRawSummary(summary(out));
            dc.setError((String) out.get("error"));
            dc.setCheckedAt((String) out.get("checked_at"));
            dc.setManual(manual);
            // Hata teşhisi (2026-10-05): yalnız veri getirilemeyen (UNKNOWN) satırda dolu — classifyUnknown yazar.
            dc.setFailureReason(com.sitemonitor.service.failure.CheckFailure.reasonOf(out));
            dc.setFailureDetail(com.sitemonitor.service.failure.CheckFailure.detailOf(out));
            DomainCheck saved = checkRepo.save(dc);
            LAST_PERSISTED.set(saved != null ? saved : dc);
        } catch (Exception e) {
            log.warn("Domain kaydı yazılamadı: {} — {}", out.get("domain"), e.getMessage());
        }
    }

    /**
     * Hata teşhisi (2026-10-05): veri getirilemeyen (UNKNOWN) kontrolün NEDENİ ({@code failure_reason} +
     * {@code failure_detail}) — RDAP bulunamadı / erişilemedi / hız sınırı, herkese açık kayıt sunucusu yok, WHOIS
     * erişilemedi, kaynak yanıt verdi ama bitiş tarihi yok, ya da ağ/TLS/vekil hatası. Yalnız ÜST VERİ: status, error,
     * değişiklik tespiti ve alarm değişmez; asla fırlatmaz.
     */
    private static void classifyUnknown(Map<String, Object> out, String error, Boolean registryKnown, boolean whoisTried,
                                        String whoisError, String source, Integer timeoutMs) {
        try {
            com.sitemonitor.service.failure.CheckFailureClassifier.forDomain(error, registryKnown, whoisTried, whoisError)
                    .with("target", out.get("domain"))
                    .with("source", source)
                    .with("timeout_ms", timeoutMs)
                    .applyTo(out);
        } catch (Exception ignore) { /* üst veri — kontrol sonucu olduğu gibi kalır */ }
    }

    // ── Ters-DNS (PTR) süre tavanı (2026-10-08, "zaman aşımı olmayan servis çağrısı" denetimi) ─────────────────────
    //
    // InetAddress.getCanonicalHostName() uygulama zaman aşımı ALMAZ: işletim sistemi çözücüsü yanıtsız bir PTR için
    // saniyelerce (çözücü × deneme) bekler ve en fazla 8 IP SIRAYLA sorgulanıyordu — tek bir alan adı kontrolü (ve
    // onu bekleyen sıralı günlük süpürme) PTR'ları yanıtsız bir ağda dakikalara uzayabiliyordu. AuditGeoEnricher bu
    // çağrıyı zaten 1,5 sn ile sınırlıyordu. Sorgular artık SINIRLI bir havuzda paralel koşar ve hepsi ortak bir
    // tavanla (REVERSE_DNS_TOTAL_MS) beklenir; süresi dolan ya da havuz dolu olduğu için yapılamayan sorgunun IP'si
    // ADSIZ kalır — bugün başarısız bir sorgunun sonucuyla AYNI (IP listesi değişmez, yalnız hostname eksik).

    /** Ters-DNS'te en fazla sorgulanan IP sayısı (eski davranış). */
    static final int REVERSE_DNS_MAX_IPS = 8;

    /** Tüm PTR sorgularının ortak bekleme tavanı (ms) — paralel koştukları için sorgu başına da tavandır. Normal bir PTR
     *  milisaniyeler sürer; 8 sn, bir kayıp UDP paketinin çözücü yinelemesine bile pay bırakan cömert bir sınırdır. */
    static final long REVERSE_DNS_TOTAL_MS = 8_000L;

    /** Askıda kalan PTR sorguları için SINIRLI havuz (doğrudan devir, en fazla 64 iş parçacığı; taşarsa sorgu yapılmaz).
     *  Zaman aşımına uğrayan sorgu işletim sistemi bırakana dek bir iş parçacığını tutar; sınır bu birikimi keser. */
    private static final java.util.concurrent.ThreadPoolExecutor PTR_POOL = newPtrPool();

    private static java.util.concurrent.ThreadPoolExecutor newPtrPool() {
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        return new java.util.concurrent.ThreadPoolExecutor(0, 64, 30, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "domain-ptr-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    }

    /** Çözülen IP'ler için reverse-DNS (PTR) — best-effort, en fazla ilk 8 IP; PTR yoksa (host==ip) atlanır. */
    private static List<String> reverseDns(List<String> ips) {
        return reverseDns(ips, DomainCheckerService::canonicalHostName, REVERSE_DNS_TOTAL_MS);
    }

    /**
     * {@link #reverseDns(List)} gövdesi — sorgu ve tavan testte değiştirilebilir. Sonuç sırası IP sırasıdır; süresi dolan,
     * hata veren ya da havuz dolu olduğu için yapılamayan sorgu atlanır (eskiden başarısız sorgu da atlanıyordu).
     */
    static List<String> reverseDns(List<String> ips, java.util.function.UnaryOperator<String> lookup, long totalMs) {
        List<String> targets = new ArrayList<>();
        for (String ip : ips) {
            if (ip == null || ip.isBlank()) continue;
            if (targets.size() >= REVERSE_DNS_MAX_IPS) break;
            targets.add(ip);
        }
        List<java.util.concurrent.Future<String>> futures = new ArrayList<>(targets.size());
        for (String ip : targets) {
            try {
                futures.add(PTR_POOL.submit(() -> lookup.apply(ip)));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                futures.add(null);   // havuz askıda sorgularla dolu → bu IP adsız kalır
            }
        }
        long deadline = System.nanoTime() + Math.max(0L, totalMs) * 1_000_000L;
        List<String> out = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            java.util.concurrent.Future<String> f = futures.get(i);
            if (f == null) continue;
            String ip = targets.get(i);
            try {
                long remainingMs = Math.max(0L, (deadline - System.nanoTime()) / 1_000_000L);
                String host = f.get(remainingMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (host != null && !host.equalsIgnoreCase(ip)) out.add(host.toLowerCase(java.util.Locale.ROOT));
            } catch (java.util.concurrent.TimeoutException e) {
                f.cancel(true);
                log.debug("Ters-DNS {} ms içinde bitmedi, IP adsız bırakıldı: {}", totalMs, ip);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                for (int j = i; j < futures.size(); j++) if (futures.get(j) != null) futures.get(j).cancel(true);
                break;
            } catch (Exception ignore) {
                // sorgu hatası — eskisi gibi atlanır
            }
        }
        return out;
    }

    private static String canonicalHostName(String ip) {
        try {
            return java.net.InetAddress.getByName(ip).getCanonicalHostName();
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, Object> unknownResult(String domain, String error, String checkedAt) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("domain", domain); out.put("source", "NONE"); out.put("status", "UNKNOWN");
        out.put("days_remaining", null); out.put("expiry_date", null); out.put("registration_date", null);
        out.put("last_changed", null); out.put("registrar", null);
        out.put("status_codes", List.of()); out.put("nameservers", List.of()); out.put("ns_resolves", null);
        out.put("changed", false); out.put("change_detail", null);
        out.put("epp_critical", false); out.put("epp_warn", false); out.put("no_transfer_lock", false);
        // Veri yokken "kilit yok" ya da "temiz" DEMEK YOK — ikisi de doğrulanamadı.
        out.put("transfer_lock", "UNKNOWN"); out.put("transfer_lock_alert", true);
        out.put("blacklist_status", DnsblCheckerService.UNKNOWN);
        out.put("blacklist_detail", null); out.put("blacklist_hits", 0);
        out.put("error", error); out.put("checked_at", checkedAt);
        return out;
    }

    // ── Yardımcılar ─────────────────────────────────────────────────────────────

    /**
     * Önceki ve şimdiki kara liste kanıtını karşılaştırır: "hâlâ N listede" / "M listeden çıktı".
     *
     * <p>Rakamı tek başına yazmak yetmiyor: operatör delist talebinden sonra ilerlemeyi görmek
     * istiyor. Değişiklik yoksa {@code null} — mail dipnotu ancak söyleyecek bir şey varsa çıkar.
     */
    static String blacklistDelta(String prevDetail, String nowDetail) {
        var before = DnsblCheckerService.parseDetail(prevDetail).keySet();
        var after = DnsblCheckerService.parseDetail(nowDetail).keySet();
        if (before.isEmpty() && after.isEmpty()) return null;
        java.util.Set<String> gone = new java.util.LinkedHashSet<>(before);
        gone.removeAll(after);
        java.util.Set<String> added = new java.util.LinkedHashSet<>(after);
        added.removeAll(before);
        if (gone.isEmpty() && added.isEmpty()) {
            return after.isEmpty() ? null : "hâlâ " + after.size() + " listede";
        }
        StringBuilder sb = new StringBuilder();
        if (!gone.isEmpty()) sb.append("çıktı: ").append(String.join(", ", gone));
        if (!added.isEmpty()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("yeni: ").append(String.join(", ", added));
        }
        return sb.toString();
    }

    /** Kurum takvimi — yalnız-tarih bitişlerin gün farkı bu dilimde alınır (frontend {@code localDay.daysFromToday} eşleniği). */
    static final java.time.ZoneId ORG_ZONE = java.time.ZoneId.of("Europe/Istanbul");

    /**
     * ISO tarihten bugüne kalan tam gün (negatif = geçmiş). Parse edilemezse null.
     *
     * <p>A5 O-5 (2026-09-29): WHOIS/.tr web-whois çoğunlukla YALNIZ TARİH döner ({@code yyyy-MM-dd}). O değer bir zaman
     * damgası değil takvim günüdür: eskiden UTC gece yarısına çevrilip {@code floorDiv} alınıyor, "2026-10-01" bitişi
     * 30 Eylül 10:00 İstanbul'da 0 gün, 1 Ekim sabahı −1 gün ("dün doldu") çıkıyordu — kritik eşiği bir gün erken, hatırlatma
     * takvimden bir gün kaymış. Yalnız-tarih → kurum gününe göre TAKVİM GÜNÜ farkı (bugün 0, yarın 1); saatli damgada
     * (RDAP) {@code floorDiv} kalır (CertificateCheckerService ile aynı kural).
     */
    static Integer daysUntil(String iso) { return daysUntil(iso, Instant.now()); }

    /**
     * {@link #daysUntil(String)} — "şimdi" verilerek (2026-11-15, inceleme LOW 2). Kart canlı kalan günü bu kuralla hesaplar
     * ({@code domainCardModel.domainDaysUntil}); iki taraf {@code DomainDaysUntilTableTest.DAYS_TABLE}'ı paylaşır.
     */
    public static Integer daysUntil(String iso, Instant now) {
        if (iso == null || iso.isBlank()) return null;
        try {
            Instant when;
            try { when = OffsetDateTime.parse(iso).toInstant(); }
            catch (Exception e1) {
                try { when = Instant.parse(iso); }
                catch (Exception e2) {
                    LocalDate day = LocalDate.parse(iso.substring(0, 10));
                    return (int) ChronoUnit.DAYS.between(now.atZone(ORG_ZONE).toLocalDate(), day);
                }
            }
            // D5: ChronoUnit.DAYS sıfıra doğru kırpar — dolalı <24 saat olmuş domain 0 gün
            // gösterirdi. floorDiv negatifi korur (CertificateCheckerService ile aynı kural).
            return (int) Math.floorDiv(when.toEpochMilli() - now.toEpochMilli(), 86_400_000L);
        } catch (Exception e) { return null; }
    }

    static String normEpp(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
    }

    @SuppressWarnings("unchecked")
    private static List<String> asList(Object o) {
        if (o instanceof List<?> l) return (List<String>) l;
        return new ArrayList<>();
    }

    private static String join(List<String> l) {
        return (l == null || l.isEmpty()) ? null : String.join(",", l);
    }

    /** Önceki CSV ile yeni liste (küçük harf, sıra bağımsız) farklı mı. */
    private static boolean setChanged(String prevCsv, List<String> now) {
        return setChanged(prevCsv, now, s -> s.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * EPP statü seti değişti mi — {@link #normEpp} ile karşılaştırılır. RDAP kodu boşluklu
     * ({@code client transfer prohibited}), WHOIS camelCase ({@code clientTransferProhibited}) verir; kaynak
     * RDAP ↔ WHOIS arasında gidip gelince yalnız küçük harfe indirmek AYNI kodu "değişti" sayıp sahte
     * DOMAINMON_CHANGED açıyordu. Nameserver seti bu normalleştirmeyi KULLANMAZ (rakam/nokta anlamlı).
     */
    static boolean eppSetChanged(String prevCsv, List<String> now) {
        return setChanged(prevCsv, now, DomainCheckerService::normEpp);
    }

    private static boolean setChanged(String prevCsv, List<String> now, java.util.function.UnaryOperator<String> norm) {
        Set<String> prev = new LinkedHashSet<>();
        if (prevCsv != null) for (String s : prevCsv.split(",")) { s = norm.apply(s); if (!s.isEmpty()) prev.add(s); }
        Set<String> cur = now == null ? Set.of() : now.stream().filter(java.util.Objects::nonNull).map(norm).filter(s -> !s.isEmpty()).collect(Collectors.toCollection(LinkedHashSet::new));
        if (prev.isEmpty() || cur.isEmpty()) return false;   // veri eksikse "değişti" deme (gürültü önleme)
        return !prev.equals(cur);
    }

    private static String summary(Map<String, Object> out) {
        StringBuilder sb = new StringBuilder();
        sb.append("source=").append(out.get("source"));
        if (out.get("expiry_date") != null) sb.append(" expiry=").append(out.get("expiry_date"));
        if (out.get("registrar") != null) sb.append(" registrar=").append(out.get("registrar"));
        List<String> sc = asList(out.get("status_codes"));
        if (!sc.isEmpty()) sb.append(" status=").append(String.join("|", sc));
        return sb.length() > 1000 ? sb.substring(0, 1000) : sb.toString();
    }
}
