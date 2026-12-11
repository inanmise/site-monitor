package com.sitemonitor.service;

import com.sitemonitor.model.AlertThreshold;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.service.CertificateHealthRules.Status;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sertifika sağlık kontrol listesinin TEK değerlendirme çekirdeği.
 *
 * <p><b>Metin kurmaz, HÜKÜM verir.</b> Her satır bir i18n ANAHTARI döndürür; cümleyi arayüz kurar.
 * Böylece aynı çekirdek ileride haftalık rapora ve e-postaya da servis verebilir — orada Türkçe
 * cümle, burada karar. Backend'de cümle kurmak, aynı hükmü iki dilde iki kez yazmak demekti.
 *
 * <p><b>Frontend'de İKİNCİ bir sağlık mantığı yazılmaz.</b> Arayüz yalnız sunar: rozet rengi
 * {@code status}'tan, metin {@code *Key}'lerden gelir. Aksi halde iki taraf zamanla ayrışır ve
 * kullanıcı hangisine inanacağını bilemez.
 *
 * <p><b>UNKNOWN ayrı bir durumdur.</b> Kurumsal proxy arkasında OCSP/CRL erişilemez, eski
 * kayıtlarda cipher/protokol boştur, sayfa çekilemeyebilir. Bunları kırmızıya boyamak yanlış alarm
 * üretir; kullanıcı bir süre sonra kırmızıları görmezden gelmeye başlar.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CertificateHealthService {

    /** Satır grubu — liste uzun, başlıklarla okunur hâle gelir. */
    public static final String GROUP_CERTIFICATE = "certificate";
    public static final String GROUP_TRANSPORT = "transport";
    public static final String GROUP_APPLICATION = "application";

    /**
     * Kanonik satır anahtarları — SIRA da sözleşmenin parçası (ekran bu sırayı çizer).
     * Uç yanıtı bu listeyle karşılaştırılır: bilinmeyen bir anahtar üretilirse build kırılır.
     *
     * <p>Her anahtar HER değerlendirmede üretilir — satırın "uygulanamaz" hâli yoktur.
     */
    public static final List<String> ROW_KEYS = List.of(
            "expiry", "revocation", "chain", "chromeP256", "trust", "signature", "keySize", "intermediate",
            "sanMatch", "pinnedFingerprint", "protocol", "cipher", "pfs", "hsts", "mixedContent");


    /** Sertifika değişimi bu kadar gün "yeni" sayılır; sonra satır kendiliğinden yeşile döner. */
    private static final int CHANGE_NOTICE_DAYS = 7;

    private final com.sitemonitor.repository.AlertThresholdRepository thresholdRepo;

    /**
     * Tek satırlık hüküm.
     *
     * @param key         kanonik satır anahtarı (i18n: {@code hlth.<key>.title/desc})
     * @param group       başlık grubu
     * @param status      OK / WARN / FAIL / UNKNOWN / NA
     * @param valueKey    değer rozeti metni ({@code hlth.val.<valueKey>})
     * @param valueArgs   rozet içine giren değerler (ör. kalan gün, TLS sürümü)
     * @param actionKey   aksiyon metni ({@code hlth.act.<actionKey>}); {@code none} = işlem gerekmez
     * @param actionArgs  aksiyon metnine giren değerler
     * @param evidence    satır açılınca gösterilen kanıt (OCSP URL, cipher adı, SAN listesi…)
     */
    public record HealthRow(String key, String group, Status status,
                            String valueKey, List<Object> valueArgs,
                            String actionKey, List<Object> actionArgs,
                            Map<String, Object> evidence) { }

    /** Değerlendirme sonucu — satırlar + özet sayaç (K7). */
    public record HealthResult(List<HealthRow> rows, int okCount, int evaluatedCount) {
        /** UNKNOWN ve NA sayıma girmez: "8/9 temiz" derken doğrulanamayanı başarısız gibi göstermeyiz. */
        public boolean allClear() { return evaluatedCount > 0 && okCount == evaluatedCount; }
    }

    public HealthResult evaluate(LatestCheck lc, CertificateInventory inv, boolean hasPageMonitor) {
        int[] d = thresholdDays(inv != null ? inv.getTier() : null);
        return evaluate(lc, inv, hasPageMonitor, d[0], d[1]);
    }

    /** Aktif VARSAYILAN alarm eşiği {uyarı, kritik} gün — tier'sız kullanım. */
    public int[] thresholdDays() {
        AlertThreshold th = safeThreshold();
        return new int[]{th.getWarningDays() != null ? th.getWarningDays() : 30,
                         th.getCriticalDays() != null ? th.getCriticalDays() : 7};
    }

    /** Tier'a göre {uyarı, kritik} gün (2026-09-20) — tier satırı yoksa varsayılan. */
    public int[] thresholdDays(Integer tier) {
        return thresholdDays(thresholdResolution(), tier);
    }

    /** Toplu değerlendirme için: çözüm BİR kez yüklenir, alan başına bu metot çağrılır (ek sorgu yok). */
    public static int[] thresholdDays(ThresholdResolution res, Integer tier) {
        return new int[]{res.warningDays(tier), res.criticalDays(tier)};
    }

    public ThresholdResolution thresholdResolution() {
        return ThresholdResolution.load(thresholdRepo, safeThreshold());
    }

    /** Eşikleri çağıranın verdiği değerlendirme — alan başına ek sorgu yok (2026-09-19). */
    public HealthResult evaluate(LatestCheck lc, CertificateInventory inv, boolean hasPageMonitor, int warn, int crit) {
        List<HealthRow> rows = new ArrayList<>();
        if (lc == null) {
            // Hiç kontrol edilmemiş domain: tek satırlık dürüst cevap, uydurma OK üretme.
            rows.add(new HealthRow("expiry", GROUP_CERTIFICATE, Status.UNKNOWN,
                    "unknown", List.of(), "runCheck", List.of(), Map.of()));
            return summarise(rows);
        }

        // Elle yüklenen sertifika (2026-10-06): ağa bağlanılmadığı için ağa özgü satırlar (ad kapsaması, protokol,
        // şifre, PFS, HSTS, karışık içerik) NA + gerekçe MANUAL; sertifikaya dayalı satırlar aynen değerlendirilir.
        boolean manual = inv != null && inv.isManual();
        rows.add(expiryRow(lc, warn, crit));
        rows.add(revocationRow(lc));
        rows.add(chainRow(lc));
        rows.add(manual ? manualNa("chromeP256", GROUP_CERTIFICATE) : chromeP256Row(lc));
        rows.add(trustRow(lc));
        rows.add(signatureRow(lc));
        rows.add(keySizeRow(lc));
        rows.add(intermediateRow(lc, warn, crit));
        rows.add(manual ? manualNa("sanMatch", GROUP_CERTIFICATE) : sanMatchRow(lc));
        rows.add(certificateChangeRow(lc));
        rows.add(manual ? manualNa("protocol", GROUP_TRANSPORT) : protocolRow(lc));
        rows.add(manual ? manualNa("cipher", GROUP_TRANSPORT) : cipherRow(lc));
        rows.add(manual ? manualNa("pfs", GROUP_TRANSPORT) : pfsRow(lc));
        rows.add(manual ? manualNa("hsts", GROUP_APPLICATION) : hstsRow(lc));
        rows.add(manual ? manualNa("mixedContent", GROUP_APPLICATION) : mixedContentRow(lc, hasPageMonitor));
        return summarise(rows);
    }

    /** NA gerekçesi: elle yüklenen sertifika — ağa özgü kontrol uygulanamaz. */
    public static final String NA_REASON_MANUAL = "MANUAL";

    /** Ağa özgü satırın manuel sertifikadaki hâli — sayıma girmez (NA), kanıt {@code reason=MANUAL} taşır. */
    private static HealthRow manualNa(String key, String group) {
        return new HealthRow(key, group, Status.NA, "notApplicableManual", List.of(), "none", List.of(),
                Map.of("reason", NA_REASON_MANUAL));
    }

    private HealthResult summarise(List<HealthRow> rows) {
        int ok = 0, evaluated = 0;
        for (HealthRow r : rows) {
            if (r.status() == Status.UNKNOWN || r.status() == Status.NA) continue;
            evaluated++;
            if (r.status() == Status.OK) ok++;
        }
        return new HealthResult(List.copyOf(rows), ok, evaluated);
    }

    private AlertThreshold safeThreshold() {
        try {
            AlertThreshold t = thresholdRepo.findFirstByActiveTrue().orElse(null);
            if (t != null) return t;
        } catch (Exception e) {
            log.debug("Alarm eşiği okunamadı, varsayılana düşülüyor: {}", e.toString());
        }
        AlertThreshold fallback = new AlertThreshold();
        fallback.setWarningDays(30);
        fallback.setCriticalDays(7);
        return fallback;
    }

    // ── Sertifika grubu ─────────────────────────────────────────────────────

    private HealthRow expiryRow(LatestCheck lc, int warn, int crit) {
        Integer days = lc.getDaysRemaining();
        Status st = CertificateHealthRules.expiryStatus(days, warn, crit);
        Map<String, Object> ev = ev("not_before", lc.getNotBefore(), "not_after", lc.getNotAfter());

        // Aksiyon EŞİKLERLE konuşur: "17 gün kaldı" tek başına bir hüküm değil; uyarı eşiğinin
        // altındaysa yenileme planlanmalı, kritik eşikteyse iş acildir.
        if (st == Status.FAIL && days != null && days < 0) {
            return new HealthRow("expiry", GROUP_CERTIFICATE, st, "expired", List.of(Math.abs(days)),
                    "renewNow", List.of(), ev);
        }
        if (st == Status.FAIL) {
            return new HealthRow("expiry", GROUP_CERTIFICATE, st, "daysLeft", List.of(days),
                    "renewUrgent", List.of(days, crit), ev);
        }
        if (st == Status.WARN) {
            return new HealthRow("expiry", GROUP_CERTIFICATE, st, "daysLeft", List.of(days),
                    "renewPlan", List.of(days, warn), ev);
        }
        if (st == Status.UNKNOWN) {
            return new HealthRow("expiry", GROUP_CERTIFICATE, st, "unknown", List.of(), "runCheck", List.of(), ev);
        }
        return new HealthRow("expiry", GROUP_CERTIFICATE, st, "daysLeft", List.of(days), "none", List.of(), ev);
    }

    /**
     * İptal satırı (2026-10-08, kullanıcı isteği: "boş da olsa adres alanlarını gösterelim, yanıltıcı uyarıları kaldıralım").
     * OCSP / CRL adresi kanıtta HER ZAMAN var (null = sertifikada tanımlı değil — arayüz öyle yazar). UNKNOWN artık
     * nedenine göre ayrılır: sertifikada adres yoksa denetlenecek bir şey yoktur → NA (sorun sayılmaz, "erişimi kontrol
     * edin" denmez); erişim önerisi yalnız adres var ama ulaşılamadıysa çıkar.
     */
    private HealthRow revocationRow(LatestCheck lc) {
        Status st = CertificateHealthRules.fromStatusLabel(lc.getRevocationStatus(), "VALID", "REVOKED");
        String reason = RevocationReason.effective(lc.getRevocationReason(), lc.getRevocationStatus(),
                lc.getOcspUrl(), lc.getCrlUrl(), lc.getFingerprint() != null);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("ocsp_url", blankToNull(lc.getOcspUrl()));
        ev.put("crl_url", blankToNull(lc.getCrlUrl()));
        if (reason != null) ev.put("revocation_reason", reason);
        List<Map<String, Object>> attempts = RevocationReason.parse(lc.getRevocationDetail());
        if (!attempts.isEmpty()) ev.put("revocation_attempts", attempts);
        if (lc.getRevocationStatus() != null && !lc.getRevocationStatus().isBlank()) ev.put("raw", lc.getRevocationStatus());
        if (st == Status.FAIL) {
            return new HealthRow("revocation", GROUP_CERTIFICATE, st, "revoked", List.of(), "replaceNow", List.of(), ev);
        }
        if (st == Status.UNKNOWN) {
            if (RevocationReason.NO_ENDPOINTS.equals(reason)) {
                // Sertifika iptal adresi yayımlamıyor: hiçbir istemci denetleyemez, düzeltilecek erişim de yok.
                return new HealthRow("revocation", GROUP_CERTIFICATE, Status.NA, "revNoEndpoints", List.of(),
                        "none", List.of(), ev);
            }
            String value = "unverified";
            String action = "checkNetworkAccess";   // adres var ama yanıt yok (ya da eski kayıtta sebep bilinmiyor)
            if (RevocationReason.UNSUPPORTED_SCHEME.equals(reason)) { value = "revLdapOnly"; action = "revLdapOnly"; }
            else if (RevocationReason.NO_ISSUER.equals(reason)) action = "revNoIssuer";
            else if (RevocationReason.NOT_CHECKED.equals(reason)) { value = "notChecked"; action = "revFullCheck"; }
            else if (RevocationReason.PENDING.equals(reason)) { value = "revPending"; action = "revPending"; }
            return new HealthRow("revocation", GROUP_CERTIFICATE, st, value, List.of(), action, List.of(), ev);
        }
        return new HealthRow("revocation", GROUP_CERTIFICATE, st, "valid", List.of(), "none", List.of(), ev);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private HealthRow chainRow(LatestCheck lc) {
        Status st = CertificateHealthRules.fromStatusLabel(lc.getChainStatus(), "VALID", "BROKEN");
        Map<String, Object> ev = ev("chain_details", lc.getChainDetails(), "raw", lc.getChainStatus());
        if (st == Status.FAIL) {
            return new HealthRow("chain", GROUP_CERTIFICATE, st, "broken", List.of(), "fixChain", List.of(), ev);
        }
        if (st == Status.UNKNOWN) {
            return new HealthRow("chain", GROUP_CERTIFICATE, st, "unverified", List.of(), "runCheck", List.of(), ev);
        }
        return new HealthRow("chain", GROUP_CERTIFICATE, st, "valid", List.of(), "none", List.of(), ev);
    }

    private HealthRow trustRow(LatestCheck lc) {
        Status st = CertificateHealthRules.fromStatusLabel(lc.getTrustStatus(), "TRUSTED", "UNTRUSTED");
        Map<String, Object> ev = ev("raw", lc.getTrustStatus(), "issuer", lc.getIssuerCn());
        if (st == Status.FAIL) {
            return new HealthRow("trust", GROUP_CERTIFICATE, st, "untrusted", List.of(), "checkCa", List.of(), ev);
        }
        if (st == Status.UNKNOWN) {
            return new HealthRow("trust", GROUP_CERTIFICATE, st, "unverified", List.of(), "runCheck", List.of(), ev);
        }
        return new HealthRow("trust", GROUP_CERTIFICATE, st, "trusted", List.of(), "none", List.of(), ev);
    }

    private HealthRow signatureRow(LatestCheck lc) {
        Status st = CertificateHealthRules.signatureStatus(lc.getSignatureAlgorithm());
        Map<String, Object> ev = ev("algorithm", lc.getSignatureAlgorithm());
        if (st == Status.FAIL) {
            return new HealthRow("signature", GROUP_CERTIFICATE, st, "weakAlgorithm",
                    List.of(str(lc.getSignatureAlgorithm())), "reissueStrongerHash", List.of(), ev);
        }
        if (st == Status.UNKNOWN) {
            return new HealthRow("signature", GROUP_CERTIFICATE, st, "unverified", List.of(), "runCheck", List.of(), ev);
        }
        return new HealthRow("signature", GROUP_CERTIFICATE, st, "modernAlgorithm",
                List.of(str(lc.getSignatureAlgorithm())), "none", List.of(), ev);
    }

    private HealthRow keySizeRow(LatestCheck lc) {
        Status st = CertificateHealthRules.keySizeStatus(lc.getPublicKeyAlgorithm(), lc.getPublicKeySize());
        Map<String, Object> ev = ev("algorithm", lc.getPublicKeyAlgorithm(), "size", lc.getPublicKeySize());
        List<Object> args = List.of(str(lc.getPublicKeyAlgorithm()), lc.getPublicKeySize() == null ? 0 : lc.getPublicKeySize());
        if (st == Status.FAIL) {
            return new HealthRow("keySize", GROUP_CERTIFICATE, st, "shortKey", args, "reissueLongerKey", List.of(), ev);
        }
        if (st == Status.UNKNOWN) {
            return new HealthRow("keySize", GROUP_CERTIFICATE, st, "unverified", List.of(), "runCheck", List.of(), ev);
        }
        return new HealthRow("keySize", GROUP_CERTIFICATE, st, "strongKey", args, "none", List.of(), ev);
    }

    private HealthRow intermediateRow(LatestCheck lc, int warn, int crit) {
        Integer days = lc.getIntermediateDaysRemaining();
        Map<String, Object> ev = ev("expiry", lc.getIntermediateExpiry(), "days", days);
        if (days == null) {
            // Ara sertifika bilgisi her zincirde çıkmaz — yokluğu bir kusur değildir.
            return new HealthRow("intermediate", GROUP_CERTIFICATE, Status.UNKNOWN, "unverified",
                    List.of(), "runCheck", List.of(), ev);
        }
        Status st = CertificateHealthRules.expiryStatus(days, warn, crit);
        if (st == Status.FAIL) {
            return new HealthRow("intermediate", GROUP_CERTIFICATE, st, "daysLeft", List.of(days),
                    "contactCaIntermediate", List.of(days), ev);
        }
        if (st == Status.WARN) {
            return new HealthRow("intermediate", GROUP_CERTIFICATE, st, "daysLeft", List.of(days),
                    "watchIntermediate", List.of(days), ev);
        }
        return new HealthRow("intermediate", GROUP_CERTIFICATE, st, "daysLeft", List.of(days), "none", List.of(), ev);
    }

    /**
     * Alan adı sertifikanın SAN listesinde mi — GERÇEK kapsama kontrolü.
     *
     * <p>İlk sürüm bu satırı {@code deploymentStatus}'a bağlamıştı; o alan SAN kapsamasını DEĞİL,
     * beklenen parmak izi pinini anlatıyor (ayrı satır olarak aşağıda). Üstelik eşleme de yanlıştı
     * ("COMPLETE" bekleniyordu, üretilen değer "OK"), o yüzden sağlıklı her sertifika
     * "Doğrulanamadı" görünüyordu (2026-08-23 kullanıcı bildirimi).
     */
    private HealthRow sanMatchRow(LatestCheck lc) {
        List<String> san = parseSan(lc.getSan());
        Status st = CertificateHealthRules.sanCoverage(lc.getDomain(), san);
        Map<String, Object> ev = ev("domain", lc.getDomain(), "san", String.join(", ", san));
        if (st == Status.FAIL) {
            return new HealthRow("sanMatch", GROUP_CERTIFICATE, st, "incomplete", List.of(),
                    "fixDeployment", List.of(), ev);
        }
        if (st == Status.UNKNOWN) {
            return new HealthRow("sanMatch", GROUP_CERTIFICATE, st, "unverified", List.of(), "runCheck", List.of(), ev);
        }
        return new HealthRow("sanMatch", GROUP_CERTIFICATE, st, "complete", List.of(), "none", List.of(), ev);
    }

    /**
     * Sertifika sessizce değişti mi — OTOMATİK pin (TOFU) ile.
     *
     * <p><b>Kullanıcıdan aksiyon istemez.</b> İlk kontrolde parmak izi kendiliğinden sabitlenir;
     * sonraki her kontrolde sunulanla karşılaştırılır. Değişim görülünce yenisi hemen sabitlenir
     * ({@code CertificateService.applyAutoPin}) ve satır bunu bildirir. İlk sürüm elle
     * sabitlenmiş bir pin bekliyordu; hiç kimse pin girmediği için satır kalıcı olarak gri
     * kalıyordu (kullanıcı bildirimi 2026-08-23).
     *
     * <p><b>Değişim UYARIDIR, hata değil.</b> Sertifika yenilemesi normal ve beklenen bir olaydır;
     * 90 günde bir kırmızı yakmak kullanıcıyı kırmızıları görmezden gelmeye alıştırır. Satır
     * "doğrula: planlı yenileme miydi" der ve pencere geçince kendiliğinden yeşile döner.
     */
    private HealthRow certificateChangeRow(LatestCheck lc) {
        Map<String, Object> ev = ev("pinned", lc.getPinnedFingerprint(), "pinned_at", lc.getPinnedAt(),
                "previous", lc.getPreviousFingerprint(), "changed_at", lc.getFingerprintChangedAt(),
                "served", lc.getFingerprint());

        if (lc.getPinnedFingerprint() == null || lc.getPinnedFingerprint().isBlank()) {
            // Henüz hiç parmak izi görülmemiş (erişilemeyen domain) — hüküm verecek veri yok.
            return new HealthRow("pinnedFingerprint", GROUP_CERTIFICATE, Status.UNKNOWN, "unverified",
                    List.of(), "runCheck", List.of(), ev);
        }

        // Sunulan ≠ sabitlenen: pin, güven kapısı yüzünden KORUNMUŞ demektir
        // ({@code CertificateService.applyAutoPin}) — sunulan sertifika ya bu adı kapsamıyor ya da
        // güvenilmiyor. Kapı olmasaydı burası sessizce yeniden sabitlenir ve araya giren taraf
        // pini kendi lehine yazdırırdı; kapıyla birlikte durum GÖRÜNÜR olmalı, yoksa yalnızca
        // sessizleşmiş olurduk. Araya girme/DNS yönlendirme imzası olduğu için WARN değil FAIL.
        String served = lc.getFingerprint();
        if (served != null && !served.isBlank()
                && !lc.getPinnedFingerprint().equalsIgnoreCase(served)) {
            return new HealthRow("pinnedFingerprint", GROUP_CERTIFICATE, Status.FAIL, "certPinMismatch",
                    List.of(), "investigateInterception", List.of(), ev);
        }

        String changedAt = lc.getFingerprintChangedAt();
        if (changedAt != null && isRecent(changedAt)) {
            // Kullanıcı "planlı yenilemeydi" dediyse satır yeşile döner ve kimin/ne zaman onayladığını
            // taşır (2026-09-11 kullanıcı bildirimi: uyarı 7 gün sarı kalıyor, onaylayacak yer yoktu).
            // Onay SABİTLENEN parmak izine bağlıdır — pin yeniden değişirse eski onay o değişimi
            // kapsamaz, satır yeniden uyarır (aksi hâlde tek onay sonsuza dek susturur).
            if (isRenewalConfirmed(lc)) {
                ev.put("confirmed_by", lc.getFingerprintAckBy());
                ev.put("confirmed_at", lc.getFingerprintAckAt());
                return new HealthRow("pinnedFingerprint", GROUP_CERTIFICATE, Status.OK, "certRenewalConfirmed",
                        List.of(shortDate(lc.getFingerprintAckAt())), "renewalConfirmed", List.of(), ev);
            }
            return new HealthRow("pinnedFingerprint", GROUP_CERTIFICATE, Status.WARN, "certChanged",
                    List.of(shortDate(changedAt)), "confirmRenewal", List.of(), ev);
        }
        return new HealthRow("pinnedFingerprint", GROUP_CERTIFICATE, Status.OK, "certStable",
                List.of(), "none", List.of(), ev);
    }

    /** Onay, ŞU AN sabitlenen parmak izi için mi verilmiş? (büyük/küçük harf duyarsız; eski onay sayılmaz) */
    static boolean isRenewalConfirmed(LatestCheck lc) {
        String ack = lc.getFingerprintAckFingerprint();
        return ack != null && !ack.isBlank() && lc.getFingerprintAckAt() != null
                && ack.equalsIgnoreCase(lc.getPinnedFingerprint());
    }

    /**
     * Değişim "yeni" mi — {@value #CHANGE_NOTICE_DAYS} günlük pencere.
     *
     * <p>Pencere olmadan iki seçenek kalırdı: değişimi hiç göstermemek (sinyal kaybolur) ya da
     * sonsuza dek göstermek (satır kalıcı sarı olur). Ayrıştırılamayan tarih "yeni değil" sayılır —
     * biçim hatası uyarı üretmemeli.
     */
    private static boolean isRecent(String iso) {
        try {
            var t = java.time.LocalDateTime.parse(iso).toInstant(java.time.ZoneOffset.UTC);
            return t.isAfter(java.time.Instant.now().minus(CHANGE_NOTICE_DAYS, java.time.temporal.ChronoUnit.DAYS));
        } catch (Exception e) {
            return false;
        }
    }

    /** ISO → "23.08.2026" (rozet kısa kalsın; tam değer kanıtta). */
    private static String shortDate(String iso) {
        if (iso == null || iso.length() < 10) return String.valueOf(iso);
        return iso.substring(8, 10) + "." + iso.substring(5, 7) + "." + iso.substring(0, 4);
    }

    /** SAN JSON dizisi → liste. Bozuk/boş içerik boş liste döner (satır UNKNOWN olur, çökmez). */
    private static List<String> parseSan(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() { });
        } catch (Exception e) {
            log.debug("SAN listesi ayrıştırılamadı: {}", e.toString());
            return List.of();
        }
    }

    // ── Protokol & şifreleme grubu ──────────────────────────────────────────

    private HealthRow protocolRow(LatestCheck lc) {
        String tls = lc.getTlsVersion();
        Status st = CertificateHealthRules.protocolStatus(tls);
        // TLS_MODE=browser: istemci 1.2'ye sabitlenmiş olabilir → sunucunun MAKSİMUMU bu olmayabilir.
        // Ek el sıkışma yapmıyoruz (K6a); arayüz bu notu satır altında gösterir.
        Map<String, Object> ev = ev("tls_mode_used", lc.getTlsModeUsed(), "raw", tls);
        if (st == Status.FAIL) {
            return new HealthRow("protocol", GROUP_TRANSPORT, st, "outdatedProtocol", List.of(str(tls)),
                    "disableOldProtocols", List.of(), ev);
        }
        if (st == Status.UNKNOWN) {
            return new HealthRow("protocol", GROUP_TRANSPORT, st, "unverified", List.of(), "runCheck", List.of(), ev);
        }
        String valueKey = CertificateHealthRules.isLatestProtocol(tls) ? "currentProtocol" : "acceptedProtocol";
        String action = CertificateHealthRules.isLatestProtocol(tls) ? "none" : "considerTls13";
        return new HealthRow("protocol", GROUP_TRANSPORT, st, valueKey, List.of(str(tls)), action, List.of(), ev);
    }

    private HealthRow cipherRow(LatestCheck lc) {
        String suite = lc.getCipherSuite();
        Status st = CertificateHealthRules.cipherStatus(suite);
        var tier = CertificateHealthRules.cipherTier(suite);
        Map<String, Object> ev = ev("cipher_suite", suite);
        String action = switch (tier) {
            case WEAK -> "replaceCipher";
            case ACCEPTABLE -> "preferAead";
            case UNKNOWN -> "runCheck";
            case STRONG -> "none";
        };
        String valueKey = switch (tier) {
            case STRONG -> "cipherStrong";
            case ACCEPTABLE -> "cipherAcceptable";
            case WEAK -> "cipherWeak";
            case UNKNOWN -> "unverified";
        };
        return new HealthRow("cipher", GROUP_TRANSPORT, st, valueKey,
                tier == CertificateHealthRules.CipherTier.UNKNOWN ? List.of() : List.of(str(suite)),
                action, List.of(), ev);
    }

    /**
     * Chrome 15 Mart 2027 P-256 CA kuralı ({@code ChromeP256CaRule}). Etkilenen zincir tarihten önce WARN, sonra FAIL
     * (Chrome tam sayfa uyarı gösterir); özel PKI (Chrome Root Store'da olmayan kök) NA; ölçülmemiş (eski kayıt) UNKNOWN —
     * sayıma girmez.
     */
    private HealthRow chromeP256Row(LatestCheck lc) {
        return chromeP256Row(lc.getChromeP256Ca(), lc.getChromeP256CaSubjects(), java.time.Instant.now());
    }

    static HealthRow chromeP256Row(String status, String subjectLines, java.time.Instant now) {
        String s = status == null ? "" : status.trim().toUpperCase(java.util.Locale.ROOT);
        String day = com.sitemonitor.service.crypto.ChromeP256CaRule.ENFORCEMENT.toString().substring(0, 10);
        Map<String, Object> ev = ev("chrome_p256_ca", status, "subjects", subjectLines);
        if (com.sitemonitor.service.crypto.ChromeP256CaRule.AFFECTED.equals(s)) {
            boolean after = !now.isBefore(com.sitemonitor.service.crypto.ChromeP256CaRule.ENFORCEMENT);
            String cas = subjectLines == null ? "" : String.join(", ", subjectLines.split("\n"));
            return new HealthRow("chromeP256", GROUP_CERTIFICATE, after ? Status.FAIL : Status.WARN,
                    after ? "p256Distrusted" : "p256Affected", List.of(cas, day), "replaceP256Ca", List.of(day), ev);
        }
        if (com.sitemonitor.service.crypto.ChromeP256CaRule.OK.equals(s)) {
            return new HealthRow("chromeP256", GROUP_CERTIFICATE, Status.OK, "p256NotAffected", List.of(day), "none", List.of(), ev);
        }
        if (com.sitemonitor.service.crypto.ChromeP256CaRule.PRIVATE.equals(s)) {
            // Özel PKI (2026-12-11 güncellemesi): kural yalnız Chrome Root Store köklerine uygulanır.
            return new HealthRow("chromeP256", GROUP_CERTIFICATE, Status.NA, "p256PrivatePki", List.of(day), "none", List.of(), ev);
        }
        return new HealthRow("chromeP256", GROUP_CERTIFICATE, Status.UNKNOWN, "unverified", List.of(), "runCheck", List.of(), ev);
    }

    private HealthRow pfsRow(LatestCheck lc) {
        Status st = CertificateHealthRules.pfsStatus(lc.getTlsVersion(), lc.getCipherSuite());
        Map<String, Object> ev = ev("tls_version", lc.getTlsVersion(), "cipher_suite", lc.getCipherSuite());
        if (st == Status.FAIL) {
            return new HealthRow("pfs", GROUP_TRANSPORT, st, "disabled", List.of(), "enablePfs", List.of(), ev);
        }
        if (st == Status.UNKNOWN) {
            return new HealthRow("pfs", GROUP_TRANSPORT, st, "unverified", List.of(), "runCheck", List.of(), ev);
        }
        return new HealthRow("pfs", GROUP_TRANSPORT, st, "enabled", List.of(), "none", List.of(), ev);
    }

    // ── Uygulama katmanı grubu ──────────────────────────────────────────────

    private HealthRow hstsRow(LatestCheck lc) {
        String status = lc.getHstsStatus();
        // Gerekçe kanıta girer: "Doğrulanamadı" deyip nedenini söylememek, kullanıcıyı
        // ekranı bırakıp koda bakmaya zorlayan şeydi (vekil kararı sapması vakası).
        Map<String, Object> ev = ev("raw", status, "checked_at", lc.getHstsAt(),
                "note", lc.getHstsNote());
        // Politika ayrıntısı (2026-10-08): ham başlık + max-age / includeSubDomains / preload / HTTP→HTTPS — arayüz satırı
        // açınca "bu sitede durum" ve "ne yapmalı" açıklamasını bundan kurar. Yoksa (eski kayıt) satır eskisi gibi.
        Map<String, Object> policy = parseJsonMap(lc.getHstsPolicy());
        if (!policy.isEmpty()) {
            ev = new LinkedHashMap<>(ev);
            ev.put("hsts_policy", policy);
        }
        Long maxAge = policy.get("max_age") instanceof Number n ? Long.valueOf(n.longValue()) : null;
        boolean headerSent = policy.get("header") instanceof String h && !h.isBlank();
        if (status == null || status.isBlank()) {
            // Hiç bakılmamış: kullanıcı isteğiyle koşar (K4) — otomatik başlık çekmiyoruz.
            return new HealthRow("hsts", GROUP_APPLICATION, Status.UNKNOWN, "notChecked", List.of(),
                    "checkOnDemand", List.of(), ev);
        }
        if ("ENABLED".equalsIgnoreCase(status)) {
            // Başlık var ama süre kısa (< 180 gün): tarayıcı politikayı çabuk unutur, koruma aralıklı kalır.
            if (maxAge != null && maxAge > 0 && maxAge < HSTS_MIN_MAX_AGE_SECONDS) {
                return new HealthRow("hsts", GROUP_APPLICATION, Status.WARN, "hstsShortMaxAge",
                        List.of(maxAge / 86_400L), "raiseHstsMaxAge", List.of(), ev);
            }
            return new HealthRow("hsts", GROUP_APPLICATION, Status.OK, "enabled", List.of(), "none", List.of(), ev);
        }
        if ("MISSING".equalsIgnoreCase(status)) {
            // Başlık GÖNDERİLİYOR ama etkisiz: max-age=0 politikayı bilerek siler; max-age yoksa başlık geçersizdir.
            if (headerSent && maxAge != null && maxAge == 0L) {
                return new HealthRow("hsts", GROUP_APPLICATION, Status.WARN, "hstsDisabled", List.of(), "enableHsts", List.of(), ev);
            }
            if (headerSent && maxAge == null) {
                return new HealthRow("hsts", GROUP_APPLICATION, Status.WARN, "hstsInvalid", List.of(), "fixHstsHeader", List.of(), ev);
            }
            return new HealthRow("hsts", GROUP_APPLICATION, Status.WARN, "missing", List.of(), "enableHsts", List.of(), ev);
        }
        return new HealthRow("hsts", GROUP_APPLICATION, Status.UNKNOWN, "unverified", List.of(),
                "checkOnDemand", List.of(), ev);
    }

    /**
     * Karışık içerik satırı — HSTS ile AYNI ayrımı yapar: "hiç bakılmadı" ile "bakıldı ama
     * belirlenemedi" farklı şeylerdir.
     *
     * <p><b>Neden değişti.</b> Eskiden her iki durum da {@code notChecked} ("Kontrol edilmedi")
     * etiketiyle çıkıyor ve önerilen eylem yine "kontrol edin" oluyordu. Kullanıcı "Şimdi kontrol
     * et"e basınca kontrol GERÇEKTEN koşuyor (zaman damgası ve kaynak kaydediliyor) ama satır
     * hiç değişmiyordu — ekran, az önce yapılan şeyi öneren kapalı bir döngüye giriyordu.
     * En sık sebebi API uçları: {@code GET /} 401/403/404 dönünce taranacak HTML yoktur.
     * Artık o durum "Doğrulanamadı" olarak çıkar, gerekçesi kanıtta görünür ve "Sayfa İzleme
     * ekleyin" önerisi anlam kazanır.
     */
    private HealthRow mixedContentRow(LatestCheck lc, boolean hasPageMonitor) {
        String status = lc.getMixedContentStatus();
        Map<String, Object> ev = ev("raw", status, "checked_at", lc.getMixedContentAt(),
                "source", hasPageMonitor ? "pageMonitor" : "onDemand",
                "note", lc.getMixedContentNote());

        if ("CLEAN".equalsIgnoreCase(status)) {
            return new HealthRow("mixedContent", GROUP_APPLICATION, Status.OK, "noMixedContent",
                    List.of(), "none", List.of(), ev);
        }
        if ("MIXED".equalsIgnoreCase(status)) {
            return new HealthRow("mixedContent", GROUP_APPLICATION, Status.FAIL, "mixedFound",
                    List.of(), hasPageMonitor ? "fixMixedSeePageMonitor" : "fixMixed", List.of(), ev);
        }
        if (status == null || status.isBlank()) {
            // HİÇ bakılmamış: kullanıcıya ne yapabileceği söylenir.
            return new HealthRow("mixedContent", GROUP_APPLICATION, Status.UNKNOWN, "notChecked",
                    List.of(), hasPageMonitor ? "checkOnDemand" : "checkOnDemandOrAddPageMonitor",
                    List.of(), ev);
        }
        // Bakıldı ama belirlenemedi (UNKNOWN): tekrar "kontrol edin" demek işe yaramaz —
        // sayfa çekilemediği için sonuç yine aynı olur. Kalıcı çözüm Sayfa İzleme'dir.
        return new HealthRow("mixedContent", GROUP_APPLICATION, Status.UNKNOWN, "unverified",
                List.of(), hasPageMonitor ? "checkOnDemand" : "addPageMonitor", List.of(), ev);
    }

    // ── Yardımcılar ─────────────────────────────────────────────────────────

    /** null değerleri ELEYEN kanıt haritası — arayüzde boş satır çizilmesin. */
    /** HSTS max-age alt sınırı (180 gün): altı "kısa" — yaygın kabul (OWASP / tarayıcı önerileri en az 6 ay, ideal 1 yıl). */
    // public (2026-10-10): TLS notu (tlsgrade.TlsGradeRules) HSTS'i AYNI eşikle ve AYNI ayrıştırmayla okur — ikinci kural yok.
    public static final long HSTS_MIN_MAX_AGE_SECONDS = 15_552_000L;

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** Kısa JSON nesnesi → harita; boş / bozuk → boş harita (satır asla düşmez). */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Object v = JSON.readValue(json, Map.class);
            return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Map<String, Object> ev(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            Object v = kv[i + 1];
            if (v != null && !(v instanceof String s && s.isBlank())) m.put(String.valueOf(kv[i]), v);
        }
        return m;
    }

    private static String str(String s) { return s == null ? "" : s; }
}
