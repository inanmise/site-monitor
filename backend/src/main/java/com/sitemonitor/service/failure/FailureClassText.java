package com.sitemonitor.service.failure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * Arıza sınıfının bildirim metni (İ1 madde 6, 2026-12-03) — Kontrol Geçmişi'nin {@code chkfail.<KOD>.short|fix} ve
 * {@code chkfail.phase.<FAZ>} metinlerinin SUNUCU İKİZİ (TR + EN). Alarm e-postası, push, 7/24 postası ve merkezi alarm akışı bu
 * etiketi kullanır; arayüz kendi sözlüğünü. İki taraf HARFİ HARFİNE eşit kalır: {@code FailureClassTextGateTest} ön yüz
 * sözlüklerini okuyup her kodu ve fazı karşılaştırır (bir metni değiştiren ikisini birlikte değiştirir).
 *
 * <p>Yer tutucular ({@code {status}}, {@code {broken}}, {@code {timeouts}}, {@code {mixed}}, {@code {record}}) önce
 * {@code failure_detail}'den, sonra alarm bağlamından doldurulur; bilinmeyen değer {@code ?} olur (ön yüzle aynı alan adları).
 * Hiçbir yöntem fırlatmaz; bilinmeyen kod → {@code null} (çağıran hiçbir şey yazmaz — çıktı bugünkü gibi).
 */
public final class FailureClassText {

    /** Ayar anahtarı — {@code site.monitor.notify.failure-class}, GLOBAL_ONLY, VARSAYILAN KAPALI. */
    public static final String KEY = "site.monitor.notify.failure-class";

    private static final ObjectMapper JSON = new ObjectMapper();

    private FailureClassText() {}

    /** Doldurulmuş metin: kod, kısa etiket, faz adı, ilk adım. */
    public record Text(String code, String label, String phase, String firstStep) {
        /** "Etiket (faz)" — posta satırı, 7/24 postası ve akış gövdesi. */
        public String labelWithPhase() {
            return phase == null || phase.isBlank() ? label : label + " (" + phase + ")";
        }
    }

    /**
     * {@code code} katalogdaysa doldurulmuş metin, değilse {@code null}. {@code ctx}: alarm bağlamı ({@code failure_detail}
     * JSON'u + {@code broken_resources} / {@code timeout_count} / {@code mixed_content_count} / {@code record_type} /
     * {@code http_status} / {@code error}). {@code lang}: {@code en} ise İngilizce, aksi halde Türkçe.
     */
    public static Text of(String code, Map<String, Object> ctx, String lang) {
        try {
            if (code == null || code.isBlank()) return null;
            CheckFailureReason r;
            try { r = CheckFailureReason.valueOf(code.trim()); } catch (IllegalArgumentException e) { return null; }
            boolean en = lang != null && lang.trim().toLowerCase(java.util.Locale.ROOT).startsWith("en");
            String shortT = (en ? SHORT_EN : SHORT_TR).get(r.name());
            String fixT = (en ? FIX_EN : FIX_TR).get(r.name());
            String phaseT = (en ? PHASE_EN : PHASE_TR).get(r.phase.name());
            if (shortT == null) return null;
            JsonNode d = detailOf(ctx);
            return new Text(r.name(), fill(shortT, d, ctx), phaseT, fixT == null ? null : fill(fixT, d, ctx));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Bağlamdaki kodu okur ({@code failure_reason}); yoksa null. */
    public static Text fromContext(Map<String, Object> ctx, String lang) {
        if (ctx == null) return null;
        Object c = ctx.get(CheckFailure.KEY_REASON);
        return c instanceof String s ? of(s, ctx, lang) : null;
    }

    private static JsonNode detailOf(Map<String, Object> ctx) {
        if (ctx == null || !(ctx.get(CheckFailure.KEY_DETAIL) instanceof String s) || s.isBlank()
                || s.length() > CheckFailure.DETAIL_MAX) return null;
        try {
            JsonNode n = JSON.readTree(s);
            return n != null && n.isObject() ? n : null;
        } catch (Exception e) {
            return null;
        }
    }

    static String fill(String text, JsonNode d, Map<String, Object> ctx) {
        if (text == null || text.indexOf('{') < 0) return text;
        String out = text;
        out = replace(out, "{status}", firstOf(d, "http_status", ctx, "http_status", statusFromError(ctx)));
        out = replace(out, "{broken}", firstOf(d, "broken", ctx, "broken_resources", null));
        out = replace(out, "{timeouts}", firstOf(d, "timeouts", ctx, "timeout_count", null));
        out = replace(out, "{mixed}", firstOf(d, "mixed", ctx, "mixed_content_count", null));
        out = replace(out, "{record}", firstOf(d, "record_type", ctx, "record_type", null));
        return out;
    }

    private static String replace(String s, String token, String value) {
        return s.contains(token) ? s.replace(token, value == null ? "?" : value) : s;
    }

    private static String firstOf(JsonNode d, String detailKey, Map<String, Object> ctx, String ctxKey, String fallback) {
        if (d != null) {
            JsonNode v = d.get(detailKey);
            if (v != null && !v.isNull() && !v.asText("").isBlank()) return clip(v.asText());
        }
        if (ctx != null && ctx.get(ctxKey) != null && !String.valueOf(ctx.get(ctxKey)).isBlank())
            return clip(String.valueOf(ctx.get(ctxKey)));
        return fallback;
    }

    /** "HTTP 503" kalıbı — doğrusal tarama (düzenli ifade yok), ilk 300 karakter. */
    static String statusFromError(Map<String, Object> ctx) {
        if (ctx == null || !(ctx.get("error") instanceof String e)) return null;
        String s = e.length() > 300 ? e.substring(0, 300) : e;
        int i = s.indexOf("HTTP ");
        while (i >= 0) {
            int j = i + 5;
            if (j + 3 <= s.length() && Character.isDigit(s.charAt(j)) && Character.isDigit(s.charAt(j + 1))
                    && Character.isDigit(s.charAt(j + 2)) && (j + 3 == s.length() || !Character.isDigit(s.charAt(j + 3))))
                return s.substring(j, j + 3);
            i = s.indexOf("HTTP ", i + 1);
        }
        return null;
    }

    private static String clip(String v) {
        String t = v.strip();
        return t.length() > 40 ? t.substring(0, 40) : t;
    }

    // ── Ön yüz sözlüklerinden üretildi (2026-12-03) — FailureClassTextGateTest eşitliği denetler ─────────────────────────

    static final Map<String, String> SHORT_TR = Map.ofEntries(
            Map.entry("SSRF_BLOCKED", "Güvenlik kuralı engelledi"),
            Map.entry("CONFIG_ERROR", "Yapılandırma hatası"),
            Map.entry("ICMP_UNAVAILABLE", "ICMP bu sunucuda kullanılamıyor"),
            Map.entry("DNS_NXDOMAIN", "Alan adı bulunamadı (NXDOMAIN)"),
            Map.entry("DNS_SERVFAIL", "DNS sunucusu yanıt veremedi"),
            Map.entry("DNS_REFUSED", "DNS sunucusu sorguyu reddetti"),
            Map.entry("DNS_TIMEOUT", "DNS zaman aşımı"),
            Map.entry("DNS_NO_ANSWER", "Kayıt yok"),
            Map.entry("DNS_RESOLVE", "Ad çözümlenemedi"),
            Map.entry("CONNECT_REFUSED", "Bağlantı reddedildi"),
            Map.entry("CONNECT_TIMEOUT", "Bağlantı zaman aşımı"),
            Map.entry("HOST_UNREACHABLE", "Hedefe yol yok"),
            Map.entry("PROXY_REFUSED", "Vekil tüneli açmadı"),
            Map.entry("PROXY_ERROR", "Vekil hatası"),
            Map.entry("TLS_HANDSHAKE", "TLS el sıkışması başarısız"),
            Map.entry("TLS_TRUST", "Sertifikaya güvenilmiyor"),
            Map.entry("TLS_HOSTNAME", "Sertifika adı uyuşmuyor"),
            Map.entry("READ_TIMEOUT", "Yanıt zaman aşımı"),
            Map.entry("CONNECTION_RESET", "Bağlantı koptu"),
            Map.entry("PROTOCOL_ERROR", "Geçersiz yanıt"),
            Map.entry("HTTP_STATUS", "HTTP {status} döndü"),
            Map.entry("BODY_ASSERTION", "Yanıt gövdesi doğrulanamadı"),
            Map.entry("REDIRECT_LIMIT", "Çok fazla yönlendirme"),
            Map.entry("BANNER_MISMATCH", "Beklenen yanıt gelmedi"),
            Map.entry("UDP_NO_REPLY", "UDP yanıtı yok"),
            Map.entry("ICMP_NO_REPLY", "Ping yanıtı yok"),
            Map.entry("RESOURCES_BROKEN", "{broken} kırık kaynak"),
            Map.entry("RESOURCES_TIMEOUT", "{timeouts} kaynak zaman aşımında"),
            Map.entry("MIXED_CONTENT", "{mixed} güvensiz kaynak"),
            Map.entry("RDAP_NOT_FOUND", "Kayıt bulunamadı"),
            Map.entry("RDAP_UNAVAILABLE", "Kayıt sunucusuna ulaşılamadı"),
            Map.entry("RDAP_RATE_LIMITED", "Sorgu sınırına takıldı"),
            Map.entry("WHOIS_UNAVAILABLE", "WHOIS sorgusu başarısız"),
            Map.entry("NO_PUBLIC_REGISTRY", "Herkese açık kayıt sunucusu yok"),
            Map.entry("REGISTRY_NO_EXPIRY", "Bitiş tarihi yok"),
            Map.entry("SCRIPT_CHECK_FAILED", "Senaryo doğrulaması düştü"),
            Map.entry("SCRIPT_THRESHOLD_FAILED", "Eşik aşıldı"),
            Map.entry("SCRIPT_EXCEPTION", "Betik hatayla durdu"),
            Map.entry("SCRIPT_ABORTED", "Betik testi durdurdu"),
            Map.entry("SCRIPT_NO_CHECKS", "Hiçbir şey doğrulanmadı"),
            Map.entry("SCRIPT_PROCESS_TIMEOUT", "Süreç bütçesi doldu"),
            Map.entry("SCRIPT_INTERRUPTED", "Koşum kesildi"),
            Map.entry("SCRIPT_FILE_READ_BLOCKED", "Dosya erişimi engellendi"),
            Map.entry("K6_UNAVAILABLE", "k6 kullanılamıyor"),
            Map.entry("UNKNOWN", "Kontrol tamamlanamadı"));

    static final Map<String, String> SHORT_EN = Map.ofEntries(
            Map.entry("SSRF_BLOCKED", "Blocked by a security rule"),
            Map.entry("CONFIG_ERROR", "Configuration error"),
            Map.entry("ICMP_UNAVAILABLE", "ICMP is not available on this server"),
            Map.entry("DNS_NXDOMAIN", "Domain does not exist (NXDOMAIN)"),
            Map.entry("DNS_SERVFAIL", "DNS server could not answer"),
            Map.entry("DNS_REFUSED", "DNS server refused the query"),
            Map.entry("DNS_TIMEOUT", "DNS timeout"),
            Map.entry("DNS_NO_ANSWER", "No record"),
            Map.entry("DNS_RESOLVE", "Name could not be resolved"),
            Map.entry("CONNECT_REFUSED", "Connection refused"),
            Map.entry("CONNECT_TIMEOUT", "Connection timeout"),
            Map.entry("HOST_UNREACHABLE", "No route to the target"),
            Map.entry("PROXY_REFUSED", "Proxy did not open a tunnel"),
            Map.entry("PROXY_ERROR", "Proxy error"),
            Map.entry("TLS_HANDSHAKE", "TLS handshake failed"),
            Map.entry("TLS_TRUST", "Certificate is not trusted"),
            Map.entry("TLS_HOSTNAME", "Certificate name does not match"),
            Map.entry("READ_TIMEOUT", "Response timeout"),
            Map.entry("CONNECTION_RESET", "Connection dropped"),
            Map.entry("PROTOCOL_ERROR", "Invalid response"),
            Map.entry("HTTP_STATUS", "Returned HTTP {status}"),
            Map.entry("BODY_ASSERTION", "Response body failed validation"),
            Map.entry("REDIRECT_LIMIT", "Too many redirects"),
            Map.entry("BANNER_MISMATCH", "Expected response not received"),
            Map.entry("UDP_NO_REPLY", "No UDP response"),
            Map.entry("ICMP_NO_REPLY", "No ping reply"),
            Map.entry("RESOURCES_BROKEN", "{broken} broken resources"),
            Map.entry("RESOURCES_TIMEOUT", "{timeouts} resources timed out"),
            Map.entry("MIXED_CONTENT", "{mixed} insecure resources"),
            Map.entry("RDAP_NOT_FOUND", "Registration not found"),
            Map.entry("RDAP_UNAVAILABLE", "Registry could not be reached"),
            Map.entry("RDAP_RATE_LIMITED", "Query limit reached"),
            Map.entry("WHOIS_UNAVAILABLE", "WHOIS lookup failed"),
            Map.entry("NO_PUBLIC_REGISTRY", "No public registry server"),
            Map.entry("REGISTRY_NO_EXPIRY", "No expiry date"),
            Map.entry("SCRIPT_CHECK_FAILED", "Scenario check failed"),
            Map.entry("SCRIPT_THRESHOLD_FAILED", "Threshold crossed"),
            Map.entry("SCRIPT_EXCEPTION", "Script stopped with an error"),
            Map.entry("SCRIPT_ABORTED", "Script stopped the test"),
            Map.entry("SCRIPT_NO_CHECKS", "Nothing was verified"),
            Map.entry("SCRIPT_PROCESS_TIMEOUT", "Process budget ran out"),
            Map.entry("SCRIPT_INTERRUPTED", "Run was interrupted"),
            Map.entry("SCRIPT_FILE_READ_BLOCKED", "File access blocked"),
            Map.entry("K6_UNAVAILABLE", "k6 is unavailable"),
            Map.entry("UNKNOWN", "Check did not complete"));

    static final Map<String, String> FIX_TR = Map.ofEntries(
            Map.entry("SSRF_BLOCKED", "Hedef adresin doğru olduğunu kontrol edin. İç ağ ya da döngü adresinin izlenmesi gerekiyorsa genel yöneticiden hedef izinlerini (Ayarlar → Genel → İzleme Alarmları) gözden geçirmesini isteyin."),
            Map.entry("CONFIG_ERROR", "İzlemeyi düzenleyip hedef adresi tam ve geçerli biçimde yazın (ör. https://www.example.com/ ya da sunucu.example.com)."),
            Map.entry("ICMP_UNAVAILABLE", "Platform ekibinden uygulamanın çalıştığı ortama ICMP izni verilmesini isteyin ya da bu hedef için Port veya HTTP izlemesi kullanın."),
            Map.entry("DNS_NXDOMAIN", "Alan adının yazımını, DNS bölgesinde kaydın varlığını ve alan adı kaydının süresinin dolmadığını kontrol edin. Yeni eklenen kayıtlarda yayılmanın tamamlanmasını bekleyin."),
            Map.entry("DNS_SERVFAIL", "Alan adının yetkili ad sunucularının (NS) çalıştığını ve DNSSEC imzalarının geçerli olduğunu kontrol edin. Sorun sürüyorsa DNS sağlayıcısına başvurun."),
            Map.entry("DNS_REFUSED", "Uygulamanın kullandığı DNS çözümleyicisinin bu alan adına (iç ya da dış bölge) hizmet verdiğini kontrol edin."),
            Map.entry("DNS_TIMEOUT", "Çözümleyicinin erişilebilir olduğunu ve güvenlik duvarının DNS (UDP/TCP 53) trafiğine izin verdiğini kontrol edin. Sorun tekrarlıyorsa genel yöneticiden DNS sorgu zaman aşımını (Ayarlar → Genel) artırmasını isteyin."),
            Map.entry("DNS_NO_ANSWER", "DNS bölgesinde {record} kaydının tanımlı olduğunu kontrol edin. Kayıt bilinçli olarak kaldırıldıysa izlemenin kayıt türünü güncelleyin."),
            Map.entry("DNS_RESOLVE", "Alan adının yazımını ve DNS kaydının varlığını kontrol edin. Ad yalnız iç ağda çözülüyorsa uygulamanın kullandığı DNS sunucusunu ya da izlemenin vekil ayarını gözden geçirin."),
            Map.entry("CONNECT_REFUSED", "Servisin çalıştığını ve doğru portu dinlediğini kontrol edin. Servis ayaktaysa güvenlik duvarı ya da yük dengeleyici kurallarına bakın."),
            Map.entry("CONNECT_TIMEOUT", "Hedefin açık olduğunu ve aradaki güvenlik duvarının bu bağlantıya izin verdiğini kontrol edin. Hedefe yalnız vekil üzerinden erişilebiliyorsa izlemenin vekil ayarını açın."),
            Map.entry("HOST_UNREACHABLE", "Hedef adresin doğru olduğunu ve uygulamanın çalıştığı ağdan bu adrese yönlendirme bulunduğunu ağ ekibiyle kontrol edin."),
            Map.entry("PROXY_REFUSED", "Hedef port vekilin izin verdiği portlardan değilse izlemenin vekil ayarını kapatın ya da vekil yöneticisinden bu port için izin isteyin."),
            Map.entry("PROXY_ERROR", "Vekil ayarlarını (adres, port, kimlik) ve vekilin ayakta olduğunu kontrol edin. Hedefe doğrudan erişilebiliyorsa izlemenin vekil ayarını kapatmayı deneyin."),
            Map.entry("TLS_HANDSHAKE", "Sunucunun desteklediği TLS sürümlerini ve şifre takımlarını kontrol edin. Önünde WAF ya da yük dengeleyici varsa kontrol isteklerinin engellenmediğinden emin olun."),
            Map.entry("TLS_TRUST", "Sunucunun tam zinciri (ara sertifikalar dahil) gönderdiğini kontrol edin. Kurumsal SSL incelemesi kullanılıyorsa kök sertifikayı genel yöneticiye güvenilir CA paketine (Ayarlar → Genel → Güvenlik) ekletin."),
            Map.entry("TLS_HOSTNAME", "Sertifikayı bu adı da kapsayacak şekilde yenileyin ya da bu adrese doğru sertifikanın bağlandığını (SNI, yük dengeleyici) kontrol edin."),
            Map.entry("READ_TIMEOUT", "Sunucunun yükünü ve uygulama günlüklerini inceleyin. Servis olağan olarak yavaşsa izlemenin zaman aşımını artırın."),
            Map.entry("CONNECTION_RESET", "Sunucu günlüklerini ve aradaki güvenlik duvarı ya da WAF kurallarını kontrol edin. Sorun aralıklıysa sunucunun bağlantı sınırlarına bakın."),
            Map.entry("PROTOCOL_ERROR", "Portun doğru servise ait olduğunu ve izleme türünün (TCP, TLS, HTTP, BANNER) bu servise uygun olduğunu kontrol edin."),
            Map.entry("HTTP_STATUS", "4xx yanıtlarda adresi ve erişim yetkisini, 5xx yanıtlarda uygulama ve sunucu günlüklerini kontrol edin. Durum kodu bilinçliyse izlemenin beklenen kodunu güncelleyin."),
            Map.entry("BODY_ASSERTION", "Ham hata metnindeki yolu ve beklenen değeri servisin güncel yanıtıyla karşılaştırın; yanıt biçimi bilinçli olarak değiştiyse izlemenin JSON doğrulamasını ya da API kurallarını güncelleyin."),
            Map.entry("REDIRECT_LIMIT", "Yönlendirme kurallarını (http→https, www, oturum açma yönlendirmeleri) kontrol edin; izlemenin adresini doğrudan son sayfa olarak güncelleyin."),
            Map.entry("BANNER_MISMATCH", "Portta doğru servisin çalıştığını ve beklenen metnin güncel olduğunu kontrol edin. Servis önce veri bekliyorsa izlemenin “gönderilecek veri” alanını doldurun."),
            Map.entry("UDP_NO_REPLY", "Servisin bu tür bir isteğe yanıt verdiğini kontrol edin; gerekiyorsa izlemenin “gönderilecek veri” alanına servisin yanıtlayacağı bir istek yazın."),
            Map.entry("ICMP_NO_REPLY", "Hedefin açık olduğunu kontrol edin. Hedef ICMP'ye bilinçli olarak yanıt vermiyorsa ping yerine Port ya da HTTP izlemesi kullanın."),
            Map.entry("RESOURCES_BROKEN", "Hangi kaynakların kırık olduğunu Sorunlar sekmesinden inceleyin; kırık adresleri düzeltin ya da sayfadan kaldırın."),
            Map.entry("RESOURCES_TIMEOUT", "Yavaş kaynakları (çoğunlukla üçüncü taraf betikler) Sorunlar sekmesinden inceleyin; bilinçli olarak yavaşsa izlemenin zaman aşımı alarm ayarını gözden geçirin."),
            Map.entry("MIXED_CONTENT", "Kaynak adreslerini https:// ile güncelleyin ya da göreli adres kullanın."),
            Map.entry("RDAP_NOT_FOUND", "Alan adının hâlâ kayıtlı olduğunu kayıt firmasından kontrol edin ve izlenen adın kayıtlı alan adı (ör. example.com) olduğundan emin olun."),
            Map.entry("RDAP_UNAVAILABLE", "Geçici bir sorun olabilir; sonraki kontrolü bekleyin. Sorun sürüyorsa vekil ve güven ayarlarını kontrol edin ya da Sorun Tanıla aracını çalıştırın."),
            Map.entry("RDAP_RATE_LIMITED", "Aynı kayıt sunucusunu kullanan çok sayıda alan adı izleniyorsa kontrol aralığını uzatın; sorun sürerse bir süre bekleyin."),
            Map.entry("WHOIS_UNAVAILABLE", "WHOIS kaynağının (port 43 ya da web WHOIS) uygulamanın ağından erişilebilir olduğunu kontrol edin; vekil yalnız 443/80 portlarını geçiriyorsa güvenlik duvarı izni gerekir."),
            Map.entry("NO_PUBLIC_REGISTRY", "Genel yöneticiden WHOIS kaynaklarını (ör. .tr için web WHOIS; Ayarlar → Genel → İzleme Alarmları) açmasını isteyin."),
            Map.entry("REGISTRY_NO_EXPIRY", "Kayıt sunucusunun yanıtını Domain Kaydı sekmesinden inceleyin; bitiş tarihini kayıt firmasından teyit edin."),
            Map.entry("SCRIPT_CHECK_FAILED", "Adımlar listesinde düşen check'i ve adımını bulun; hedef uygulamanın o adımdaki yanıtını kontrol edin. Uygulama bilinçli olarak değiştiyse betikteki beklentiyi güncelleyin."),
            Map.entry("SCRIPT_THRESHOLD_FAILED", "Eşikler listesinde düşen eşiği bulun; yavaşlığın kaynağını hedef sistemde araştırın. Eşik gerçekçi değilse betikteki değeri gözden geçirin."),
            Map.entry("SCRIPT_EXCEPTION", "Teknik ayrıntıdaki hata satırını ve satır numarasını inceleyin; betiği düzeltip formdaki Test ile deneyin."),
            Map.entry("SCRIPT_ABORTED", "Betikte testi durduran koşulu ve iletisini inceleyin; hedefte o koşula yol açan durumu kontrol edin."),
            Map.entry("SCRIPT_NO_CHECKS", "Her önemli isteğin ardından check() ile durum ve içeriği doğrulayın; şablon kütüphanesindeki örneklere bakın."),
            Map.entry("SCRIPT_PROCESS_TIMEOUT", "İsteklere süreç bütçesinden kısa açık bir zaman aşımı verin (ör. { timeout: '20s' }) ve takılan adımın hedefini kontrol edin; gerekiyorsa izlemenin zaman aşımını artırın."),
            Map.entry("SCRIPT_INTERRUPTED", "Tek seferlikse işlem gerekmez. Sık görülüyorsa uygulamanın yeniden başlama sebebini sistem yöneticisine iletin."),
            Map.entry("SCRIPT_FILE_READ_BLOCKED", "Veriyi ortam değişkeniyle (__ENV) ya da betiğin içinde verin ve dosya erişimini kaldırın."),
            Map.entry("K6_UNAVAILABLE", "Sistem yöneticisine iletin: Ayarlar → Platform → k6 motoru sayfasından etkin ikiliyi denetleyin."),
            Map.entry("UNKNOWN", "Teknik ayrıntıdaki hata metnini inceleyin; sorun sürüyorsa izlemeyi yeniden kontrol edin ya da sistem yöneticisine iletin."));

    static final Map<String, String> FIX_EN = Map.ofEntries(
            Map.entry("SSRF_BLOCKED", "Check that the target address is correct. If an internal or loopback address must be monitored, ask a global administrator to review the target permissions (Settings → General → Monitoring Alerts)."),
            Map.entry("CONFIG_ERROR", "Edit the monitor and enter the full, valid target (for example https://www.example.com/ or server.example.com)."),
            Map.entry("ICMP_UNAVAILABLE", "Ask the platform team to allow ICMP for the environment the application runs in, or use a Port or HTTP monitor for this target."),
            Map.entry("DNS_NXDOMAIN", "Check the spelling of the name, that the record exists in the DNS zone and that the domain registration has not expired. For newly added records, wait for propagation to finish."),
            Map.entry("DNS_SERVFAIL", "Check that the authoritative name servers (NS) of the domain are working and that the DNSSEC signatures are valid. If the problem persists, contact the DNS provider."),
            Map.entry("DNS_REFUSED", "Check that the DNS resolver used by the application serves this domain (internal or external zone)."),
            Map.entry("DNS_TIMEOUT", "Check that the resolver is reachable and that the firewall allows DNS traffic (UDP/TCP 53). If it keeps happening, ask a global administrator to raise the DNS query timeout (Settings → General)."),
            Map.entry("DNS_NO_ANSWER", "Check that a {record} record is defined in the DNS zone. If the record was removed on purpose, update the record type of the monitor."),
            Map.entry("DNS_RESOLVE", "Check the spelling of the name and that the DNS record exists. If the name only resolves on the internal network, review the DNS server used by the application or the proxy setting of the monitor."),
            Map.entry("CONNECT_REFUSED", "Check that the service is running and listening on the right port. If it is up, check the firewall or load balancer rules."),
            Map.entry("CONNECT_TIMEOUT", "Check that the target is up and that firewalls on the way allow this connection. If the target is only reachable through the proxy, turn on the proxy setting of the monitor."),
            Map.entry("HOST_UNREACHABLE", "Check with the network team that the target address is correct and that it is routed from the network the application runs in."),
            Map.entry("PROXY_REFUSED", "If the target port is not one the proxy allows, turn off the proxy setting of the monitor or ask the proxy administrator to allow this port."),
            Map.entry("PROXY_ERROR", "Check the proxy settings (address, port, credentials) and that the proxy is up. If the target is reachable directly, try turning off the proxy setting of the monitor."),
            Map.entry("TLS_HANDSHAKE", "Check the TLS versions and cipher suites the server supports. If a WAF or load balancer sits in front, make sure it does not block the check requests."),
            Map.entry("TLS_TRUST", "Check that the server sends the full chain, intermediates included. If corporate SSL inspection is used, ask a global administrator to add its root certificate to the trusted CA bundle (Settings → General → Security)."),
            Map.entry("TLS_HOSTNAME", "Renew the certificate so that it also covers this name, or check that the right certificate is bound to this address (SNI, load balancer)."),
            Map.entry("READ_TIMEOUT", "Look at the load on the server and the application logs. If the service is normally slow, raise the timeout of the monitor."),
            Map.entry("CONNECTION_RESET", "Check the server logs and the firewall or WAF rules on the way. If it happens now and then, check the connection limits of the server."),
            Map.entry("PROTOCOL_ERROR", "Check that the port belongs to the right service and that the check type (TCP, TLS, HTTP, BANNER) suits this service."),
            Map.entry("HTTP_STATUS", "For 4xx responses check the address and access rights; for 5xx responses check the application and server logs. If the status is intended, update the expected status of the monitor."),
            Map.entry("BODY_ASSERTION", "Compare the path and expected value in the raw error text with the service’s current response; if the response format changed on purpose, update the monitor’s JSON validation or API rules."),
            Map.entry("REDIRECT_LIMIT", "Check the redirect rules (http→https, www, sign-in redirects) and point the monitor straight at the final page."),
            Map.entry("BANNER_MISMATCH", "Check that the right service runs on the port and that the expected text is still current. If the service waits for data first, fill in the “data to send” field of the monitor."),
            Map.entry("UDP_NO_REPLY", "Check that the service answers this kind of request; if needed, put a request the service will answer in the “data to send” field of the monitor."),
            Map.entry("ICMP_NO_REPLY", "Check that the target is up. If the target deliberately does not answer ICMP, use a Port or HTTP monitor instead of ping."),
            Map.entry("RESOURCES_BROKEN", "See which resources are broken on the Issues tab; fix the broken addresses or remove them from the page."),
            Map.entry("RESOURCES_TIMEOUT", "Look at the slow resources (often third-party scripts) on the Issues tab; if they are slow on purpose, review the timeout alert setting of the monitor."),
            Map.entry("MIXED_CONTENT", "Update the resource addresses to https:// or use relative addresses."),
            Map.entry("RDAP_NOT_FOUND", "Check with the registrar that the domain is still registered, and make sure the monitored name is the registered domain (for example example.com)."),
            Map.entry("RDAP_UNAVAILABLE", "This may be temporary; wait for the next check. If it persists, check the proxy and trust settings or run the Diagnose tool."),
            Map.entry("RDAP_RATE_LIMITED", "If many domains on the same registry are monitored, lengthen the check interval; if it persists, wait a while."),
            Map.entry("WHOIS_UNAVAILABLE", "Check that the WHOIS source (port 43 or web WHOIS) is reachable from the application network; if the proxy only passes ports 443/80, a firewall opening is needed."),
            Map.entry("NO_PUBLIC_REGISTRY", "Ask a global administrator to turn on the WHOIS sources (for example web WHOIS for .tr; Settings → General → Monitoring Alerts)."),
            Map.entry("REGISTRY_NO_EXPIRY", "Look at the registry answer on the Registration tab and confirm the expiry date with the registrar."),
            Map.entry("SCRIPT_CHECK_FAILED", "Find the failed check and its step in the steps list and check the target application's response at that step. If the application changed on purpose, update the expectation in the script."),
            Map.entry("SCRIPT_THRESHOLD_FAILED", "Find the failed threshold in the thresholds list and look for the cause of the slowness in the target system. If the threshold is unrealistic, review the value in the script."),
            Map.entry("SCRIPT_EXCEPTION", "Read the error line and line number in the technical detail, fix the script and try it with Test in the form."),
            Map.entry("SCRIPT_ABORTED", "Look at the condition and message that stop the test in the script, and check the state of the target that triggers it."),
            Map.entry("SCRIPT_NO_CHECKS", "Verify the status and content with check() after every important request; see the examples in the template library."),
            Map.entry("SCRIPT_PROCESS_TIMEOUT", "Give the requests an explicit timeout shorter than the process budget (for example { timeout: '20s' }) and check the target of the step that got stuck; raise the monitor's timeout if needed."),
            Map.entry("SCRIPT_INTERRUPTED", "No action is needed if it happened once. If it happens often, pass the reason for the restarts on to the system administrator."),
            Map.entry("SCRIPT_FILE_READ_BLOCKED", "Pass the data as an environment variable (__ENV) or inside the script and remove the file access."),
            Map.entry("K6_UNAVAILABLE", "Pass it on to the system administrator: check the active binary on Settings → Platform → k6 engine."),
            Map.entry("UNKNOWN", "Read the error text in the technical detail; if it persists, run the check again or pass it on to the system administrator."));

    static final Map<String, String> PHASE_TR = Map.ofEntries(
            Map.entry("POLICY", "Ön kontrol (istek gönderilmedi)"),
            Map.entry("DNS", "Ad çözümleme (DNS)"),
            Map.entry("CONNECT", "Bağlantı (TCP / vekil)"),
            Map.entry("TLS", "TLS el sıkışması"),
            Map.entry("REQUEST", "İstek"),
            Map.entry("RESPONSE", "Yanıt"),
            Map.entry("ICMP", "Ping (ICMP)"),
            Map.entry("CONTENT", "Sayfa içeriği"),
            Map.entry("REGISTRY", "Alan adı kaydı (RDAP / WHOIS)"),
            Map.entry("SCRIPT", "Senaryo (k6 betiği)"));

    static final Map<String, String> PHASE_EN = Map.ofEntries(
            Map.entry("POLICY", "Pre-check (no request sent)"),
            Map.entry("DNS", "Name resolution (DNS)"),
            Map.entry("CONNECT", "Connection (TCP / proxy)"),
            Map.entry("TLS", "TLS handshake"),
            Map.entry("REQUEST", "Request"),
            Map.entry("RESPONSE", "Response"),
            Map.entry("ICMP", "Ping (ICMP)"),
            Map.entry("CONTENT", "Page content"),
            Map.entry("REGISTRY", "Domain registration (RDAP / WHOIS)"),
            Map.entry("SCRIPT", "Scenario (k6 script)"));

}
