package com.sitemonitor.service;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.AlertThreshold;
import com.sitemonitor.model.CertificateCheck;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertThresholdRepository;
import com.sitemonitor.repository.CertificateCheckRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.LatestCheckRepository;
import com.sitemonitor.repository.TeamRepository;
import tools.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class CertificateService {

    /**
     * SELF-INJECTION (@Lazy: dairesel bagimlilik olmasin). @EnableCaching PROXY modunda calisir:
     * aynı bean icinden yapilan `this.getAllLatest()` cagrisi proxy'yi ATLAR ve @Cacheable HIC
     * devreye girmez. Dashboard'un tum sicak uclari (*ForTeams) bu ic cagrilari kullaniyordu →
     * cert-latest/cert-stats/cert-warnings/renewal-advice cache'lerinin hit orani fiilen %0'di;
     * 100 kullanici x 5 dk poll her istekte envanter + latest_checks tam taramasi demekti.
     * Cache'li metotlar artik self uzerinden cagrilir.
     */
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private CertificateService self;

    private final CertificateCheckRepository checkRepo;
    private final LatestCheckRepository latestRepo;
    private final CertificateCheckerService checkerService;
    private final MaintenanceService maintenanceService;
    private final CertificateInventoryRepository inventoryRepo;
    private final ObjectMapper objectMapper;
    private final TeamRepository teamRepo;
    private final AlertThresholdRepository alertThresholdRepo;
    private final ActivityLogService activityLog;   // birleşik aktivite akışı (best-effort)

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    @Value("${site.monitor.warning-days:30}")
    private int warningDays;

    /**
     * Cache eviction'lar buradan çıkarıldı — sweep boyunca saveResult N kez
     * çağrılıp 4 cache'i N×4 kez boşaltıyordu. Caller (SchedulerService veya
     * manuel /check endpoint'i) iş bitince {@link #evictAllCaches()} çağırır.
     */
    public void saveResult(Map<String, Object> result) {
        String domain = (String) result.get("domain");
        String now = ISO.format(Instant.now());

        @SuppressWarnings("unchecked")
        List<String> sanList = (List<String>) result.getOrDefault("san", Collections.emptyList());
        String sanJson = checkerService.serializeSan(sanList);

        @SuppressWarnings("unchecked")
        List<String> keyUsageList = (List<String>) result.getOrDefault("key_usage", Collections.emptyList());
        @SuppressWarnings("unchecked")
        List<String> extKeyUsageList = (List<String>) result.getOrDefault("ext_key_usage", Collections.emptyList());
        String keyUsageJson   = checkerService.serializeSan(keyUsageList);
        String extKeyUsageJson = checkerService.serializeSan(extKeyUsageList);

        // Determine deployment status by comparing fingerprints
        String servedFingerprint = (String) result.get("fingerprint");
        // Elle yüklenen sertifika (2026-10-06): "sunucuda gerçekten bu mu" sorusu ağsız cevaplanamaz → UNKNOWN
        // (MISMATCH alarmı üretmez). Ağ sonucu bu işareti taşımaz — dal ağ kayıtları için hiç girilmez.
        boolean manualSource = Boolean.TRUE.equals(result.get("manual"));
        // Envanter kaydı BİR KEZ okunur (H paketi 2026-11-26): dağıtım kararı, plan kapanışı ve aktivite aynı satırı kullanır
        // (eskiden dağıtım kararı ve aktivite iki ayrı findByDomain yapıyordu).
        CertificateInventory inv = domain == null ? null : inventoryRepo.findByDomain(domain).orElse(null);
        DeploymentDecision deployment = manualSource ? DeploymentDecision.of("UNKNOWN")
                : decideDeployment(inv, domain, servedFingerprint, (String) result.get("not_before"),
                        (String) result.get("not_after"));
        String deploymentStatus = deployment.status();
        result.put("deployment_status", deploymentStatus);

        // Serialize chain details
        String chainDetailsJson = serializeChain(result.get("chain"));

        // Save to history — wrapped so a schema error here never blocks the latest_checks upsert below
        CertificateCheck historyRow = null;
        try {
            CertificateCheck check = new CertificateCheck();
            check.setDomain(domain);
            check.setSubject((String) result.get("subject"));
            check.setIssuer((String) result.get("issuer"));
            check.setIssuerCn((String) result.get("issuer_cn"));
            check.setNotBefore((String) result.get("not_before"));
            check.setNotAfter((String) result.get("not_after"));
            check.setDaysRemaining(toInt(result.get("days_remaining")));
            // Checker "elapsed_ms" üretiyor (TLS el sıkışma dahil toplam süre); bugüne kadar okunmuyordu.
            check.setResponseMs(toInt(result.get("elapsed_ms")));
            check.setWarning(toBool(result.get("warning")));
            check.setStatus((String) result.get("status"));
            check.setError((String) result.get("error"));
            check.setSan(sanJson);
            check.setFingerprint(servedFingerprint);
            check.setChainStatus((String) result.get("chain_status"));
            check.setRevocationStatus((String) result.get("revocation_status"));
            // İptal durumunun NEDENİ + denemeler (2026-10-08) — yalnız açıklama, durum hükmünü değiştirmez.
            check.setRevocationReason(textOrNull(result.get("revocation_reason")));
            check.setRevocationDetail(textOrNull(result.get("revocation_detail")));
            check.setTrustStatus((String) result.get("trust_status"));
            check.setDeploymentStatus(deploymentStatus);
            check.setIntermediateExpiry((String) result.get("intermediate_expiry"));
            check.setIntermediateDaysRemaining(toInt(result.get("intermediate_days_remaining")));
            check.setSerialNumber((String) result.get("serial_number"));
            check.setTlsVersion((String) result.get("tls_version"));
            check.setCipherSuite((String) result.get("cipher_suite"));
            check.setPqKeyExchange(textOrNull(result.get("pq_key_exchange")));
            check.setChromeP256Ca(textOrNull(result.get("chrome_p256_ca")));
            check.setChromeP256CaSubjects(joinLines(result.get("chrome_p256_ca_subjects")));
            check.setChromeP256CaLink(textOrNull(result.get("chrome_p256_ca_link")));
            check.setTls13Supported(result.get("tls13_supported") instanceof Boolean b ? b : null);
            check.setPqKexGroup(textOrNull(result.get("pq_kex_group")));
            check.setPqHelloCompat(textOrNull(result.get("pq_hello_compat")));
            check.setPqStarttls(textOrNull(result.get("pq_starttls")));
            check.setSignatureAlgorithm((String) result.get("signature_algorithm"));
            check.setPublicKeyAlgorithm((String) result.get("public_key_algorithm"));
            check.setPublicKeySize(toInt(result.get("public_key_size")));
            check.setSubjectDn((String) result.get("subject_dn"));
            check.setIssuerDn((String) result.get("issuer_dn"));
            check.setKeyUsage(keyUsageJson);
            check.setExtKeyUsage(extKeyUsageJson);
            check.setIsCa(toBool(result.get("is_ca")));
            check.setOcspUrl((String) result.get("ocsp_url"));
            check.setCrlUrl((String) result.get("crl_url"));
            check.setRunId((String) result.get("run_id"));
            check.setCheckedAt((String) result.get("checked_at"));
            check.setCreatedAt(now);
            check.setErrorClass((String) result.get("error_class"));
            // Hata teşhisi (2026-10-05): checker'ın hesaplayıp eskiden attığı aşama + çözümlenen IP'ler — yalnız hatalı
            // kontrolde (error_class dolu). Geçmiş satırı artık "nerede, hangi IP'ye giderken" sorusunu cevaplar.
            if (result.get("error_class") != null) {
                check.setErrorStage(errorStageOf(result.get("error_stage")));
                check.setResolvedIps(resolvedIpsOf(result.get("resolved_ips")));
            }
            check.setMaintenance(maintenanceService.isUnderMaintenance(domain));   // bakımdaysa dashboard uptime %'den hariç
            CertificateCheck savedCheck = checkRepo.save(check);
            historyRow = savedCheck != null ? savedCheck : check;
        } catch (Exception e) {
            log.warn("Could not save check history for {} (run_id={}): {}", domain, result.get("run_id"), e.getMessage());
        }

        // Upsert latest — each save is isolated so one failure doesn't skip remaining domains
        try {
            LatestCheck latest = latestRepo.findById(domain).orElse(new LatestCheck());
            latest.setDomain(domain);
            latest.setSubject((String) result.get("subject"));
            latest.setIssuer((String) result.get("issuer"));
            latest.setIssuerCn((String) result.get("issuer_cn"));
            latest.setNotBefore((String) result.get("not_before"));
            latest.setNotAfter((String) result.get("not_after"));
            latest.setDaysRemaining(toInt(result.get("days_remaining")));
            latest.setWarning(toBool(result.get("warning")));
            latest.setStatus((String) result.get("status"));
            latest.setError((String) result.get("error"));
            latest.setSan(sanJson);
            latest.setFingerprint(servedFingerprint);
            latest.setChainStatus((String) result.get("chain_status"));
            latest.setTrustStatus((String) result.get("trust_status"));
            latest.setDeploymentStatus(deploymentStatus);
            latest.setIntermediateExpiry((String) result.get("intermediate_expiry"));
            latest.setIntermediateDaysRemaining(toInt(result.get("intermediate_days_remaining")));
            latest.setRevocationStatus((String) result.get("revocation_status"));
            latest.setRevocationReason(textOrNull(result.get("revocation_reason")));
            latest.setRevocationDetail(textOrNull(result.get("revocation_detail")));
            latest.setChainDetails(chainDetailsJson);
            latest.setSerialNumber((String) result.get("serial_number"));
            latest.setSignatureAlgorithm((String) result.get("signature_algorithm"));
            latest.setPublicKeyAlgorithm((String) result.get("public_key_algorithm"));
            latest.setPublicKeySize(toInt(result.get("public_key_size")));
            latest.setSubjectDn((String) result.get("subject_dn"));
            latest.setIssuerDn((String) result.get("issuer_dn"));
            latest.setKeyUsage(keyUsageJson);
            latest.setExtKeyUsage(extKeyUsageJson);
            latest.setIsCa(toBool(result.get("is_ca")));
            latest.setOcspUrl((String) result.get("ocsp_url"));
            latest.setCrlUrl((String) result.get("crl_url"));
            latest.setVia((String) result.get("via"));
            latest.setTlsModeUsed((String) result.get("tls_mode_used"));
            // Anlaşılan protokol/cipher: checker üretiyordu ama saklanmıyordu — sağlık
            // kontrol listesi bunlar olmadan protokol/PFS satırı üretemiyordu.
            latest.setTlsVersion((String) result.get("tls_version"));
            latest.setCipherSuite((String) result.get("cipher_suite"));
            latest.setPqKeyExchange(textOrNull(result.get("pq_key_exchange")));
            latest.setChromeP256Ca(textOrNull(result.get("chrome_p256_ca")));
            latest.setChromeP256CaSubjects(joinLines(result.get("chrome_p256_ca_subjects")));
            latest.setChromeP256CaLink(textOrNull(result.get("chrome_p256_ca_link")));
            latest.setTls13Supported(result.get("tls13_supported") instanceof Boolean b ? b : null);
            latest.setPqKexGroup(textOrNull(result.get("pq_kex_group")));
            latest.setPqHelloCompat(textOrNull(result.get("pq_hello_compat")));
            latest.setPqStarttls(textOrNull(result.get("pq_starttls")));
            // TOFU pin: ilk görüşte sabitle, değiştiği anda yenisini sabitle ve değişimi kaydet.
            // SAN listesi ayrıca geçilir: pin, sunulan sertifikanın bu host için KABUL EDİLEBİLİR
            // olmasına bağlı (aşağıya bakın) ve hüküm SAN + trust_status'tan çıkıyor.
            applyAutoPin(latest, servedFingerprint, now, sanList, manualSource);
            // Son bilinen bitiş (2026-12-03, S1 madde 1): YALNIZ başarılı okumada yazılır; hatalı kontrol bu üç kolona
            // DOKUNMAZ (yukarıda not_after null yazılsa da son görülen sertifikanın bitişi kaybolmaz). Elle yüklenen sertifika
            // ağ ucu değildir — yazmaz.
            if (!manualSource && com.sitemonitor.service.certexpiry.CertLastKnown.isOkRead(result)) {
                latest.setLastOkNotAfter((String) result.get("not_after"));
                latest.setLastOkFingerprint(servedFingerprint);
                Object okAt = result.get("checked_at");
                latest.setLastOkCheckedAt(okAt instanceof String s && !s.isBlank() ? s : now);
            }
            latest.setCheckedAt((String) result.get("checked_at"));
            latest.setUpdatedAt(now);
            latestRepo.save(latest);
            log.debug("Saved result for {}", domain);
        } catch (Exception e) {
            log.error("Failed to update latest_checks for {} — dashboard entry skipped: {}", domain, e.getMessage(), e);
        }

        // Birleşik aktivite akışı (best-effort). teamId envanterden türetilir (manuel /check "manual" run_id taşır).
        // monitor_id = envanter kimliği (2026-11-05, aktivite zenginleştirmesi A): TLS_GRADE_DROPPED satırlarıyla tutarlı;
        // ayrıntı sayfası, zaman çizelgesi ve ilgili satırlar sertifika satırını kaydına bağlar. Ek sorgu yok (aynı okuma).
        Long teamId = inv != null ? inv.getTeamId() : null;
        // "Sağlığı yenile" (health-refresh) de kullanıcının elle kontrolüdür (2026-11-05) — akışta MANUAL_CHECK + kullanıcı.
        boolean manual = "manual".equals(result.get("run_id")) || "health-refresh".equals(result.get("run_id"));
        activityLog.recordCheck(ActivityLogService.CERT, inv != null ? inv.getId() : null, domain, domain,
                teamId, manual, manual ? null : "scheduler", result, ActivityLogService.refs(historyRow));

        // Dağıtım tamamlandı / beklenen parmak izi eskidi (H paketi, sertifika B2): beklenen parmak izi HEDEFLİ, KOŞULLU
        // temizlenir + değişiklik geçmişi + aktivite. Hata taramayı kırmaz.
        if (inv != null && deployment.clearSeen() != null) {
            clearExpectedFingerprint(inv, deployment.clearSeen(), deployment.stale(), servedFingerprint);
        }
        // Yenileme planı (sertifika B5): plan tabanından farklı ve daha uzun geçerli sertifika görüldüyse plan kendiliğinden
        // kapanır (koşullu yazım + geçmiş + aktivite). Servis yoksa (elle kurulan birim testleri) bugünkü davranış.
        if (inv != null && renewalPlans != null && inv.getRenewalPlannedAt() != null && servedFingerprint != null) {
            renewalPlans.onCheckResult(inv, servedFingerprint, (String) result.get("not_before"), (String) result.get("not_after"));
        }
    }

    /**
     * Dağıtım hükmü + beklenen parmak izinin temizlenip temizlenmeyeceği (H paketi 2026-11-26, sertifika B2).
     *
     * @param status    {@code OK} / {@code INCOMPLETE} / {@code UNKNOWN}
     * @param clearSeen temizlenecekse okunan (saklı) beklenen parmak izi; aksi null
     * @param stale     temizleme nedeni: true = beklenen sertifika daha yenisiyle değiştirilmiş (takılı kalmış eski
     *                  beklenen), false = dağıtım tamamlandı (sunulan = beklenen)
     */
    record DeploymentDecision(String status, String clearSeen, boolean stale) {
        static DeploymentDecision of(String status) { return new DeploymentDecision(status, null, false); }
    }

    /**
     * Dağıtım kararı (H paketi 2026-11-26, sertifika B2). Satır = tek uç (alan adı + port); "tüm uçlar OK" satır başına okunur.
     * <ul>
     *   <li>Sunulan parmak izi yok → UNKNOWN; envanter yok / beklenen boş → OK (bugünkü gibi).</li>
     *   <li>Sunulan = beklenen (büyük/küçük harf, iki nokta ve boşluk yok sayılır) → OK ve beklenen TEMİZLENİR (dağıtım
     *       tamamlandı; eskiden alan sonsuza dek dolu kalıyor, sertifika yenilenince sahte MISMATCH açıyordu).</li>
     *   <li>Sunulan ≠ beklenen: beklenen sertifikanın bu uçta daha önce GÖRÜLDÜĞÜNE dair kanıt varsa ve sunulan sertifika
     *       ondan SONRA verildiyse (not_before &gt; beklenenin ilk görülmesi; beklenenin bitişi biliniyorsa sunulan daha uzun
     *       geçerli olmalı) beklenen eskimiştir → OK + temizle. Kanıt: kontrol geçmişindeki ilk görülme (indeksli tek satır),
     *       yoksa latest_checks pini (beklenen hâlâ pinliyse pinlenme anı; beklenen ÖNCEKİ pin ve sunulan yeni pin ise güven
     *       kapısından geçmiş yenileme). Kanıt yoksa TEMKİNLİ: INCOMPLETE (bugünkü gibi).</li>
     * </ul>
     */
    DeploymentDecision decideDeployment(CertificateInventory inv, String domain, String servedFingerprint,
                                        String servedNotBefore, String servedNotAfter) {
        if (servedFingerprint == null) return DeploymentDecision.of("UNKNOWN");
        String expected = inv == null ? null : inv.getExpectedFingerprint();
        if (expected == null || expected.isBlank()) return DeploymentDecision.of("OK");
        String want = normalizeFingerprint(expected);
        String served = normalizeFingerprint(servedFingerprint);
        if (served.equals(want)) return new DeploymentDecision("OK", expected, false);
        try {
            if (expectedSuperseded(domain, want, servedFingerprint, servedNotBefore, servedNotAfter)) {
                return new DeploymentDecision("OK", expected, true);
            }
        } catch (Exception e) {
            log.debug("Beklenen parmak izi kanıtı okunamadı ({}): {}", domain, e.getMessage());
        }
        return DeploymentDecision.of("INCOMPLETE");
    }

    /** Beklenen sertifika bu uçta görülmüş ve sunulan ondan sonra verilmiş mi (bkz. {@link #decideDeployment}). */
    private boolean expectedSuperseded(String domain, String want, String servedFingerprint,
                                       String servedNotBefore, String servedNotAfter) {
        Instant servedIssued = RenewalForecastService.parseUtc(servedNotBefore);
        if (servedIssued == null || domain == null) return false;
        // 1) Kontrol geçmişindeki ilk görülme — (domain, checked_at) indeksinde sıralı, ilk eşleşmede durur. Bağımsız inceleme:
        //    tarama son FIRST_SIGHTING_WINDOW_DAYS günle sınırlı ve "hiç görülmedi" cevabı alan adı × parmak izi başına bir
        //    süre bellekte tutulur (beklenen parmak izi hiç sunulmamışsa her kontrol aynı boş taramayı yapmasın). Olumsuz
        //    cevap zararsız biçimde bayatlar: beklenen sertifika sunulduğu an sunulan = beklenen dalı (bu sorgudan önce) karar verir.
        String sightingKey = domain + "|" + want;
        List<Object[]> first;
        if (sightingNeverSeen(sightingKey)) {
            first = List.of();
        } else {
            String from = ISO.format(Instant.now().minus(FIRST_SIGHTING_WINDOW_DAYS, java.time.temporal.ChronoUnit.DAYS));
            first = checkRepo.firstSightingOf(domain, fingerprintVariants(want), from);
            if (first == null || first.isEmpty() || first.get(0) == null) rememberNeverSeen(sightingKey);
        }
        if (first != null && !first.isEmpty() && first.get(0) != null) {
            Object[] row = first.get(0);
            Instant seen = RenewalForecastService.parseUtc(row[0] == null ? null : row[0].toString());
            if (seen == null || !servedIssued.isAfter(seen)) return false;
            Instant expectedEnds = RenewalForecastService.parseUtc(row.length > 1 && row[1] != null ? row[1].toString() : null);
            Instant servedEnds = RenewalForecastService.parseUtc(servedNotAfter);
            return expectedEnds == null || (servedEnds != null && servedEnds.isAfter(expectedEnds));
        }
        // 2) Geçmiş budanmışsa (saklama süresi) pin kanıtı.
        LatestCheck latest = latestRepo.findById(domain).orElse(null);
        if (latest == null) return false;
        String pinned = latest.getPinnedFingerprint() == null ? null : normalizeFingerprint(latest.getPinnedFingerprint());
        String previous = latest.getPreviousFingerprint() == null ? null : normalizeFingerprint(latest.getPreviousFingerprint());
        if (want.equals(pinned)) {
            Instant pinnedAt = RenewalForecastService.parseUtc(latest.getPinnedAt());
            return pinnedAt != null && servedIssued.isAfter(pinnedAt);
        }
        // Beklenen ÖNCEKİ pin, sunulan şimdiki pin: güven kapısından geçmiş bir yenileme beklenenin yerini almış.
        return want.equals(previous) && pinned != null && pinned.equals(normalizeFingerprint(servedFingerprint));
    }

    /** İlk görülme taramasının penceresi (gün): sertifika ömrü en çok 398 gün — daha eski ilk görülme kanıt sayılmaz. */
    static final int FIRST_SIGHTING_WINDOW_DAYS = 400;
    /** "Bu uçta hiç görülmedi" cevabının bellekte tutulma süresi (pod başına). */
    static final long NEVER_SEEN_TTL_MS = 6L * 60 * 60 * 1000;
    private static final int NEVER_SEEN_MAX = 5000;
    private final Map<String, Long> neverSeen = new java.util.concurrent.ConcurrentHashMap<>();
    /** Test edilebilir saat (ms). */
    java.util.function.LongSupplier neverSeenClock = System::currentTimeMillis;

    private boolean sightingNeverSeen(String key) {
        Long at = neverSeen.get(key);
        if (at == null) return false;
        if (neverSeenClock.getAsLong() - at < NEVER_SEEN_TTL_MS) return true;
        neverSeen.remove(key, at);
        return false;
    }

    private void rememberNeverSeen(String key) {
        long now = neverSeenClock.getAsLong();
        if (neverSeen.size() >= NEVER_SEEN_MAX) {
            neverSeen.entrySet().removeIf(e -> now - e.getValue() >= NEVER_SEEN_TTL_MS);
            if (neverSeen.size() >= NEVER_SEEN_MAX) neverSeen.clear();
        }
        neverSeen.put(key, now);
    }

    /** Parmak izi karşılaştırma biçimi: büyük harf, iki nokta / boşluk / tire yok (SHA-256 onaltılık). */
    public static String normalizeFingerprint(String fp) {
        if (fp == null) return "";
        StringBuilder sb = new StringBuilder(fp.length());
        for (int i = 0; i < fp.length() && sb.length() < 256; i++) {
            char c = fp.charAt(i);
            if (c == ':' || c == ' ' || c == '-' || c == '\t') continue;
            sb.append(Character.toUpperCase(c));
        }
        return sb.toString();
    }

    /** Geçmiş satırlarında aranacak yazımlar (kontrol hattı büyük harf + ayraçsız yazar; eski / elle yazımlar için küçük harf). */
    private static List<String> fingerprintVariants(String normalized) {
        String lower = normalized.toLowerCase(Locale.ROOT);
        return lower.equals(normalized) ? List.of(normalized) : List.of(normalized, lower);
    }

    private void clearExpectedFingerprint(CertificateInventory inv, String seen, boolean stale, String served) {
        try {
            if (inventoryRepo.clearExpectedFingerprintIfUnchanged(inv.getId(), seen) == 0) return;
            inv.setExpectedFingerprint(null);
            Map<String, Object> before = new LinkedHashMap<>();
            before.put("expectedFingerprint", seen);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("expectedFingerprint", null);
            String note = stale
                    ? "beklenen sertifika daha yenisiyle değiştirilmiş, beklenen parmak izi temizlendi"
                    : "dağıtım tamamlandı, beklenen parmak izi temizlendi";
            if (monitorHistory != null) {
                monitorHistory.record(MonitorHistoryService.INVENTORY, inv.getId(), inv.getDomain(), inv.getTeamId(),
                        MonitorHistoryService.UPDATE, before, after, note, null);
            }
            activityLog.recordLifecycle(ActivityLogService.CERT, inv.getId(), inv.getDomain(), inv.getDomain(), inv.getTeamId(),
                    ActivityLogService.ACTION_CONFIG_CHANGED, "scheduler", note);
            log.info("Beklenen parmak izi temizlendi: {} ({}; sunulan {})", inv.getDomain(), stale ? "eskimiş" : "dağıtım tamamlandı",
                    served);
        } catch (Exception e) {
            log.warn("Beklenen parmak izi temizlenemedi: {} — {}", inv.getDomain(), e.getMessage());
        }
    }

    /** Değişiklik geçmişi (H paketi): yoksa (elle kurulan birim testleri) beklenen parmak izi temizliği yine yazılır, geçmiş yazılmaz. */
    private MonitorHistoryService monitorHistory;
    /** Yenileme planı kapanışı (H paketi, sertifika B5); yoksa plan kendiliğinden kapanmaz (bugünkü davranış). */
    private CertRenewalPlanService renewalPlans;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMonitorHistory(@org.springframework.context.annotation.Lazy MonitorHistoryService monitorHistory) {
        this.monitorHistory = monitorHistory;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRenewalPlans(@org.springframework.context.annotation.Lazy CertRenewalPlanService renewalPlans) {
        this.renewalPlans = renewalPlans;
    }

    /** Kontrol geçmişi satırının API biçimi — sertifika penceresinin kart geçmişiyle ({@link #getHistory}) aynı eşleyici. */
    public CertificateDto historyRow(CertificateCheck c) {
        return c == null ? null : toDtoFromCheck(c);
    }

    /**
     * Otomatik parmak izi pini (TOFU) — kullanıcıdan hiçbir aksiyon istemez.
     *
     * <p>Kural: pin yoksa sunulanı sabitle (ilk görüş, sessiz). Sunulan pinle aynıysa dokunma.
     * Farklıysa ESKİSİNİ sakla, yenisini sabitle ve değişim anını yaz — sağlık listesi bu bilgiyle
     * "sertifika değişti" satırını gösterir. Yeniden sabitlemek şart: aksi halde bir yenilemeden
     * sonra satır kalıcı olarak kırmızı kalır ve kullanıcı onu görmezden gelmeye başlar.
     *
     * <p>Sunulan parmak izi yoksa (erişilemedi/hata) pin KORUNUR — erişim sorununu sertifika
     * değişimi gibi göstermek yanlış alarm olurdu.
     *
     * <p><b>GÜVEN KAPISI (2026-09-01).</b> Sabitleme, sunulan sertifikanın bu host için kabul
     * edilebilir olmasına bağlıdır: adı kapsamıyorsa ({@code HOSTNAME_MISMATCH}) ya da zinciri
     * bir güven köküne bağlanmıyorsa ({@code UNTRUSTED_CA}) pin'e HİÇ dokunulmaz — ne yeniden
     * sabitlenir ne de değişim damgası basılır.
     *
     * <p><b>Neden.</b> Kapısız hâlde pin, araya giren tarafın sertifikasıyla EZİLİYORDU. Yerel
     * ağda bir alan adı geçici olarak modeme çözüldüğünde ({@code CN=192.168.1.1}, kendinden
     * imzalı) sistem bunu "sertifika değişti" sayıp modemin parmak izini sabitledi; gerçek
     * sertifika döndüğünde İKİNCİ bir sahte "değişti" uyarısı daha üretti. Yani pin, tam olarak
     * yakalaması gereken şeyin lehine yeniden yazılıyordu — MITM tespiti için konmuş bir
     * mekanizmanın tersine dönmesi. Kapı, "parmak izi okunamadıysa pini koru" kuralının aynı
     * sınıftan kardeşidir: kusurlu gözlem hüküm değiştirmez.
     *
     * <p>Kusur sabitlemeyi engellediğinde sunulan parmak izi pinden farklı kalır; sağlık
     * listesindeki {@code pinnedFingerprint} satırı bunu "sabitlenenden farklı" olarak KIRMIZI
     * gösterir (bkz. {@code CertificateHealthService.certificateChangeRow}) — durum sessizce
     * yutulmaz, yalnızca pin kirletilmez.
     *
     * <p>{@code securityFlags} sözleşmesi gereği BİLİNMEYEN kusur üretmez: SAN listesi boş ya da
     * {@code trust_status} hesaplanmamışsa kapı açık kalır ve TOFU eskisi gibi çalışır (hafif
     * kontroller ve iç CA'lı ortamlar pin'siz kalmasın).
     *
     * @param san sunulan sertifikanın SAN listesi (host kapsanıyor mu hükmü buradan çıkar)
     */
    static void applyAutoPin(LatestCheck latest, String servedFingerprint, String now, List<String> san) {
        applyAutoPin(latest, servedFingerprint, now, san, false);
    }

    /**
     * @param manualSource elle yüklenen sertifika mı (2026-10-06). Yüklenen dosyada araya girme (MITM) olamaz ve takip
     *                     adı bir host adı değildir: güven kapısı (ad kapsaması + güven kökü) bu kayıtta SORULMAZ, pin
     *                     yüklenen sürümü izler. Ağ sonucunda {@code false} — davranış birebir aynı.
     */
    static void applyAutoPin(LatestCheck latest, String servedFingerprint, String now, List<String> san,
                             boolean manualSource) {
        if (servedFingerprint == null || servedFingerprint.isBlank()) return;
        String pinned = latest.getPinnedFingerprint();
        // Aynı sertifika sürüyor: hiçbir yazma gerekmiyor (güven kapısını sormaya bile gerek yok).
        if (pinned != null && pinned.equalsIgnoreCase(servedFingerprint)) return;

        List<String> flags = manualSource ? List.of() : CertificateHealthRules.securityFlags(
                latest.getDomain(), san, latest.getTrustStatus());
        if (!flags.isEmpty()) {
            log.warn("Pin KORUNDU — sunulan sertifika {} için kabul edilebilir değil: {}",
                    latest.getDomain(), flags);
            return;
        }

        if (pinned == null || pinned.isBlank()) {
            latest.setPinnedFingerprint(servedFingerprint);
            latest.setPinnedAt(now);
            return;
        }
        latest.setPreviousFingerprint(pinned);
        latest.setPinnedFingerprint(servedFingerprint);
        latest.setPinnedAt(now);
        latest.setFingerprintChangedAt(now);
    }

    /**
     * Sweep ya da manuel check sonrası liste cache'lerini tek seferde temizler.
     * Önceden her saveResult bunu yapardı — 1000 domain'lik sweep'te 4000 evict
     * tetikleniyordu. Şimdi caller batch sonunda tek çağırır.
     */
    @Caching(evict = {
        @CacheEvict(value = "cert-stats",     allEntries = true),
        @CacheEvict(value = "cert-latest",    allEntries = true),
        @CacheEvict(value = "cert-warnings",  allEntries = true),
        @CacheEvict(value = "renewal-advice", allEntries = true),
        // domain→takım haritası da envanterden türüyor: takım/domain değişince bayat kalmasın.
        @CacheEvict(value = "domain-team-names", allEntries = true),
        // Genel Bakış kart ekleri (yenileme planı çipi, sağlık, açık alarm; 60 sn). Eksikti (2026-09-27, kullanıcı:
        // "yenileme planladım, başarılı dedi ama kart hâlâ 'Yenilemeyi planla' yazıyor"): plan/onay/envanter
        // değişikliğinden hemen sonraki yeniden çekme 60 sn'ye kadar ESKİ veriyi alıyordu. Kapı:
        // CertificateServiceCacheEvictionTest (türetilmiş her sertifika önbelleği burada boşalmalı).
        @CacheEvict(value = "card-extras", allEntries = true)
    })
    public void evictAllCaches() {
        // Boşaltmayı annotation'lar (Spring AOP) yapar. 2026-10-09: ısıtıcıya haber verilir — Genel Bakış önbellekleri
        // birkaç saniye sonra ARKA PLANDA yeniden hesaplanır, ilk kullanıcı soğuk önbelleği beklemez (CertificateCacheWarmer).
        if (cacheEvents != null) {
            try { cacheEvents.publishEvent(new CachesEvictedEvent()); } catch (RuntimeException ignored) { /* ısıtma isteğe bağlı */ }
        }
    }

    /** Genel Bakış önbellekleri boşaltıldı (ısıtıcı dinler). */
    public record CachesEvictedEvent() {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher cacheEvents;

    /**
     * Isıtılan önbellekler — öteki pod'un yayını bunlardan birini boşalttıysa ısıtıcı bu pod'da da koşar (2026-10-22, çok pod
     * R2-A, MP-30). Boşaltmanın kendisini önbellek yöneticisi ({@code BusAwareCacheManager}) yapar.
     */
    static final java.util.Set<String> WARMED_CACHES =
            java.util.Set.of("cert-latest", "cert-stats", "cert-warnings", "renewal-advice", "card-extras");

    /** Pod'lar arası boşaltma dinleyicisi (MP-30) — veri yolu yoksa (birim testi) bağlanmaz. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCacheBus(com.sitemonitor.service.cache.CacheBus bus) {
        if (bus != null) bus.onRemoteEvict(this::onRemoteCachesEvicted);
    }

    /**
     * Öteki pod'un yayını Genel Bakış önbelleklerini boşalttı → ısıtıcıya haber (yoklama iş parçacığında, tek olay). Isıtıcının
     * 2 sn birleştirmesi ve pod'ların farklı yoklama evreleri, iki pod'un tam taramasını aynı ana yığmaz.
     */
    void onRemoteCachesEvicted(java.util.Set<String> names) {
        if (names == null || cacheEvents == null) return;
        for (String n : names) {
            if (WARMED_CACHES.contains(n)) {
                try { cacheEvents.publishEvent(new CachesEvictedEvent()); } catch (RuntimeException ignored) { /* ısıtma isteğe bağlı */ }
                return;
            }
        }
    }

    @Cacheable(value = "cert-latest", sync = true)
    public List<CertificateDto> getAllLatest() {
        // Active inventory'yi TEK SEFER yükle — hem domain set'i hem tier map'i bundan üret
        List<CertificateInventory> activeInventory = inventoryRepo.findByActiveTrueOrderByDomainAsc();
        Set<String> activeDomains = new HashSet<>(activeInventory.size());
        Map<String, Integer> tierMap = new HashMap<>(activeInventory.size());
        Map<String, String> sensitivityMap = new HashMap<>();   // veri hassasiyeti (kuantum paket G3) — çoğu kayıtta boş
        Set<String> pinnedDomains = new HashSet<>();            // SSL pinning bayrağı (kuantum paket K-C) — çoğu kayıtta yok
        // domain → sorumlu (SY) takım — dashboard kart etiketi + takım filtresi için.
        // Yalnız aktif envanterin atıf yaptığı takımları yükle (tüm teams tablosu yerine).
        Set<Long> neededTeamIds = activeInventory.stream()
                .map(CertificateInventory::getTeamId)
                .filter(id -> id != null)
                .collect(Collectors.toSet());
        Map<Long, String> teamNames = teamRepo.findAllById(neededTeamIds).stream()
                .filter(tm -> tm.getId() != null && tm.getName() != null)
                .collect(Collectors.toMap(Team::getId, Team::getName, (a, b) -> a));
        Map<String, Long> teamIdMap = new HashMap<>(activeInventory.size());
        Map<String, String> teamNameMap = new HashMap<>(activeInventory.size());
        Map<String, Integer> portMap = new HashMap<>(activeInventory.size());
        Map<String, Integer> intervalMap = new HashMap<>(activeInventory.size());   // alan başına sıklık → tablo "bayat" rozeti
        Map<String, String> groupMap = new HashMap<>(activeInventory.size());       // grup/etiket → Genel Bakış filtresi (2026-09-18)
        Map<String, String> tagsMap = new HashMap<>(activeInventory.size());
        Map<String, String> platformMap = new HashMap<>(activeInventory.size());        // platform (2026-09-22) — iki ayrı harita, dizeye paketleme YOK
        Map<String, String> platformDetailMap = new HashMap<>(activeInventory.size());
        // 7/24 anahtarı + grupları (2026-09-28, kart göstergesi) — aynı tek envanter okumasından (bkz. applyNoc)
        Map<String, CertificateInventory> nocSource = new HashMap<>(activeInventory.size());
        Map<String, String> platformNames = platformNameMap();
        // Sahip takımlar SY + UG (2026-10-22, FE-1): istemcinin "Şimdi kontrol et" kapısı /check/{domain} kuralıyla aynı olsun
        Map<String, List<Long>> ownerMap = new HashMap<>(activeInventory.size());
        for (CertificateInventory inv : activeInventory) {
            String d = inv.getDomain();
            if (d == null) continue;
            activeDomains.add(d);
            nocSource.put(d, inv);
            if (inv.getGroupName() != null && !inv.getGroupName().isBlank()) groupMap.put(d, inv.getGroupName());
            if (inv.getTags() != null && !inv.getTags().isBlank()) tagsMap.put(d, inv.getTags());
            if (inv.getTier() != null) tierMap.put(d, inv.getTier());
            if (inv.getDataSensitivity() != null) sensitivityMap.put(d, inv.getDataSensitivity());
            if (Boolean.TRUE.equals(inv.getSslPinning())) pinnedDomains.add(d);
            if (inv.getPlatform() != null) platformMap.put(d, inv.getPlatform());
            if (inv.getPlatformDetail() != null && !inv.getPlatformDetail().isBlank()) platformDetailMap.put(d, inv.getPlatformDetail());
            if (inv.getPort() != null) portMap.put(d, inv.getPort());
            if (inv.getCheckIntervalHours() != null) intervalMap.put(d, inv.getCheckIntervalHours());
            ownerMap.put(d, CertificateDto.ownerTeamIdsOf(inv.getTeamId(), inv.getUgTeamId()));
            if (inv.getTeamId() != null) {
                teamIdMap.put(d, inv.getTeamId());
                String tn = teamNames.get(inv.getTeamId());
                if (tn != null) teamNameMap.put(d, tn);
            }
        }
        // Elle yüklenen sertifikalar (2026-10-06): geçerli sürüm bilgisi TEK sorguyla; manuel satır yoksa sorgu YOK.
        Map<String, com.sitemonitor.model.ManualCertificateVersion> manualByDomain = manualCurrentVersions(activeInventory);
        // Tier bazlı eşik (2026-09-20): tek okuma, alan başına tier'ıyla çözülür.
        ThresholdResolution thresholds = ThresholdResolution.load(alertThresholdRepo, null);
        // Sıklaştırma nedeni (2026-12-03, S1 madde 2): ayar kapalıyken / aralığı saatlikten uzun kayıt yokken sorgu YOK.
        java.util.function.BiFunction<LatestCheck, CertificateInventory, String> tighten = tighteningRule(activeInventory, thresholds);
        // TLS notu (2026-10-10): profil + son bilinen not İKİ toplu okumayla (satır başına sorgu yok); servis yoksa atlanır.
        com.sitemonitor.service.tlsgrade.TlsGradeService.Snapshot tlsSnap = tlsGradeService == null ? null
                : tlsGradeService.snapshot(activeDomains, activeInventory.stream().map(CertificateInventory::getId)
                        .filter(java.util.Objects::nonNull).collect(Collectors.toSet()));
        // findByDomainIn → tüm latest_checks yerine sadece aktif domain'lerin satırlarını çek
        return latestRepo.findByDomainIn(activeDomains).stream()
                .sorted(Comparator.comparing(LatestCheck::getDomain,
                        Comparator.nullsLast(String::compareTo)))
                .map(c -> {
                    CertificateDto dto = toDto(c);
                    dto.setTier(tierMap.get(c.getDomain()));
                    dto.setDataSensitivity(sensitivityMap.get(c.getDomain()));
                    if (pinnedDomains.contains(c.getDomain())) dto.setSslPinning(Boolean.TRUE);
                    dto.setPort(portMap.get(c.getDomain()));
                    dto.setTeamId(teamIdMap.get(c.getDomain()));
                    dto.setTeamName(teamNameMap.get(c.getDomain()));
                    dto.setGroupName(groupMap.get(c.getDomain()));
                    dto.setOwnerTeamIds(ownerMap.get(c.getDomain()));
                    dto.setTags(tagsMap.get(c.getDomain()));
                    dto.setPlatform(platformMap.get(c.getDomain()));
                    dto.setPlatformDetail(platformDetailMap.get(c.getDomain()));
                    if (dto.getPlatform() != null) dto.setPlatformName(platformNames.get(dto.getPlatform()));
                    dto.setCheckIntervalHours(intervalMap.get(c.getDomain()));
                    applyNoc(dto, nocSource.get(c.getDomain()));
                    applyManual(dto, nocSource.get(c.getDomain()), manualByDomain.get(c.getDomain()));
                    int[] td = thresholds.days(tierMap.get(c.getDomain()));
                    dto.setAlertLevel(computeAlertLevel(dto, td[0], td[1], td[2]));
                    if (tighten != null) dto.setIntervalTightened(tighten.apply(c, nocSource.get(c.getDomain())));
                    if (tlsSnap != null) tlsGradeService.apply(dto, c, nocSource.get(c.getDomain()), tlsSnap);
                    return dto;
                })
                .collect(Collectors.toList());
    }

    /** Ayar okuyucu — isteğe bağlı (elle kurulan birim testlerinde yok → sıklaştırma ayarı kapalı sayılır). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AppSettingsService appSettings;

    /** Açık sertifika alarmı olan alan adları (sıklaştırma nedeni) — isteğe bağlı. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.AlertEventRepository alertEventRepo;

    /**
     * Pano satırının sıklaştırma nedeni kuralı (S1 madde 2) — süpürme süzgeciyle AYNI karar
     * ({@link com.sitemonitor.service.certexpiry.CertIntervalTightening#reason}). Ayar kapalıyken / aralığı saatlikten uzun
     * kayıt yokken {@code null} ve sorgu yok; açıkken açık sertifika alarmı olan alan adları TEK sorguyla. Okuma hatası
     * {@code null} (neden gösterilmez — süpürme kararı kendi okumasını yapar).
     */
    java.util.function.BiFunction<LatestCheck, CertificateInventory, String> tighteningRule(
            List<CertificateInventory> activeInventory, ThresholdResolution thresholds) {
        try {
            if (appSettings == null
                    || !appSettings.getBoolean(com.sitemonitor.service.certexpiry.CertIntervalTightening.KEY, false)) return null;
        } catch (RuntimeException e) {
            return null;
        }
        boolean any = false;
        for (CertificateInventory i : activeInventory) {
            if (i.getCheckIntervalHours() != null && i.getCheckIntervalHours() > 1 && !i.isManual()) { any = true; break; }
        }
        if (!any) return null;
        Set<String> openAlarm = new HashSet<>();
        try {
            if (alertEventRepo != null) openAlarm.addAll(alertEventRepo.findOpenDomainsByAlertTypes(EscalationService.CERT_ALERT_TYPES));
        } catch (RuntimeException e) {
            log.debug("Sıklaştırma için açık sertifika alarmları okunamadı: {}", e.toString());
            return null;
        }
        Instant nowAt = Instant.now();
        java.time.LocalDate today = com.sitemonitor.service.certexpiry.CertIntervalTightening.today(nowAt);
        return (c, inv) -> {
            if (inv == null || inv.isManual() || inv.getCheckIntervalHours() == null || inv.getCheckIntervalHours() <= 1) return null;
            return com.sitemonitor.service.certexpiry.CertIntervalTightening.reason(c.getStatus(),
                    com.sitemonitor.service.certexpiry.CertIntervalTightening.daysLeft(c.getNotAfter(), c.getDaysRemaining(), nowAt),
                    thresholds.warningDays(inv.getTier()), openAlarm.contains(c.getDomain()), inv.getRenewalPlannedAt(), today);
        };
    }

    /** TLS yapılandırma notu (2026-10-10) — isteğe bağlı: birim testi bağlamında yok → liste satırları notsuz. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.tlsgrade.TlsGradeService tlsGradeService;

    /** Manuel sertifika sürümleri — isteğe bağlı (birim testi bağlamında yok → alanlar boş kalır). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.ManualCertificateVersionRepository manualVersionRepo;

    /**
     * Aktif envanterdeki manuel kayıtların geçerli sürümleri, alan adına göre. Manuel kayıt yoksa sorgu atılmaz
     * (ağ kayıtlarının yolu bugünküyle aynı).
     */
    Map<String, com.sitemonitor.model.ManualCertificateVersion> manualCurrentVersions(List<CertificateInventory> inventory) {
        if (manualVersionRepo == null || inventory == null) return Map.of();
        Map<Long, String> domainById = new HashMap<>();
        for (CertificateInventory inv : inventory) {
            if (inv.isManual() && inv.getId() != null && inv.getDomain() != null) domainById.put(inv.getId(), inv.getDomain());
        }
        if (domainById.isEmpty()) return Map.of();
        Map<String, com.sitemonitor.model.ManualCertificateVersion> out = new HashMap<>();
        try {
            for (var v : manualVersionRepo.findByInventoryIdInAndCurrentTrue(domainById.keySet())) {
                String d = domainById.get(v.getInventoryId());
                if (d != null) out.put(d, v);
            }
        } catch (Exception e) {
            log.debug("Manuel sertifika sürümleri okunamadı: {}", e.toString());
        }
        return out;
    }

    /** Manuel satırın kaynak + sürüm alanları (ağ satırında hiçbir şey yazılmaz). */
    static void applyManual(CertificateDto dto, CertificateInventory inv,
                            com.sitemonitor.model.ManualCertificateVersion current) {
        if (inv == null || !inv.isManual()) return;
        dto.setCertSource(CertificateInventory.SOURCE_MANUAL);
        // Elle yüklenen sertifika ağ ucu değildir — "son bilinen bitiş" (S1 madde 1) gösterilmez.
        dto.setLastKnownNotAfter(null);
        dto.setLastKnownDays(null);
        dto.setLastKnownSeenAt(null);
        if (current != null) {
            dto.setManualVersion(current.getVersion());
            dto.setManualUploadedAt(current.getUploadedAt());
        }
    }

    /**
     * 7/24 alanları (2026-09-28, sertifika satırındaki 7/24 göstergesi) — ÇAĞIRANIN ZATEN OKUDUĞU envanter satırından;
     * satır başına sorgu yok. Sözleşme ({@code NocTarget}): null kolon = kapalı; boş/null grup listesi = varsayılan gruplar
     * (izleme listeleriyle aynı biçim, {@link com.sitemonitor.service.noc.NocGroupIds#parse}). Envanter satırı yoksa
     * (aktif küme dışı — normalde oluşmaz) kapalı sayılır: {@code getAllLatest}'in önceki {@code getOrDefault(FALSE)}'u.
     */
    static void applyNoc(CertificateDto dto, CertificateInventory inv) {
        dto.setNocNotify(inv != null && Boolean.TRUE.equals(inv.getNocNotify()));
        dto.setNocGroupIds(com.sitemonitor.service.noc.NocGroupIds.parse(inv != null ? inv.getNocGroupIds() : null));
    }

    private String computeAlertLevel(CertificateDto dto, int critDays, int highDays, int warnDays) {
        if ("error".equals(dto.getStatus())) return "error";
        Integer days = dto.getDaysRemaining();
        if (days == null) return "valid";
        if (days < 0)         return "expired";
        if (days <= critDays) return "critical";
        if (days <= highDays) return "high";
        // Uyarı: kontrolün sakladığı bayrak (global warning-days) VEYA bu alanın tier eşiği — tier'ı daha
        // erken uyaran alan kartta da sarı görünsün, alarm e-postasıyla çelişmesin.
        if (days <= warnDays || Boolean.TRUE.equals(dto.getWarning())) return "warning";
        return "valid";
    }

    /**
     * Takım id→ad haritası (izleme listesi zenginleştirmesi). Takımlar nadiren değişir →
     * 60s cache; her liste isteğinde (keyword/ping/port/dns) teamRepo.findAll() round-trip'ini önler.
     */
    @Cacheable("teamNames")
    public Map<Long, String> teamNamesById() {
        return teamRepo.findAll().stream()
                .filter(tm -> tm.getId() != null && tm.getName() != null)
                .collect(Collectors.toMap(Team::getId, Team::getName, (a, b) -> a));
    }

    /**
     * domain → sorumlu (SY) takım adı (aktif envanter). İzleme ekranları (uptime/port/dns)
     * yanıtlarını takımla zenginleştirmek için — getAllLatest'teki aynı domain→team deseni.
     * Cache'li sıcak yolu (getAllLatest) bozmamak için ayrı, bağımsız bir okuma.
     *
     * CACHE: ikizi teamNamesById() 300 sn cache'liydi, bu değildi — oysa uptimeOverview/listPort/
     * listDns/createPort/updatePort/triggerPort gibi 5+ sıcak uç her çağrıda teams + 1000 satırlık
     * certificate_inventory TAM TARAMASI yaptırıyordu (100 kullanıcı × 5 dk poll → dakikada ~2000
     * gereksiz tarama). Envanter değişince zaten evictAllCaches çalışıyor.
     *
     * <p>{@code sync = true} (çok pod R2-A inceleme D-4): eşzamanlı ıskalamalar tek hesabı paylaşır ve kuşak korumalı yükleme
     * ({@code BusAwareCacheManager}) bir boşaltmayla yarışan hesabı saklamaz — eskiden boşaltmadan önce başlamış bir hesap
     * eski takım adlarını 300 sn yerleştirebiliyordu.
     */
    @Cacheable(value = "domain-team-names", sync = true)
    public Map<String, String> domainTeamNameMap() {
        Map<Long, String> teamNames = teamRepo.findAll().stream()
                .filter(tm -> tm.getId() != null && tm.getName() != null)
                .collect(Collectors.toMap(Team::getId, Team::getName, (a, b) -> a));
        Map<String, String> out = new HashMap<>();
        for (CertificateInventory inv : inventoryRepo.findByActiveTrueOrderByDomainAsc()) {
            if (inv.getDomain() == null || inv.getTeamId() == null) continue;
            String tn = teamNames.get(inv.getTeamId());
            if (tn != null) out.put(inv.getDomain(), tn);
        }
        return out;
    }

    /** Platform kataloğu (2026-09-22) — isteğe bağlı: test bağlamlarında yok, o zaman ad haritası boş (arayüz kodu gösterir). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.PlatformRepository platformRepo;
    private Map<String, String> platformNameMap() {
        Map<String, String> m = new HashMap<>();
        if (platformRepo == null) return m;
        try { for (var p : platformRepo.findAll()) m.put(p.getCode(), p.getName()); } catch (Exception ignore) { /* katalog okunamadı → kod gösterilir */ }
        return m;
    }

    private Map<String, Integer> buildTierMap() {
        // Yalnız aktif envanteri çek + tier set olanları seç. findAll() ile
        // tüm tabloyu yüklemek yerine WHERE active=true filtresi DB tarafına iner.
        return inventoryRepo.findByActiveTrueOrderByDomainAsc().stream()
                .filter(i -> i.getTier() != null && i.getDomain() != null)
                .collect(Collectors.toMap(
                        CertificateInventory::getDomain,
                        CertificateInventory::getTier,
                        (a, b) -> a));
    }

    /**
     * İzlemesi durdurulmuş (pasif) sertifikalar — Pano kartları için (2026-10-08, kullanıcı: "aktif olmayan sertifikalar
     * kartlarda gösterilmiyor; kullanıcı aktif ya da pasif kartları görebilmeli, süzebilmeli").
     *
     * <p>Aktif liste ({@link #getAllLatest}) BİLEREK değişmez: o liste İstatistik, Uyarılar, sayaçlar ve takım
     * özetlerini de besler — pasif kayıtlar oralara karışmamalı. Bu okuma ayrı ve önbelleksizdir (pasif küme küçük;
     * Pano yalnız kendi sekmesindeyken ve veri tazelenince çağırır).
     *
     * <p>Kapsam {@link #getAllLatestForTeams} ile AYNI: null = tümü, boş = hiçbiri, aksi hâlde sorumlu (SY) takım.
     * Aynı alan adının aktif bir kaydı varsa pasif ikizi listelenmez (kart alan adıyla anahtarlı). Son kontrol satırı
     * olmayan kayıt (hiç kontrol edilmemiş) envanter bilgisiyle döner. Her satır {@code paused=true} taşır; ton ve
     * kalan gün son kontrolden hesaplanır (bayat olabilir — kart bunu söyler).
     */
    public List<CertificateDto> getPausedForTeams(java.util.Collection<Long> teamIds) {
        if (teamIds != null && teamIds.isEmpty()) return List.of();
        Set<String> activeDomains = new HashSet<>(inventoryRepo.findAllActiveDomainNames());
        Map<String, CertificateInventory> byDomain = new java.util.LinkedHashMap<>();
        for (CertificateInventory inv : inventoryRepo.findByActiveFalseOrderByDomainAsc()) {
            String d = inv.getDomain();
            if (d == null || d.isBlank() || inv.getDeletedAt() != null) continue;
            if (activeDomains.contains(d)) continue;
            if (teamIds != null && (inv.getTeamId() == null || !teamIds.contains(inv.getTeamId()))) continue;
            byDomain.putIfAbsent(d, inv);
        }
        if (byDomain.isEmpty()) return List.of();
        Set<Long> neededTeamIds = byDomain.values().stream()
                .map(CertificateInventory::getTeamId).filter(id -> id != null).collect(Collectors.toSet());
        Map<Long, String> teamNames = neededTeamIds.isEmpty() ? Map.of() : teamRepo.findAllById(neededTeamIds).stream()
                .filter(tm -> tm.getId() != null && tm.getName() != null)
                .collect(Collectors.toMap(Team::getId, Team::getName, (a, b) -> a));
        Map<String, LatestCheck> latest = new HashMap<>();
        for (LatestCheck c : latestRepo.findByDomainIn(byDomain.keySet())) {
            if (c.getDomain() != null) latest.putIfAbsent(c.getDomain(), c);
        }
        Map<String, com.sitemonitor.model.ManualCertificateVersion> manualByDomain =
                manualCurrentVersions(new java.util.ArrayList<>(byDomain.values()));
        Map<String, String> platformNames = platformNameMap();
        ThresholdResolution thresholds = ThresholdResolution.load(alertThresholdRepo, null);
        List<CertificateDto> out = new java.util.ArrayList<>(byDomain.size());
        for (Map.Entry<String, CertificateInventory> e : byDomain.entrySet()) {
            String d = e.getKey();
            CertificateInventory inv = e.getValue();
            LatestCheck c = latest.get(d);
            CertificateDto dto;
            if (c != null) {
                dto = toDto(c);
            } else {
                dto = new CertificateDto();   // hiç kontrol edilmemiş pasif kayıt: yalnız envanter bilgisi
                dto.setDomain(d);
            }
            dto.setTier(inv.getTier());
            dto.setDataSensitivity(inv.getDataSensitivity());
            dto.setPort(inv.getPort());
            dto.setTeamId(inv.getTeamId());
            dto.setTeamName(inv.getTeamId() == null ? null : teamNames.get(inv.getTeamId()));
            dto.setOwnerTeamIds(CertificateDto.ownerTeamIdsOf(inv.getTeamId(), inv.getUgTeamId()));
            if (inv.getGroupName() != null && !inv.getGroupName().isBlank()) dto.setGroupName(inv.getGroupName());
            if (inv.getTags() != null && !inv.getTags().isBlank()) dto.setTags(inv.getTags());
            dto.setPlatform(inv.getPlatform());
            if (inv.getPlatformDetail() != null && !inv.getPlatformDetail().isBlank()) dto.setPlatformDetail(inv.getPlatformDetail());
            if (dto.getPlatform() != null) dto.setPlatformName(platformNames.get(dto.getPlatform()));
            dto.setCheckIntervalHours(inv.getCheckIntervalHours());
            applyNoc(dto, inv);
            applyManual(dto, inv, manualByDomain.get(d));
            if (c != null) {
                int[] td = thresholds.days(inv.getTier());
                dto.setAlertLevel(computeAlertLevel(dto, td[0], td[1], td[2]));
            }
            dto.setPaused(Boolean.TRUE);
            out.add(dto);
        }
        return out;
    }

    /** Certs visible to the given team scope. null = unrestricted (global); empty = none. */
    public List<CertificateDto> getAllLatestForTeams(java.util.Collection<Long> teamIds) {
        if (teamIds == null) return self.getAllLatest();
        if (teamIds.isEmpty()) return List.of();
        Set<String> domains = getTeamDomains(teamIds);
        return self.getAllLatest().stream()
                .filter(c -> domains.contains(c.getDomain()))
                .collect(Collectors.toList());
    }

    /** Distinct domains owned (SY slot) by any of the given teams. */
    private Set<String> getTeamDomains(java.util.Collection<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) return Set.of();
        return new HashSet<>(inventoryRepo.findActiveDomainNamesByTeamIds(teamIds));   // tek sütun (2026-10-09)
    }

    /** Eski sekiz parametreli biçim — {@link CertListQuery#of} üzerinden yeni yola düşer. */
    public Map<String, Object> getPaginated(int page, int perPage,
                                             String sortBy, String sortDir,
                                             String filterDomain, String filterIssuer,
                                             String filterStatus, java.util.Collection<Long> teamIds) {
        return getPaginated(com.sitemonitor.dto.CertListQuery.of(page, perPage, sortBy, sortDir,
                filterDomain, filterIssuer, filterStatus), teamIds);
    }

    /**
     * Tüm Sertifikalar tablosu (2026-09-13 zenginleştirme): süzgeç + sıralama + dilim + FACET sayaçları.
     *
     * <p>Durum süzgeci artık satırla AYNI hükmü ({@code alert_level}) okur — eskiden süzgeç kendi
     * merdivenini kuruyordu ve "Kritik" süzgeci "Süresi doldu" yazan satırları da getiriyordu.
     *
     * <p>Facet'ler: her boyut, KENDİSİ HARİÇ tüm süzgeçler uygulanmış listeden sayılır (kullanıcı
     * "Kritik"i seçince öteki durumların sayıları kaybolmaz). {@code shared_count} tam liste
     * üzerinden parmak izi sayımıdır: süzgeç sertifikanın kaç alanda kullanıldığını değiştirmez.
     */
    public Map<String, Object> getPaginated(com.sitemonitor.dto.CertListQuery q, java.util.Collection<Long> teamIds) {
        List<CertificateDto> all = getAllLatestForTeams(teamIds);

        // Parmak izi → alan sayısı (tam liste; süzgeçten bağımsız). CACHE'LENMİŞ DTO'YA YAZILMAZ:
        // liste görüş kapsamına göre süzülü geliyor, aynı nesneyi iki kapsamın isteği farklı sayıyla
        // ezerdi. Sayım ayrı haritada döner (`shared`: yalnız >1 olanlar), sıralama/CSV oradan okur.
        Map<String, Integer> sharedByDomain = sharedCounts(all);

        String fd = q.filterDomain().toLowerCase(), fi = q.filterIssuer().toLowerCase();
        java.util.function.Predicate<CertificateDto> byText = c ->
                (fd.isEmpty() || c.getDomain().toLowerCase().contains(fd)
                        || (c.getSubject() != null && c.getSubject().toLowerCase().contains(fd))
                        || (c.getSan() != null && c.getSan().stream().anyMatch(x -> x != null && x.toLowerCase().contains(fd))))
                && (fi.isEmpty() || issuerStr(c).contains(fi));
        java.util.function.Predicate<CertificateDto> byStatus = c -> matchesStatus(c, q.filterStatus());
        java.util.function.Predicate<CertificateDto> byWindow = c -> matchesWindow(c, q.filterWindow());
        java.util.function.Predicate<CertificateDto> byTeam = c -> {
            String ft = q.filterTeam();
            if (ft.isEmpty()) return true;
            if ("__none__".equals(ft)) return c.getTeamId() == null;
            return c.getTeamId() != null && ft.equals(String.valueOf(c.getTeamId()));
        };
        java.util.function.Predicate<CertificateDto> byInsecure = c -> !q.filterInsecure() || !Boolean.TRUE.equals(c.getSecure());
        java.util.function.Predicate<CertificateDto> byTier = c -> q.filterTier() == null || q.filterTier().equals(c.getTier());
        java.util.function.Predicate<CertificateDto> byPort = c -> {
            String fp = q.filterPort();
            if (fp.isEmpty()) return true;
            int port = c.getPort() == null ? 443 : c.getPort();
            if ("nonstd".equals(fp)) return port != 443;
            try { return port == Integer.parseInt(fp); } catch (NumberFormatException e) { return true; }
        };
        java.util.function.Predicate<CertificateDto> byFp = c -> q.filterFp().isEmpty() || q.filterFp().equalsIgnoreCase(c.getFingerprint());
        // Güven sütunu süzgeci (2026-10-09): sütunun gösterdiği hükmün AYNISI (CertTrustVerdict = arayüz trustOf)
        java.util.function.Predicate<CertificateDto> byTrust = c -> CertTrustVerdict.matches(c, q.filterTrust());
        // TLS notu sütunu süzgeci (2026-10-10): satırın gösterdiği not; "none" = notsuz (elle yüklenen / veri yok)
        java.util.function.Predicate<CertificateDto> byGrade = c -> matchesGrade(c, q.filterGrade());
        // Kuantum geçişi seviyesi süzgeci (2026-12-11): virgüllü seviye listesi; satır seviyesiz (eski DTO) → eşleşmez
        java.util.Set<String> pqcWanted = java.util.Arrays.stream(q.filterPqc().split(","))
                .map(x -> x.trim().toUpperCase(java.util.Locale.ROOT))
                .filter(com.sitemonitor.service.crypto.PqcReadiness.LEVELS::contains)
                .collect(Collectors.toSet());
        java.util.function.Predicate<CertificateDto> byPqc = c -> pqcWanted.isEmpty() || pqcWanted.contains(c.getPqcLevel());
        // Desteklenen TLS sürümleri süzgeci (2026-12-24): satırın protokol şeridiyle AYNI kural (TlsVersionsView = arayüz modeli)
        java.util.function.Predicate<CertificateDto> byTls = c -> com.sitemonitor.service.tlsgrade.TlsVersionsView.matches(c, q.filterTls());

        // Boyut adı → süzgeç; facet sayımında o boyut dışarıda bırakılır
        Map<String, java.util.function.Predicate<CertificateDto>> dims = new LinkedHashMap<>();
        dims.put("text", byText); dims.put("status", byStatus); dims.put("window", byWindow); dims.put("team", byTeam);
        dims.put("insecure", byInsecure); dims.put("tier", byTier); dims.put("port", byPort); dims.put("fp", byFp);
        dims.put("trust", byTrust); dims.put("grade", byGrade); dims.put("pqc", byPqc); dims.put("tls", byTls);
        java.util.function.Function<String, List<CertificateDto>> allBut = skip -> all.stream()
                .filter(c -> dims.entrySet().stream().allMatch(e -> e.getKey().equals(skip) || e.getValue().test(c)))
                .collect(Collectors.toList());

        List<CertificateDto> filtered = allBut.apply("");

        Comparator<CertificateDto> comparator = comparatorFor(q.sortBy(), sharedByDomain);
        if (!"priority".equals(q.sortBy()) && "desc".equalsIgnoreCase(q.sortDir())) comparator = comparator.reversed();
        filtered.sort(comparator);

        int perPage = q.perPage(), page = q.page();
        int total = filtered.size();
        int totalPages = (int) Math.ceil((double) total / perPage);
        // long aritmetik (2026-10-09): page=500000 × per_page=5000 int taşıyıp negatif oluyor, subList 500 veriyordu
        int from = (int) Math.min((long) Math.max(page - 1, 0) * perPage, total);
        int to = Math.min(from + perPage, total);

        // ── Facet'ler ──
        Map<String, Integer> levels = new LinkedHashMap<>();
        for (String lv : List.of("expired", "critical", "high", "warning", "valid", "error")) levels.put(lv, 0);
        for (CertificateDto c : allBut.apply("status")) levels.merge(levelOf(c), 1, Integer::sum);
        Map<String, Integer> windows = new LinkedHashMap<>();
        List<CertificateDto> forWindow = allBut.apply("window");
        for (String w : List.of("expired", "7", "30", "60", "90")) windows.put(w, (int) forWindow.stream().filter(c -> matchesWindow(c, w)).count());
        Map<Long, String> teamNames = new HashMap<>();
        Map<Long, Integer> teamCounts = new HashMap<>();
        int noTeam = 0;
        for (CertificateDto c : allBut.apply("team")) {
            if (c.getTeamId() == null) { noTeam++; continue; }
            teamCounts.merge(c.getTeamId(), 1, Integer::sum);
            if (c.getTeamName() != null) teamNames.putIfAbsent(c.getTeamId(), c.getTeamName());
        }
        List<Map<String, Object>> teams = teamCounts.entrySet().stream()
                .map(e -> { Map<String, Object> m = new LinkedHashMap<>(); m.put("id", e.getKey()); m.put("name", teamNames.getOrDefault(e.getKey(), "#" + e.getKey())); m.put("count", e.getValue()); return m; })
                .sorted(Comparator.comparing(m -> String.valueOf(m.get("name")), String.CASE_INSENSITIVE_ORDER))
                .collect(Collectors.toList());
        int insecure = (int) allBut.apply("insecure").stream().filter(c -> !Boolean.TRUE.equals(c.getSecure())).count();
        Map<String, Integer> tiers = new TreeMap<>();
        for (CertificateDto c : allBut.apply("tier")) if (c.getTier() != null) tiers.merge(String.valueOf(c.getTier()), 1, Integer::sum);
        int nonstd = (int) allBut.apply("port").stream().filter(c -> c.getPort() != null && c.getPort() != 443).count();
        // Güven facet'i: dört hüküm + sorun türleri (bir satır birden çok sorun türünde sayılabilir)
        Map<String, Integer> trust = new LinkedHashMap<>();
        for (String f : CertTrustVerdict.FILTERS) trust.put(f, 0);
        for (CertificateDto c : allBut.apply("trust")) {
            trust.merge(CertTrustVerdict.tone(c), 1, Integer::sum);
            for (String issue : CertTrustVerdict.issues(c)) trust.merge(issue, 1, Integer::sum);
        }
        // TLS notu facet'i: A+ … F + notsuz (2026-10-10)
        Map<String, Integer> grades = new LinkedHashMap<>();
        for (String g : com.sitemonitor.service.tlsgrade.TlsGradeRules.GRADES) grades.put(g, 0);
        grades.put(GRADE_NONE, 0);
        for (CertificateDto c : allBut.apply("grade")) {
            String g = c.getTlsGrade();
            grades.merge(com.sitemonitor.service.tlsgrade.TlsGradeRules.isGrade(g) ? g : GRADE_NONE, 1, Integer::sum);
        }

        // Kuantum geçişi seviyesi facet'i (2026-12-11): LEVELS sırası, sıfırlar dahil
        Map<String, Integer> pqc = new LinkedHashMap<>();
        for (String lv : com.sitemonitor.service.crypto.PqcReadiness.LEVELS) pqc.put(lv, 0);
        for (CertificateDto c : allBut.apply("pqc")) {
            if (c.getPqcLevel() != null) pqc.merge(c.getPqcLevel(), 1, Integer::sum);
        }

        // Desteklenen TLS sürümleri facet'i (2026-12-24): değerler örtüşebilir (eski sürüm açık + TLS 1.3 kapalı), sıfırlar dahil
        Map<String, Integer> tlsVersions = new LinkedHashMap<>();
        for (String f : com.sitemonitor.service.tlsgrade.TlsVersionsView.FILTERS) tlsVersions.put(f, 0);
        // Profil okuması hata verdiği için sürümleri OKUNAMAYAN satırlar ayrı sayılır (hiçbir süzgece uymazlar; arayüz
        // "TLS sürümleri okunamadı" der — "ölçülmedi" sayısına karışmaz)
        int tlsUnreadable = 0;
        for (CertificateDto c : allBut.apply("tls")) {
            for (String f : com.sitemonitor.service.tlsgrade.TlsVersionsView.FILTERS) {
                if (com.sitemonitor.service.tlsgrade.TlsVersionsView.matches(c, f)) tlsVersions.merge(f, 1, Integer::sum);
            }
            if (com.sitemonitor.service.tlsgrade.TlsVersionsView.unreadable(c)) tlsUnreadable++;
        }

        Map<String, Object> facets = new LinkedHashMap<>();
        facets.put("levels", levels);
        facets.put("windows", windows);
        facets.put("teams", teams);
        facets.put("no_team", noTeam);
        facets.put("insecure", insecure);
        facets.put("tiers", tiers);
        facets.put("nonstd_port", nonstd);
        facets.put("trust", trust);
        facets.put("grades", grades);
        facets.put("pqc", pqc);
        facets.put("tls_versions", tlsVersions);
        facets.put("tls_unreadable", tlsUnreadable);
        facets.put("all", all.size());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", filtered.subList(from, to));
        out.put("pagination", Map.of(
                "current_page", page,
                "per_page", perPage,
                "total", total,
                "total_pages", Math.max(totalPages, 1)));
        out.put("facets", facets);
        Map<String, Integer> shared = new LinkedHashMap<>();
        sharedByDomain.forEach((d, n) -> { if (n > 1) shared.put(d, n); });
        out.put("shared", shared);
        return out;
    }

    /** domain → aynı parmak izini taşıyan alan sayısı (parmak izi yoksa 1). */
    static Map<String, Integer> sharedCounts(List<CertificateDto> all) {
        Map<String, Integer> fpCount = new HashMap<>();
        for (CertificateDto c : all) {
            if (c.getFingerprint() != null && !c.getFingerprint().isBlank()) fpCount.merge(c.getFingerprint(), 1, Integer::sum);
        }
        Map<String, Integer> byDomain = new HashMap<>(all.size());
        for (CertificateDto c : all) {
            byDomain.put(c.getDomain(), c.getFingerprint() == null || c.getFingerprint().isBlank() ? 1 : fpCount.getOrDefault(c.getFingerprint(), 1));
        }
        return byDomain;
    }

    /** Satırın gösterdiği seviye — {@code alert_level} yoksa (eski cache) aynı kuralla türetilir. */
    private static String levelOf(CertificateDto c) {
        if (c.getAlertLevel() != null) return c.getAlertLevel();
        if ("error".equals(c.getStatus())) return "error";
        Integer d = c.getDaysRemaining();
        if (d != null && d < 0) return "expired";
        return Boolean.TRUE.equals(c.getWarning()) ? "warning" : "valid";
    }

    private static boolean matchesStatus(CertificateDto c, String filter) {
        if (filter.isEmpty()) return true;
        return switch (filter) {
            case "expiring7" -> c.getDaysRemaining() != null && c.getDaysRemaining() >= 0 && c.getDaysRemaining() <= 7;   // eski takma ad
            case "expired", "critical", "high", "warning", "valid", "error" -> filter.equals(levelOf(c));
            default -> filter.equals(c.getStatus());
        };
    }

    /** Notsuz satırın süzgeç / facet değeri (elle yüklenen, hiç kontrol edilmemiş ya da son kontrolü başarısız). */
    static final String GRADE_NONE = "none";

    /** TLS notu süzgeci (2026-10-10): tam not ya da {@code none}; tanınmayan değer = süzgeç yok (bozuk bağlantı listeyi boşaltmasın). */
    static boolean matchesGrade(CertificateDto c, String filter) {
        String f = filter == null ? "" : filter.trim().toUpperCase(java.util.Locale.ROOT);
        if (f.isEmpty()) return true;
        if ("NONE".equals(f)) return !com.sitemonitor.service.tlsgrade.TlsGradeRules.isGrade(c.getTlsGrade());
        if (!com.sitemonitor.service.tlsgrade.TlsGradeRules.isGrade(f)) return true;
        return f.equals(c.getTlsGrade());
    }

    /** Sıralama sırası: F (0) … A+ (5), notsuz en sonda (6) — artan sıralama sorunluyu öne alır. */
    static int gradeOrder(CertificateDto c) {
        int r = com.sitemonitor.service.tlsgrade.TlsGradeRules.rank(c.getTlsGrade());
        return r == 0 ? 6 : r - 1;
    }

    private static boolean matchesWindow(CertificateDto c, String window) {
        if (window.isEmpty()) return true;
        Integer d = c.getDaysRemaining();
        if (d == null) return false;
        if ("expired".equals(window)) return d < 0;
        try { int n = Integer.parseInt(window); return d >= 0 && d <= n; } catch (NumberFormatException e) { return true; }
    }

    /** Sıralama beyaz listesi — bilinmeyen anahtar alan adına düşer (istemciden gelen dizeyle yansıma yok). */
    private Comparator<CertificateDto> comparatorFor(String sortBy, Map<String, Integer> shared) {
        Comparator<String> ci = Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER);
        return switch (sortBy) {
            case "priority" ->
                    Comparator.<CertificateDto, Integer>comparing(c -> "error".equals(c.getStatus()) ? 0 : 1)
                              .thenComparingInt(c -> c.getDaysRemaining() == null ? 999999 : c.getDaysRemaining());
            case "issuer" -> Comparator.comparing(this::issuerStr);
            case "subject" -> Comparator.comparing(CertificateDto::getSubject, ci);
            case "days_remaining", "not_after" -> Comparator.comparingInt(c -> c.getDaysRemaining() == null ? 999999 : c.getDaysRemaining());
            case "checked_at" -> Comparator.comparing(c -> c.getCheckedAt() == null ? "" : c.getCheckedAt());
            case "team" -> Comparator.comparing(CertificateDto::getTeamName, ci);
            case "key_size" -> Comparator.comparingInt(c -> c.getPublicKeySize() == null ? -1 : c.getPublicKeySize());
            case "signature" -> Comparator.comparing(CertificateDto::getSignatureAlgorithm, ci);
            case "tier" -> Comparator.comparingInt(c -> c.getTier() == null ? 99 : c.getTier());
            case "port" -> Comparator.comparingInt(c -> c.getPort() == null ? 443 : c.getPort());
            case "shared" -> Comparator.comparingInt(c -> shared.getOrDefault(c.getDomain(), 1));
            case "not_before" -> Comparator.comparing(c -> c.getNotBefore() == null ? "" : c.getNotBefore());
            case "intermediate" -> Comparator.comparingInt(c -> c.getIntermediateDaysRemaining() == null ? 999999 : c.getIntermediateDaysRemaining());
            case "tls_grade" -> Comparator.comparingInt(CertificateService::gradeOrder)
                    .thenComparing(c -> c.getDomain().toLowerCase());
            case "pqc" -> Comparator.comparingInt((CertificateDto c) -> pqcOrder(c.getPqcLevel()))
                    .thenComparing(c -> c.getDomain().toLowerCase());
            case "tls_versions" -> Comparator.comparingInt(com.sitemonitor.service.tlsgrade.TlsVersionsView::rank)
                    .thenComparing(c -> c.getDomain().toLowerCase());
            default -> Comparator.comparing(c -> c.getDomain().toLowerCase());
        };
    }

    /** Kuantum seviyesi sıralama anahtarı: kötüden iyiye (LEVELS sırası), seviyesiz en sonda. */
    static int pqcOrder(String level) {
        int i = level == null ? -1 : com.sitemonitor.service.crypto.PqcReadiness.LEVELS.indexOf(level);
        return i < 0 ? 99 : i;
    }

    /**
     * CSV dışa aktarma — tablodaki süzgeçle AYNI sonuç, tüm sayfalar; görünür sütun sırası istemciden.
     * Hücre kaçışı TEK yerde: {@link com.sitemonitor.util.Csv} (formül nötrleme + tırnaklama; kapı
     * {@code CsvExportGuardTest}). Bilinmeyen sütun anahtarı atlanır.
     */
    public String exportCsv(com.sitemonitor.dto.CertListQuery q, java.util.Collection<Long> teamIds, List<String> cols) {
        Map<String, Object> res = getPaginated(
                new com.sitemonitor.dto.CertListQuery(1, 5000, q.sortBy(), q.sortDir(), q.filterDomain(), q.filterIssuer(),
                        q.filterStatus(), q.filterTeam(), q.filterWindow(), q.filterInsecure(), q.filterTier(), q.filterPort(), q.filterFp(),
                        q.filterTrust(), q.filterGrade(), q.filterPqc(), q.filterTls()),
                teamIds);
        @SuppressWarnings("unchecked")
        List<CertificateDto> rows = (List<CertificateDto>) res.get("data");
        @SuppressWarnings("unchecked")
        Map<String, Integer> shared = (Map<String, Integer>) res.get("shared");
        List<String> keys = cols.stream().filter(CSV_COLUMNS::containsKey).collect(Collectors.toList());
        if (keys.isEmpty()) keys = new ArrayList<>(CSV_COLUMNS.keySet());
        StringBuilder sb = new StringBuilder();
        sb.append(com.sitemonitor.util.Csv.row(keys.toArray()));
        for (CertificateDto c : rows) {
            CsvRow row = new CsvRow(c, shared.getOrDefault(c.getDomain(), 1));
            Object[] cells = new Object[keys.size()];
            for (int i = 0; i < keys.size(); i++) cells[i] = CSV_COLUMNS.get(keys.get(i)).apply(row);
            sb.append(com.sitemonitor.util.Csv.row(cells));
        }
        return sb.toString();
    }

    /** CSV satırı: DTO + paylaşım sayısı (DTO'da tutulmaz, bkz. sharedCounts). */
    record CsvRow(CertificateDto c, int shared) {}

    private static final Map<String, java.util.function.Function<CsvRow, Object>> CSV_COLUMNS;
    static {
        Map<String, java.util.function.Function<CsvRow, Object>> m = new LinkedHashMap<>();
        m.put("domain", r -> r.c().getDomain());
        m.put("issuer", r -> r.c().getIssuerCn() != null ? r.c().getIssuerCn() : r.c().getIssuer());
        m.put("subject", r -> r.c().getSubject());
        m.put("team", r -> r.c().getTeamName());
        m.put("not_before", r -> r.c().getNotBefore());
        m.put("expiry", r -> r.c().getNotAfter());
        m.put("days", r -> r.c().getDaysRemaining());
        m.put("status", r -> levelOf(r.c()));
        m.put("trust", r -> String.join("|", List.of(nz(r.c().getChainStatus()), nz(r.c().getTrustStatus()), nz(r.c().getRevocationStatus()))));
        m.put("insecure", r -> Boolean.TRUE.equals(r.c().getSecure()) ? "" : String.join("|", r.c().getSecurityFlags() == null ? List.of() : r.c().getSecurityFlags()));
        m.put("key", r -> r.c().getPublicKeyAlgorithm() == null ? "" : r.c().getPublicKeyAlgorithm() + (r.c().getPublicKeySize() == null ? "" : " " + r.c().getPublicKeySize()));
        m.put("signature", r -> r.c().getSignatureAlgorithm());
        m.put("san", r -> r.c().getSan() == null ? 0 : r.c().getSan().size());
        m.put("shared", CsvRow::shared);
        m.put("port", r -> r.c().getPort() == null ? 443 : r.c().getPort());
        m.put("tier", r -> r.c().getTier());
        m.put("via", r -> r.c().getVia());
        m.put("tls", r -> r.c().getTlsModeUsed());
        m.put("intermediate", r -> r.c().getIntermediateDaysRemaining());
        m.put("fingerprint", r -> r.c().getFingerprint());
        m.put("serial", r -> r.c().getSerialNumber());
        m.put("checked", r -> r.c().getCheckedAt());
        m.put("error", r -> r.c().getError());
        // TLS notu (2026-10-10) — sona eklendi: varsayılan sütun sırası (cols boş) değişmesin
        m.put("tls_grade", r -> r.c().getTlsGrade() == null ? "" : r.c().getTlsGrade());
        m.put("tls_grade_reasons", r -> r.c().getTlsGradeReasons() == null ? "" : String.join("|", r.c().getTlsGradeReasons()));
        m.put("pqc_level", r -> r.c().getPqcLevel() == null ? "" : r.c().getPqcLevel());
        m.put("pqc_reasons", r -> r.c().getPqcReasons() == null ? "" : String.join("|", r.c().getPqcReasons()));
        // Desteklenen TLS sürümleri (2026-12-24) — sona eklendi: on | off | unknown (elle yüklenen satırda boş)
        m.put("tls10", r -> com.sitemonitor.service.tlsgrade.TlsVersionsView.csvState(r.c(), "1.0"));
        m.put("tls11", r -> com.sitemonitor.service.tlsgrade.TlsVersionsView.csvState(r.c(), "1.1"));
        m.put("tls12", r -> com.sitemonitor.service.tlsgrade.TlsVersionsView.csvState(r.c(), "1.2"));
        m.put("tls13", r -> com.sitemonitor.service.tlsgrade.TlsVersionsView.csvState(r.c(), "1.3"));
        m.put("tls_negotiated", r -> r.c().getTlsNegotiated() == null ? "" : r.c().getTlsNegotiated());
        CSV_COLUMNS = Collections.unmodifiableMap(m);
    }

    private static String nz(String s) { return s == null ? "" : s; }

    /**
     * Uyarılar ({@code /api/warnings}): uyarı penceresindeki ya da hatalı AKTİF envanter satırları.
     *
     * <p>7/24 alanları (2026-09-28, Uyarılar göstergesi): aktif süzgeç için zaten yapılan TEK envanter okumasından
     * ({@link #applyNoc}) — satır başına sorgu yok, ikinci tarama yok. Sonuç {@code cert-warnings}'te önbellekli;
     * 7/24 aç/kapa (NocController → {@link #evictAllCaches}) ve envanter yazan her uç bu önbelleği boşaltır
     * (kapı {@code CertificateServiceCacheEvictionTest}).
     */
    @Cacheable(value = "cert-warnings", sync = true)
    public List<CertificateDto> getWarnings() {
        Map<String, CertificateInventory> active = new HashMap<>();
        for (CertificateInventory inv : inventoryRepo.findByActiveTrueOrderByDomainAsc()) {
            if (inv.getDomain() != null) active.putIfAbsent(inv.getDomain(), inv);
        }
        List<LatestCheck> rows = new ArrayList<>(latestRepo.findByWarningTrueOrStatus("error"));
        rows.addAll(tierWarningCandidates(active));
        return rows.stream()
                .filter(c -> active.containsKey(c.getDomain()))
                .sorted(Comparator.comparingInt(c -> c.getDaysRemaining() == null ? 0 : c.getDaysRemaining()))
                .map(c -> {
                    CertificateDto dto = toDto(c);
                    applyNoc(dto, active.get(c.getDomain()));
                    clearLastKnownIfManual(dto, active.get(c.getDomain()));   // diğer yüzeylerle aynı kural (S1 inceleme L10)
                    return dto;
                })
                .collect(Collectors.toList());
    }

    /** Elle yüklenen sertifikada "son bilinen bitiş" yoktur (ağ ucu değil) — {@link #applyManual} ile aynı kural. */
    static void clearLastKnownIfManual(CertificateDto dto, CertificateInventory inv) {
        if (inv == null || !inv.isManual()) return;
        dto.setLastKnownNotAfter(null);
        dto.setLastKnownDays(null);
        dto.setLastKnownSeenAt(null);
    }

    /**
     * Global {@code warning} bayrağı kalkık olmayan ama TIER uyarı eşiğinin içindeki satırlar (H paketi 2026-11-26,
     * sertifika B1): tier uyarı eşiği global eşikten büyükse (ör. T1 uyarı 60) 40 günlük sertifika kartta "Yüksek" iken
     * Uyarılar listesinde yoktu. Alarm (EscalationService EXPIRY) aynı kuralı kullanır. Hiçbir tier eşiği global eşiği
     * aşmıyorsa sorgu YOK (eşikler eşitken liste birebir aynı).
     */
    private List<LatestCheck> tierWarningCandidates(Map<String, CertificateInventory> active) {
        try {
            ThresholdResolution th = thresholdResolution();
            int global = warningDays > 0 ? warningDays : 30;
            int maxWarn = th.warningDays(null);
            for (AlertThreshold t : th.overrides().values()) {
                if (t != null && t.getWarningDays() != null) maxWarn = Math.max(maxWarn, t.getWarningDays());
            }
            if (maxWarn <= global) return List.of();
            List<LatestCheck> out = new ArrayList<>();
            for (LatestCheck c : latestRepo.findTierWarningCandidates(maxWarn)) {
                CertificateInventory inv = c.getDomain() == null ? null : active.get(c.getDomain());
                if (inv == null) continue;
                if (th.levelFor(inv.getTier(), c.getDaysRemaining()) != null) out.add(c);
            }
            return out;
        } catch (Exception e) {
            log.warn("Uyarılar listesinin tier adayları okunamadı — yalnız global eşik: {}", e.getMessage());
            return List.of();
        }
    }

    public List<CertificateDto> getWarningsForTeams(java.util.Collection<Long> teamIds) {
        if (teamIds == null) return self.getWarnings();
        if (teamIds.isEmpty()) return List.of();
        Set<String> domains = getTeamDomains(teamIds);
        return self.getWarnings().stream()
                .filter(c -> domains.contains(c.getDomain()))
                .collect(Collectors.toList());
    }

    /**
     * Adds the domain to certificate_inventory if not already present,
     * assigning it to the given team. Called when a user checks a domain via the UI.
     */
    @Transactional
    public void ensureInInventory(String domain, int port, Long teamId) {
        if (inventoryRepo.existsByDomain(domain)) return;
        String now = ISO.format(Instant.now());
        com.sitemonitor.model.CertificateInventory inv = new com.sitemonitor.model.CertificateInventory();
        inv.setDomain(domain);
        inv.setPort(port);
        inv.setTeamId(teamId);
        inv.setActive(true);
        inv.setCreatedAt(now);
        inv.setUpdatedAt(now);
        inventoryRepo.save(inv);
        log.info("Auto-added {} to inventory (port {}, teamId={})", domain, port, teamId);
    }

    public List<CertificateDto> getHistory(String domain, int limit) {
        List<CertificateDto> out = checkRepo.findTopByDomainOrderByCheckedAtDesc(domain, limit).stream()
                .map(this::toDtoFromCheck)
                .collect(Collectors.toList());
        // latest_checks EN ÇOK BİR kez okunur (geçmiş yanıtı başına tek PK okuması): elle sertifikanın kuantum seviyesi
        // (yüklenen sertifikada anahtar değişimi ölçülemez → yalnız zincir) ve son bilinen bitiş (S1 inceleme M1: sertifika
        // penceresi SSL sekmesini bu yanıtın İLK satırından çizer; en yeni satır hatalıysa — elle yüklenende yok).
        if (!out.isEmpty()) {
            LatestCheck lc = null;
            try {
                lc = latestRepo.findById(domain).orElse(null);
            } catch (RuntimeException e) {
                log.debug("Geçmiş yanıtı için latest_checks okunamadı ({}): {}", domain, e.getMessage());
            }
            boolean manual = lc != null && com.sitemonitor.service.CertificateHealthRules.VIA_UPLOAD.equals(lc.getVia());
            if (manual) {
                for (CertificateDto d : out) {
                    d.applyPqcDetail(d.getChromeP256CaLink(), d.getTls13Supported(), d.getPqKexGroup(), true);
                }
            } else if (lc != null) {
                CertificateDto first = out.get(0);
                if ("error".equals(first.getStatus())) first.applyLastKnown(lc);
                // Paket K-A (2026-12-25): derin kuantum ölçümü uç noktanın GÜNCEL hâlidir → yalnız ilk (en yeni) satır.
                if (lc.getPqGroups() != null || lc.getPqNodes() != null) {
                    first.applyPqDeep(lc.getPqGroups(), lc.getPqNodes(), lc.getPqDeepAt())
                            .applyPqcDetail(first.getChromeP256CaLink(), first.getTls13Supported(), first.getPqKexGroup(), false);
                }
            }
        }
        return out;
    }

    public Map<String, Object> getStatsForTeams(java.util.Collection<Long> teamIds) {
        if (teamIds == null) return self.getStats();
        List<CertificateDto> all = getAllLatestForTeams(teamIds);
        List<CertificateDto> warnings = getWarningsForTeams(teamIds);
        return computeStats(all, warnings);
    }

    private Set<String> getUgTeamDomains(Long ugTeamId) {
        return inventoryRepo.findByUgTeamIdAndActiveTrueOrderByDomainAsc(ugTeamId)
                .stream().map(CertificateInventory::getDomain)
                .collect(Collectors.toSet());
    }

    public Map<String, Object> getTeamBreakdownStats(Long teamId, String teamName) {
        List<CertificateDto> syAll  = getAllLatestForTeams(List.of(teamId));
        List<CertificateDto> syWarn = getWarningsForTeams(List.of(teamId));

        Set<String> ugDomains = getUgTeamDomains(teamId);
        List<CertificateDto> ugAll  = self.getAllLatest().stream()
                .filter(c -> ugDomains.contains(c.getDomain())).toList();
        List<CertificateDto> ugWarn = self.getWarnings().stream()
                .filter(c -> ugDomains.contains(c.getDomain())).toList();

        Map<String, Integer> tierMap = buildTierMap();
        List<CertificateDto> syT1All  = syAll.stream().filter(c -> Integer.valueOf(1).equals(tierMap.get(c.getDomain()))).toList();
        List<CertificateDto> syT1Warn = syWarn.stream().filter(c -> Integer.valueOf(1).equals(tierMap.get(c.getDomain()))).toList();
        List<CertificateDto> syT2All  = syAll.stream().filter(c -> Integer.valueOf(2).equals(tierMap.get(c.getDomain()))).toList();
        List<CertificateDto> syT2Warn = syWarn.stream().filter(c -> Integer.valueOf(2).equals(tierMap.get(c.getDomain()))).toList();

        ThresholdResolution th = thresholdResolution(); // eşik tek okuma → 4 alt-grup aynı çözümü kullanır
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("mode",        "personal");
        res.put("team_id",     teamId);
        res.put("team_name",   teamName != null ? teamName : "");
        res.put("sy_stats",    computeStats(syAll, syWarn, th, tierMap));
        res.put("ug_stats",    computeStats(ugAll, ugWarn, th, tierMap));
        res.put("sy_t1_stats", computeStats(syT1All, syT1Warn, th, tierMap));
        res.put("sy_t2_stats", computeStats(syT2All, syT2Warn, th, tierMap));
        return res;
    }

    /**
     * İstatistik sekmesinin takım listesi — YALIN biçim (2026-11-13, performans): arayüz kırılımdan yalnız takımın SY ve UG
     * alan adı kümelerini okuyor (matris, tablo takım süzgeci, aramada takım adı). Tek dar envanter sorgusu + aktif takımlar;
     * son kontrol / eşik / dört istatistik nesnesi KURULMAZ. Kapsam {@code /stats/teams} ile aynı: null = tüm aktif takımlar,
     * boş = hiçbiri, aksi hâlde verilen takımlar. Alan listeleri sıralı; aktif envanter satırları.
     * Biçim: {@code {mode: "domains", teams: [{team_id, team_name, sy_domains, ug_domains}]}}.
     */
    public Map<String, Object> getTeamDomainLists(java.util.Collection<Long> onlyTeamIds) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (onlyTeamIds != null && onlyTeamIds.isEmpty()) return Map.of("mode", "domains", "teams", result);
        Map<Long, java.util.TreeSet<String>> syMap = new HashMap<>();
        Map<Long, java.util.TreeSet<String>> ugMap = new HashMap<>();
        for (Object[] r : inventoryRepo.findActiveDomainTeams()) {
            if (r == null || r.length < 2 || r[0] == null) continue;
            String d = String.valueOf(r[0]);
            if (r[1] instanceof Number n) syMap.computeIfAbsent(n.longValue(), k -> new java.util.TreeSet<>()).add(d);
            if (r.length > 2 && r[2] instanceof Number n2) ugMap.computeIfAbsent(n2.longValue(), k -> new java.util.TreeSet<>()).add(d);
        }
        for (Team team : teamRepo.findByActiveTrueOrderByNameAsc()) {
            Long tid = team.getId();
            if (onlyTeamIds != null && !onlyTeamIds.contains(tid)) continue;
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("team_id", tid);
            entry.put("team_name", team.getName());
            entry.put("sy_domains", new ArrayList<>(syMap.getOrDefault(tid, new java.util.TreeSet<>())));
            entry.put("ug_domains", new ArrayList<>(ugMap.getOrDefault(tid, new java.util.TreeSet<>())));
            result.add(entry);
        }
        return Map.of("mode", "domains", "teams", result);
    }

    public Map<String, Object> getAllTeamsBreakdownStats() { return teamsBreakdown(null); }

    /** Per-team breakdown limited to the given teams (Faz 3b scoped müdür/PO). null = all. */
    public Map<String, Object> getTeamsBreakdownStats(java.util.Collection<Long> onlyTeamIds) {
        return teamsBreakdown(onlyTeamIds);
    }

    private Map<String, Object> teamsBreakdown(java.util.Collection<Long> onlyTeamIds) {
        List<CertificateInventory> allInv     = inventoryRepo.findByActiveTrueOrderByDomainAsc();
        List<CertificateDto>       allLatest  = self.getAllLatest();
        List<CertificateDto>       allWarnings = self.getWarnings();

        Map<Long, Set<String>> syMap = new HashMap<>();
        Map<Long, Set<String>> ugMap = new HashMap<>();
        for (CertificateInventory inv : allInv) {
            if (inv.getTeamId()   != null) syMap.computeIfAbsent(inv.getTeamId(),   k -> new HashSet<>()).add(inv.getDomain());
            if (inv.getUgTeamId() != null) ugMap.computeIfAbsent(inv.getUgTeamId(), k -> new HashSet<>()).add(inv.getDomain());
        }

        // Domain → DTO indeksleri (her domain için tek satır: latest_checks per-domain'dir).
        // Böylece per-team filtrelemede TÜM sertifikaları taramak yerine takımın kendi
        // (küçük) domain kümesinden O(1) lookup yapılır → O(takım × sertifika) yerine ~O(sertifika).
        Map<String, CertificateDto> latestByDomain = new HashMap<>(allLatest.size() * 2);
        for (CertificateDto c : allLatest) latestByDomain.putIfAbsent(c.getDomain(), c);
        Map<String, CertificateDto> warnByDomain = new HashMap<>(allWarnings.size() * 2);
        for (CertificateDto c : allWarnings) warnByDomain.putIfAbsent(c.getDomain(), c);

        Map<String, Integer> tierMap = buildTierMap();
        ThresholdResolution th = thresholdResolution(); // eşik tek okuma → döngüde her team için DB okunmaz
        List<Map<String, Object>> result = new ArrayList<>();
        // findAll() yerine sadece aktif team'leri çek — DB tarafında WHERE active=true
        for (Team team : teamRepo.findByActiveTrueOrderByNameAsc()) {
            Long tid = team.getId();
            if (onlyTeamIds != null && !onlyTeamIds.contains(tid)) continue;  // Faz 3b scope
            Set<String> sy = syMap.getOrDefault(tid, Set.of());
            Set<String> ug = ugMap.getOrDefault(tid, Set.of());

            // Takımın kendi domain'leri üzerinden lookup (domain'e göre sıralı → çıktı sırası
            // eski "allLatest.filter" sürümüyle birebir aynı; allLatest zaten domain-sıralı).
            List<CertificateDto> syAll  = lookupByDomains(sy, latestByDomain);
            List<CertificateDto> syWarn = lookupByDomains(sy, warnByDomain);
            List<CertificateDto> ugAll  = lookupByDomains(ug, latestByDomain);
            List<CertificateDto> ugWarn = lookupByDomains(ug, warnByDomain);

            List<CertificateDto> syT1All  = filterTier(syAll,  tierMap, 1);
            List<CertificateDto> syT1Warn = filterTier(syWarn, tierMap, 1);
            List<CertificateDto> syT2All  = filterTier(syAll,  tierMap, 2);
            List<CertificateDto> syT2Warn = filterTier(syWarn, tierMap, 2);

            Map<String, Object> entry = new HashMap<>();
            entry.put("team_id",   tid);
            entry.put("team_name", team.getName());
            entry.put("sy_stats",  computeStats(syAll, syWarn, th, tierMap));
            entry.put("ug_stats",  computeStats(ugAll, ugWarn, th, tierMap));
            entry.put("sy_t1_stats", computeStats(syT1All, syT1Warn, th, tierMap));
            entry.put("sy_t2_stats", computeStats(syT2All, syT2Warn, th, tierMap));
            result.add(entry);
        }
        return Map.of("mode", "all_teams", "teams", result);
    }

    /** Verilen domain kümesine ait DTO'ları indeksten toplar; domain'e göre sıralı döner
     *  (kaynak allLatest/allWarnings domain-sıralı olduğu için eski filter sırasıyla aynı). */
    private static List<CertificateDto> lookupByDomains(Set<String> domains, Map<String, CertificateDto> byDomain) {
        List<CertificateDto> out = new ArrayList<>(domains.size());
        for (String d : domains) {
            CertificateDto c = byDomain.get(d);
            if (c != null) out.add(c);
        }
        out.sort(Comparator.comparing(CertificateDto::getDomain, Comparator.nullsLast(String::compareTo)));
        return out;
    }

    private static List<CertificateDto> filterTier(List<CertificateDto> certs, Map<String, Integer> tierMap, int tier) {
        List<CertificateDto> out = new ArrayList<>();
        for (CertificateDto c : certs) {
            if (Integer.valueOf(tier).equals(tierMap.get(c.getDomain()))) out.add(c);
        }
        return out;
    }

    @Cacheable(value = "cert-stats", sync = true)
    public Map<String, Object> getStats() {
        return computeStats(self.getAllLatest(), self.getWarnings());
    }

    /** Tier bazlı eşik çözümü — TEK okuma; computeStats'e geçirilir (2026-09-20). */
    private ThresholdResolution thresholdResolution() {
        return ThresholdResolution.load(alertThresholdRepo, null);
    }

    private Map<String, Object> computeStats(List<CertificateDto> all, List<CertificateDto> warnings) {
        return computeStats(all, warnings, thresholdResolution(), buildTierMap());
    }

    /** Alan başına eşik: tier haritası + çözüm (varsayılan/tier satırı). */
    private Map<String, Object> computeStats(List<CertificateDto> all, List<CertificateDto> warnings,
                                             ThresholdResolution th, Map<String, Integer> tierMap) {
        return computeStats(all, warnings, d -> th.days(tierMap.get(d)));
    }

    /** Sabit eşikli çözüm (eski imza — tier'sız kullanım ve testler). */
    private Map<String, Object> computeStats(List<CertificateDto> all, List<CertificateDto> warnings,
                                             int critDays, int highDays) {
        int[] fixed = {critDays, highDays, 30};
        return computeStats(all, warnings, d -> fixed);
    }

    /**
     * İstatistikleri TEK GEÇİŞ ile hesaplar — eski 12+ ayrı stream yerine 2 döngü
     * (warnings'te bir, all'da bir). Çıktı eski sürümle birebir aynıdır; eşik günleri
     * dışarıdan verilir ki toplu (per-team) çağrılarda her seferinde DB okunmasın.
     */
    private Map<String, Object> computeStats(List<CertificateDto> all, List<CertificateDto> warnings,
                                             java.util.function.Function<String, int[]> daysFor) {
        long errors = 0, criticalCount = 0, highCount = 0, expiring30 = 0, expiring7 = 0, expired = 0;
        long expiredActive = 0;   // hatasız + d<0: warningOnly türetiminde düşülür (O1a yan etkisi)
        List<String> warningDomains  = new ArrayList<>();
        List<String> highDomains     = new ArrayList<>();
        List<String> criticalDomains = new ArrayList<>();
        List<String> expiredDomains  = new ArrayList<>();
        List<String> errorDomains    = new ArrayList<>();
        Set<String> warnDomainSet    = new HashSet<>();

        // UIM-18 / K12 (2026-10-22): kovalar satırın GÖSTERDİĞİ seviyeyi (alert_level — tier eşikleri) izler. Aday
        // kümesi eskiden yalnız saklı `warning` bayrağıydı (global site.monitor.warning-days, 30): tier uyarı / yüksek
        // eşiği 30 günün üstündeyse (ör. T1 uyarı 60, yüksek 45) 40 günlük sertifika kartta turuncu "Yüksek" görünürken
        // sayaçlarda "Geçerli" sayılıyordu. Uyarı listesinde olmayan ama seviyesi uyarı / yüksek / kritik / dolmuş olan
        // satırlar da aday; kovaya aynı tier eşikleriyle (daysFor) yerleşir — eşikler eşitken çıktı birebir aynı.
        List<CertificateDto> candidates = new ArrayList<>(warnings);
        Set<String> inWarnings = new HashSet<>();
        for (CertificateDto c : warnings) inWarnings.add(c.getDomain());
        for (CertificateDto c : all) {
            if (c.getDomain() == null || inWarnings.contains(c.getDomain())) continue;
            String lvl = c.getAlertLevel();
            if ("warning".equals(lvl) || "high".equals(lvl) || "critical".equals(lvl) || "expired".equals(lvl)) {
                candidates.add(c);
            }
        }

        for (CertificateDto c : candidates) {
            warnDomainSet.add(c.getDomain());
            boolean isError = "error".equals(c.getStatus());
            Integer d = c.getDaysRemaining();
            int[] td = daysFor.apply(c.getDomain());
            int critDays = td[0], highDays = td[1];
            if (isError) { errors++; errorDomains.add(c.getDomain()); }
            if (!isError && d != null) {
                // O1a: alt sınır ŞART — dolmuş (d<0) sertifika hem critical_count'a hem expired'a
                // sayılıyordu (çift sayım) ve drill-down listesi (criticalDomains, d>=0 süzer)
                // sayaçla çelişiyordu: "kritik: 1" görünür, liste boş gelirdi. Dolmuşların yeri
                // yalnız expired.
                if (d >= 0 && d <= critDays) criticalCount++;
                else if (d >= 0 && d <= highDays) highCount++;
                else if (d < 0) expiredActive++;
                if (d > highDays) warningDomains.add(c.getDomain());
                if (d > critDays && d <= highDays) highDomains.add(c.getDomain());
                if (d >= 0 && d <= critDays) criticalDomains.add(c.getDomain());
            }
            if (d != null) {
                // O1b: sınır kuralı iki pencerede AYNI olmalı — d==0 (bugün dolan; tamsayı
                // kırpmasıyla çok yaygın) "7 gün içinde"ye girip "30 gün içinde"ye girmiyordu →
                // 30-gün sayısı 7-gün sayısından küçük görünebiliyordu (mantıksal imkânsız).
                if (d >= 0 && d <= 30) expiring30++;
                if (d >= 0 && d <= 7)  expiring7++;
                if (d < 0) { expired++; expiredDomains.add(c.getDomain()); }
            }
        }
        // Sayaç, DRILL-DOWN LİSTESİNDEN türetilir — çıkarmayla değil. Çıkarma yolu
        // daysRemaining == null olan hatasız satırları "warning" kovasına düşürüyordu: o satırlar
        // warnings.size() içinde ama criticalCount/highCount/expiredActive'in HİÇBİRİNİ
        // artırmıyor (hepsi `d != null` bloğunun içinde) ve warningDomains'e de eklenmiyorlar.
        // Sonuç: panoda "uyarı: 3" yazıyor, tıklanınca 2 alan adı listeleniyordu. Tek kaynak =
        // listenin kendisi; tarihi bilinmeyenler ayrı kovaya alınır (sessizce kaybolmasınlar).
        long warningOnly = warningDomains.size();

        long valid = 0, revoked = 0, mismatch = 0, chainBroken = 0;
        List<String> validDomains = new ArrayList<>();
        for (CertificateDto c : all) {
            if (!warnDomainSet.contains(c.getDomain())) { valid++; validDomains.add(c.getDomain()); }
            if ("REVOKED".equals(c.getRevocationStatus()))    revoked++;
            if ("INCOMPLETE".equals(c.getDeploymentStatus())) mismatch++;
            if ("BROKEN".equals(c.getChainStatus()))          chainBroken++;
        }

        Map<String, Object> result = new HashMap<>();
        result.put("total_certificates",  all.size());
        result.put("valid_count",          valid);
        result.put("critical_count",       criticalCount);
        result.put("high_count",           highCount);
        result.put("warning_count",        warningOnly);
        result.put("error_count",          errors);
        result.put("expiring_in_7_days",   expiring7);
        result.put("expiring_in_30_days",  expiring30);
        result.put("expired",              expired);
        result.put("revoked",              revoked);
        result.put("deployment_mismatch",  mismatch);
        result.put("chain_broken",         chainBroken);
        result.put("valid_domains",        validDomains);
        result.put("warning_domains",      warningDomains);
        result.put("high_domains",         highDomains);
        result.put("critical_domains",     criticalDomains);
        result.put("expired_domains",      expiredDomains);
        result.put("error_domains",        errorDomains);
        return result;
    }

    // (getActivityLog kaldırıldı — birleşik activity_log / ActivityController onun yerini aldı; ölü koddu.)

    public List<Map<String, Object>> getRenewalAdviceForTeams(java.util.Collection<Long> teamIds) {
        if (teamIds == null) return self.getRenewalAdvice();
        return computeRenewalAdvice(getAllLatestForTeams(teamIds));
    }

    @Cacheable(value = "renewal-advice", sync = true)
    public List<Map<String, Object>> getRenewalAdvice() {
        return computeRenewalAdvice(self.getAllLatest());
    }

    /**
     * Yenileme önerileri. Süre kovaları (2026-12-03, S1 madde 10): kaydın tier'ının KENDİ eşik satırı varsa alarmla AYNI
     * kaynaktan — kritik = kalan gün ≤ tier KRİTİK eşiği, uyarı = ≤ tier UYARI eşiği, bilgi = ≤ max(60, uyarı eşiği + tier
     * hazırlık süresi); tier satırı yoksa eski sabit 7 / 30 / 60 (bugünkü davranış, varsayılan eşik satırı değişmiş olsa da).
     * Eskiden her kayıt sabitti: tier-1 eşiği 14 gün kritik olan sertifika alarmda KRİTİK, öneride "uyarı" olabiliyordu.
     * Satıra eklenen alanlar:
     * {@code alert_level} (tier seviyesi), {@code lead_days}, {@code renew_by} (bitiş − hazırlık, İstanbul günü — Vade
     * Takviminin "en geç" günüyle aynı kural) ve {@code window_days} (bilgi kovasının genişliği). Ulaşılamayan uçta son
     * bilinen bitiş (S1 madde 1) satıra ve iletiye eklenir.
     */
    /** Tier eşiği tanımlı olmayan kayıtta öneri kovalarının eski sabitleri (kritik / uyarı / bilgi penceresi, gün). */
    static final int LEGACY_ADVICE_CRITICAL = 7, LEGACY_ADVICE_WARNING = 30, LEGACY_ADVICE_WINDOW = 60;

    private List<Map<String, Object>> computeRenewalAdvice(List<CertificateDto> all) {
        List<Map<String, Object>> advice = new ArrayList<>();
        Map<String, String[]> plans = renewalPlans();
        ThresholdResolution th = thresholdResolution();
        Map<String, Integer> lead = RenewalForecastService.leadDaysFrom(appSettings);

        for (CertificateDto cert : all) {
            Integer days = cert.getDaysRemaining();
            String domain = cert.getDomain();
            // Kovalar yalnız kaydın tier'ının KENDİ eşik satırı varsa ona göre; yoksa eski sabit 7 / 30 / 60 (bugünkü davranış).
            boolean tierRule = th.hasOverride(cert.getTier());
            int[] td = tierRule ? th.days(cert.getTier()) : null;
            int crit = tierRule ? td[0] : LEGACY_ADVICE_CRITICAL;
            int warn = tierRule ? td[2] : LEGACY_ADVICE_WARNING;
            int leadDays = RenewalForecastService.leadForTier(cert.getTier(), lead);
            int window = tierRule ? Math.max(LEGACY_ADVICE_WINDOW, warn + leadDays) : LEGACY_ADVICE_WINDOW;
            Map<String, Object> row = null;

            if ("REVOKED".equals(cert.getRevocationStatus())) {
                row = buildAdvice(domain, "REVOKED", "critical",
                        "Sertifika İPTAL EDİLDİ! Trafiği derhal kesin.",
                        "Sertifikayı yenileyin ve CDN/load-balancer yapılandırmasını güncelleyin.",
                        days, cert);
            } else if ("INCOMPLETE".equals(cert.getDeploymentStatus())) {
                row = buildAdvice(domain, "DEPLOYMENT_INCOMPLETE", "critical",
                        "DEPLOYMENT EKSİK: Yenileme yapıldı ancak uç nokta eski sertifikayı sunuyor.",
                        "Yeni sertifikayı uç noktalara deploy edin ve konfigürasyonu yeniden yükleyin.",
                        days, cert);
            } else if ("BROKEN".equals(cert.getChainStatus())) {
                row = buildAdvice(domain, "CHAIN_BROKEN", "critical",
                        "ZİNCİR SORUNLU: Ara/kök CA sertifikası süresi dolmuş veya geçersiz.",
                        "Ara sertifika zincirini güncelleyin. Sunucu yapılandırmasını kontrol edin.",
                        days, cert);
            } else if ("error".equals(cert.getStatus())) {
                String msg = "Sertifikaya ulaşılamıyor.";
                if (cert.getLastKnownDays() != null) {
                    int lk = cert.getLastKnownDays();
                    msg += lk < 0 ? " Son görülen sertifikanın süresi " + (-lk) + " gün önce dolmuştu."
                            : lk == 0 ? " Son görülen sertifika bugün bitiyor."
                            : " Son görülen sertifika " + lk + " gün sonra bitiyor.";
                }
                row = buildAdvice(domain, "UNREACHABLE", "critical", msg,
                        "Bağlantıyı ve domain yapılandırmasını kontrol edin.",
                        null, cert);
                if (cert.getLastKnownDays() != null) {
                    row.put("last_known_days", cert.getLastKnownDays());
                    row.put("last_known_not_after", cert.getLastKnownNotAfter());
                    row.put("last_known_seen_at", cert.getLastKnownSeenAt());
                }
            } else if (days != null && days < 0) {
                row = buildAdvice(domain, "EXPIRED", "critical",
                        "Sertifika süresi dolmuş! " + Math.abs(days) + " gün önce bitti.",
                        "Sertifikayı derhal yenileyin.",
                        days, cert);
            } else if (days != null && days <= crit) {
                row = buildAdvice(domain, "EXPIRING_CRITICAL", "critical",
                        "Sertifika " + days + " gün içinde bitiyor! Acil yenileme gerekli.",
                        "Sertifikayı bugün yenileyin.",
                        days, cert);
            } else if (days != null && days <= warn) {
                row = buildAdvice(domain, "EXPIRING_WARNING", "warning",
                        "Sertifika " + days + " gün içinde bitiyor.",
                        "Sertifika yenileme sürecini başlatın.",
                        days, cert);
            } else if (days != null && days <= window) {
                row = buildAdvice(domain, "EXPIRING_INFO", "info",
                        "Sertifika " + days + " gün içinde bitiyor.",
                        "Sertifika yenileme takviminizi güncelleyin.",
                        days, cert);
            }
            if (row == null) continue;
            // Zamanlama alanları (S1 madde 10) — yalnız bitişi bilinen satırda; ulaşılamayan uçta yazılmaz.
            if (days != null) {
                String level = th.levelFor(cert.getTier(), days);
                if (level != null) row.put("alert_level", level);
                row.put("lead_days", leadDays);
                String renewBy = RenewalForecastService.renewBy(cert.getNotAfter(), leadDays);
                if (renewBy != null) row.put("renew_by", renewBy);
            }
            row.put("window_days", window);
            advice.add(row);
        }

        // Kayıtlı plan (2026-10-09, hata düzeltmesi): satırlar planı taşımıyordu → başka oturumda / sayfa yenilenince
        // plan rozeti kayboluyor, "Planla" penceresi kayıtlı tarihi değil BOŞ formu açıyordu. Yalnız planlı satıra eklenir.
        for (Map<String, Object> a : advice) {
            String[] p = plans.get((String) a.get("domain"));
            if (p == null) continue;
            a.put("renewal_planned_at", p[0]);
            if (p[1] != null) a.put("renewal_planned_note", p[1]);
        }
        Map<String, Integer> order = Map.of("critical", 0, "warning", 1, "info", 2);
        advice.sort(Comparator.comparingInt(a -> order.getOrDefault((String) a.get("priority"), 9)));
        return advice;
    }

    /** domain → {planlanan gün, not}; okunamazsa boş (öneriler plansız da doğru). */
    private Map<String, String[]> renewalPlans() {
        Map<String, String[]> out = renewalPlansOrNull();
        return out == null ? new HashMap<>() : out;
    }

    /**
     * domain → {planlanan gün (yyyy-MM-dd), not}; yalnız planı olan kayıtlar (tek küçük sorgu). Okunamazsa {@code null}
     * (bilinmiyor — çağıran "plan yok" demez; kuantum geçişi paket F2 eylem listesi bunu ayırır).
     */
    public Map<String, String[]> renewalPlansOrNull() {
        Map<String, String[]> out = new HashMap<>();
        try {
            List<Object[]> rows = inventoryRepo.findRenewalPlans();
            if (rows == null) return out;
            for (Object[] r : rows) {
                if (r == null || r.length < 3 || r[0] == null || r[1] == null) continue;
                out.putIfAbsent(String.valueOf(r[0]), new String[]{String.valueOf(r[1]), r[2] == null ? null : String.valueOf(r[2])});
            }
        } catch (RuntimeException e) {
            log.debug("Yenileme planları okunamadı: {}", e.toString());
            return null;
        }
        return out;
    }

    private Map<String, Object> buildAdvice(String domain, String code, String priority,
                                             String message, String action,
                                             Integer days, CertificateDto cert) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("domain", domain);
        m.put("code", code);
        m.put("priority", priority);
        m.put("message", message);
        m.put("action", action);
        m.put("days_remaining", days);
        m.put("not_after", cert.getNotAfter());
        // Zenginleştirme (2026-09-18, Yenileme Önerileri yeniden tasarımı): süzme/gruplama/karar için bağlam.
        m.put("team_id", cert.getTeamId());
        m.put("team_name", cert.getTeamName());
        m.put("tier", cert.getTier());
        m.put("group_name", cert.getGroupName());
        m.put("tags", cert.getTags());
        m.put("port", cert.getPort());
        m.put("issuer_cn", cert.getIssuerCn());
        m.put("fingerprint", cert.getFingerprint());   // aynı sertifikayı paylaşan alanlar tek yenileme işidir
        return m;
    }

    private CertificateDto toDto(LatestCheck c) {
        return CertificateDto.from(c,
                checkerService.deserializeSan(c.getSan()),
                checkerService.deserializeSan(c.getKeyUsage()),
                checkerService.deserializeSan(c.getExtKeyUsage()));
    }

    private CertificateDto toDtoFromCheck(CertificateCheck c) {
        LatestCheck l = new LatestCheck();
        l.setDomain(c.getDomain());
        l.setSubject(c.getSubject());
        l.setIssuer(c.getIssuer());
        l.setIssuerCn(c.getIssuerCn());
        l.setNotBefore(c.getNotBefore());
        l.setNotAfter(c.getNotAfter());
        l.setDaysRemaining(c.getDaysRemaining());
        l.setWarning(c.getWarning());
        l.setStatus(c.getStatus());
        l.setError(c.getError());
        l.setSan(c.getSan());
        l.setFingerprint(c.getFingerprint());
        l.setChainStatus(c.getChainStatus());
        l.setRevocationStatus(c.getRevocationStatus());
        // Güven durumu kopyalanmıyordu (2026-09-28): /history → sertifika penceresi Detaylar'da güven hiç görünmüyor,
        // security_flags güven boşken hesaplandığı için UNTRUSTED_CA bayrağı da çıkamıyordu.
        l.setTrustStatus(c.getTrustStatus());
        l.setDeploymentStatus(c.getDeploymentStatus());
        l.setIntermediateExpiry(c.getIntermediateExpiry());
        l.setIntermediateDaysRemaining(c.getIntermediateDaysRemaining());
        l.setSerialNumber(c.getSerialNumber());
        l.setSignatureAlgorithm(c.getSignatureAlgorithm());
        l.setPublicKeyAlgorithm(c.getPublicKeyAlgorithm());
        l.setPublicKeySize(c.getPublicKeySize());
        l.setSubjectDn(c.getSubjectDn());
        l.setIssuerDn(c.getIssuerDn());
        l.setKeyUsage(c.getKeyUsage());
        l.setExtKeyUsage(c.getExtKeyUsage());
        l.setIsCa(c.getIsCa());
        l.setOcspUrl(c.getOcspUrl());
        l.setCrlUrl(c.getCrlUrl());
        l.setCheckedAt(c.getCheckedAt());
        // Kuantum geçişi paket F4: büyük ClientHello uyumu + STARTTLS lehçesi (from() yalnız bilinen değeri yazar)
        l.setPqHelloCompat(c.getPqHelloCompat());
        l.setPqStarttls(c.getPqStarttls());
        // TLS sürümü + şifre takımı (2026-09-28): sertifika penceresi Detaylar'ı bu yoldan okur. from() DOLDURMAZ —
        // Pano/Tüm Sertifikalar listeleri şişmesin (alanlar NON_NULL, orada hiç yazılmaz).
        return CertificateDto.from(l,
                checkerService.deserializeSan(c.getSan()),
                checkerService.deserializeSan(c.getKeyUsage()),
                checkerService.deserializeSan(c.getExtKeyUsage()))
                .applyTls(c.getTlsVersion(), c.getCipherSuite())
                .applyPqKeyExchange(c.getPqKeyExchange())
                .applyChromeP256(c.getChromeP256Ca(), c.getChromeP256CaSubjects())
                .applyPqcDetail(c.getChromeP256CaLink(), c.getTls13Supported(), c.getPqKexGroup(), false)
                .applyRevocation(c.getRevocationReason(), c.getRevocationDetail());
    }

    private String issuerStr(CertificateDto c) {
        String s = c.getIssuerCn() != null ? c.getIssuerCn() : (c.getIssuer() != null ? c.getIssuer() : "");
        return s.toLowerCase();
    }

    @SuppressWarnings("unchecked")
    private String serializeChain(Object chain) {
        try {
            if (chain == null) return "[]";
            return objectMapper.writeValueAsString(chain);
        } catch (Exception e) {
            return "[]";
        }
    }

    private Integer toInt(Object v) {
        if (v == null) return null;
        if (v instanceof Integer i) return i;
        if (v instanceof Number n) return n.intValue();
        try { return Integer.parseInt(v.toString()); } catch (Exception e) { return null; }
    }

    private Boolean toBool(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        return Boolean.parseBoolean(v.toString());
    }

    /** Boş olmayan metin ya da null — iptal nedeni / denemeleri (kod 40 karakteri geçmez; JSON TEXT kolonunda). */
    static String textOrNull(Object v) {
        if (!(v instanceof String s) || s.isBlank()) return null;
        return s.length() > 4000 ? null : s.trim();
    }

    /** Hata aşaması — kolon VARCHAR(32); boş/uzun değer yazılmaz (kayıt asla bu yüzden düşmesin). */
    static String errorStageOf(Object v) {
        if (!(v instanceof String s) || s.isBlank()) return null;
        String t = s.trim();
        return t.length() <= 32 ? t : null;
    }

    /** Çözümlenen IP'ler → virgüllü metin (en fazla 16 adres, yalnız IP/host karakterleri); boşsa null. */
    static String resolvedIpsOf(Object v) {
        if (!(v instanceof java.util.Collection<?> c) || c.isEmpty()) return null;
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Object o : c) {
            if (o == null) continue;
            String ip = o.toString().trim();
            if (ip.isEmpty() || !ip.matches("[0-9A-Za-z.:%\\-\\[\\]]{1,64}")) continue;
            out.add(ip);
            if (out.size() >= 16) break;
        }
        return out.isEmpty() ? null : String.join(",", out);
    }

    /** Liste değeri → satır başına bir öğe (boş / liste değil → null). Chrome P-256 CA adları için. */
    static String joinLines(Object v) {
        if (!(v instanceof java.util.Collection<?> c) || c.isEmpty()) return null;
        java.util.StringJoiner j = new java.util.StringJoiner("\n");
        for (Object o : c) if (o != null && !String.valueOf(o).isBlank()) j.add(String.valueOf(o).trim());
        return j.length() == 0 ? null : j.toString();
    }

}
