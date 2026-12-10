package com.sitemonitor.service;

import tools.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookService {

    /** Yanıt gövdesinden okunacak tavan — yanıt yalnız günlüğe yazılıyor, sınırsız okumaya gerek yok. */
    private static final int MAX_RESPONSE_BYTES = 8192;

    private final ObjectMapper objectMapper;
    private final SsrfGuard ssrfGuard;
    private final TrustEvaluator trustEvaluator;
    private final CaAutoPinService caAutoPinService;

    @Value("${site.monitor.webhook.timeout-seconds:10}")
    private int timeoutSeconds;

    private HttpClient httpClient;

    @PostConstruct
    public void init() {
        HttpClient.Builder b = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds));
        // Kurumsal TLS güveni: cacerts → admin'in yapıştırdığı CA paketi → host'un otomatik pinlenmiş
        // CA'sı. İÇ ağdaki bir webhook alıcısı kurumsal CA ile imzalıysa düz istemci PKIX ile düşerdi
        // (kişi-webhook kanalında aynısı prod'da yaşandı). null → varsayılan güvene düş.
        SSLContext ssl = trustEvaluator.pinAwareOutboundSslContext(
                caAutoPinService::trustManagerForHost, (h, prt) -> caAutoPinService.recordTrustFailure("webhook", h, prt));
        if (ssl != null) b.sslContext(ssl);
        httpClient = b.build();
    }

    /**
     * Istemciyi kapat — UserPushService.shutdown() ile simetrik.
     *
     * <p>Tek pod omru boyunca zararsizdi ama context refresh ve testlerde her yeniden kurulum bir
     * SelectorManager thread'i + FD sizdiriyordu. Kardes servis kapatiyor, bu kapatmiyordu.
     */
    @jakarta.annotation.PreDestroy
    public void shutdown() {
        try { if (httpClient != null) httpClient.close(); } catch (Exception ignored) { }
    }

    /** Teams MessageCard gövdesi. AYRI metot: gövde post() içinde serileştirildiği için testten
     *  okunamıyordu ve "renk/format" iddia eden testler aslında yalnız URI'yi doğruluyordu. */
    static Map<String, Object> buildTeamsPayload(String title, String message, String color) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("@type", "MessageCard");
        payload.put("@context", "http://schema.org/extensions");
        payload.put("themeColor", color);
        payload.put("summary", title);
        payload.put("title", title);
        payload.put("text", message);
        return payload;
    }

    /** Teams "Workflows" (Power Automate) webhook türü — Adaptive Card gövdesi (İ3 §3, 2026-12-03). */
    public static final String TYPE_TEAMS_WORKFLOW = "TEAMS_WORKFLOW";
    /** Kabul edilen webhook türleri (kayıt doğrulaması tek yerden). Bilinmeyen / boş tür eski davranışla TEAMS sayılır. */
    public static final List<String> TYPES = List.of("TEAMS", TYPE_TEAMS_WORKFLOW, "SLACK");

    /** Teslim edildi (2xx, 202 hariç). */
    public static final String STATUS_SENT = "SENT";
    /**
     * 202 Accepted (İ3 §3): uç isteği KUYRUĞA aldı ama işlemedi — Teams Workflows tetikleyicisi akış çalışmadan 202 döner;
     * akış sonradan düşse bile biz bilemeyiz. "Gönderildi" sayılmaz (ekranda bilgi tonu), teslim edildi diye de yazılmaz.
     * Önek {@code ACCEPTED} sabittir — sayaçlar ve arayüz öneki okur.
     */
    public static final String STATUS_ACCEPTED = "ACCEPTED: 202 — kanal teslimi doğrulanamadı";
    public static final String STATUS_ACCEPTED_PREFIX = "ACCEPTED";

    /** Adaptive Card metin tavanı — Teams ileti sınırı (~28 KB) altında kalmak için. */
    static final int CARD_TEXT_MAX = 6000;
    /** Adaptive Card'daki en çok paragraf (TextBlock) sayısı. */
    static final int CARD_BLOCKS_MAX = 40;

    /** Durum ifadesi: {@link #STATUS_SENT} ya da {@link #STATUS_ACCEPTED} (kabul edildi ama doğrulanamadı) — teslime verildi mi. */
    public static boolean handedOver(String webhookStatus) {
        return webhookStatus != null && (STATUS_SENT.equals(webhookStatus) || webhookStatus.startsWith(STATUS_ACCEPTED_PREFIX));
    }

    /**
     * {@link #send} dönüşünü günlüğe yazılacak duruma çevirir. Mock'lanmış servis (birim testleri) {@code null} döner →
     * eski davranış ({@link #STATUS_SENT}).
     */
    public static String statusOf(String returned) {
        return returned == null || returned.isBlank() ? STATUS_SENT : returned;
    }

    /**
     * Adresin Teams Workflows (Power Automate) adresi olup olmadığı — kişi / grup formunun "Workflows biçimini seçin"
     * önerisi bu kuralı kullanır (ön yüz ikizi {@code webhookTypes.js}). {@code *.logic.azure.com},
     * {@code *.powerplatform.com} ve {@code *.powerautomate.com}; büyük/küçük harf duyarsız.
     */
    public static boolean looksLikeWorkflowsUrl(String url) {
        if (url == null || url.isBlank() || url.length() > 4000) return false;
        try {
            String host = URI.create(url.trim()).getHost();
            if (host == null) return false;
            String h = host.toLowerCase(java.util.Locale.ROOT);
            return h.endsWith(".logic.azure.com") || h.endsWith(".powerplatform.com") || h.endsWith(".powerautomate.com");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Teams Workflows ("Webhook isteği alındığında kanala gönder" şablonu) gövdesi: {@code message} zarfı içinde tek Adaptive
     * Card (sürüm 1.4). Başlık seviye renginde bir kapta ({@code Container.style}: KRİTİK attention, YÜKSEK / UYARI warning,
     * BİLGİ (çözüm, test) good); seviye bir FactSet satırı; ileti paragraf paragraf TextBlock (boş satırla ayrılır,
     * {@value #CARD_BLOCKS_MAX} paragraf, {@value #CARD_TEXT_MAX} karakter tavanı). "Ne yapılmalı" paragrafı vurgulu kapta.
     */
    static Map<String, Object> buildWorkflowPayload(String title, String message, String level) {
        String lvl = level == null ? "" : level.trim().toUpperCase(java.util.Locale.ROOT);
        String style = switch (lvl) {
            case "CRITICAL" -> "attention";
            case "HIGH", "WARNING" -> "warning";
            case "INFO" -> "good";
            default -> "accent";
        };
        String levelWord = switch (lvl) {
            case "CRITICAL" -> "KRİTİK";
            case "HIGH" -> "YÜKSEK";
            case "WARNING" -> "UYARI";
            case "INFO" -> "BİLGİ";
            default -> lvl.isEmpty() ? "—" : lvl;
        };
        List<Object> body = new java.util.ArrayList<>();
        Map<String, Object> head = new LinkedHashMap<>();
        head.put("type", "Container");
        head.put("style", style);
        head.put("bleed", true);
        head.put("items", List.of(textBlock(title == null || title.isBlank() ? "Site Monitor" : title, true, "Medium")));
        body.add(head);
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("type", "FactSet");
        facts.put("facts", List.of(Map.of("title", "Seviye", "value", levelWord)));
        body.add(facts);
        String text = message == null ? "" : message.replace("\r\n", "\n").replace('\r', '\n');
        if (text.length() > CARD_TEXT_MAX) text = text.substring(0, CARD_TEXT_MAX) + "…";
        int blocks = 0;
        for (String para : text.split("\\n\\s*\\n")) {
            String p = para.strip();
            if (p.isEmpty()) continue;
            if (++blocks > CARD_BLOCKS_MAX) break;
            if (p.startsWith(com.sitemonitor.service.mail.RunbookNote.TITLE + ":")) {
                Map<String, Object> guide = new LinkedHashMap<>();
                guide.put("type", "Container");
                guide.put("style", "emphasis");
                guide.put("items", List.of(textBlock(p, false, null)));
                body.add(guide);
            } else {
                body.add(textBlock(p, false, null));
            }
        }
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("$schema", "http://adaptivecards.io/schemas/adaptive-card.json");
        card.put("type", "AdaptiveCard");
        card.put("version", "1.4");
        card.put("msteams", Map.of("width", "Full"));
        card.put("body", body);
        Map<String, Object> attachment = new LinkedHashMap<>();
        attachment.put("contentType", "application/vnd.microsoft.card.adaptive");
        attachment.put("contentUrl", null);
        attachment.put("content", card);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "message");
        payload.put("attachments", List.of(attachment));
        return payload;
    }

    private static Map<String, Object> textBlock(String text, boolean bold, String size) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("type", "TextBlock");
        b.put("text", text);
        b.put("wrap", true);
        if (bold) b.put("weight", "Bolder");
        if (size != null) b.put("size", size);
        return b;
    }

    /** Slack attachment gövdesi (Teams'ten FARKLI şekil — karışırsa mesaj sessizce bozuk gider). */
    static Map<String, Object> buildSlackPayload(String title, String message, String color) {
        Map<String, Object> attachment = new LinkedHashMap<>();
        attachment.put("color", color);
        attachment.put("title", title);
        attachment.put("text", message);
        attachment.put("footer", "SiteMonitor Enterprise");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("attachments", List.of(attachment));
        return payload;
    }

    /**
     * Teslim edilemeyen webhook — çağırana YAYILIR.
     *
     * <p>Eskiden {@code sendTeams}/{@code sendSlack} her istisnayı içeride yutup {@code void}
     * dönüyordu. Sonuç sessiz bir yalandı: {@code EscalationService}'teki
     * {@code catch { webhookStatus = "FAILED" }} bloğuna ASLA girilemiyor, dolayısıyla
     * {@code notification_log.webhook_status} teslim edilmemiş alarmlar için de "SENT" yazıyordu.
     * Bildirim Geçmişi ekranı bunu yeşil "Gönderildi" rozetiyle gösteriyordu — bir izleme
     * ürününde yanlış yeşil, kırmızıdan tehlikelidir.
     *
     * <p>Unchecked seçildi ki iki çağrının imzası değişmesin; ikisinin de {@code catch (Exception)}
     * bloğu zaten var ve artık gerçekten çalışıyor.
     */
    public static class WebhookDeliveryException extends RuntimeException {
        WebhookDeliveryException(String message, Throwable cause) { super(message, cause); }
        WebhookDeliveryException(String message) { super(message); }
    }

    public String sendTeams(String webhookUrl, String title, String message, String color) {
        return dispatch("Teams", webhookUrl, buildTeamsPayload(title, message, color));
    }

    public String sendSlack(String webhookUrl, String title, String message, String color) {
        return dispatch("Slack", webhookUrl, buildSlackPayload(title, message, color));
    }

    /** Teams Workflows: Adaptive Card. Workflows tetikleyicisi 202 döner → {@link #STATUS_ACCEPTED}. */
    public String sendTeamsWorkflow(String webhookUrl, String title, String message, String level) {
        return dispatch("Teams Workflows", webhookUrl, buildWorkflowPayload(title, message, level));
    }

    private String dispatch(String kind, String webhookUrl, Object payload) {
        try {
            int status = post(webhookUrl, payload);
            return status == 202 ? STATUS_ACCEPTED : STATUS_SENT;
        } catch (WebhookDeliveryException e) {
            log.warn("{} webhook başarısız [{}]: {}", kind, maskUrl(webhookUrl), e.getMessage());
            throw e;
        } catch (Exception e) {
            log.warn("{} webhook başarısız [{}]: {}", kind, maskUrl(webhookUrl), e.getMessage());
            throw new WebhookDeliveryException(e.getMessage(), e);
        }
    }

    /**
     * Türüne göre gönderir. Dönüş: günlüğe yazılacak webhook durumu — {@link #STATUS_SENT} ya da 202 için
     * {@link #STATUS_ACCEPTED} (İ3 §3: "kuyruğa alındı, teslim doğrulanamadı" — yeşil "Gönderildi" değildir). Teslim
     * edilemezse {@link WebhookDeliveryException} yükselir (çağıran {@code FAILED: …} yazar). Adres boşsa {@code null}.
     * Bilinmeyen / boş tür eski davranışla Teams MessageCard'dır.
     */
    public String send(String type, String webhookUrl, String title, String message, String alertLevel) {
        if (webhookUrl == null || webhookUrl.isBlank()) return null;
        if ("SLACK".equalsIgnoreCase(type)) {
            return sendSlack(webhookUrl, title, message, levelToColor(alertLevel));
        }
        if (TYPE_TEAMS_WORKFLOW.equalsIgnoreCase(type == null ? "" : type.trim())) {
            return sendTeamsWorkflow(webhookUrl, title, message, alertLevel);
        }
        return sendTeams(webhookUrl, title, message, levelToColor(alertLevel));
    }

    /**
     * Günlüğe basılabilir webhook kimliği: {@code host/…<son 6 karakter>}.
     *
     * <p>Slack/Teams incoming-webhook ADRESİNİN KENDİSİ bir kimlik bilgisidir
     * ({@code https://hooks.slack.com/services/T…/B…/<secret>}); tam URL WARN seviyesinde
     * basılıyordu ve WARN prod'da açık, günlükler 30 gün saklanıyor. Log okuyabilen herkes o
     * kanala mesaj atabilirdi. Sorunu ayıklamak için host + kısa kuyruk yeter.
     */
    public static String maskUrl(String url) {
        if (url == null || url.isBlank()) return "-";
        try {
            URI u = URI.create(url);
            String host = u.getHost() == null ? "?" : u.getHost();
            String path = u.getPath() == null ? "" : u.getPath();
            String tail = path.length() <= 6 ? "" : path.substring(path.length() - 6);
            return host + "/…" + tail;
        } catch (Exception e) {
            return "?";
        }
    }

    /** @return HTTP durum kodu (2xx; 2xx değilse {@link WebhookDeliveryException}). */
    private int post(String url, Object payload) throws Exception {
        String body = objectMapper.writeValueAsString(payload);
        URI uri = URI.create(url);
        // SSRF: webhook adresi kullanıcı/yönetici girdisidir ve gövdesi ALARM METNİ taşır — doğrulanmamış
        // bir hedef, iç ağdaki bir uca alarm içeriğini POST etmenin yolu olurdu. Politika reddi
        // BlockedException fırlatır; çağıran sendTeams/sendSlack zaten yakalayıp uyarı olarak günlüğe yazar.
        ssrfGuard.validate(uri.getHost());
        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        // Yanıt gövdesi TAVANLI okunur: yalnız günlüğe yazılacak bir metin için hedefin gönderdiği
        // her şeyi belleğe almak gereksiz (tek pod; OOM = kesinti).
        HttpResponse<java.io.InputStream> response =
                httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        // Gövde SÜRE sınırıyla (prod kapısı 2026-09-25, N1): istek zaman aşımı yalnız başlıklara kadar işler;
        // başlığı gönderip gövdeyi bitirmeyen bir uç alarm iş parçacığını süresiz tutardı (EscalationService
        // bu çağrıyı senkron yapıyor). Önizleme yalnız günlük içindir — süre dolarsa okunan kısım yeter.
        String preview = new String(com.sitemonitor.util.HttpBodies.readPreview(response.body(), MAX_RESPONSE_BYTES,
                timeoutSeconds * 1000L, "Webhook"), java.nio.charset.StandardCharsets.UTF_8);
        int status = response.statusCode();
        log.debug("Webhook response {}: {}", status, preview);
        // DURUM KODU KONTROLÜ: eskiden yalnız debug'a yazılıyordu, dolayısıyla silinmiş bir
        // webhook'un 404'ü ya da 403 de "başarı" sayılıyordu. Kardeş kanal UserPushService.sendBatch
        // bu aralığı zaten doğru kontrol ediyor — burada aynı kural.
        if (status < 200 || status >= 300) {
            throw new WebhookDeliveryException("HTTP " + status
                    + (preview.isBlank() ? "" : ": " + preview.strip()));
        }
        return status;
    }

    static String levelToColor(String level) {
        return switch (level == null ? "" : level) {
            case "CRITICAL" -> "FF0000";
            case "HIGH" -> "FF8C00";
            default -> "FFC107";
        };
    }
}
