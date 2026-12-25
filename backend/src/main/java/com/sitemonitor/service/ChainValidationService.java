package com.sitemonitor.service;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.x509.*;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;
import org.bouncycastle.cert.ocsp.*;
import org.bouncycastle.operator.DigestCalculatorProvider;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

@Slf4j
@Service
public class ChainValidationService {

    /**
     * OCSP/CRL hedefleri SUNUCUNUN KONTROLİNDEKİ sertifikadan gelir (AIA / CRL-DP uzantıları),
     * yani saldırgan-kontrollü bir URL'dir. Bağlanmadan önce politika kapısı şart.
     */
    @org.springframework.beans.factory.annotation.Autowired
    private SsrfGuard ssrfGuard;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private static final String OID_AIA = "1.3.6.1.5.5.7.1.1";
    private static final String OID_CRL_DP = "2.5.29.31";

    /**
     * OCSP/CRL gövde tavanları. İkisinin de adresi izlenen sunucunun sertifikasından okunuyor
     * (AIA / CRL-DP), yani karşı tarafın yazdığı dizeler — tavansız okuma tek-pod üretimde
     * OOM ile kesinti demekti. Aynı desen dört kardeş istemcide zaten vardı
     * ({@code HttpBodies.readCapped}); bu sınıf o süpürmede atlanmıştı.
     *
     * <p>Ölçek: OCSP yanıtları birkaç KB, CRL'ler çoğunlukla &lt; 1 MB. Tavan aşılırsa indirme
     * başarısız sayılır ve iptal durumu {@code UNKNOWN} olur — yani sessiz bir "temiz" değil,
     * görünür bir "doğrulanamadı".
     */
    private static final int MAX_OCSP_BYTES = 256 * 1024;
    private static final int MAX_CRL_BYTES  = 5 * 1024 * 1024;

    /**
     * TOPLAM süre bütçeleri (bağlantı + başlık + gövde; BO8, bug regresyon 2026-09-27). Bayt tavanı tek başına
     * yetmiyordu: yavaş damlatan uç okuma-arası zaman aşımını hiç tetiklemeden OCSP'de ~256 KB × 5 sn, CRL'de
     * ~5 MB × 10 sn boyunca certCheckExecutor iş parçacığını tutabiliyordu. Gerçek OCSP yanıtı milisaniyeler,
     * büyük bir CRL yavaş vekil arkasında bile birkaç saniye sürer; süre dolarsa sonuç UNKNOWN (görünür
     * "doğrulanamadı"), sessiz "temiz" değil.
     *
     * <p>Kesin üst sınır = bütçe + BİR okuma zaman aşımı (OCSP ≤ 20 sn, CRL ≤ 70 sn): gövde aşamasında süre
     * dolunca JDK keep-alive akışını soketi kapatmadan temizleyiciye devreder; o anda bloklu olan tek okuma en
     * çok {@code setReadTimeout} kadar sürer, sonraki okuma hiç yapılmaz. Eskiden sınır YOKTU.
     */
    static final long OCSP_TOTAL_MS = 15_000L;
    static final long CRL_TOTAL_MS  = 60_000L;
    /** Test dikişi: kapı testi süreleri kısaltır (gerçek 60+10 sn beklenmesin). Üretimde sabitlerin değeri. */
    long ocspTotalMs = OCSP_TOTAL_MS;
    long crlTotalMs  = CRL_TOTAL_MS;
    /** Bir sertifikanın CRL döngüsünde en çok kaç liste İNDİRİLİR (önbellekteki listeler sayılmaz) — 2026-10-09. */
    static final int MAX_CRL_DOWNLOADS = 3;
    /** Tüm CRL indirmelerinin paylaştığı toplam süre: iki tam indirme bütçesi (yeni indirme bu süre dolunca başlamaz). */
    long crlLoopTotalMs = 2 * CRL_TOTAL_MS;
    int ocspReadTimeoutMs = 5_000;
    int crlReadTimeoutMs  = 10_000;

    @Value("${site.monitor.cache.crl-max-size:200}")
    private int crlCacheMaxSize;

    /**
     * CRL önbelleğinin BAYT bütçesi (MB, 2026-12-24 güvenlik incelemesi). Yalnız kayıt sayısı sınırı yetmiyordu:
     * tek liste {@link #MAX_CRL_BYTES} (5 MB) olabilir ve ayrıştırılmış X509CRL bellekte DER'in kat kat fazlasını
     * tutar — 200 kayıt × büyük liste heap'i tek başına doldurabiliyordu. Ağırlık = DER uzunluğu ×
     * {@link #CRL_HEAP_FACTOR}; her kayıt en az bütçe / {@code crl-max-size} sayılır, böylece kayıt sayısı sınırı da
     * korunur. 0 ya da negatif = önbellek kapalı (her kontrol listeyi yeniden indirir).
     */
    @Value("${site.monitor.cache.crl-max-mb:64}")
    private int crlCacheMaxMb = 64;

    /** Ayrıştırılmış CRL'nin heap'te DER boyutuna göre kaba katsayısı (girdi nesneleri + imzalı baytlar). */
    static final int CRL_HEAP_FACTOR = 8;
    /** Bütçe üst sınırı (MB): yanlış girilmiş dev bir değer int / long taşmasına yol açmasın. */
    static final int CRL_CACHE_MAX_MB_CAP = 4096;

    @Value("${site.monitor.cache.crl-ttl-hours:1}")
    private int crlCacheTtlHours;

    @Value("${site.monitor.proxy.host:}")
    private String proxyHost;

    @Value("${site.monitor.proxy.port:0}")
    private int proxyPort;

    @Value("${site.monitor.proxy.user:}")
    private String proxyUser;

    @Value("${site.monitor.proxy.pass:}")
    private String proxyPass;

    /**
     * NO_PROXY listesi. Bu sınıfta EKSİKTİ: proxy tanımlıyken CRL/OCSP adreslerinin HEPSİ vekile
     * gidiyordu — İÇ ağdaki dağıtım noktaları dâhil. Kardeş giden-istek sınıflarının üçünde
     * (CertificateCheckerService, RdapDomainClient, TrWebWhoisClient) bu atlama zaten vardı.
     */
    @Value("${site.monitor.proxy.no-proxy:}")
    private String noProxyList;

    private Cache<String, X509CRL> crlCache;

    @PostConstruct
    public void init() {
        long budget = crlCacheBudgetBytes();
        int floor = crlCacheMaxSize > 0 && budget > 0
                ? (int) Math.min(Integer.MAX_VALUE, Math.max(1L, budget / crlCacheMaxSize)) : 1;
        crlCache = Caffeine.newBuilder()
                .maximumWeight(crlCacheMaxSize > 0 ? budget : 0L)
                .weigher((String url, X509CRL crl) -> crlWeight(crl, floor))
                .expireAfterWrite(crlCacheTtlHours, TimeUnit.HOURS)
                .build();
        resolveProxyFromEnv();
    }

    /** Önbelleğin bayt bütçesi; ayar sıkıştırılır (0 … {@link #CRL_CACHE_MAX_MB_CAP} MB). */
    long crlCacheBudgetBytes() {
        int mb = Math.max(0, Math.min(CRL_CACHE_MAX_MB_CAP, crlCacheMaxMb));
        return mb * 1024L * 1024L;
    }

    /**
     * Bir CRL'nin önbellek ağırlığı: DER uzunluğu × {@link #CRL_HEAP_FACTOR}, en az {@code floor}. Kodlama
     * okunamazsa en kötü durum ({@link #MAX_CRL_BYTES}) sayılır — ağırlık hiçbir zaman eksik tahmin edilmez.
     */
    static int crlWeight(X509CRL crl, int floor) {
        long der;
        try {
            byte[] enc = crl == null ? null : crl.getEncoded();
            der = enc == null ? MAX_CRL_BYTES : enc.length;
        } catch (Exception e) {
            der = MAX_CRL_BYTES;
        }
        long w = Math.max((long) Math.max(1, floor), der * CRL_HEAP_FACTOR);
        return (int) Math.min(Integer.MAX_VALUE, w);
    }

    /** Test dikişi: önbellekteki kayıt sayısı ve toplam ağırlık (bekleyen tahliyeler işlendikten sonra). */
    long[] crlCacheStats() {
        crlCache.cleanUp();
        long weighted = crlCache.policy().eviction().map(e -> e.weightedSize().orElse(-1L)).orElse(-1L);
        return new long[] { crlCache.estimatedSize(), weighted };
    }

    /**
     * site.monitor.proxy.host ayarlanmamışsa (HTTP_PROXY_HOST env), standart
     * HTTPS_PROXY / HTTP_PROXY URL env değişkenlerini ayrıştırmaya geri döner (Linux geleneği).
     */
    private void resolveProxyFromEnv() {
        if (proxyHost != null && !proxyHost.isBlank()) return;
        String url = System.getenv("HTTPS_PROXY");
        if (url == null || url.isBlank()) url = System.getenv("HTTP_PROXY");
        if (url == null || url.isBlank()) {
            url = System.getenv("https_proxy");
            if (url == null || url.isBlank()) url = System.getenv("http_proxy");
        }
        if (url == null || url.isBlank()) return;
        try {
            java.net.URI uri = new java.net.URI(url);
            String host = uri.getHost();
            int port = uri.getPort();
            if (host == null || host.isBlank()) return;
            proxyHost = host;
            proxyPort = port > 0 ? port : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
            String info = uri.getUserInfo();
            if (info != null && info.contains(":")) {
                String[] parts = info.split(":", 2);
                if (proxyUser == null || proxyUser.isBlank()) proxyUser = parts[0];
                if (proxyPass == null || proxyPass.isBlank()) proxyPass = parts[1];
            }
            log.info("Resolved proxy from env URL: {}:{}", proxyHost, proxyPort);
        } catch (Exception e) {
            log.warn("Failed to parse proxy URL '{}': {}", SecretMask.logUrl(url), e.getMessage());
        }
    }

    public String calculateFingerprint(X509Certificate cert) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha256.digest(cert.getEncoded());
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) sb.append(String.format("%02X", b));
            return sb.toString();
        } catch (Exception e) {
            log.warn("Fingerprint calculation failed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Tam SSL peer sertifika zincirinden zincir bilgisini oluşturur.
     * Şu anahtarlarla bir map döner: chain (liste), intermediate_expiry, intermediate_days_remaining, chain_status.
     */
    public Map<String, Object> analyzeChain(java.security.cert.Certificate[] peerCerts) {
        List<Map<String, Object>> chainList = new ArrayList<>();
        String chainStatus = "VALID";
        String earliestIntermediateExpiry = null;
        int earliestIntermediateDays = Integer.MAX_VALUE;

        Instant now = Instant.now();

        for (int i = 0; i < peerCerts.length; i++) {
            if (!(peerCerts[i] instanceof X509Certificate x509)) continue;

            Instant notAfter = x509.getNotAfter().toInstant();
            // Y19: düz `/` sıfıra doğru kırpar — 24 saatten az süre önce dolmuş ara sertifika 0 gün
            // görünüp expired=false / zincir VALID kalıyordu. floorDiv negatifi korur
            // (CertificateCheckerService ve DomainCheckerService.daysUntil ile aynı kural).
            long daysRemaining = Math.floorDiv(notAfter.toEpochMilli() - now.toEpochMilli(), 86_400_000L);
            boolean isRoot = isRootCa(x509);
            boolean isLeaf = (i == 0);

            Map<String, Object> certInfo = new LinkedHashMap<>();
            certInfo.put("position", i);
            certInfo.put("subject", x509.getSubjectX500Principal().getName());
            certInfo.put("issuer", x509.getIssuerX500Principal().getName());
            certInfo.put("not_after", ISO.format(notAfter));
            certInfo.put("days_remaining", (int) Math.max(daysRemaining, 0));
            certInfo.put("is_root", isRoot);
            certInfo.put("is_leaf", isLeaf);
            certInfo.put("not_before",          ISO.format(x509.getNotBefore().toInstant()));
            certInfo.put("serial_number",       x509.getSerialNumber().toString(16).toUpperCase());
            certInfo.put("signature_algorithm", x509.getSigAlgName());
            // Paket K-A: ML-DSA / SLH-DSA imzası (yalnız bilgi; zincir hükmü değişmez)
            com.sitemonitor.service.crypto.PqSignatureAlgs.put(certInfo, x509.getSigAlgName());

            if (daysRemaining < 0) {
                certInfo.put("expired", true);
                if (!isLeaf) chainStatus = "BROKEN";
            } else {
                certInfo.put("expired", false);
            }

            // En erken leaf-olmayan (intermediate) sertifikanın son kullanımını izle
            if (!isLeaf) {
                String expiryIso = ISO.format(notAfter);
                int days = (int) Math.max(daysRemaining, 0);
                if (days < earliestIntermediateDays) {
                    earliestIntermediateDays = days;
                    earliestIntermediateExpiry = expiryIso;
                }
            }

            chainList.add(certInfo);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("chain", chainList);
        result.put("chain_status", chainStatus);
        result.put("intermediate_expiry", earliestIntermediateExpiry);
        result.put("intermediate_days_remaining",
                earliestIntermediateDays == Integer.MAX_VALUE ? null : earliestIntermediateDays);
        return result;
    }

    /**
     * Leaf sertifikanın OCSP iptal (revocation) durumunu, zincirdeki issuer'ıyla kontrol eder.
     * VALID, REVOKED veya UNKNOWN döner.
     */
    public String checkRevocation(java.security.cert.Certificate[] peerCerts) {
        return checkRevocationDetailed(peerCerts).status();
    }

    /**
     * İptal sorgusunun sonucu: durum (VALID | REVOKED | UNKNOWN) + NEDEN kodu ({@link RevocationReason}) + denemeler
     * (yalnız ulaşılamadığında / desteklenmeyen şemada; kısa JSON, {@link RevocationReason#toJson}).
     */
    public record RevocationCheck(String status, String reason, String detail) {
        public static RevocationCheck unknown(String reason, String detail) {
            return new RevocationCheck("UNKNOWN", reason, detail);
        }
    }

    /**
     * Ağa ÇIKMADAN verilebilen sonuç (2026-10-08): sertifikada adres yok, adreslerin hiçbiri http/https değil ya da
     * veren sertifika yok → kesin UNKNOWN + neden. Sorgu gerekiyorsa {@code null}. Elle yüklenen sertifikada önbellek /
     * arka plan ısıtması bu durumları "sorgu bekleniyor" diye göstermesin diye ayrı çağrılabilir.
     */
    public RevocationCheck revocationPrecheck(java.security.cert.Certificate[] peerCerts) {
        if (peerCerts == null || peerCerts.length == 0 || !(peerCerts[0] instanceof X509Certificate leaf)) {
            return RevocationCheck.unknown(null, null);
        }
        String ocspUrl = getOcspUrl(leaf);
        List<String> crlUrls = getCrlUrls(leaf);
        if (ocspUrl == null && crlUrls.isEmpty()) return RevocationCheck.unknown(RevocationReason.NO_ENDPOINTS, null);
        boolean anyHttp = RevocationReason.isHttpUrl(ocspUrl) || crlUrls.stream().anyMatch(RevocationReason::isHttpUrl);
        if (!anyHttp) {
            List<RevocationReason.Attempt> attempts = new ArrayList<>();
            if (ocspUrl != null) attempts.add(new RevocationReason.Attempt("OCSP", ocspUrl, RevocationReason.FAIL_SCHEME, null));
            for (String u : crlUrls) attempts.add(new RevocationReason.Attempt("CRL", u, RevocationReason.FAIL_SCHEME, null));
            return RevocationCheck.unknown(RevocationReason.UNSUPPORTED_SCHEME, RevocationReason.toJson(attempts));
        }
        if (peerCerts.length < 2 || !(peerCerts[1] instanceof X509Certificate)) {
            return RevocationCheck.unknown(RevocationReason.NO_ISSUER, null);
        }
        return null;
    }

    /**
     * {@link #checkRevocation} ile AYNI sorgu ve AYNI durum; ayrıca neden + denemeler. Önce OCSP, olmazsa CRL.
     * Ağ çağrısı sayısı değişmedi: ön karar verilebilen durumlarda eski kod da hiçbir indirme yapmıyordu.
     */
    public RevocationCheck checkRevocationDetailed(java.security.cert.Certificate[] peerCerts) {
        RevocationCheck pre = revocationPrecheck(peerCerts);
        if (pre != null) return pre;
        X509Certificate leaf = (X509Certificate) peerCerts[0];
        X509Certificate issuer = (X509Certificate) peerCerts[1];
        List<RevocationReason.Attempt> attempts = new ArrayList<>();

        // Önce OCSP dene, olmazsa CRL'e geri düş
        String ocspResult = checkOcsp(leaf, issuer, attempts);
        if (!"UNKNOWN".equals(ocspResult)) return new RevocationCheck(ocspResult, RevocationReason.OCSP, null);

        String crlResult = checkCrl(leaf, attempts);
        if (!"UNKNOWN".equals(crlResult)) return new RevocationCheck(crlResult, RevocationReason.CRL, null);
        return RevocationCheck.unknown(RevocationReason.UNREACHABLE, RevocationReason.toJson(attempts));
    }

    /**
     * Ağ hatası → deneme kodu. {@link HttpFailureDiagnostics#classify} ile aynı sınıflandırma; HttpURLConnection'ın
     * "Server returned HTTP response code: 404" istisnası HTTP koduna çevrilir.
     */
    static RevocationReason.Attempt failure(String via, String url, Throwable e) {
        String msg = e == null || e.getMessage() == null ? "" : e.getMessage();
        java.util.regex.Matcher m = HTTP_CODE.matcher(msg);
        if (m.find()) return new RevocationReason.Attempt(via, url, RevocationReason.FAIL_HTTP, Integer.valueOf(m.group(1)));
        // HttpURLConnection 404'ü (ve nadir 410'u) "response code" yerine FileNotFoundException(url) diye fırlatır.
        if (e instanceof java.io.FileNotFoundException) return new RevocationReason.Attempt(via, url, RevocationReason.FAIL_HTTP, 404);
        if (msg.startsWith(UNSUPPORTED_SCHEME_MSG)) return new RevocationReason.Attempt(via, url, RevocationReason.FAIL_SCHEME, null);
        String code = switch (HttpFailureDiagnostics.classify(e)) {
            case SSRF_BLOCKED -> RevocationReason.FAIL_BLOCKED;
            case DNS_UNRESOLVED -> RevocationReason.FAIL_DNS;
            case CONNECT_TIMEOUT, RESPONSE_TIMEOUT -> RevocationReason.FAIL_TIMEOUT;
            case CONNECT_REFUSED, HOST_UNREACHABLE -> RevocationReason.FAIL_REFUSED;
            case PROXY_CONNECT, PROXY_AUTH -> RevocationReason.FAIL_PROXY;
            case TLS_CERT_UNTRUSTED, TLS_HOSTNAME_MISMATCH, TLS_HANDSHAKE -> RevocationReason.FAIL_TLS;
            case CONNECTION_RESET, CONNECTION_CLOSED, PROTOCOL_ERROR -> RevocationReason.FAIL_NETWORK;
            default -> msg.toLowerCase(Locale.ROOT).contains("timed out") || msg.contains("süre")
                    ? RevocationReason.FAIL_TIMEOUT : RevocationReason.FAIL_OTHER;
        };
        return new RevocationReason.Attempt(via, url, code, null);
    }

    private static final java.util.regex.Pattern HTTP_CODE =
            java.util.regex.Pattern.compile("(?i)response code:\\s*(\\d{3})");
    private static final String UNSUPPORTED_SCHEME_MSG = "desteklenmeyen OCSP/CRL şeması";

    private String checkOcsp(X509Certificate cert, X509Certificate issuer, List<RevocationReason.Attempt> attempts) {
        String ocspUrl = getOcspUrl(cert);
        if (ocspUrl == null) return "UNKNOWN";
        try {

            DigestCalculatorProvider digCalcProv = new JcaDigestCalculatorProviderBuilder().build();
            CertificateID certId = new CertificateID(
                    digCalcProv.get(CertificateID.HASH_SHA1),
                    new JcaX509CertificateHolder(issuer),
                    cert.getSerialNumber());

            OCSPReqBuilder reqBuilder = new OCSPReqBuilder();
            reqBuilder.addRequest(certId);
            OCSPReq request = reqBuilder.build();

            HttpURLConnection conn = openWithProxy(ocspUrl);
            // TOPLAM süre (BO8): connect/read zaman aşımları yalnız TEK okumayı sınırlar; bayt bayt damlatan
            // bir OCSP ucu (adres sertifikanın AIA'sından — karşı tarafın seçimi) iş parçacığını süresiz tutardı.
            try (com.sitemonitor.util.HttpBodies.ConnectionDeadline dl =
                         com.sitemonitor.util.HttpBodies.deadline(conn, ocspTotalMs, "OCSP")) {
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/ocsp-request");
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(ocspReadTimeoutMs);
                conn.getOutputStream().write(request.getEncoded());

                try (InputStream is = dl.open()) {
                    // TAVANLI: OCSP yanıtı ayrıştırılıyor ve adresi sertifikanın AIA uzantısından,
                    // yani izlenen sunucunun yazdığı bir dizeden geliyor. Gerçek yanıtlar birkaç KB;
                    // 256 KB fazlasıyla geniş. Tavan yokken sunucu istediği kadar veri akıtabilirdi
                    // (setReadTimeout okumalar ARASI süredir — sürekli akan bir gövdede hiç tetiklenmez).
                    OCSPResp response = new OCSPResp(
                            com.sitemonitor.util.HttpBodies.readCapped(is, MAX_OCSP_BYTES, "OCSP"));
                    if (response.getStatus() != OCSPRespBuilder.SUCCESSFUL) {
                        // Yanıtlayıcı durumu (1 malformedRequest, 2 internalError, 3 tryLater, 5 sigRequired, 6 unauthorized)
                        attempts.add(new RevocationReason.Attempt("OCSP", ocspUrl, RevocationReason.FAIL_BAD_RESPONSE, response.getStatus()));
                        return "UNKNOWN";
                    }
                    BasicOCSPResp basicResp = (BasicOCSPResp) response.getResponseObject();
                    SingleResp[] singleResps = basicResp == null ? new SingleResp[0] : basicResp.getResponses();
                    if (singleResps.length == 0) {
                        attempts.add(new RevocationReason.Attempt("OCSP", ocspUrl, RevocationReason.FAIL_BAD_RESPONSE, null));
                        return "UNKNOWN";
                    }
                    CertificateStatus status = singleResps[0].getCertStatus();
                    if (status == CertificateStatus.GOOD) return "VALID";
                    if (status instanceof RevokedStatus) return "REVOKED";
                }
                // Yanıtlayıcı sertifikayı TANIMIYOR (UnknownStatus) — CRL'e düşülür.
                attempts.add(new RevocationReason.Attempt("OCSP", ocspUrl, RevocationReason.FAIL_UNKNOWN_CERT, null));
                return "UNKNOWN";
            } finally {
                conn.disconnect();
            }
        } catch (Exception e) {
            log.debug("OCSP check failed: {}", e.getMessage());
            attempts.add(failure("OCSP", ocspUrl, e));
            return "UNKNOWN";
        }
    }

    /**
     * CRL üzerinden iptal durumu — VALID yalnız GERÇEKTEN DANIŞILMIŞ bir listeye dayanır.
     *
     * <p><b>Neden bu ayrım.</b> Eski hâli {@code return urls.isEmpty() ? "UNKNOWN" : "VALID"}
     * diyordu: dağıtım noktası TANIMLI ama hiçbiri indirilemediğinde döngü hiçbir şey kontrol
     * etmeden bitiyor ve sonuç "iptal edilmemiş" oluyordu. {@link #downloadCrl} başarısızlıkta
     * fırlatmaz, {@code null} döner — yani hata bu metoda hiç ulaşmıyordu.
     *
     * <p>Üretimde teorik değildi: iç CA ile imzalı sertifikalarda dağıtım noktalarının biri
     * {@code ldap://} (bu istemcinin desteklemediği şema), diğeri erişilemeyen bir HTTP adresi;
     * ikisi de düşüyor, sertifika yine de "iptal edilmemiş" raporlanıyordu. Bir sertifika izleme
     * ürününde bu en pahalı hata türü: İPTAL EDİLMİŞ bir sertifika temiz görünür.
     *
     * <p>Doğru anlam: hiçbir listeye danışılamadıysa cevap "hayır" değil, BİLİNMİYOR.
     * {@code urls} boş olduğu durum da bu ifadeye dahildir (danışılan liste yok → UNKNOWN).
     */
    // Paket-gorunur: kapi testi (ChainValidationServiceTest) dogrudan cagirir.
    String checkCrl(X509Certificate cert) {
        return checkCrl(cert, new ArrayList<>());
    }

    /** {@link #checkCrl(X509Certificate)} + indirilemeyen her dağıtım noktası için bir deneme kaydı. */
    String checkCrl(X509Certificate cert, List<RevocationReason.Attempt> attempts) {
        try {
            boolean consulted = false;
            // Sonsuz bekleme savunması (2026-10-09): dağıtım noktası listesi SERTİFİKADAN gelir — tekrar eden ya da
            // yüzlerce adres (her biri 60+10 sn bütçeli) bir kontrolü saatlerce, saatlik taramayı ve kilidini kilitleyebilirdi.
            // Adresler tekilleştirilir; en çok MAX_CRL_DOWNLOADS indirme denenir ve hepsi TEK bir toplam süreyi paylaşır.
            // Gerçek sertifikalar 1–3 adres taşır: davranış aynı. Danışılamayan liste → sonuç yine dürüstçe UNKNOWN.
            long loopDeadline = System.currentTimeMillis() + crlLoopTotalMs;
            int downloads = 0;
            for (String url : new LinkedHashSet<>(getCrlUrls(cert))) {
                // Herhangi bir cache kilidi tutmadan kontrol et; bloklamayı önlemek için ayrı indir
                X509CRL crl = crlCache.getIfPresent(url);
                if (crl == null) {
                    // Yalnız AĞA çıkan (http/https) denemeler sayılır: ldap:// gibi şema reddi anında döner,
                    // AD sertifikalarındaki "ldap + http" çiftinde http adresi sınırdan etkilenmez.
                    boolean network = isHttpUrl(url);
                    if (network && (downloads >= MAX_CRL_DOWNLOADS || System.currentTimeMillis() >= loopDeadline)) {
                        log.debug("CRL dağıtım noktası atlandı (indirme/süre sınırı): {}", SecretMask.logUrl(url));
                        continue;
                    }
                    if (network) downloads++;
                    crl = downloadCrl(url, attempts);
                    if (crl != null) crlCache.put(url, crl);
                }
                if (crl == null) continue;   // indirilemedi → bu listeye DANIŞILMADI
                consulted = true;
                if (crl.isRevoked(cert)) return "REVOKED";
            }
            return consulted ? "VALID" : "UNKNOWN";
        } catch (Exception e) {
            log.debug("CRL check failed: {}", e.getMessage());
            return "UNKNOWN";
        }
    }

    public String extractOcspUrl(X509Certificate cert) { return getOcspUrl(cert); }

    /** {@code latest_checks.crl_url} / {@code certificate_checks.crl_url} sütun boyu (VARCHAR(255)). */
    static final int CRL_URL_MAX = 255;

    /**
     * Gösterilen / saklanan CRL adresi: SIĞAN ilk dağıtım noktası (DATA-14, 2026-10-22). AD CS sertifikaları çoğunlukla
     * önce uzun bir LDAP CDP'si ({@code ldap:///CN=…,CN=CDP,CN=Public%20Key%20Services,…?certificateRevocationList…})
     * listeler; 255'i aşınca {@code latest_checks} upsert'i PostgreSQL'de düşüyor, pano ESKİ durumu gösteriyordu. Hiçbiri
     * sığmıyorsa ilki kırpılır ("…"). İptal denetimi bundan etkilenmez — tüm adresleri {@link #getCrlUrls} okur.
     */
    public String extractCrlUrl(X509Certificate cert) {
        List<String> urls = getCrlUrls(cert);
        if (urls.isEmpty()) return null;
        for (String u : urls) if (u != null && u.length() <= CRL_URL_MAX) return u;
        String first = urls.get(0);
        if (first == null) return null;
        int end = CRL_URL_MAX - 1;
        if (Character.isHighSurrogate(first.charAt(end - 1))) end--;
        return first.substring(0, end) + "…";
    }

    private String getOcspUrl(X509Certificate cert) {
        try {
            byte[] rawExt = cert.getExtensionValue(OID_AIA);
            if (rawExt == null) return null;
            byte[] extBytes = ASN1OctetString.getInstance(ASN1Primitive.fromByteArray(rawExt)).getOctets();
            AuthorityInformationAccess aia = AuthorityInformationAccess.getInstance(
                    ASN1Primitive.fromByteArray(extBytes));
            for (AccessDescription ad : aia.getAccessDescriptions()) {
                if (X509ObjectIdentifiers.id_ad_ocsp.equals(ad.getAccessMethod())) {
                    GeneralName gn = ad.getAccessLocation();
                    if (gn.getTagNo() == GeneralName.uniformResourceIdentifier) {
                        return gn.getName().toString();
                    }
                }
            }
        } catch (Exception e) {
            log.debug("AIA parse failed: {}", e.getMessage());
        }
        return null;
    }

    private List<String> getCrlUrls(X509Certificate cert) {
        List<String> urls = new ArrayList<>();
        try {
            byte[] rawExt = cert.getExtensionValue(OID_CRL_DP);
            if (rawExt == null) return urls;
            byte[] extBytes = ASN1OctetString.getInstance(ASN1Primitive.fromByteArray(rawExt)).getOctets();
            CRLDistPoint cdp = CRLDistPoint.getInstance(ASN1Primitive.fromByteArray(extBytes));
            for (DistributionPoint dp : cdp.getDistributionPoints()) {
                DistributionPointName dpn = dp.getDistributionPoint();
                if (dpn == null || dpn.getType() != DistributionPointName.FULL_NAME) continue;
                for (GeneralName gn : GeneralNames.getInstance(dpn.getName()).getNames()) {
                    if (gn.getTagNo() == GeneralName.uniformResourceIdentifier) {
                        urls.add(gn.getName().toString());
                    }
                }
            }
        } catch (Exception e) {
            log.debug("CRL DP parse failed: {}", e.getMessage());
        }
        return urls;
    }

    private static boolean isHttpUrl(String url) {
        String s = url == null ? "" : url.toLowerCase(Locale.ROOT);
        return s.startsWith("http://") || s.startsWith("https://");
    }

    private X509CRL downloadCrl(String url, List<RevocationReason.Attempt> attempts) {
        // BEKLENEN durum, hata değil: AD ortamlarında CRL dağıtım noktası çoğu kez ldap:// olur ve
        // bu istemci yalnız http/https konuşur (guardTarget şema allow-list'i). Her kontrolde, her
        // iç sertifika için WARN basmak kalıcı gürültü üretiyordu — asıl indirme hataları bu
        // gürültünün içinde kayboluyor. Şema reddi DEBUG, gerçek başarısızlıklar WARN kalır.
        String scheme = url == null ? "" : url.toLowerCase(Locale.ROOT);
        if (!scheme.startsWith("http://") && !scheme.startsWith("https://")) {
            log.debug("CRL atlandı (desteklenmeyen şema): {}", SecretMask.logUrl(url));
            attempts.add(new RevocationReason.Attempt("CRL", url, RevocationReason.FAIL_SCHEME, null));
            return null;
        }
        byte[] der;
        try {
            HttpURLConnection conn = openWithProxy(url);
            // TOPLAM süre (BO8): CRL adresi sertifikanın CRL-DP'sinden gelir; yavaş damlatan uç 5 MB'lık tavana
            // 10 sn'lik okuma aralıklarıyla ilerleyip iş parçacığını saatlerce tutabiliyordu.
            try (com.sitemonitor.util.HttpBodies.ConnectionDeadline dl =
                         com.sitemonitor.util.HttpBodies.deadline(conn, crlTotalMs, "CRL")) {
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(crlReadTimeoutMs);
                try (InputStream is = dl.open()) {
                    // TAVANLI: CRL adresi sertifikanın CRL-DP uzantısından geliyor — izlenen
                    // sunucunun yazdığı bir dize. İzleme hedefini sıradan bir kullanıcı
                    // tanımlayabildiği için tavansız okuma, tek-pod üretimde OOM ile kesinti
                    // demekti. AYRICA: indirilen CRL crlCache'e giriyor; önbellek artık BAYT
                    // bütçesiyle (crl-max-mb) sınırlı, bu tavan tek kaydın üst sınırı.
                    // Gerçek CRL'ler çoğunlukla < 1 MB.
                    der = com.sitemonitor.util.HttpBodies.readCapped(is, MAX_CRL_BYTES, "CRL");
                }
            } finally {
                conn.disconnect();
            }
        } catch (Exception e) {
            log.warn("CRL download failed {}: {}", SecretMask.logUrl(url), e.getMessage());
            attempts.add(failure("CRL", url, e));
            return null;
        }
        // Ayrıştırma AYRI: indirilen gövde CRL değilse bu bir ağ hatası değil, "yanıt bozuk" denemesidir.
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            return (X509CRL) cf.generateCRL(new java.io.ByteArrayInputStream(der));
        } catch (Exception e) {
            log.warn("CRL download failed {}: {}", SecretMask.logUrl(url), e.getMessage());
            attempts.add(new RevocationReason.Attempt("CRL", url, RevocationReason.FAIL_BAD_RESPONSE, null));
            return null;
        }
    }

    private boolean isRootCa(X509Certificate cert) {
        return cert.getSubjectX500Principal().equals(cert.getIssuerX500Principal());
    }

    /**
     * Ayarlıysa yapılandırılmış proxy üzerinden, değilse doğrudan HTTP bağlantısı açar.
     * CertificateCheckerService proxy desenini yansıtır; böylece OCSP/CRL trafiği de
     * kurumsal çıkış (egress) proxy'sinden geçer (OpenShift / kısıtlı ağlar).
     */
    /**
     * OCSP/CRL indirmesi için bağlantı açar — <b>politika kapısından geçerek</b>.
     *
     * <p><b>Neden gerekti.</b> Hedef URL, izlenen sunucunun sunduğu sertifikanın AIA / CRL-DP
     * uzantısından okunuyor ({@link #getOcspUrl} / {@link #getCrlUrls}) — tamamen karşı tarafın
     * yazdığı bir dize. Kapı yokken AIA'sı {@code http://169.254.169.254/...} ya da bir iç servis
     * olan bir sertifika, uygulamaya iç ağa POST (OCSP) ve GET (CRL) attırabiliyordu; sonuç
     * {@code revocation_status} ve zamanlama üzerinden kör bir orakl olarak okunabiliyordu.
     *
     * <p><b>Yönlendirme KAPALI.</b> {@code HttpURLConnection} varsayılanı takip eder; OCSP/CRL'nin
     * yönlendirmeye ihtiyacı yoktur ve takip, kapıdan geçen ilk host'tan sonra başka bir hedefe
     * sıçramak demektir (SafeRedirect'in çözdüğü sınıfın ta kendisi).
     *
     * <p>Çözülemeyen host bağlantıyı DURDURMAZ: vekil arkasında (split-DNS) pod çözemese de vekil
     * çözebilir — {@code HstsDiagnosticsService.guardHost} ile aynı hoşgörü.
     */
    // Paket-gorunur: kapi testi (OcspCrlSsrfGuardTest) dogrudan cagirir.
    HttpURLConnection openWithProxy(String url) throws IOException {
        guardTarget(url);
        HttpURLConnection conn;
        String targetHost;
        try { targetHost = java.net.URI.create(url).getHost(); } catch (Exception e) { targetHost = null; }
        if (proxyHost != null && !proxyHost.isBlank() && proxyPort > 0 && !shouldBypass(targetHost)) {
            Proxy proxy = new Proxy(Proxy.Type.HTTP,
                    new InetSocketAddress(proxyHost, proxyPort));
            conn = (HttpURLConnection) new URL(url).openConnection(proxy);
            if (proxyUser != null && !proxyUser.isBlank()) {
                String auth = Base64.getEncoder().encodeToString(
                        (proxyUser + ":" + proxyPass).getBytes(StandardCharsets.UTF_8));
                conn.setRequestProperty("Proxy-Authorization", "Basic " + auth);
            }
        } else {
            conn = (HttpURLConnection) new URL(url).openConnection();
        }
        conn.setInstanceFollowRedirects(false);
        return conn;
    }

    /**
     * NO_PROXY eşleşmesi — vekil ATLANMALI mı? (RdapDomainClient/TrWebWhoisClient ile aynı kural:
     * tam ad ya da nokta-sınırlı sonek; baştaki nokta yok sayılır.)
     *
     * <p>İç CA'ların CRL dağıtım noktaları iç adreslerdir; onları DMZ vekiline göndermek indirmeyi
     * düşürür ve iptal durumu doğrulanamaz hâle gelir. Not: bu atlama ancak NO_PROXY tanımlıysa
     * çalışır — liste boşken davranış eskisiyle aynıdır (ortam tarafı ayrıca ayarlanmalı).
     */
    private boolean shouldBypass(String host) {
        if (noProxyList == null || noProxyList.isBlank() || host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        for (String raw : noProxyList.split(",")) {
            String e = raw.trim().toLowerCase(Locale.ROOT);
            if (e.isEmpty()) continue;
            if (e.startsWith(".")) e = e.substring(1);
            if (h.equals(e) || h.endsWith("." + e)) return true;
        }
        return false;
    }

    /** Şema allow-list + {@link SsrfGuard}; çözülemeyen host geçer (vekil senaryosu). */
    void guardTarget(String url) throws IOException {
        java.net.URI uri;
        try {
            uri = java.net.URI.create(url);
        } catch (Exception e) {
            throw new IOException("geçersiz OCSP/CRL URL'si");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            // ldap:// CRL-DP'leri sahada görülür; HttpURLConnection zaten açamaz, burada açıkça reddedilir.
            throw new IOException("desteklenmeyen OCSP/CRL şeması: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new IOException("OCSP/CRL URL'sinde host yok");
        try {
            ssrfGuard.validate(host);
        } catch (SsrfGuard.UnresolvableHostException ue) {
            log.debug("OCSP/CRL: {} yerelde çözülemedi, bağlantı yine denenecek", host);
        }
    }
}
