package com.sitemonitor.config;

import com.sitemonitor.service.ClientIpResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Logs all incoming HTTP requests at DEBUG level: timing, method, URI, query,
 * client IP, headers (sensitive redacted), request body, response status,
 * response body, total duration.
 *
 * Skipped paths: /health, static assets — too noisy.
 * Sensitive headers redacted: Authorization, Cookie, etc.
 * Sensitive body fields masked: password, token, etc.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 10)
@Slf4j
public class RequestLoggingFilter extends OncePerRequestFilter {

    // required=false: @WebMvcTest filtreyi yükler ama bu @Component'i sağlamaz → null'da fallback.
    @Autowired(required = false)
    private ClientIpResolver clientIpResolver;

    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "cookie", "set-cookie",
            "x-csrf-token", "x-auth-token", "x-api-key",
            "x-access-token", "x-refresh-token",
            "proxy-authorization",
            // Nabız izleme (2026-11-26): işin anahtarı — asla günlüğe yazılmaz
            "x-heartbeat-key"
    );

    /**
     * Sensitive field-name token. Used inside three regex patterns:
     * - JSON body:  "<field>" : "value"        → value masked
     * - Form body:  <field>=value              → value masked
     * - URL query:  ?<field>=value             → value masked
     *
     * Covers EN + TR variations of password, secrets, tokens, keys,
     * service passwords (SMTP/DB/mail/proxy), PIN/OTP, session IDs,
     * private keys, client secrets.
     */
    private static final String SENSITIVE_FIELD_NAMES =
            // Generic passwords (EN + TR)
            "password|passwd|pwd|pass|parola|sifre|" +
            // Password variations
            "old_password|new_password|current_password|confirm_password|password_confirmation|" +
            "oldPassword|newPassword|currentPassword|confirmPassword|passwordConfirmation|" +
            "old_pass|new_pass|currentPass|oldPass|newPass|" +
            // Service passwords
            "smtp_pass|smtpPass|smtp_password|smtpPassword|" +
            "db_password|dbPassword|db_pass|dbPass|" +
            "mail_password|mailPassword|mail_pass|mailPass|" +
            "proxy_password|proxyPassword|proxy_pass|proxyPass|" +
            "ldap_password|ldapPassword|" +
            // İzleme formlarının write-only sırları (HTTP / Sayfa Hızı: Basic auth parolası; özel başlıklar
            // Authorization / X-Api-Key taşır) — 2026-10-01
            "basicAuthPass|basic_auth_pass|customHeaders|custom_headers|" +
            // Tokens, bearer
            "token|access_token|accessToken|refresh_token|refreshToken|" +
            "auth_token|authToken|bearer|bearer_token|bearerToken|" +
            "csrf|csrf_token|csrfToken|xsrf_token|xsrfToken|" +
            // Secrets, API keys
            "secret|secret_key|secretKey|api_key|apiKey|api_secret|apiSecret|" +
            "client_secret|clientSecret|client_id|clientId|" +
            "private_key|privateKey|encryption_key|encryptionKey|" +
            // Session / cookies (in body)
            "session_id|sessionId|jsessionid|sid|" +
            // PINs / OTPs / verification codes
            "pin|pin_code|pinCode|otp|otp_code|otpCode|verification_code|verificationCode|" +
            "mfa_code|mfaCode|two_factor|twoFactor|" +
            // Teams / Slack webhook adresi — URL'nin kendisi taşıyıcı sırdır (2026-10-22, hata avı AUTH-12): eskalasyon kişisi,
            // bildirim grubu ve takım uçlarının gövdelerinde düz yazılıyordu.
            "webhook_url|webhookUrl|url_secret|urlSecret";

    /**
     * Hassas JSON anahtarının değer ÖNCESİ kısmı — açılış tırnağına kadar. DEĞERİN kendisi düzenli ifadeyle DEĞİL
     * {@link #maskJsonStringValues} ile doğrusal taranır (2026-10-22, hata avı AUTH-12): eski "[^"]*" deseni JSON kaçışlı
     * tırnakta erken bitiyor, parolanın tırnaktan sonrası günlüğe düşüyordu; kapanmamış (kırpılmış) değeri hiç maskelemiyordu.
     * Kaçışı tanıyan bir grup döngüsü Java'da tekrar başına özyineler (64 KB'lik gövdede yığın taşması) — güvenilmeyen
     * veride grup döngüsü yok, doğrusal tarama.
     */
    private static final Pattern SENSITIVE_JSON_FIELDS = Pattern.compile(
            "(?i)(\"(?:" + SENSITIVE_FIELD_NAMES + ")\"\\s*:\\s*)\""
    );

    /**
     * SON EKİ hassas olan JSON anahtarları (2026-10-12): {@code bind_password}, {@code admin_password},
     * {@code webhook_secret}, {@code push_token} … tam ad listesinde yoktu ve TRACE günlüğüne düz düşüyordu. Önek SINIRLI
     * ({@code {0,64}}, desen {@code "} ile başlar) — doğrusal tarama, geri izleme patlaması yok.
     */
    private static final Pattern SENSITIVE_JSON_SUFFIX_FIELDS = Pattern.compile(
            "(?i)(\"[A-Za-z0-9_\\-]{0,64}(?:password|passwd|secret|token|api_key|apikey|private_key)\"\\s*:\\s*)\""
    );

    private static final Pattern SENSITIVE_FORM_FIELDS = Pattern.compile(
            "(?i)((?:^|&)(?:" + SENSITIVE_FIELD_NAMES + ")=)[^&]*"
    );

    private static final Pattern SENSITIVE_QUERY_FIELDS = Pattern.compile(
            "(?i)([?&](?:" + SENSITIVE_FIELD_NAMES + ")=)[^&]*"
    );

    /**
     * Gövdesi (istek VE yanıt) HİÇ loglanmayan uçlar (2026-09-28). Alan adı maskesi burada yetmez: Anahtar
     * Çözümleme isteği {@code {"key":"…"}}, yanıtı {@code {"data":[{"value":"<düz parola>"}]}} taşır — {@code key}
     * ve {@code value} genel adlardır, maske listesine eklemek her ayar/istatistik logunu körleştirirdi. Bu uçlarda
     * TRACE açıkken bile ne aday anahtar ne de çözülen parola log'a düşer (ekrandaki "loglanmaz" sözü buna dayanır).
     */
    // Kodla giriş (2026-10-02): doğrulama isteği tek kullanımlık kodu `code` alanında taşır — genel bir ad (maske listesine
    // eklemek her `code`/`error_code` logunu körleştirirdi). Kod HİÇBİR log'a düşmez sözü bu uçlarda da tutulsun.
    // Manuel sertifika yükleme (2026-10-06): gövde dosya parolası + anahtar deposu/özel anahtar içerebilir — HİÇ loglanmaz.
    // Önek eğik çizgisiz: koleksiyon ucu (POST /api/manual-certs) da kapsansın.
    // 2026-10-12: LDAP ayarları (bağlama parolası, test bağlaması, öznitelik görüntüleyici), betikli izleme (env DEĞERLERİ
    // serbest adlı sırlardır — ad listesiyle maskelenemez) ve kişisel push ayarları (ağ geçidi URL'si / başlıkları jeton
    // taşır) da gövdesiz loglanır.
    private static final List<String> BODY_NEVER_LOGGED = List.of("/api/admin/secret-tools/", "/api/login/otp/",
            "/api/manual-certs", "/api/admin/ldap", "/api/monitoring/scripted", "/api/admin/user-push",
            // Veritabanı sorgu izlemesi (2026-10-31): bağlantı gövdesi PAROLA, izleme gövdesi sorgu metni taşır (bağlantılar /
            // şablonlar / deneme uçları aynı önekin altında)
            "/api/monitoring/dbquery",
            // Nabız izleme (2026-11-26): oluşturma / anahtar yenileme yanıtı anahtarı BİR KEZ taşır; genel sinyal ucunun
            // gövdesi işin serbest iletisidir (maskeli saklanır, ham hâli günlüğe yazılmaz)
            "/api/monitoring/heartbeat", "/api/public/heartbeat",
            // İzleme CSV dışa / içe aktarımı (2026-11-19): k6 betikleri, SQL ve dosyanın tamamı gövdede gider
            "/api/monitoring/csv",
            // Kanal notları (2026-11-20): istek / yanıt gövdesi takımın serbest metnidir ("veriyi nereden / nasıl alıyorum" —
            // adres, hesap adı, adım içerebilir); görsel ucunun yanıtı ham bayttır. Hiçbiri günlüğe yazılmaz
            "/api/tech-error-reports/channel-notes",
            // Nöbet rutinleri (2026-11-26): şablon bağlantıları (sorgu dizesinde belirteç olabilir), notlar ve sorun metinleri
            // serbest metindir; sorun görseli yanıtı ham bayttır — hiçbiri günlüğe yazılmaz
            "/api/oncall-routines",
            // Hatırlatmalar (2026-12-24 prod kapısı): kişisel hatırlatmanın başlığı / notu / adresi YALNIZ sahibinindir;
            // takım hatırlatmasının notu serbest metindir; görsel yanıtı ham bayttır — hiçbiri günlüğe yazılmaz
            "/api/reminders",
            // SQL Playground (2026-11-13): sorgu sonucu satırları (hassas tablolar dahil), parametre DEĞERLERİ ve dışa
            // aktarım dosyası taşır — parametre değeri hiçbir günlüğe yazılmaz
            "/api/admin/sql",
            // Genel ayarlar katalogu ham değerleri genel "value" anahtarıyla taşır (push ağ geçidi URL'si jeton içerir)
            "/api/admin/general/settings",
            // Prometheus kazıması: /metrics/sitemonitor bütün izleme envanterini taşır (2026-10-18). shouldSkip ham URI'ye
            // bakar; ";x=1" yol parametresi ya da yüzde kodlaması (/%6Detrics/…) onu atlatıp denetleyiciye ulaşabilir —
            // bu normalleştiren kontrol de gövdeyi asla yazmaz.
            "/metrics");
    static final String BODY_OMITTED = "[omitted: sensitive endpoint]";

    private static final int MAX_BODY_LOG = 2000;
    // Yanıt gövdesinden loglama için yakalanacak azami bayt. truncate() zaten MAX_BODY_LOG
    // karaktere kısar; bu kadar yakalama yeter, gerisi atılır (bellek koruması).
    private static final int CAPTURE_CAP = 8 * 1024;

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {

        if (!log.isTraceEnabled() || shouldSkip(req)) {
            chain.doFilter(req, resp);
            return;
        }

        // Spring Framework 7: ContentCachingRequestWrapper artık zorunlu bir cache limiti ister.
        // Sadece TRACE log'da çalışırız ve gövdeyi zaten truncate ederiz → 64 KB fazlasıyla yeter.
        ContentCachingRequestWrapper wReq = new ContentCachingRequestWrapper(req, 64 * 1024);
        // Yanıtı TEE'leriz: baytlar gerçek çıkışa doğrudan akar (Tomcat gzip sıkıştırması ve
        // Content-Length aynen çalışır), aynı anda loglama için sınırlı bir tampona kopyalanır.
        // Buffer-and-replay (ContentCachingResponseWrapper.copyBodyToResponse) KULLANMAYIZ; o yöntem
        // sıkıştırılmamış uzunlukla Content-Length yazıp connector gzip'iyle çakışıyor ve TRACE'te
        // yanıtı bozup beyaz ekrana yol açıyordu.
        TeeResponseWrapper wResp = new TeeResponseWrapper(resp, CAPTURE_CAP);
        long start = System.currentTimeMillis();
        String query = req.getQueryString();
        String fullUri = req.getRequestURI() + (query != null ? "?" + sanitizeQuery(query) : "");

        log.trace(">>> {} {} from {} | headers={}",
                req.getMethod(), fullUri, clientIp(req), sanitizedHeaders(req));

        try {
            chain.doFilter(wReq, wResp);
        } finally {
            // Writer buffer'ındaki son baytları tee'ye (gerçek çıkış + capture) it ki loglanan
            // gövde eksik kalmasın. Content-Length'e DOKUNMAYIZ; gövde gerçek yanıta zaten yazıldı.
            try { wResp.flushBuffer(); } catch (Exception ignore) { /* yanıt kapanmış olabilir */ }
            long durationMs = System.currentTimeMillis() - start;
            boolean omit = bodyNeverLogged(req);
            String reqBody  = omit ? BODY_OMITTED : redact(bodyOf(wReq.getContentAsByteArray()));
            String respBody = omit ? BODY_OMITTED : redact(bodyOf(wResp.getCaptured()));
            log.trace("<<< {} {} -> {} ({} ms) | reqBody={} | respBody={}",
                    req.getMethod(), fullUri, wResp.getStatus(), durationMs,
                    truncate(reqBody), truncate(respBody));
        }
    }

    /**
     * Yol parametresi (;jsessionid=…), çift eğik çizgi, harf farkı ve YÜZDE KODLAMASI (%2D, %73…; konteyner çözüp aynı
     * uca yönlendirir) eşleşmeyi atlatamasın — regresyon taraması 2026-09-28b B2. Ham URI ve iki tur çözülmüş biçimi
     * denenir; biri eşleşirse gövde atlanır (şüphede atla).
     */
    static boolean bodyNeverLogged(HttpServletRequest req) {
        String uri = req.getRequestURI();
        if (uri == null) return false;
        String once = percentDecode(uri);
        for (String candidate : new String[] { uri, once, percentDecode(once) }) {
            String norm = candidate.replaceAll(";[^/]*", "").replaceAll("/{2,}", "/").toLowerCase(Locale.ROOT);
            if (BODY_NEVER_LOGGED.stream().anyMatch(norm::startsWith)) return true;
            if (resourceScanImagePath(norm)) return true;
            if (incidentImportPath(norm)) return true;
        }
        return false;
    }

    /**
     * Kaynak analizi görsel uçları (2026-11-14): {@code /api/monitoring/page/{id}/resource-scans/{scanId}/image} yanıtı ham
     * GÖRSEL baytıdır (metin olarak günlüğe basılmaz), isteği ve {@code …/image-projection} gövdesi izlenen sitenin nesne
     * adreslerini taşır. Kimlikler yolun ortasında olduğu için önek listesine yazılamaz — düzenli ifadesiz, doğrusal denetim.
     */
    private static boolean resourceScanImagePath(String norm) {
        // Sayfa Hızı → görsel aracı köprüsü (2026-11-15): /api/monitoring/pagespeed/{id}/image — yanıt ham görsel baytı
        if (norm.startsWith("/api/monitoring/pagespeed/") && norm.endsWith("/image")) return true;
        if (!norm.startsWith("/api/monitoring/page/")) return false;
        int scans = norm.indexOf("/resource-scans/");
        return scans >= 0 && norm.indexOf("/image", scans) >= 0;
    }

    /**
     * Olay kaydı → teknik hata raporu içe alma uçları (2026-11-20): {@code /api/tech-error-reports/…/incident-…} (adaylar,
     * önizleme, içe alma, bağ senkronu / yenileme / koparma, kullanım). Gövdeler olay kaydının serbest metnini (kök neden,
     * iş etkisi, çözüm adımları) ve raporun tüm değerlerini taşır — günlüğe yazılmaz. Kimlik yolun ortasında: doğrusal denetim.
     */
    private static boolean incidentImportPath(String norm) {
        return norm.startsWith("/api/tech-error-reports/") && norm.indexOf("/incident-", "/api/tech-error-reports".length()) >= 0;
    }

    private static String percentDecode(String s) {
        try {
            // '+' yolda boşluk değildir — URLDecoder'ın form davranışına karşı koru
            return java.net.URLDecoder.decode(s.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;   // bozuk kodlama → ham biçimle devam
        }
    }

    private boolean shouldSkip(HttpServletRequest req) {
        String uri = req.getRequestURI();
        if (uri == null) return false;
        // /metrics ve /metrics/sitemonitor: Prometheus kazıması (her 15–60 sn) — iş ölçümleri yanıtı envanteri taşır,
        // günlüğe hiç yazılmaz (2026-10-18)
        return uri.equals("/health") || uri.equals("/favicon.ico") || uri.equals("/metrics") || uri.startsWith("/metrics/")
                || uri.startsWith("/assets/") || uri.startsWith("/static/")
                || uri.endsWith(".js") || uri.endsWith(".css") || uri.endsWith(".map")
                || uri.endsWith(".png") || uri.endsWith(".svg") || uri.endsWith(".woff2")
                || uri.endsWith(".ico");
    }

    private static final String MASK = "*******";

    private String sanitizedHeaders(HttpServletRequest req) {
        Map<String, String> map = new LinkedHashMap<>();
        Enumeration<String> names = req.getHeaderNames();
        if (names == null) return "{}";
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            String value = SENSITIVE_HEADERS.contains(name.toLowerCase())
                    ? MASK
                    : req.getHeader(name);
            // Log injection (CWE-117): header değerindeki CR/LF'i temizle (sahte log satırı enjekte edilmesin).
            if (value != null) value = value.replaceAll("[\\r\\n]", " ");
            map.put(name, value);
        }
        return map.toString();
    }

    private String bodyOf(byte[] buf) {
        if (buf == null || buf.length == 0) return "";
        return new String(buf, StandardCharsets.UTF_8);
    }

    /**
     * Serbest metindeki (JSON / form gövdesi) hassas alan DEĞERLERİNİ bu filtrenin AYNI desenleriyle maskeler —
     * HTTP uçtan uca tanılamasının yanıt gövdesi önizlemesi için (2026-10-02). Filtrenin kendi log yolu
     * ({@link #redact}) DEĞİŞMEDİ; bu yalnız aynı desenleri dışarıya açan saf yardımcıdır.
     */
    public static String redactSensitiveFields(String text) {
        if (text == null || text.isEmpty()) return text;
        String redacted = maskJsonStringValues(text, SENSITIVE_JSON_FIELDS);
        redacted = maskJsonStringValues(redacted, SENSITIVE_JSON_SUFFIX_FIELDS);
        return SENSITIVE_FORM_FIELDS.matcher(redacted).replaceAll("$1" + MASK);
    }

    private String redact(String body) {
        if (body == null || body.isEmpty()) return body;
        // JSON: "field":"value" — tam ad listesi, sonra hassas son ekli anahtarlar (bind_password, webhook_secret …)
        String redacted = maskJsonStringValues(body, SENSITIVE_JSON_FIELDS);
        redacted = maskJsonStringValues(redacted, SENSITIVE_JSON_SUFFIX_FIELDS);
        // Form: field=value&...
        redacted = SENSITIVE_FORM_FIELDS.matcher(redacted).replaceAll("$1" + MASK);
        return redacted;
    }

    /**
     * {@code keyPrefix} (açılış tırnağıyla biten anahtar deseni) her eşleştiğinde ardından gelen JSON DİZE değerini —
     * kaçışlı karakterler dâhil, kapanış tırnağına kadar — {@link #MASK} ile değiştirir. Kapanış yoksa (kırpılmış gövde)
     * metnin sonuna kadar maskeler. Doğrusal: her karakter bir kez taranır, düzenli ifade değere girmez.
     */
    static String maskJsonStringValues(String text, Pattern keyPrefix) {
        if (text == null || text.isEmpty()) return text;
        java.util.regex.Matcher m = keyPrefix.matcher(text);
        StringBuilder out = null;
        int last = 0;
        int from = 0;
        while (from < text.length() && m.find(from)) {
            int valueStart = m.end();
            int end = text.length();
            for (int i = valueStart; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\\') { i++; continue; }   // kaçışlı karakter değeri bitirmez
                if (c == '"') { end = i + 1; break; }
            }
            if (out == null) out = new StringBuilder(text.length());
            out.append(text, last, valueStart).append(MASK).append('"');
            last = end;
            from = end;
        }
        if (out == null) return text;
        out.append(text, last, text.length());
        return out.toString();
    }

    private String sanitizeQuery(String query) {
        if (query == null || query.isEmpty()) return query;
        return SENSITIVE_QUERY_FIELDS.matcher("?" + query).replaceAll("$1" + MASK).substring(1);
    }

    private String truncate(String s) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() <= MAX_BODY_LOG ? s : s.substring(0, MAX_BODY_LOG) + "...[truncated]";
    }

    private String clientIp(HttpServletRequest req) {
        if (clientIpResolver != null) return clientIpResolver.resolve(req);
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) return xff.split(",")[0].trim();
        return req.getRemoteAddr();
    }

    /**
     * Yanıtı TEE'leyen wrapper: gerçek çıkışa normal yazar (sıkıştırma/Content-Length aynen çalışır),
     * aynı anda loglama için sınırlı bir tampona kopyalar. getOutputStream/getWriter tek seferlik ve
     * birbirini dışlar (servlet sözleşmesi). copyBodyToResponse YOKtur — replay yapılmaz.
     */
    private static final class TeeResponseWrapper extends HttpServletResponseWrapper {
        private final ByteArrayOutputStream capture = new ByteArrayOutputStream();
        private final int cap;
        private TeeServletOutputStream tee;
        private PrintWriter writer;

        TeeResponseWrapper(HttpServletResponse response, int cap) {
            super(response);
            this.cap = cap;
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            if (writer != null) {
                throw new IllegalStateException("getWriter() already called on this response");
            }
            if (tee == null) {
                tee = new TeeServletOutputStream(getResponse().getOutputStream(), capture, cap);
            }
            return tee;
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (tee != null) {
                throw new IllegalStateException("getOutputStream() already called on this response");
            }
            if (writer == null) {
                String enc = getCharacterEncoding();
                TeeServletOutputStream out =
                        new TeeServletOutputStream(getResponse().getOutputStream(), capture, cap);
                this.tee = out;
                writer = new PrintWriter(new OutputStreamWriter(
                        out, enc != null ? enc : StandardCharsets.UTF_8.name()));
            }
            return writer;
        }

        @Override
        public void flushBuffer() throws IOException {
            if (writer != null) writer.flush();
            if (tee != null) tee.flush();
            super.flushBuffer();
        }

        byte[] getCaptured() {
            return capture.toByteArray();
        }
    }

    /**
     * Tüm yazımları gerçek {@code delegate}'e geçirir; bir yandan {@code capture}'a (cap'e kadar)
     * kopyalar. flush/close yalnız delegate'e gider — capture açık kalır, sonradan okunur.
     */
    private static final class TeeServletOutputStream extends ServletOutputStream {
        private final ServletOutputStream delegate;
        private final ByteArrayOutputStream capture;
        private final int cap;

        TeeServletOutputStream(ServletOutputStream delegate, ByteArrayOutputStream capture, int cap) {
            this.delegate = delegate;
            this.capture = capture;
            this.cap = cap;
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            if (capture.size() < cap) capture.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            int remaining = cap - capture.size();
            if (remaining > 0) capture.write(b, off, Math.min(len, remaining));
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setWriteListener(WriteListener writeListener) {
            delegate.setWriteListener(writeListener);
        }
    }
}
