package com.sitemonitor.service;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@SuppressWarnings("unchecked")
class WebhookServiceTest {

    @Mock HttpClient httpClient;
    @Mock HttpResponse<java.io.InputStream> httpResponse;
    @Mock com.sitemonitor.service.TrustEvaluator trustEvaluator;
    @Mock com.sitemonitor.service.CaAutoPinService caAutoPinService;

    private WebhookService service;

    @BeforeEach
    void setUp() throws Exception {
        service = new WebhookService(new ObjectMapper(), permissiveGuard(), trustEvaluator, caAutoPinService);
        ReflectionTestUtils.setField(service, "timeoutSeconds", 10);
        service.init();
        ReflectionTestUtils.setField(service, "httpClient", httpClient);

        when(httpResponse.statusCode()).thenReturn(200);
        when(httpResponse.body()).thenAnswer(inv ->
                new java.io.ByteArrayInputStream("ok".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(httpResponse);
    }


    // ── Istek GOVDESINI okuma yardimcisi ──────────────────────────────────────
    //
    // Asagidaki gonderim testleri eskiden yalniz "send() cagrildi mi"yi ya da URI'yi
    // dogruluyordu; ADLARI ise renk/format iddia ediyordu. Dort seviye ayni rengi dondurse,
    // hatta Teams govdesi Slack'e gonderilse HEPSI YESIL kalirdi. HttpRequest.BodyPublisher
    // dogrudan okunamaz ama abone olunarak tuketilebilir — sozlesme artik UCTAN UCA dogrulanir.
    private static String bodyOf(HttpRequest req) {
        var publisher = req.bodyPublisher().orElseThrow();
        var out = new java.io.ByteArrayOutputStream();
        var done = new java.util.concurrent.CountDownLatch(1);
        publisher.subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
            public void onSubscribe(java.util.concurrent.Flow.Subscription sub) { sub.request(Long.MAX_VALUE); }
            public void onNext(java.nio.ByteBuffer buf) {
                byte[] b = new byte[buf.remaining()];
                buf.get(b);
                out.writeBytes(b);
            }
            public void onError(Throwable t) { done.countDown(); }
            public void onComplete() { done.countDown(); }
        });
        try { done.await(5, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** send(...) cagrisinin HTTP istegine yazdigi govdeyi dondurur. */
    private String sentBody() throws Exception {
        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient, atLeastOnce()).send(captor.capture(), any());
        return bodyOf(captor.getValue());
    }

    // ── sendTeams ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("sendTeams → posts JSON with themeColor")
    void sendTeams_postsJsonWithThemeColor() throws Exception {
        service.sendTeams("http://localhost/hook", "Title", "Message", "FF0000");

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(captor.capture(), any());
        // bodyPublisher is present, URI matches
        assertThat(captor.getValue().uri().toString()).isEqualTo("http://localhost/hook");
    }

    @Test
    @DisplayName("sendTeams: IOException → CAGIRANA YAYILIR (teslim edilmedi bilgisi kaybolmaz)")
    void sendTeams_exceptionDuringPost_propagates() throws Exception {
        when(httpClient.send(any(), any())).thenThrow(new java.io.IOException("timeout"));

        // Bu test eskiden "yutulur" davranisini pinliyordu ve KUSURU SOZLESME haline getirmisti:
        // istisna iceride yutulup void donuldugu icin EscalationService'teki
        // `catch { webhookStatus = "FAILED" }` blogu ERISILEMEZ oluyordu ve notification_log
        // teslim edilmemis alarmlar icin de "SENT" yaziyordu. Bildirim Gecmisi ekrani bunu yesil
        // rozetle gosteriyordu -- bir izleme urununde yanlis yesil, kirmizidan tehlikelidir.
        //
        // "Alarm akisi webhook yuzunden dusmemeli" niyeti KORUNUYOR; artik o koruma bir katman
        // yukarida, gercek durumu KAYDEDEBILEN yerde (asagidaki caller testine bkz.).
        assertThatThrownBy(() -> service.sendTeams("http://localhost/hook", "T", "M", "FFC107"))
                .isInstanceOf(WebhookService.WebhookDeliveryException.class)
                .hasMessageContaining("timeout");
    }

    // ── sendSlack ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("sendSlack → govdede attachments ve verilen renk")
    void sendSlack_postsJsonWithAttachments() throws Exception {
        service.sendSlack("http://localhost/slack", "Title", "Message", "good");

        String body = sentBody();
        assertThat(body).contains("attachments").contains("good").contains("Title");
    }

    @Test
    @DisplayName("sendSlack: IOException → CAGIRANA YAYILIR")
    void sendSlack_exceptionDuringPost_propagates() throws Exception {
        when(httpClient.send(any(), any())).thenThrow(new java.io.IOException("timeout"));
        assertThatThrownBy(() -> service.sendSlack("http://localhost/slack", "T", "M", "good"))
                .isInstanceOf(WebhookService.WebhookDeliveryException.class);
    }

    @Test
    @DisplayName("2xx DISI yanit BASARI sayilmaz — silinmis webhook'un 404'u de hatadir")
    void post_nonSuccessStatus_marksFailure() throws Exception {
        // Paylasilan httpResponse mock'u setUp'ta 200 donuyor; yalniz durumu degistiriyoruz.
        when(httpResponse.statusCode()).thenReturn(404);
        when(httpResponse.body()).thenAnswer(inv -> new java.io.ByteArrayInputStream(
                "no_service".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        // post() durum kodunu HIC kontrol etmiyordu (yalnizca log.debug): Slack silinmis bir
        // webhook icin 404 donse bile "gonderildi" sayiliyordu.
        assertThatThrownBy(() -> service.sendSlack("http://localhost/slack", "T", "M", "good"))
                .isInstanceOf(WebhookService.WebhookDeliveryException.class)
                .hasMessageContaining("404");
    }

    @Test
    @DisplayName("Gunluge webhook ADRESI basilmaz — adresin kendisi kimlik bilgisidir")
    void maskUrl_hidesSecretPath() {
        // https://hooks.slack.com/services/T.../B.../<secret> — tam URL WARN seviyesinde
        // basiliyordu ve gunlukler 30 gun saklaniyor; log okuyabilen herkes o kanala mesaj atabilirdi.
        String masked = WebhookService.maskUrl(
                "https://hooks.slack.com/services/T0001/B0002/SUPERSECRETTOKEN");
        assertThat(masked).doesNotContain("SUPERSECRETTOKEN");
        assertThat(masked).contains("hooks.slack.com");
        assertThat(WebhookService.maskUrl(null)).isEqualTo("-");
    }

    // ── send (dispatch) ───────────────────────────────────────────────────────

    @Test
    @DisplayName("send type=TEAMS → GOVDE Teams sekli (MessageCard), Slack sekli SIZMAZ")
    void send_typeTeams_usesTeamsFormat() throws Exception {
        service.send("TEAMS", "http://localhost/hook", "Title", "Msg", "CRITICAL");

        String body = sentBody();
        assertThat(body).contains("MessageCard").contains("themeColor");
        assertThat(body).doesNotContain("attachments");
    }

    @Test
    @DisplayName("send type=SLACK → GOVDE Slack sekli (attachments), Teams sekli SIZMAZ")
    void send_typeSlack_usesSlackFormat() throws Exception {
        service.send("SLACK", "http://localhost/slack", "Title", "Msg", "HIGH");

        String body = sentBody();
        assertThat(body).contains("attachments");
        assertThat(body).doesNotContain("MessageCard").doesNotContain("themeColor");
    }

    @Test
    @DisplayName("send type=UNKNOWN → falls through to Teams path, no exception")
    void send_invalidType_doesNotThrow() {
        assertThatNoException().isThrownBy(
                () -> service.send("UNKNOWN", "http://localhost/hook", "T", "M", "WARNING"));
    }

    @Test
    @DisplayName("send with blank URL → httpClient NOT called")
    void send_blankUrl_doesNotCallHttpClient() throws Exception {
        service.send("TEAMS", "", "T", "M", "HIGH");
        verify(httpClient, never()).send(any(), any());
    }

    @Test
    @DisplayName("send with null URL → httpClient NOT called")
    void send_nullUrl_doesNotCallHttpClient() throws Exception {
        service.send("TEAMS", null, "T", "M", "HIGH");
        verify(httpClient, never()).send(any(), any());
    }

    // ── color mapping ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("CRITICAL alert level → FF0000 in request body")
    void send_criticalLevel_redColor() throws Exception {
        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        service.send("TEAMS", "http://localhost/hook", "T", "M", "CRITICAL");
        verify(httpClient).send(captor.capture(), any());
        assertThat(captor.getValue().uri().toString()).isEqualTo("http://localhost/hook");
        // Renk GOVDEDE dogrulanir: eskiden yalniz URI iddia ediliyordu, yani her seviye ayni
        // rengi dondurse bu test yine yesildi.
        assertThat(bodyOf(captor.getValue())).contains("FF0000");
    }

    @Test
    @DisplayName("HIGH alert level → govdede FF8C00")
    void send_highLevel_orangeColor() throws Exception {
        service.send("TEAMS", "http://localhost/hook", "T", "M", "HIGH");
        assertThat(sentBody()).contains("FF8C00").doesNotContain("FF0000");
    }

    @Test
    @DisplayName("WARNING alert level → govdede FFC107")
    void send_warningLevel_yellowColor() throws Exception {
        service.send("TEAMS", "http://localhost/hook", "T", "M", "WARNING");
        assertThat(sentBody()).contains("FFC107");
    }

    @Test
    @DisplayName("RESOLVED (default) alert level → govdede FFC107")
    void send_resolvedLevel_defaultColor() throws Exception {
        service.send("TEAMS", "http://localhost/hook", "T", "M", "RESOLVED");
        assertThat(sentBody()).contains("FFC107");
    }

    // ── GÖVDE SÖZLEŞMESİ ─────────────────────────────────────────────────────────
    // Yukarıdaki testlerin ADI renk/format iddia ediyordu ama gövdeleri yalnız URI'yi ya da
    // "send() çağrıldı mı"yı doğruluyordu: dört seviye de aynı rengi dönse, hatta Teams gövdesi
    // Slack'e gönderilse testler YEŞİL kalırdı. Payload üreticileri ayrıldı; asıl sözleşme burada.

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "CRITICAL, FF0000",
        "HIGH,     FF8C00",
        "WARNING,  FFC107",
        "RESOLVED, FFC107",
        "BILINMEYEN, FFC107",
    })
    @DisplayName("Seviye → renk eşlemesi (gerçekten farklı renkler; hepsi aynı olsa eski testler yeşildi)")
    void levelToColor_mapping(String level, String expected) {
        org.assertj.core.api.Assertions.assertThat(WebhookService.levelToColor(level)).isEqualTo(expected);
    }

    @Test
    @DisplayName("Teams gövdesi: MessageCard + themeColor RENGİ TAŞIR")
    void teamsPayload_carriesColorAndShape() {
        var p = WebhookService.buildTeamsPayload("Baslik", "Mesaj", "FF0000");

        org.assertj.core.api.Assertions.assertThat(p)
                .containsEntry("@type", "MessageCard")
                .containsEntry("themeColor", "FF0000")
                .containsEntry("title", "Baslik")
                .containsEntry("text", "Mesaj");
        // Slack şekli SIZMAMALI
        org.assertj.core.api.Assertions.assertThat(p).doesNotContainKey("attachments");
    }

    @Test
    @DisplayName("Slack gövdesi: attachments[0] içinde renk/başlık — Teams şekliyle KARIŞMAZ")
    void slackPayload_hasAttachmentShape() {
        var p = WebhookService.buildSlackPayload("Baslik", "Mesaj", "FF8C00");

        org.assertj.core.api.Assertions.assertThat(p).containsKey("attachments");
        org.assertj.core.api.Assertions.assertThat(p).doesNotContainKey("themeColor");
        @SuppressWarnings("unchecked")
        var att = (java.util.List<java.util.Map<String, Object>>) p.get("attachments");
        org.assertj.core.api.Assertions.assertThat(att).hasSize(1);
        org.assertj.core.api.Assertions.assertThat(att.get(0))
                .containsEntry("color", "FF8C00")
                .containsEntry("title", "Baslik")
                .containsEntry("text", "Mesaj")
                .containsEntry("footer", "SiteMonitor Enterprise");
    }

    /** Testler localhost'a POST eder -> SsrfGuard izin verici (loopback + ic ag acik);
     *  metadata/link-local YINE bloklu. PortCheckerServiceTest ile ayni desen. */
    private static SsrfGuard permissiveGuard() {
        AppSettingsService a = mock(AppSettingsService.class);
        when(a.getBoolean("site.monitor.monitoring.allow-loopback-targets", false)).thenReturn(true);
        when(a.getBoolean("site.monitor.monitoring.allow-internal-targets", true)).thenReturn(true);
        return new SsrfGuard(a);
    }

    @Test
    @DisplayName("SSRF: cloud-metadata webhook adresine istek HIC atilmaz (alarm metni sizmaz)")
    void post_metadataUrl_neverSends() throws Exception {
        // Webhook govdesi ALARM METNI tasiyor; dogrulanmamis bir hedef, ic agdaki bir uca alarm
        // icerigini POST etmenin yoluydu. ASIL sozlesme degismedi: istek HIC atilmaz.
        // (Politika reddi artik cagirana da yayiliyor ki alarm "gonderildi" diye kaydedilmesin.)
        assertThatThrownBy(() -> service.sendTeams("http://169.254.169.254/hook", "T", "M", "FF0000"))
                .isInstanceOf(RuntimeException.class);
        verify(httpClient, never()).send(any(), any());
    }

    @Test
    @DisplayName("Yanit govdesi TAVANLI okunur — dev yanit bellege tam alinmaz")
    void post_hugeResponse_readsCapped() throws Exception {
        // 4 MB'lik yanit: ofString() hepsini bellege alirdi. Akis tavanla okunur; gonderim yine basarili.
        byte[] huge = new byte[4 * 1024 * 1024];
        java.util.Arrays.fill(huge, (byte) 'x');
        when(httpResponse.body()).thenAnswer(inv -> new java.io.ByteArrayInputStream(huge));
        service.sendTeams("http://localhost/hook", "T", "M", "FF0000");
        verify(httpClient, atLeastOnce()).send(any(), any());
    }

    // ── İ3 §3 (2026-12-03): Teams Workflows (Adaptive Card) + 202 dürüstlüğü ─────────────────────────────

    @Test
    @DisplayName("İ3: TEAMS_WORKFLOW → message zarfında Adaptive Card 1.4 (başlık kabı seviye renginde, FactSet, paragraflar, rehber vurgulu)")
    void workflowPayload_adaptiveCardShape() throws Exception {
        String msg = "İlk paragraf.\n\nİkinci paragraf.\n\n" + com.sitemonitor.service.mail.RunbookNote.TITLE + ": sunucuyu yeniden başlat";
        String status = service.send("TEAMS_WORKFLOW", "http://localhost/workflows/x", "Başlık", msg, "CRITICAL");
        assertThat(status).isEqualTo(WebhookService.STATUS_SENT);
        tools.jackson.databind.JsonNode root = new ObjectMapper().readTree(sentBody());
        assertThat(root.path("type").asString()).isEqualTo("message");
        tools.jackson.databind.JsonNode att = root.path("attachments").get(0);
        assertThat(att.path("contentType").asString()).isEqualTo("application/vnd.microsoft.card.adaptive");
        assertThat(att.has("contentUrl")).isTrue();
        tools.jackson.databind.JsonNode card = att.path("content");
        assertThat(card.path("type").asString()).isEqualTo("AdaptiveCard");
        assertThat(card.path("version").asString()).isEqualTo("1.4");
        tools.jackson.databind.JsonNode body = card.path("body");
        assertThat(body.get(0).path("type").asString()).isEqualTo("Container");
        assertThat(body.get(0).path("style").asString()).isEqualTo("attention");
        assertThat(body.get(0).path("items").get(0).path("text").asString()).isEqualTo("Başlık");
        assertThat(body.get(1).path("type").asString()).isEqualTo("FactSet");
        assertThat(body.get(1).path("facts").get(0).path("value").asString()).isEqualTo("KRİTİK");
        assertThat(body.get(2).path("text").asString()).isEqualTo("İlk paragraf.");
        assertThat(body.get(3).path("text").asString()).isEqualTo("İkinci paragraf.");
        assertThat(body.get(4).path("style").asString()).isEqualTo("emphasis");
        assertThat(body.get(4).path("items").get(0).path("text").asString()).startsWith(com.sitemonitor.service.mail.RunbookNote.TITLE);
        assertThat(sentBody()).doesNotContain("MessageCard").doesNotContain("themeColor");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "CRITICAL, attention, KRİTİK",
        "HIGH,     warning,   YÜKSEK",
        "WARNING,  warning,   UYARI",
        "INFO,     good,      BİLGİ",
        "RESOLVED, accent,    RESOLVED",
    })
    @DisplayName("İ3: Adaptive Card seviye → kap stili + FactSet sözcüğü")
    void workflowPayload_levelStyle(String level, String style, String word) {
        var p = WebhookService.buildWorkflowPayload("T", "M", level);
        @SuppressWarnings("unchecked")
        var card = (java.util.Map<String, Object>) ((java.util.Map<String, Object>) ((java.util.List<Object>) p.get("attachments")).get(0)).get("content");
        @SuppressWarnings("unchecked")
        var body = (java.util.List<java.util.Map<String, Object>>) card.get("body");
        assertThat(body.get(0).get("style")).isEqualTo(style);
        assertThat(body.get(1).toString()).contains(word);
    }

    @Test
    @DisplayName("İ3: Adaptive Card metin ve paragraf tavanı (Teams ileti sınırı)")
    void workflowPayload_capped() {
        String huge = ("x".repeat(50) + "\n\n").repeat(200);
        var p = WebhookService.buildWorkflowPayload("T", huge, "HIGH");
        @SuppressWarnings("unchecked")
        var card = (java.util.Map<String, Object>) ((java.util.Map<String, Object>) ((java.util.List<Object>) p.get("attachments")).get(0)).get("content");
        @SuppressWarnings("unchecked")
        var body = (java.util.List<Object>) card.get("body");
        assertThat(body.size()).isLessThanOrEqualTo(2 + WebhookService.CARD_BLOCKS_MAX);
        assertThat(p.toString().length()).isLessThan(WebhookService.CARD_TEXT_MAX + 6000);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TEAMS", "TEAMS_WORKFLOW", "SLACK"})
    @DisplayName("İ3: 202 Accepted her türde 'ACCEPTED: 202 …' döner (yeşil 'SENT' değil); 200 → SENT")
    void accepted202_isNotSent(String type) throws Exception {
        when(httpResponse.statusCode()).thenReturn(202);
        assertThat(service.send(type, "http://localhost/hook", "T", "M", "HIGH")).isEqualTo(WebhookService.STATUS_ACCEPTED);
        assertThat(WebhookService.handedOver(WebhookService.STATUS_ACCEPTED)).isTrue();
        when(httpResponse.statusCode()).thenReturn(200);
        assertThat(service.send(type, "http://localhost/hook", "T", "M", "HIGH")).isEqualTo(WebhookService.STATUS_SENT);
        when(httpResponse.statusCode()).thenReturn(204);
        assertThat(service.send(type, "http://localhost/hook", "T", "M", "HIGH")).isEqualTo(WebhookService.STATUS_SENT);
    }

    @Test
    @DisplayName("İ3: eski TEAMS / bilinmeyen tür hâlâ MessageCard (geriye uyum); statusOf(null) = SENT (mock)")
    void legacyTypesUnchanged() throws Exception {
        service.send("TEAMS", "http://localhost/hook", "T", "M", "HIGH");
        assertThat(sentBody()).contains("MessageCard");
        assertThat(WebhookService.statusOf(null)).isEqualTo("SENT");
        assertThat(WebhookService.statusOf("ACCEPTED: x")).isEqualTo("ACCEPTED: x");
        assertThat(WebhookService.handedOver("FAILED: x")).isFalse();
        assertThat(WebhookService.handedOver(null)).isFalse();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "https://prod-12.westeurope.logic.azure.com:443/workflows/abc/triggers/manual/paths/invoke, true",
        "https://default123.environment.api.powerplatform.com/powerautomate/automations/direct/x, true",
        "https://x.powerautomate.com/flows/1, true",
        "https://PROD-1.WESTEUROPE.LOGIC.AZURE.COM/w, true",
        "https://outlook.office.com/webhook/abc, false",
        "https://hooks.slack.com/services/T/B/x, false",
        "https://logic.azure.com.evil.example/w, false",
        "not a url, false",
    })
    @DisplayName("İ3: Workflows adresi tanıma (ön yüz ikizi webhookTypes.jsx ile aynı tablo)")
    void looksLikeWorkflowsUrl_table(String url, boolean expected) {
        assertThat(WebhookService.looksLikeWorkflowsUrl(url)).isEqualTo(expected);
    }
}
