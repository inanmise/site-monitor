package com.sitemonitor.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RequestLoggingFilter TRACE davranışı. Kritik regresyon: TRACE açıkken yanıt gövdesi loglanırken
 * gerçek yanıt BOZULMAMALI (eski ContentCachingResponseWrapper + copyBodyToResponse, server.compression
 * ile çakışıp gövdeyi bozuyor → beyaz ekrandı). Tee-stream gövdeyi gerçek çıkışa olduğu gibi geçirir.
 */
class RequestLoggingFilterTest {

    private RequestLoggingFilter filter;
    private Logger logbackLogger;
    private ListAppender<ILoggingEvent> appender;
    private Level original;

    @BeforeEach
    void setUp() {
        filter = new RequestLoggingFilter();
        logbackLogger = (Logger) LoggerFactory.getLogger(RequestLoggingFilter.class);
        original = logbackLogger.getLevel();
        appender = new ListAppender<>();
        appender.start();
        logbackLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logbackLogger.detachAppender(appender);
        logbackLogger.setLevel(original);
    }

    @Test
    @DisplayName("TRACE: büyük yanıt gövdesi TAM ve bozulmadan teslim edilir; log truncate edilir")
    void trace_largeBody_deliveredIntact_andLogTruncated() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/certificates");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        byte[] big = new byte[20_000];
        java.util.Arrays.fill(big, (byte) 'A'); // 20 KB — capture cap (8 KB) ve log truncate (2000) üstü

        FilterChain chain = (request, response) -> {
            ((HttpServletResponse) response).setStatus(200);
            response.getOutputStream().write(big);
        };

        filter.doFilter(req, resp, chain);

        // Gerçek yanıt BOZULMADAN tam gelmeli (tee delegate'e her baytı geçirir)
        assertThat(resp.getContentAsByteArray()).hasSize(20_000).containsOnly((byte) 'A');
        assertThat(resp.getStatus()).isEqualTo(200);

        // respBody loglanır ama truncate edilir (büyük gövde belleği/log'u şişirmez)
        String logged = lastResponseLogLine();
        assertThat(logged).contains("respBody=").contains("[truncated]");
    }

    @Test
    @DisplayName("TRACE: getWriter() yolu da tee'lenir — metin gerçek yanıta tam yazılır")
    void trace_writerPath_deliveredIntact() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/stats");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());

        String payload = "{\"ok\":true,\"items\":[1,2,3]}";
        FilterChain chain = (request, response) -> {
            ((HttpServletResponse) response).setStatus(200);
            response.getWriter().write(payload);
        };

        filter.doFilter(req, resp, chain);

        assertThat(resp.getContentAsString()).isEqualTo(payload);
        assertThat(resp.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("TRACE: yanıt gövdesi gerçek yanıtta maskelenmez — redaction yalnız log'a aittir")
    void trace_bodyNotMutated_onlyLogRedacted() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/login");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        String body = "{\"token\":\"super-secret-value\"}";
        FilterChain chain = (request, response) -> {
            ((HttpServletResponse) response).setStatus(200);
            response.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        };

        filter.doFilter(req, resp, chain);

        // Teslim edilen gövde DEĞİŞMEZ
        assertThat(resp.getContentAsString()).isEqualTo(body);
        // Log'da maskelenir
        assertThat(lastResponseLogLine()).contains("respBody=").doesNotContain("super-secret-value");
    }

    @Test
    @DisplayName("TRACE: Anahtar Çözümleme ucunda aday anahtar ve çözülen parola log'a DÜŞMEZ (gövdeler atlanır)")
    void trace_secretTools_bodiesNeverLogged() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        // Sahte değerler — `key`/`value` alan adları maske listesinde YOK, bu yüzden uç bazlı atlama şart.
        String reqJson = "{\"key\":\"SAHTE-ADAY-ANAHTAR-0000\"}";
        String respJson = "{\"data\":[{\"column\":\"smtp_settings.password_enc\",\"value\":\"SAHTE-DUZ-PAROLA-0000\"}],\"success\":true}";
        for (String uri : new String[] {
                "/api/admin/secret-tools/decrypt",
                "/api/admin/secret-tools/decrypt;jsessionid=ABC",
                "//api/admin/Secret-Tools/decrypt",
                // yüzde kodlaması (konteyner çözüp AYNI uca yönlendirir) — regresyon 2026-09-28b B2
                "/api/admin/secret%2Dtools/decrypt",
                "/api/admin/%73ecret-tools/decrypt",
                "/api%2Fadmin%2Fsecret-tools/decrypt" }) {
            appender.list.clear();
            MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
            req.setContentType("application/json");
            req.setContent(reqJson.getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse resp = new MockHttpServletResponse();

            FilterChain chain = (request, response) -> {
                request.getInputStream().readAllBytes();   // controller @RequestBody okur → önbelleğe girer
                ((HttpServletResponse) response).setStatus(200);
                response.getOutputStream().write(respJson.getBytes(StandardCharsets.UTF_8));
            };

            filter.doFilter(req, resp, chain);

            assertThat(resp.getContentAsString()).as("gerçek yanıt değişmez").isEqualTo(respJson);
            String all = String.join("\n", appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
            assertThat(all).as(uri).contains("<<<").contains(RequestLoggingFilter.BODY_OMITTED)
                    .doesNotContain("SAHTE-ADAY-ANAHTAR-0000").doesNotContain("SAHTE-DUZ-PAROLA-0000");
        }

        // Kontrol: sıradan bir uçta gövde hâlâ loglanır (atlama kapsamı dar)
        appender.list.clear();
        MockHttpServletRequest other = new MockHttpServletRequest("POST", "/api/admin/settings");
        other.setContent("{\"note\":\"gorunur-deger\"}".getBytes(StandardCharsets.UTF_8));
        filter.doFilter(other, new MockHttpServletResponse(), (request, response) -> request.getInputStream().readAllBytes());
        assertThat(lastResponseLogLine()).contains("gorunur-deger").doesNotContain(RequestLoggingFilter.BODY_OMITTED);
    }

    @Test
    @DisplayName("TRACE: izleme formlarının write-only sırları (basicAuthPass, customHeaders) log'a düz DÜŞMEZ")
    void trace_monitorFormSecrets_masked() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        String reqJson = "{\"url\":\"https://gorunur.example.com/\",\"basicAuthPass\":\"SAHTE-PAROLA-1111\","
                + "\"customHeaders\":\"Authorization: Bearer SAHTE-JETON-2222\",\"basic_auth_pass\":\"SAHTE-PAROLA-3333\"}";
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/monitoring/http");
        req.setContentType("application/json");
        req.setContent(reqJson.getBytes(StandardCharsets.UTF_8));
        filter.doFilter(req, new MockHttpServletResponse(), (request, response) -> request.getInputStream().readAllBytes());
        assertThat(lastResponseLogLine()).contains("gorunur.example.com")
                .doesNotContain("SAHTE-PAROLA-1111").doesNotContain("SAHTE-JETON-2222").doesNotContain("SAHTE-PAROLA-3333");
    }

    @Test
    @DisplayName("2026-10-12: son eki parola / sır / jeton olan anahtarlar (bind_password, admin_password, webhook_secret) log'a düz DÜŞMEZ; boolean ve sıradan alan etkilenmez")
    void trace_suffixSecrets_masked() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        String reqJson = "{\"url\":\"https://gorunur.example.com/\",\"bind_password\":\"SAHTE-BAG-1111\","
                + "\"admin_password\":\"SAHTE-YON-2222\",\"webhook_secret\":\"SAHTE-SIR-3333\",\"push_token\":\"SAHTE-JET-4444\","
                + "\"has_password\":true,\"password_set\":\"evet-gorunur\"}";
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/admin/settings");
        req.setContentType("application/json");
        req.setContent(reqJson.getBytes(StandardCharsets.UTF_8));
        filter.doFilter(req, new MockHttpServletResponse(), (request, response) -> request.getInputStream().readAllBytes());
        assertThat(lastResponseLogLine()).contains("gorunur.example.com").contains("\"has_password\":true").contains("evet-gorunur")
                .doesNotContain("SAHTE-BAG-1111").doesNotContain("SAHTE-YON-2222").doesNotContain("SAHTE-SIR-3333")
                .doesNotContain("SAHTE-JET-4444");
        assertThat(RequestLoggingFilter.redactSensitiveFields("{\"smtp_password\":\"SAHTE-5555\"}")).doesNotContain("SAHTE-5555");
    }

    @Test
    @DisplayName("2026-10-12: LDAP ayarları, betikli izleme ve kişisel push ayar uçlarının gövdeleri HİÇ loglanmaz (serbest adlı sırlar)")
    void trace_freeFormSecretEndpoints_bodiesOmitted() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        for (String uri : new String[] { "/api/admin/ldap/settings", "/api/monitoring/scripted/5", "/api/monitoring/scripted/test",
                "/api/admin/user-push/settings" }) {
            appender.list.clear();
            MockHttpServletRequest req = new MockHttpServletRequest("PUT", uri);
            req.setContentType("application/json");
            req.setContent("{\"env\":{\"MUSTERI_API\":\"SAHTE-ENV-6666\"}}".getBytes(StandardCharsets.UTF_8));
            filter.doFilter(req, new MockHttpServletResponse(), (request, response) -> request.getInputStream().readAllBytes());
            assertThat(lastResponseLogLine()).as(uri).contains(RequestLoggingFilter.BODY_OMITTED).doesNotContain("SAHTE-ENV-6666");
        }
    }

    @Test
    @DisplayName("2026-10-19: gizli env değerini gösterme ucunun YANITI (çözülmüş değer) hiçbir biçimde loglanmaz")
    void trace_scriptedSecretReveal_responseNeverLogged() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        for (String uri : new String[] { "/api/monitoring/scripted/7/env/API_TOKEN/reveal",
                "/api/monitoring/scripted;x=1/7/env/API_TOKEN/reveal", "/api//monitoring/Scripted/7/env/API_TOKEN/reveal",
                "/api/%6Donitoring/scripted/7/env/API_TOKEN/reveal" }) {
            appender.list.clear();
            MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (request, response) -> {
                response.setContentType("application/json");
                response.getOutputStream().write("{\"success\":true,\"data\":{\"name\":\"API_TOKEN\",\"value\":\"SAHTE-GIZLI-7777\"}}"
                        .getBytes(StandardCharsets.UTF_8));
            });
            assertThat(resp.getContentAsString()).as(uri).contains("SAHTE-GIZLI-7777");   // yanıt bozulmaz
            String all = appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
            assertThat(all).as(uri).contains(RequestLoggingFilter.BODY_OMITTED).doesNotContain("SAHTE-GIZLI-7777");
        }
    }

    @Test
    @DisplayName("2026-11-14: kaynak analizi görsel uçları — istek gövdesi (nesne adresleri) ve yanıt (ham görsel baytı / projeksiyon) hiçbir biçimde loglanmaz")
    void trace_resourceScanImage_bodiesNeverLogged() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        String requestBody = "{\"url\":\"https://ic.example.test/gorsel/GIZLI-ADRES.png\"}";
        byte[] image = "?PNG-SAHTE-GORSEL-BAYTLARI".getBytes(StandardCharsets.ISO_8859_1);
        image[0] = (byte) 0x89;
        for (String uri : new String[] { "/api/monitoring/page/61/resource-scans/900/image",
                "/api/monitoring/page/61/resource-scans/900/image-projection",
                "/api/monitoring/page;x=1/61/resource-scans/900/image", "/api//monitoring/Page/61/resource-scans/900/image",
                "/api/%6Donitoring/page/61/resource-scans/900/image", "/api/monitoring/page/61/resource-scans/900/%69mage" }) {
            assertThat(RequestLoggingFilter.bodyNeverLogged(new MockHttpServletRequest("POST", uri))).as(uri).isTrue();
            appender.list.clear();
            MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
            req.setContentType("application/json");
            req.setContent(requestBody.getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (request, response) -> {
                request.getInputStream().readAllBytes();
                response.setContentType("image/png");
                response.getOutputStream().write(image);
            });
            assertThat(resp.getContentAsByteArray()).as("yanıt bozulmaz").isEqualTo(image);
            String all = appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
            assertThat(all).as(uri).contains(RequestLoggingFilter.BODY_OMITTED)
                    .doesNotContain("GIZLI-ADRES").doesNotContain("SAHTE-GORSEL");
        }
        // Tarama listesi / tek tarama uçları kapsam dışı (bugünkü davranış)
        assertThat(RequestLoggingFilter.bodyNeverLogged(
                new MockHttpServletRequest("GET", "/api/monitoring/page/61/resource-scans/900"))).isFalse();
        assertThat(RequestLoggingFilter.bodyNeverLogged(
                new MockHttpServletRequest("POST", "/api/monitoring/page/61/resource-scans"))).isFalse();
        assertThat(RequestLoggingFilter.bodyNeverLogged(
                new MockHttpServletRequest("GET", "/api/monitoring/http/61/image"))).isFalse();
    }

    @Test
    @DisplayName("2026-11-20: olay kaydı içe alma / canlı bağ uçları — olayın kök neden / iş etkisi metni (önizleme ve rapor yanıtı)"
            + " hiçbir biçimde loglanmaz; başka teknik hata raporu uçları kapsam dışı")
    void trace_incidentImport_bodiesNeverLogged() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        String requestBody = "{\"version\":4,\"section_id\":\"issues\",\"incident_ids\":[7]}";
        String response = "{\"data\":{\"proposals\":[{\"description_preview\":\"GIZLI-KOK-NEDEN\"}]}}";
        for (String uri : new String[] { "/api/tech-error-reports/reports/100/incident-imports",
                "/api/tech-error-reports/reports/100/incident-imports/preview",
                "/api/tech-error-reports/reports/100/incident-candidates",
                "/api/tech-error-reports/reports/100/incident-links/sync",
                "/api/tech-error-reports/reports/100/incident-links/issues/i-abc/refresh",
                "/api/tech-error-reports/incident-usage",
                "/api/tech-error-reports/reports/100/%69ncident-imports" }) {
            assertThat(RequestLoggingFilter.bodyNeverLogged(new MockHttpServletRequest("POST", uri))).as(uri).isTrue();
            appender.list.clear();
            MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
            req.setContentType("application/json");
            req.setContent(requestBody.getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (request, r2) -> {
                request.getInputStream().readAllBytes();
                r2.setContentType("application/json");
                r2.getOutputStream().write(response.getBytes(StandardCharsets.UTF_8));
            });
            String all = appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
            assertThat(all).as(uri).doesNotContain("GIZLI-KOK-NEDEN");
        }
        assertThat(RequestLoggingFilter.bodyNeverLogged(
                new MockHttpServletRequest("PUT", "/api/tech-error-reports/reports/100"))).isFalse();
    }

    @Test
    @DisplayName("2026-11-20: kanal notu uçları — not metni (istek + yanıt) ve görsel baytı hiçbir biçimde loglanmaz")
    void trace_channelNotes_bodiesNeverLogged() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        String requestBody = "{\"version\":3,\"body\":\"GIZLI-NOT-METNI: veri ic-rapor.example.test adresinden alinir\"}";
        String responseBody = "{\"success\":true,\"data\":{\"body\":\"GIZLI-YANIT-METNI\",\"version\":4}}";
        for (String uri : new String[] { "/api/tech-error-reports/channel-notes/61",
                "/api/tech-error-reports/channel-notes/61/versions/3", "/api/tech-error-reports/channel-notes/61/images",
                "/api/tech-error-reports/channel-notes/images/900",
                "/api/tech-error-reports;x=1/channel-notes/61", "/api//tech-error-reports/Channel-Notes/61",
                "/api/tech-error-reports/%63hannel-notes/61" }) {
            assertThat(RequestLoggingFilter.bodyNeverLogged(new MockHttpServletRequest("PUT", uri))).as(uri).isTrue();
            appender.list.clear();
            MockHttpServletRequest req = new MockHttpServletRequest("PUT", uri);
            req.setContentType("application/json");
            req.setContent(requestBody.getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (request, response) -> {
                request.getInputStream().readAllBytes();
                response.setContentType("application/json");
                response.getOutputStream().write(responseBody.getBytes(StandardCharsets.UTF_8));
            });
            assertThat(resp.getContentAsString()).as("yanıt bozulmaz").isEqualTo(responseBody);
            String all = appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
            assertThat(all).as(uri).contains(RequestLoggingFilter.BODY_OMITTED)
                    .doesNotContain("GIZLI-NOT-METNI").doesNotContain("ic-rapor.example.test").doesNotContain("GIZLI-YANIT-METNI");
        }
        // Modülün diğer uçları kapsam dışı (bugünkü davranış)
        assertThat(RequestLoggingFilter.bodyNeverLogged(
                new MockHttpServletRequest("GET", "/api/tech-error-reports/channels/61/reports"))).isFalse();
        assertThat(RequestLoggingFilter.bodyNeverLogged(
                new MockHttpServletRequest("GET", "/api/tech-error-reports/reports/900"))).isFalse();
    }

    @Test
    @DisplayName("2026-12-24 prod kapısı: hatırlatma uçları — kişisel başlık / not (istek + yanıt) hiçbir biçimde loglanmaz")
    void trace_reminders_bodiesNeverLogged() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        String requestBody = "{\"title\":\"GIZLI-KISISEL-BASLIK\",\"notes\":\"GIZLI-NOT\",\"owner\":\"USER\"}";
        String responseBody = "{\"success\":true,\"data\":{\"title\":\"GIZLI-YANIT-BASLIK\",\"version\":1}}";
        for (String uri : new String[] { "/api/reminders", "/api/reminders/42", "/api/reminders/42/complete",
                "/api/reminders/images/7", "/api;x=1/reminders/42", "/api//Reminders/42", "/api/%72eminders/42" }) {
            assertThat(RequestLoggingFilter.bodyNeverLogged(new MockHttpServletRequest("PUT", uri))).as(uri).isTrue();
            appender.list.clear();
            MockHttpServletRequest req = new MockHttpServletRequest("PUT", uri);
            req.setContentType("application/json");
            req.setContent(requestBody.getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (request, response) -> {
                request.getInputStream().readAllBytes();
                response.setContentType("application/json");
                response.getOutputStream().write(responseBody.getBytes(StandardCharsets.UTF_8));
            });
            assertThat(resp.getContentAsString()).as("yanıt bozulmaz").isEqualTo(responseBody);
            String all = appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
            assertThat(all).as(uri).contains(RequestLoggingFilter.BODY_OMITTED)
                    .doesNotContain("GIZLI-KISISEL-BASLIK").doesNotContain("GIZLI-NOT").doesNotContain("GIZLI-YANIT-BASLIK");
        }
    }

    @Test
    @DisplayName("2026-11-26: nabız uçları — X-Heartbeat-Key başlığı maskeli, sinyal / anahtar yanıtı gövdeleri hiç loglanmaz")
    void trace_heartbeat_keyHeaderMaskedAndBodiesNeverLogged() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        String key = "hbk_GIZLIANAHTAR0123456789abcdefghijklmnopqrs";
        String requestBody = "{\"message\":\"GIZLI-IS-ILETISI\"}";
        String responseBody = "{\"success\":true,\"key\":\"" + key + "\"}";
        for (String uri : new String[] { "/api/public/heartbeat/hb_abcdefghijklmnopqrstuv",
                "/api/public/heartbeat/hb_abcdefghijklmnopqrstuv/fail", "/api/monitoring/heartbeat",
                "/api/monitoring/heartbeat/7/key", "/api;x=1/monitoring/heartbeat/7/key",
                // 2026-12-25: anahtarı yeniden göster — yanıt anahtarın kendisini taşır
                "/api/monitoring/heartbeat/7/key/reveal", "/api//monitoring/Heartbeat/7/key/reveal",
                "/api/%6Donitoring/heartbeat/7/key/reveal" }) {
            assertThat(RequestLoggingFilter.bodyNeverLogged(new MockHttpServletRequest("POST", uri))).as(uri).isTrue();
            appender.list.clear();
            MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
            req.setContentType("application/json");
            req.addHeader("X-Heartbeat-Key", key);
            req.setContent(requestBody.getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (request, response) -> {
                request.getInputStream().readAllBytes();
                response.setContentType("application/json");
                response.getOutputStream().write(responseBody.getBytes(StandardCharsets.UTF_8));
            });
            assertThat(resp.getContentAsString()).as("yanıt bozulmaz").isEqualTo(responseBody);
            String all = appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
            assertThat(all).as(uri).contains(RequestLoggingFilter.BODY_OMITTED)
                    .doesNotContain("GIZLIANAHTAR").doesNotContain("GIZLI-IS-ILETISI");
        }
        assertThat(RequestLoggingFilter.bodyNeverLogged(new MockHttpServletRequest("GET", "/api/monitoring/http"))).isFalse();
    }

    @Test
    @DisplayName("TRACE kapalı (INFO): filtre baypas — yanıt sarmalanmaz")
    void nonTrace_bypassesWrapping() throws Exception {
        logbackLogger.setLevel(Level.INFO);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/me");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        HttpServletResponse[] seen = new HttpServletResponse[1];
        FilterChain chain = (request, response) -> {
            seen[0] = (HttpServletResponse) response;
            ((HttpServletResponse) response).setStatus(200);
            response.getOutputStream().write("x".getBytes(StandardCharsets.UTF_8));
        };

        filter.doFilter(req, resp, chain);

        // Sarmalama yok: handler GERÇEK response örneğini alır
        assertThat(seen[0]).isSameAs(resp);
        assertThat(resp.getContentAsString()).isEqualTo("x");
        assertThat(appender.list).isEmpty(); // TRACE kapalı → hiç log yok
    }

    @Test
    @DisplayName("TRACE: statik/JS yolu shouldSkip ile baypas — sarmalanmaz")
    void trace_staticAsset_skipped() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/assets/index-abc.js");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        HttpServletResponse[] seen = new HttpServletResponse[1];
        FilterChain chain = (request, response) -> {
            seen[0] = (HttpServletResponse) response;
            ((HttpServletResponse) response).setStatus(200);
        };

        filter.doFilter(req, resp, chain);

        assertThat(seen[0]).isSameAs(resp);                 // skip → wrap yok
        assertThat(seen[0]).isNotInstanceOf(HttpServletResponseWrapper.class);
    }

    @Test
    @DisplayName("TRACE: /metrics ve /metrics/sitemonitor hiç yazılmaz (iş ölçümleri yanıtı envanter taşır; belirteç başlığı da yok)")
    void trace_metricsPaths_skipped() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        for (String path : new String[] { "/metrics", "/metrics/sitemonitor" }) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
            req.addHeader("Authorization", "Bearer secret-token-0123456789abcdef");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            HttpServletResponse[] seen = new HttpServletResponse[1];
            FilterChain chain = (request, response) -> {
                seen[0] = (HttpServletResponse) response;
                ((HttpServletResponse) response).setStatus(200);
            };
            filter.doFilter(req, resp, chain);
            assertThat(seen[0]).as(path).isSameAs(resp);
        }
        assertThat(appender.list).isEmpty();
    }

    @Test
    @DisplayName("TRACE: /metrics yol parametresi ve yüzde kodlamasıyla (shouldSkip'i atlatsa da) envanter gövdesi YAZILMAZ")
    void trace_metricsVariants_bodyNeverLogged() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        String inventory = "sitemonitor_monitor_state{team=\"GIZLI-TAKIM\",target=\"https://gizli.example.com\"} 2.0";
        for (String uri : new String[] { "/metrics;x=1/sitemonitor", "/%6Detrics/sitemonitor", "/%256Detrics/sitemonitor",
                "//metrics/sitemonitor", "/Metrics/sitemonitor" }) {
            assertThat(RequestLoggingFilter.bodyNeverLogged(new MockHttpServletRequest("GET", uri))).as(uri).isTrue();
            appender.list.clear();
            MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
            req.addHeader("Authorization", "Bearer secret-token-0123456789abcdef0123456789");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (request, response) -> {
                ((HttpServletResponse) response).setStatus(200);
                response.getOutputStream().write(inventory.getBytes(StandardCharsets.UTF_8));
            });
            assertThat(resp.getContentAsString()).as("gerçek yanıt değişmez").isEqualTo(inventory);
            String all = String.join("\n", appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
            assertThat(all).as(uri).doesNotContain("GIZLI-TAKIM").doesNotContain("gizli.example.com")
                    .doesNotContain("secret-token-0123456789abcdef0123456789");
        }
        assertThat(RequestLoggingFilter.bodyNeverLogged(new MockHttpServletRequest("GET", "/api/admin/settings"))).isFalse();
    }

    /** En son "<<<" (yanıt) TRACE satırının formatlanmış mesajı. */
    private String lastResponseLogLine() {
        return appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("<<<"))
                .reduce((a, b) -> b)
                .orElse("");
    }

    // ── AUTH-12 (2026-10-22): kaçışlı tırnak + webhook adresi ────────────────────────────────────────────────

    @Test
    @DisplayName("AUTH-12: JSON kaçışlı tırnaklı parola (ab\\\"cd) TAMAMEN maskelenir — tırnaktan sonrası günlüğe düşmez")
    void trace_escapedQuoteInPassword_fullyMasked() throws Exception {
        logbackLogger.setLevel(Level.TRACE);
        String reqJson = "{\"username\":\"ali\",\"password\":\"ab\\\"SAHTE-KUYRUK-7\\\\x\",\"next\":\"gorunur\"}";
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/admin/users");
        req.setContentType("application/json");
        req.setContent(reqJson.getBytes(StandardCharsets.UTF_8));
        filter.doFilter(req, new MockHttpServletResponse(), (request, response) -> request.getInputStream().readAllBytes());
        assertThat(lastResponseLogLine()).doesNotContain("SAHTE-KUYRUK-7").contains("\"password\":\"*******\"")
                .contains("\"next\":\"gorunur\"").contains("\"username\":\"ali\"");
    }

    @Test
    @DisplayName("AUTH-12: Teams / Slack webhook adresi (webhook_url, webhookUrl, url_secret) maskelenir; hassas olmayan url kalır")
    void trace_webhookUrlMasked() {
        String masked = RequestLoggingFilter.redactSensitiveFields(
                "{\"name\":\"Ops\",\"webhook_url\":\"https://x.webhook.office.com/SAHTE-HOOK-1\","
                        + "\"webhookUrl\":\"https://hooks.slack.com/SAHTE-HOOK-2\",\"url_secret\":\"SAHTE-HOOK-3\","
                        + "\"url\":\"https://site.example.com/gorunur\"}");
        assertThat(masked).doesNotContain("SAHTE-HOOK-1").doesNotContain("SAHTE-HOOK-2").doesNotContain("SAHTE-HOOK-3")
                .contains("\"name\":\"Ops\"").contains("https://site.example.com/gorunur");
    }

    @Test
    @DisplayName("AUTH-12: kırpılmış (kapanmamış) değer sonuna kadar maskelenir; eski desen hiç maskelemiyordu")
    void unterminatedValueMaskedToEnd() {
        String masked = RequestLoggingFilter.redactSensitiveFields("{\"a\":1,\"password\":\"SAHTE-KIRPIK-9");
        assertThat(masked).doesNotContain("SAHTE-KIRPIK-9").startsWith("{\"a\":1,\"password\":\"*******");
    }

    @Test
    @DisplayName("AUTH-12: doğrusal tarama — kaçışsız girdide eski düzenli ifadeyle BİREBİR aynı çıktı (kehanet); büyük kaçış dizisinde yığın taşması yok")
    void linearScan_matchesOldRegexOracle_andIsBounded() {
        java.util.regex.Pattern oldJson = java.util.regex.Pattern.compile(
                "(?i)(\"(?:password|token|secret|api_key)\"\\s*:\\s*)\"[^\"]*\"");
        String[] samples = {
                "{\"password\":\"p1\",\"x\":\"y\"}",
                "{\"token\" : \"t1\", \"Password\":\"P2\"}",
                "[{\"secret\":\"\"},{\"api_key\":\"k\"}]",
                "{\"nothing\":\"here\"}",
                "",
                "{\"password\":123}"
        };
        java.util.regex.Pattern prefix = java.util.regex.Pattern.compile(
                "(?i)(\"(?:password|token|secret|api_key)\"\\s*:\\s*)\"");
        for (String in : samples) {
            String expected = oldJson.matcher(in).replaceAll("$1\"*******\"");
            assertThat(RequestLoggingFilter.maskJsonStringValues(in, prefix)).as(in).isEqualTo(expected);
        }
        String huge = "{\"password\":\"" + "\\\\".repeat(40_000) + "\"}";   // 80 KB kaçış dizisi
        String out = RequestLoggingFilter.maskJsonStringValues(huge, prefix);
        assertThat(out).isEqualTo("{\"password\":\"*******\"}");
    }
}
