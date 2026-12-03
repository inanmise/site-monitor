package com.sitemonitor.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import com.sitemonitor.model.SmtpSettings;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.NotificationLogRepository;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import jakarta.mail.internet.MimeMessage;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EmailNotificationServiceTest {

    @Mock SmtpSettingsService settingsService;
    @Mock SmtpMailService smtpMailService;
    @Mock JavaMailSenderImpl sender;
    @Mock NotificationLogRepository notificationLogRepo;
    @Mock AppSettingsService appSettings;

    private EmailNotificationService service;

    // Logback yakalayıcılar: mail TRACE detayları "com.sitemonitor.mail"; operasyonel
    // ERROR/WARN (stack dahil) EmailNotificationService sınıf logger'ında.
    private Logger mailLogger;
    private Logger classLogger;
    private ListAppender<ILoggingEvent> mailAppender;
    private ListAppender<ILoggingEvent> classAppender;
    private Level mailOrig;
    private Level classOrig;

    @BeforeEach
    void setUp() {
        when(appSettings.getString(eq("site.monitor.app.base-url"), any())).thenAnswer(inv -> inv.getArgument(1));
        EmailTemplateBuilder templateBuilder = new EmailTemplateBuilder(appSettings);
        ReflectionTestUtils.setField(templateBuilder, "appBaseUrl", "http://localhost:5173");
        service = new EmailNotificationService(settingsService, smtpMailService, notificationLogRepo, appSettings, templateBuilder);
        when(settingsService.getOrDefaults()).thenReturn(settings(false));

        mailLogger = (Logger) LoggerFactory.getLogger("com.sitemonitor.mail");
        classLogger = (Logger) LoggerFactory.getLogger(EmailNotificationService.class);
        mailOrig = mailLogger.getLevel();
        classOrig = classLogger.getLevel();
        mailAppender = new ListAppender<>();
        classAppender = new ListAppender<>();
        mailAppender.start();
        classAppender.start();
        mailLogger.addAppender(mailAppender);
        classLogger.addAppender(classAppender);
    }

    @AfterEach
    void tearDown() {
        mailLogger.detachAppender(mailAppender);
        classLogger.detachAppender(classAppender);
        mailLogger.setLevel(mailOrig);
        classLogger.setLevel(classOrig);
    }

    /** Tam SMTP ayarlı (host/auth/TLS/timeout) etkin profil — bağlam loglarını anlamlı test eder. */
    private SmtpSettings settingsEnabledFull() {
        SmtpSettings s = settings(true);
        s.setFromAddress("noreply@sitemonitor.com");
        s.setHost("smtp.test");
        s.setPort(587);
        s.setAuthEnabled(true);
        s.setUsername("svc@sitemonitor.com");
        s.setStartTlsEnable(true);
        s.setStartTlsRequired(true);
        s.setConnectionTimeoutMs(10000);
        s.setReadTimeoutMs(15000);
        s.setWriteTimeoutMs(15000);
        return s;
    }

    /** mailAppender'daki, prefiks ile başlayan son formatlanmış TRACE satırı. */
    private String lastMailLine(String prefix) {
        return mailAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith(prefix))
                .reduce((a, b) -> b)
                .orElse("");
    }

    private SmtpSettings settings(boolean enabled) {
        SmtpSettings s = new SmtpSettings();
        s.setEnabled(enabled);
        s.setFromAddress("noreply@sitemonitor");
        s.setFromName(null);
        s.setRetryDelayMs(90000);
        return s;
    }

    // ── Email disabled (SKIPPED) ───────────────────────────────────────────────

    @Test
    @DisplayName("sendAlert returns SKIPPED_DISABLED when email is disabled")
    void sendAlert_emailDisabled_returnsSkipped() {
        String result = service.sendAlert("to@test.com", "Test subject", "Test message");

        assertThat(result).isEqualTo("SKIPPED_DISABLED");
        verify(smtpMailService, never()).currentSender();
    }

    @Test
    @DisplayName("sendAlert (rich) returns SKIPPED_DISABLED when email is disabled")
    void sendAlert_rich_emailDisabled_returnsSkipped() {
        String result = service.sendAlert(
                "to@test.com", "[SiteMonitor UYARI] test.com — 25 gün kaldı",
                "Test message", "test.com", "WARNING", "EXPIRY", 25, null);

        assertThat(result).isEqualTo("SKIPPED_DISABLED");
        verify(smtpMailService, never()).currentSender();
    }

    @Test
    @DisplayName("sendResolutionAlert returns SKIPPED_DISABLED when email is disabled")
    void sendResolutionAlert_emailDisabled_returnsSkipped() {
        String result = service.sendResolutionAlert(
                "to@test.com",
                "[SiteMonitor ✅ ÇÖZÜLDÜ] test.com — Sertifika Süre Bitişi sorunu giderildi",
                "test.com", "EXPIRY", "WARNING",
                25, "john.doe", "2026-05-16T10:00:00", "2026-05-01T08:00:00", null);

        assertThat(result).isEqualTo("SKIPPED_DISABLED");
        verify(smtpMailService, never()).currentSender();
    }

    // ── Başarısız-login anomali admin uyarısı ─────────────────────────────────

    private FailedLoginAnomalyService.AnomalyReport sampleAnomalyReport() {
        var hits = java.util.List.of(
                new FailedLoginAnomalyService.RuleHit("GLOBAL_VOLUME", 47, 20, "47 başarısız login"),
                new FailedLoginAnomalyService.RuleHit("ACCOUNT_TARGETED", 12, 5, "'alice'"));
        var topAccounts = java.util.List.of(
                new FailedLoginAnomalyService.KV("alice", 12), new FailedLoginAnomalyService.KV("bob", 8));
        var topIps = java.util.List.of(new FailedLoginAnomalyService.KV("1.2.3.4", 30));
        var stuffing = java.util.List.of(new FailedLoginAnomalyService.KV("1.2.3.4", 7));
        var reasons = new java.util.LinkedHashMap<String, Long>();
        reasons.put("BAD_PASSWORD", 30L);
        reasons.put("UNKNOWN_USER", 17L);
        return new FailedLoginAnomalyService.AnomalyReport(
                "2026-07-28T10:00:00", "2026-07-28T10:10:00", 10, 47, 3,
                hits, topAccounts, topIps, stuffing, java.util.List.of(), reasons);
    }

    private static String extractText(jakarta.mail.Part part) throws Exception {
        Object c = part.getContent();
        if (c instanceof String s) return s;
        if (c instanceof jakarta.mail.Multipart mp) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < mp.getCount(); i++) sb.append(extractText(mp.getBodyPart(i)));
            return sb.toString();
        }
        return String.valueOf(c);
    }

    @Test
    @DisplayName("login anomaly alert: email kapalı → SKIPPED_DISABLED")
    void loginAnomalyAlert_disabled_skipped() {
        String r = service.sendSystemAdminLoginAnomalyAlert(new String[]{"ops@x"}, sampleAnomalyReport(), "INITIAL");
        assertThat(r).isEqualTo("SKIPPED_DISABLED");
        verify(smtpMailService, never()).currentSender();
    }

    @Test
    @DisplayName("login anomaly alert: alıcı yok → SKIPPED_NO_RECIPIENT")
    void loginAnomalyAlert_noRecipient_skipped() {
        when(settingsService.getOrDefaults()).thenReturn(settingsEnabledFull());
        String r = service.sendSystemAdminLoginAnomalyAlert(new String[0], sampleAnomalyReport(), "INITIAL");
        assertThat(r).isEqualTo("SKIPPED_NO_RECIPIENT");
    }

    @Test
    @DisplayName("login anomaly alert: etkin → gönderilir; konu+gövde doğru, parola/hassas veri YOK")
    void loginAnomalyAlert_enabled_correctSubjectAndBody_noSensitive() throws Exception {
        when(settingsService.getOrDefaults()).thenReturn(settingsEnabledFull());
        JavaMailSenderImpl spySender = spy(new JavaMailSenderImpl());
        doNothing().when(spySender).send(any(MimeMessage.class));
        when(smtpMailService.currentSender()).thenReturn(spySender);

        String r = service.sendSystemAdminLoginAnomalyAlert(
                new String[]{"ops@x", "sec@x"}, sampleAnomalyReport(), "INITIAL");
        assertThat(r).isEqualTo("SENT");

        ArgumentCaptor<MimeMessage> cap = ArgumentCaptor.forClass(MimeMessage.class);
        verify(spySender).send(cap.capture());
        MimeMessage msg = cap.getValue();
        // Konu: ciddiyet + özet
        assertThat(msg.getSubject()).contains("Anomali").contains("47").contains("2 kural");
        // Gövde: kural etiketleri + top hesap/IP
        String body = extractText(msg);
        assertThat(body).contains("Genel hacim").contains("Hesap odaklı").contains("alice").contains("1.2.3.4");
        // Hassas veri (parola düz metni) ASLA yok
        assertThat(body).doesNotContain("P@ssw0rd").doesNotContainIgnoringCase("parola:");
    }

    // ── Sertifika alarm tipleri (EXPIRY/REVOKED/MISMATCH/CHAIN_BROKEN) ─────────

    private Map<String, Object> certCtx() {
        Map<String, Object> c = new java.util.LinkedHashMap<>();
        c.put("issuer", "Test CA");
        c.put("issuer_cn", "Test CA");
        c.put("not_after", "2026-01-01T00:00:00");
        c.put("days_remaining", 25);
        return c;
    }

    @Test
    @DisplayName("EXPIRY alarm HTML (executive): domain + hero gün + sertifika detay satırları + Sertifika İzleme footer")
    void buildAlertEmailHtml_expiry_executive() {
        String html = service.buildAlertEmailHtml(
                "[SiteMonitor] ORTA · x.com · Sertifika 25 gün içinde doluyor", "msg",
                "x.com", "WARNING", "EXPIRY", 25, certCtx());
        assertThat(html).contains("x.com");
        assertThat(html).contains(">25<");                       // 56px hero metrik
        assertThat(html).contains("Veren Kurum (CA)").contains("Test CA");
        assertThat(html).contains("Sertifika İzleme");           // footer alt-sistem
        assertThat(html).contains(BrandMailAssets.headerLockup(com.sitemonitor.service.mail.MailTokens.FG)); // nötr beyaz başlık (renkli bant YOK)
        assertThat(html).doesNotContain("SÜRE BITIŞI TESPİT");   // eski turuncu hero yok
    }

    @Test
    @DisplayName("REVOKED alarm HTML (executive): KRİTİK rozet + domain")
    void buildAlertEmailHtml_revoked_executive() {
        String html = service.buildAlertEmailHtml(
                "[SiteMonitor] KRİTİK · x.com · sertifika iptal", "Sertifika iptal edildi",
                "x.com", "CRITICAL", "REVOKED", null, certCtx());
        assertThat(html).contains("x.com").contains("KRİTİK").contains("#dc2626");   // destructive ton
    }

    @Test
    @DisplayName("MISMATCH alarm HTML (executive): YÜKSEK rozet")
    void buildAlertEmailHtml_mismatch_executive() {
        String html = service.buildAlertEmailHtml(
                "[SiteMonitor] YÜKSEK · x.com · dağıtım", "Dağıtım eksik",
                "x.com", "HIGH", "MISMATCH", null, certCtx());
        assertThat(html).contains("x.com").contains("YÜKSEK").contains("#d97706");   // warning ton
    }

    @Test
    @DisplayName("XSS: domain/registrar user-controlled → HTML escape edilir")
    void buildAlertEmailHtml_escapesUserInput() {
        Map<String, Object> ctx = certCtx();
        ctx.put("registrar", "<script>alert(1)</script>");
        String html = service.buildAlertEmailHtml(
                "s", "m", "evil\"><img src=x>.com", "HIGH", "DOMAINMON_EXPIRY", 10, ctx);
        assertThat(html).doesNotContain("<script>alert(1)</script>");
        assertThat(html).doesNotContain("<img src=x>");
        assertThat(html).contains("&lt;script&gt;");
    }

    // ── Haftalık rapor: onay-bekleyen (CTA) + iade builder'ları ────────────────

    @Test
    @DisplayName("Onay-bekleyen mail: rapor + 'Onayla' CTA + onay linki içerir")
    void buildWeeklyReportSubmittedHtml_containsApproveCta() {
        String url = "https://cm.example.com/api/weekly-reports/approve-link?token=ABC123";
        String html = service.buildWeeklyReportSubmittedHtml("TakimA", "2026-W24", "Erdi", url);
        assertThat(html).contains(url);
        assertThat(html).contains("onaylamak için tıklayınız");
    }

    @Test
    @DisplayName("İade maili: düzeltme notu + iade eden içerir")
    void buildWeeklyReportRejectedHtml_containsNoteAndRejecter() {
        String html = service.buildWeeklyReportRejectedHtml(
                "TakimA", "2026-W24", "Madde 2 eksik, düzeltiniz", "PO Bey");
        assertThat(html).contains("Madde 2 eksik, düzeltiniz");
        assertThat(html).contains("PO Bey");
    }

    // ── Accessibility (erişim kesintisi) mailleri ──────────────────────────────

    @Test
    @DisplayName("Accessibility alert HTML contains endpoint, outage hero and red accent")
    void buildAlertEmailHtml_accessibility_containsOutageDetails() {
        Map<String, Object> ctx = new java.util.LinkedHashMap<>();
        ctx.put("port", 443);
        ctx.put("first_failure_at", "2026-06-11T10:00:00");
        ctx.put("last_error", "Connection timed out");
        ctx.put("confirm_attempt_count", 3);
        ctx.put("confirm_delay_ms", 30000L);
        ctx.put("confirm_attempts", java.util.List.of(
                Map.of("attempt", 1, "checked_at", "2026-06-11T10:00:30", "status", "down", "error", "timeout"),
                Map.of("attempt", 2, "checked_at", "2026-06-11T10:01:00", "status", "down", "error", "timeout"),
                Map.of("attempt", 3, "checked_at", "2026-06-11T10:01:30", "status", "down", "error", "timeout")));

        String html = service.buildAlertEmailHtml(
                "[SiteMonitor KRİTİK] down.example.com — Erişim Kesintisi",
                "KRİTİK: down.example.com adresine erişilemiyor.",
                "down.example.com", "CRITICAL", "ACCESSIBILITY", null, ctx);

        assertThat(html).contains("down.example.com:443");
        assertThat(html).contains("Site Erişilemez");
        assertThat(html).contains("#dc2626");
        assertThat(html).contains("Erişilebilirlik İzleme");
        assertThat(html).contains("3/3 deneme başarısız");
        assertThat(html).contains("Deneme 1");
        // Düz metin parçası artık aynı belgeden: kesinti ayrıntıları metinde de var (jenerik özet değil).
        String text = service.buildAlertEmailText("s", "KRİTİK: down.example.com adresine erişilemiyor.",
                "down.example.com", "CRITICAL", "ACCESSIBILITY", null, ctx);
        assertThat(text).contains("down.example.com:443").contains("3/3 deneme başarısız").contains("Deneme 1").doesNotContain("<");
    }

    @Test
    @DisplayName("Accessibility alert HTML tolerates null context (Tekrar Bildir path)")
    void buildAlertEmailHtml_accessibility_nullContext_renders() {
        String html = service.buildAlertEmailHtml(
                "subj", "mesaj", "down.example.com", "CRITICAL", "ACCESSIBILITY", null, null);

        assertThat(html).contains("down.example.com");
        assertThat(html).contains("Site Erişilemez");
    }

    @Test
    @DisplayName("Accessibility resolved HTML: yeşil aksan + Türkçe süre + StatusCake tarzı kompakt saat + tutarlı etiket + kesinti aralığı")
    void buildResolutionEmailHtml_accessibility_containsDuration() {
        String html = service.buildResolutionEmailHtml(
                "down.example.com", "ACCESSIBILITY", "CRITICAL", null,
                "Sistem (otomatik)", "2026-06-11T12:14:00", "2026-06-11T10:00:00", null);

        assertThat(html).contains("#16a34a");
        assertThat(html).contains("Erişim Yeniden Sağlandı");
        assertThat(html).contains("2 saat 14 dakika");
        assertThat(html).contains("002:14:00");                 // kompakt saat (HHH:MM:SS)
        assertThat(html).contains("Toplam Kesinti Süresi");      // tutarlı etiket
        assertThat(html).contains("Kesinti Başlangıcı")          // net başlangıç→bitiş çifti
                        .contains("Yeniden Ulaşılabilir");
    }

    @Test
    @DisplayName("formatOutageClock: HHH:MM:SS (saniye dahil, <1dk, çok saatli); geçersiz → yok")
    void formatOutageClock_zeroPadded() throws Exception {
        var m = EmailNotificationService.class.getDeclaredMethod("formatOutageClock", String.class, String.class);
        m.setAccessible(true);
        assertThat(m.invoke(service, "2026-06-11T10:00:00", "2026-06-11T10:05:25")).isEqualTo("000:05:25");
        assertThat(m.invoke(service, "2026-06-11T10:00:00", "2026-06-11T10:00:40")).isEqualTo("000:00:40");
        assertThat(m.invoke(service, "2026-06-11T10:00:00", "2026-06-13T11:02:03")).isEqualTo("049:02:03");
        assertThat(m.invoke(service, "bozuk", "2026-06-11T10:05:25")).isNull();
    }

    @Test
    @DisplayName("PORT_DOWN alert HTML contains endpoint, protocol and Port İzleme kicker")
    void buildAlertEmailHtml_portDown_containsPortDetails() {
        Map<String, Object> ctx = new java.util.LinkedHashMap<>();
        ctx.put("port", 8443);
        ctx.put("protocol", "TCP");
        ctx.put("first_failure_at", "2026-06-11T10:00:00");
        ctx.put("confirm_attempt_count", 3);
        ctx.put("confirm_delay_ms", 30000L);

        String html = service.buildAlertEmailHtml(
                "[SiteMonitor KRİTİK] down.example.com — Port Kesintisi",
                "KRİTİK: port kapalı", "down.example.com", "CRITICAL", "PORT_DOWN", null, ctx);

        assertThat(html).contains("down.example.com:8443");
        assertThat(html).contains("Port Erişilemez");
        assertThat(html).contains("Port İzleme");
        assertThat(html).contains("TCP");
        assertThat(html).contains("#dc2626");
    }

    @Test
    @DisplayName("DNS_FAILURE alert HTML contains record type and DNS ÇÖZÜLEMİYOR hero")
    void buildAlertEmailHtml_dnsFailure_containsRecordType() {
        Map<String, Object> ctx = new java.util.LinkedHashMap<>();
        ctx.put("record_type", "MX");
        ctx.put("first_failure_at", "2026-06-11T10:00:00");

        String html = service.buildAlertEmailHtml(
                "subj", "mesaj", "down.example.com", "CRITICAL", "DNS_FAILURE", null, ctx);

        assertThat(html).contains("MX kaydı");
        assertThat(html).contains("DNS Çözülemiyor");
        assertThat(html).contains("DNS İzleme");
    }

    @Test
    @DisplayName("DNS_CHANGED HTML: ESKİ/YENİ kolonları, mor aksan, otomatik-kapanış yok, deneme bölümü yok")
    void buildAlertEmailHtml_dnsChanged_oldNewColumns() {
        Map<String, Object> ctx = new java.util.LinkedHashMap<>();
        ctx.put("record_type", "A");
        ctx.put("old_values", java.util.List.of("1.2.3.4", "5.6.7.8"));
        ctx.put("new_values", java.util.List.of("9.9.9.9"));
        ctx.put("changed_at", "2026-06-11T10:00:00");

        String html = service.buildAlertEmailHtml(
                "subj", "YÜKSEK: kayıt değişti", "changed.example.com", "HIGH", "DNS_CHANGED", null, ctx);

        assertThat(html).contains("ESKİ DEĞERLER").contains("YENİ DEĞERLER");
        assertThat(html).contains("1.2.3.4").contains("5.6.7.8").contains("9.9.9.9");
        assertThat(html).contains("#d97706");                  // YÜKSEK → warning tonu (mor yerine belirteç)
        assertThat(html).contains("DNS Kaydı Değişti");
        assertThat(html).doesNotContain("otomatik kapatılır");
        assertThat(html).doesNotContain("Deneme 1");
        // Satır-kilitli fark tablosu: max(2 eski, 1 yeni) = 2 satır → 2 yön oku; silinen değer üstü çizik.
        assertThat(html).contains("&#8594;");
        assertThat(html).contains("line-through");
        assertThat(count(html, "&#8594;")).isEqualTo(2);
        assertThat(html).contains("ESKİ DEĞERLER &#183; 2").contains("YENİ DEĞERLER &#183; 1");
    }

    private static int count(String haystack, String needle) {
        int n = 0, i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) { n++; i += needle.length(); }
        return n;
    }

    @Test
    @DisplayName("DNS fark tablosu kenar durumları: eski yok / yeni yok / çok değer / uzun TXT")
    void dnsChanged_valueEdgeCases() {
        String noOld = dnsHtml(java.util.List.of(), java.util.List.of("9.9.9.9"));
        assertThat(noOld).contains("kayıt yoktu").contains("ESKİ DEĞERLER &#183; 0");

        String noNew = dnsHtml(java.util.List.of("1.2.3.4"), java.util.List.of());
        assertThat(noNew).contains("kayıt kalmadı").contains("YENİ DEĞERLER &#183; 0");

        java.util.List<String> many = new java.util.ArrayList<>();
        for (int i = 1; i <= 9; i++) many.add("10.0.0." + i);
        String big = dnsHtml(many, java.util.List.of("9.9.9.9"));
        assertThat(big).contains("…ve 3 tane daha");
        assertThat(count(big, "&#8594;")).isEqualTo(6);          // DNS_MAX_VALUE_ROWS

        String longTxt = "v=DKIM1; k=rsa; p=" + "A".repeat(300);
        String txt = dnsHtml(java.util.List.of(longTxt), java.util.List.of("kısa"));
        assertThat(txt).contains("…");
        assertThat(txt).doesNotContain("A".repeat(200));          // 160 karakterde kırpıldı
    }

    private String dnsHtml(java.util.List<String> oldValues, java.util.List<String> newValues) {
        Map<String, Object> ctx = new java.util.LinkedHashMap<>();
        ctx.put("record_type", "A");
        ctx.put("old_values", oldValues);
        ctx.put("new_values", newValues);
        return service.buildAlertEmailHtml("subj", "mesaj", "changed.example.com", "HIGH", "DNS_CHANGED", null, ctx);
    }

    @Test
    @DisplayName("Olay aksiyonları: alert_event_id varsa detay+yorum butonları basılır (alarm ve çözüm)")
    void incidentActions_renderedWhenEventIdPresent() {
        for (String type : new String[]{ "ACCESSIBILITY", "PORT_DOWN", "DNS_FAILURE", "KEYWORD", "PING_DOWN", "DNS_CHANGED" }) {
            Map<String, Object> ctx = new java.util.LinkedHashMap<>();
            ctx.put("alert_event_id", 4242L);
            ctx.put("record_type", "A");
            String html = service.buildAlertEmailHtml("subj", "mesaj", "x.example.com", "CRITICAL", type, null, ctx);
            assertThat(html).as(type).contains("tab=incidents").contains("incident=4242")
                    .contains("action=comment")
                    .contains("Olay detayını görüntüle").contains("Olaya yorum yap");
        }
        Map<String, Object> ctx = new java.util.LinkedHashMap<>();
        ctx.put("alert_event_id", 77L);
        String resolved = service.buildResolutionEmailHtml("x.example.com", "ACCESSIBILITY", "CRITICAL", null,
                "admin", "2026-06-11T12:00:00", "2026-06-11T10:00:00", ctx, "SY-Test", null);
        assertThat(resolved).contains("incident=77").contains("action=comment");
    }

    @Test
    @DisplayName("Olay aksiyonları: alert_event_id yoksa hiç basılmaz (çıktı bugünküyle aynı)")
    void incidentActions_absentWhenNoEventId() {
        String html = service.buildAlertEmailHtml("subj", "mesaj", "x.example.com", "CRITICAL", "ACCESSIBILITY", null, null);
        assertThat(html).doesNotContain("action=comment").doesNotContain("BU OLAY İÇİN");
    }

    @Test
    @DisplayName("DNS_CHANGED HTML tolerates null context (Tekrar Bildir path)")
    void buildAlertEmailHtml_dnsChanged_nullContext_renders() {
        String html = service.buildAlertEmailHtml(
                "subj", "mesaj", "changed.example.com", "HIGH", "DNS_CHANGED", null, null);

        assertThat(html).contains("changed.example.com");
        assertThat(html).contains("DNS Kaydı Değişti");
    }

    @Test
    @DisplayName("Monitoring resolved HTML per type: hero ve süre etiketi tipe göre")
    void buildResolutionEmailHtml_monitoringTypes() {
        String port = service.buildResolutionEmailHtml(
                "d.example.com", "PORT_DOWN", "CRITICAL", null,
                "Sistem (otomatik)", "2026-06-11T12:00:00", "2026-06-11T10:00:00", null);
        assertThat(port).contains("Port Yeniden Açıldı").contains("Toplam Kesinti").contains("#16a34a");

        String dnsChanged = service.buildResolutionEmailHtml(
                "d.example.com", "DNS_CHANGED", "HIGH", null,
                "admin", "2026-06-11T12:00:00", "2026-06-11T10:00:00", null);
        assertThat(dnsChanged).contains("DNS Değişikliği Alarmı Kapatıldı")
                .contains("Alarm Süresi").contains("YÜKSEK");
    }

    @Test
    @DisplayName("Recovery mail: teamNames → şeffaflık bloğu + uptime özet kartı (24s/7g uptime% + kesinti)")
    void resolved_whyBlockAndUptimeCard() {
        var uptime = new EmailNotificationService.UptimeSummary(99.95, 1, 99.80, 3);
        String html = service.buildResolutionEmailHtml(
                "down.example.com", "ACCESSIBILITY", "CRITICAL", null,
                "Sistem (otomatik)", "2026-06-11T12:14:00", "2026-06-11T10:00:00", null,
                "SY-Takım A", uptime);
        assertThat(html)
                .contains("Neden bu e-postayı aldınız?").contains("SY-Takım A")
                .contains("Erişilebilirlik Özeti").contains("99.95% uptime").contains("99.80% uptime")
                .contains("1 kesinti");
    }

    @Test
    @DisplayName("Recovery mail: uptime=null → erişilebilirlik kartı YOK; teamNames=null → jenerik şeffaflık ifadesi")
    void resolved_noUptimeCard_genericTeam() {
        String html = service.buildResolutionEmailHtml(
                "down.example.com", "ACCESSIBILITY", "CRITICAL", null,
                "Sistem (otomatik)", "2026-06-11T12:14:00", "2026-06-11T10:00:00", null,
                null, null);
        assertThat(html).doesNotContain("Erişilebilirlik Özeti")
                .contains("Neden bu e-postayı aldınız?").contains("ilgili izleme grubuna");
    }

    // ── Haftalık rapor mailleri ─────────────────────────────────────────────────

    private static final String WR_CONTENT = """
        {"version":1,
         "item1":{"total":12,"urgent":2,"high":3,"medium":4,"low":3,"status_text":"Çalışılıyor","tracking_url":"https://jira/x","notes_md":"| Kayıt | Durum |\\n| --- | --- |\\n| SSL | OK |"},
         "item2":{"open_incidents":1,"problem_records":2,"postmortems":0,"incidents_url":"https://jira/inc","problems_url":"https://jira/prb","postmortems_url":"https://jira/pm","notes_md":""},
         "item3":{"notes_md":"- Çalışma A — tamamlandı\\n- Çalışma B — devam ediyor"},
         "item4":{"channels":[{"id":"c-1","name":"İnternet","notes_md":"![Grafik](/api/weekly-reports/images/5)"}]}}
        """;

    @Test
    @DisplayName("Weekly report HTML: hitap, hafta etiketi, 4 madde, markdown tablo render")
    void buildWeeklyReportHtml_structure() {
        String html = service.buildWeeklyReportHtml("TakimA", "2026-W24 (8–12 Haziran 2026)",
                "Ali Müdür", WR_CONTENT, false);

        assertThat(html).contains("Sayın Ali Müdür,");
        assertThat(html).contains("2026-W24 (8–12 Haziran 2026)");
        assertThat(html).contains("1. Proaktif Servis İyileştirme Kayıtları");
        assertThat(html).contains("2. Aşım Yaşanan Olay / Problem ve Açık Postmortem Kayıtları");
        assertThat(html).contains("3. Haftalık Katılım Sağlanan Çalışmalar");
        assertThat(html).contains("4. Domain Bazlı Kritik İşlerin Durumu");
        // Sayılar istatistik kutusu (etiket + değer); düz metin parçasında "Toplam: 12" biçiminde
        assertThat(html).contains(">Toplam</p>").contains(">12</p>").contains(">Acil</p>");
        assertThat(com.sitemonitor.service.mail.MailKit.plainTextFor(html)).contains("Toplam: 12").contains("Acil: 2");
        assertThat(html).contains("<th").contains(">SSL<");   // markdown tablo render edildi (satır içi stilli)
        assertThat(html).contains("İnternet");

        // shadcn belirteç paleti + Outlook bgcolor attribute güvencesi; eski lacivert/mor kalmadı
        assertThat(html).contains(com.sitemonitor.service.mail.MailTokens.PRIMARY).contains("bgcolor=")
                .doesNotContain("#4f46e5").doesNotContain("#1f3864");

        // URL'ler açık yazılmaz — etiket hyperlink'tir (href'te var, görünür metinde yok)
        assertThat(html).contains("href=\"https://jira/x\"").doesNotContain(">https://jira/x<");
        assertThat(html).contains("href=\"https://jira/inc\"").doesNotContain(">https://jira/inc<");
        // Açıklayıcı tıklama metni hyperlink'tir; jenerik "Takip Linki" yazısı kalmadı
        assertThat(html).contains(">Açık olay kayıtları için tıklayınız</a>")
                .contains(">Problem kayıtları için tıklayınız</a>")
                .contains(">Postmortem kayıtları için tıklayınız</a>")
                .contains(">Proaktif İyileştirme kayıtlarına erişmek için tıklayınız</a>")
                .doesNotContain("Takip Linki");

        // Sayı kutuları akışkan inline-block (medya sorgusu olmadan telefonda sarar) + Outlook hayalet
        // hücreleri; 8-haneli hex ve hap (999px) YOK
        assertThat(html).contains("display:inline-block;vertical-align:top;width:100%;min-width:96px;max-width:33.33%")
                .contains("<!--[if mso]><td width=\"")
                .doesNotContain("#33415514").doesNotContain("#dc262614")
                .doesNotContain("border-radius:999px");
    }

    @Test
    @DisplayName("Weekly report HTML (mail): markdown blokları inline stilli (Outlook=önizleme); footer IST + onay")
    void buildWeeklyReportHtml_emailInlineAndFooter() {
        String html = service.buildWeeklyReportHtml("TakimA", "2026-W24 (8–12 Haziran 2026)",
                "Ali Müdür", WR_CONTENT, true, null,
                "Onaylayan Kişi", "2026-06-13T09:00:00", "2026-06-13T09:05:00");

        // Madde 3/4 markdown listeleri Outlook için inline girintili (style bloğuna bağlı değil)
        assertThat(html).contains("<ul style=\"margin:6px 0;padding-left:22px");
        // Madde 1 markdown tablosu inline stilli
        assertThat(html).contains("<table style=\"border-collapse:collapse;width:100%");
        // Footer: onaylayan + UTC→Europe/Istanbul (+3) çevrimi + oluşturma satırı
        assertThat(html).contains("Onaylayan: Onaylayan Kişi");
        assertThat(html).contains("Onay: 13.06.2026 12:00");      // 09:00 UTC → 12:00 IST
        assertThat(html).contains("Gönderim: 13.06.2026 12:05");  // 09:05 UTC → 12:05 IST
        assertThat(html).contains("Oluşturuldu:");
    }

    @Test
    @DisplayName("Weekly report HTML: footer onay bilgisi yoksa (DRAFT önizleme) yalnız Oluşturuldu satırı")
    void buildWeeklyReportHtml_footerNoApprovalInfo() {
        String html = service.buildWeeklyReportHtml("TakimA", "2026-W24 (8–12 Haziran 2026)",
                "Ali Müdür", WR_CONTENT, false);
        assertThat(html).contains("Oluşturuldu:")
                .doesNotContain("Onaylayan:").doesNotContain("Gönderim:");
    }

    @Test
    @DisplayName("tint: hex'i beyazla harmanlar (düz açık ton)")
    void tint_blendsTowardWhite() {
        assertThat(EmailNotificationService.tint("#dc2626", 0.12)).isEqualTo("#fbe5e5");
        assertThat(EmailNotificationService.tint("#ffffff", 0.12)).isEqualTo("#ffffff");
        assertThat(EmailNotificationService.tint("#000000", 0.0)).isEqualTo("#ffffff");
    }

    @Test
    @DisplayName("Weekly report HTML: Madde 2 üç sayı da 0 ise otomatik 'kayıt yok' notu; değilse yok")
    void buildWeeklyReportHtml_item2AutoNote() {
        String zero = "{\"version\":1,\"item2\":{\"open_incidents\":0,\"problem_records\":0,\"postmortems\":0}}";
        assertThat(service.buildWeeklyReportHtml("T", "W", "M", zero, false))
                .contains("aşım yaşanan olay, problem veya açık postmortem kaydı bulunmamaktadır");

        String nonZero = "{\"version\":1,\"item2\":{\"open_incidents\":1,\"problem_records\":0,\"postmortems\":0}}";
        assertThat(service.buildWeeklyReportHtml("T", "W", "M", nonZero, false))
                .doesNotContain("kaydı bulunmamaktadır");
    }

    @Test
    @DisplayName("Weekly report HTML: görev listesi checkbox'ları ☑/☐ sembolüne dönüşür (mail uyumu)")
    void buildWeeklyReportHtml_taskListSymbols() {
        String content = "{\"version\":1,\"item3\":{\"notes_md\":\"- [x] yapıldı\\n- [ ] bekleniyor\"}}";
        String html = service.buildWeeklyReportHtml("T", "W", "M", content, false);
        assertThat(html).contains("☑").contains("☐")
                .contains("yapıldı").contains("bekleniyor")
                .doesNotContain("<input");
    }

    @Test
    @DisplayName("Weekly report HTML: eski raporlardaki genel tracking_url hâlâ render edilir")
    void buildWeeklyReportHtml_legacyTrackingUrl() {
        String legacy = "{\"version\":1,\"item2\":{\"open_incidents\":1,\"tracking_url\":\"https://jira/old\"}}";
        String html = service.buildWeeklyReportHtml("T", "W", "M", legacy, false);
        assertThat(html).contains("https://jira/old");
    }

    @Test
    @DisplayName("BD1: haftalık rapor takip bağlantısı javascript:/data:/vbscript: ise TIKLANAMAZ düz metin; https bağlantı kalır")
    void buildWeeklyReportHtml_unsafeTrackingSchemes_notLinked() {
        // Takip bağlantıları kullanıcı girdisi; WeeklyReportService doğrulamıyor → API'ye doğrudan yazılabiliyordu.
        String content = "{\"version\":1,"
                + "\"item1\":{\"tracking_url\":\"javascript:alert(1)\"},"
                + "\"item2\":{\"incidents_url\":\"JaVaScRiPt:alert(2)\",\"problems_url\":\"java\\tscript:alert(3)\","
                + "\"postmortems_url\":\"data:text/html;base64,PHNjcmlwdD5hbGVydCg0KTwvc2NyaXB0Pg==\","
                + "\"tracking_url\":\"https://www.example.com/kayitlar\"}}";
        String html = service.buildWeeklyReportHtml("T", "W", "M", content, false);

        java.util.regex.Matcher m = java.util.regex.Pattern.compile("href=\"([^\"]*)\"").matcher(html);
        java.util.List<String> hrefs = new java.util.ArrayList<>();
        while (m.find()) hrefs.add(m.group(1));
        assertThat(hrefs).as("hiçbir href tehlikeli şema taşımamalı")
                .noneMatch(h -> h.toLowerCase().replaceAll("[\\s\\x00-\\x1f]", "").matches("^(javascript|data|vbscript):.*"));
        assertThat(hrefs).contains("https://www.example.com/kayitlar");
        // Değer kaybolmaz: düz (tıklanamaz) metin olarak görünür.
        assertThat(html).contains("javascript:alert(1)").contains("JaVaScRiPt:alert(2)");
    }

    @Test
    @DisplayName("Weekly report HTML: Madde 1 durum dağılımı dört kutu; dağılım boşsa eski tekil Durum satırı; ikisi de yoksa hiçbiri")
    void buildWeeklyReportHtml_item1StatusBreakdown() {
        String counts = "{\"version\":1,\"item1\":{\"total\":11,\"urgent\":1,\"status_counts\":{\"working\":5,\"planned\":3,\"on_hold\":1,\"done\":2},"
                + "\"status_text\":\"Çalışılıyor\"}}";
        String html = service.buildWeeklyReportHtml("T", "W", "M", counts, false);
        assertThat(html).contains(">Durum dağılımı</p>")
                .contains(">Çalışılıyor</p>").contains(">Planlandı</p>").contains(">Beklemede</p>").contains(">Tamamlandı</p>")
                .doesNotContain("<strong>Durum:</strong>");   // dağılım varken eski tekil satır basılmaz
        assertThat(com.sitemonitor.service.mail.MailKit.plainTextFor(html))
                .contains("Çalışılıyor: 5").contains("Planlandı: 3").contains("Beklemede: 1").contains("Tamamlandı: 2");

        // Eski rapor: dağılım yok (ya da hepsi 0) → tekil status_text geri döner
        String legacy = "{\"version\":1,\"item1\":{\"total\":3,\"status_text\":\"Planlandı\",\"status_counts\":{\"working\":0}}}";
        String old = service.buildWeeklyReportHtml("T", "W", "M", legacy, false);
        assertThat(old).contains("<strong>Durum:</strong> Planlandı").doesNotContain("Durum dağılımı");

        // Bozuk alanlar çökertmez; ikisi de yoksa satır yok
        String broken = "{\"version\":1,\"item1\":{\"status_counts\":\"x\"}}";
        assertThat(service.buildWeeklyReportHtml("T", "W", "M", broken, false))
                .doesNotContain("Durum dağılımı").doesNotContain("<strong>Durum:</strong>");
    }

    @Test
    @DisplayName("Weekly report HTML: forEmail=true cid dönüşümü, false /api URL korunur")
    void buildWeeklyReportHtml_cidRewrite() {
        String forMail = service.buildWeeklyReportHtml("T", "W", "M", WR_CONTENT, true);
        assertThat(forMail).contains("cid:img5");
        assertThat(forMail).doesNotContain("/api/weekly-reports/images/5");

        String forUi = service.buildWeeklyReportHtml("T", "W", "M", WR_CONTENT, false);
        assertThat(forUi).contains("/api/weekly-reports/images/5");
        assertThat(forUi).doesNotContain("cid:img5");
    }

    @Test
    @DisplayName("Weekly report HTML: görsel genişliği konuma göre dinamik (madde1→556, kanal→520); Outlook width attr")
    void buildWeeklyReportHtml_imageWidths() {
        // id 7 → madde 1 (tavan 556); id 5 → madde 4 kanal alt-kartı (tavan 520) — 640px akışkan rapor kartı
        String content = "{\"version\":1,"
                + "\"item1\":{\"notes_md\":\"![A](/api/weekly-reports/images/7)\"},"
                + "\"item4\":{\"channels\":[{\"id\":\"c-1\",\"name\":\"İnternet\","
                + "\"notes_md\":\"![B](/api/weekly-reports/images/5)\"}]}}";

        // Geniş görseller → bulundukları bölümün tavanına kırpılır (dinamik)
        String wide = service.buildWeeklyReportHtml("T", "W", "M", content, true,
                java.util.Map.of(7L, 1600, 5L, 1600));
        assertThat(wide).contains("width=\"556\"").contains("max-width:556px")   // madde 1
                .contains("width=\"520\"").contains("max-width:520px")           // madde 4 kanal
                .contains("display:block").contains("cid:img7").contains("cid:img5");

        // Dar görsel → doğal genişliğinde kalır (upscale yok)
        String narrow = service.buildWeeklyReportHtml("T", "W", "M", content, true,
                java.util.Map.of(7L, 300, 5L, 300));
        assertThat(narrow).contains("width=\"300\"").contains("max-width:300px");

        // Genişlik bilinmiyorsa bölüm tavanı fallback (madde1→556, kanal→520)
        String fallback = service.buildWeeklyReportHtml("T", "W", "M", content, true, null);
        assertThat(fallback).contains("width=\"556\"").contains("width=\"520\"");

        // Önizleme: /api URL korunur + inline max-width:100%, sabit width attr yok
        String preview = service.buildWeeklyReportHtml("T", "W", "M", content, false);
        assertThat(preview).contains("/api/weekly-reports/images/7")
                .contains("max-width:100%").doesNotContain("width=\"556\"");
    }

    @Test
    @DisplayName("Weekly report HTML: markdown içindeki raw HTML escape edilir")
    void buildWeeklyReportHtml_escapesInjectedHtml() {
        String content = "{\"version\":1,\"item3\":{\"notes_md\":\"<script>alert(1)</script>\"}}";
        String html = service.buildWeeklyReportHtml("T", "W", "M", content, false);
        assertThat(html).doesNotContain("<script>alert(1)</script>");
    }

    @Test
    @DisplayName("D-3: markdown'daki javascript:/vbscript:/data: bağlantısı href ÜRETMEZ; http, göreli ve mail CID görseli korunur")
    void buildWeeklyReportHtml_neutralisesDangerousLinkSchemes() {
        String content = "{\"version\":1,\"item3\":{\"notes_md\":\""
                + "[tikla](javascript:alert(1)) [vb](VBScript:msgbox) [veri](data:text/html;base64,PHNjcmlwdD4=) "
                + "[kayit](https://jira.example.com/x) [goreli](/api/weekly-reports/images/5)\"},"
                + "\"item4\":{\"channels\":[{\"id\":\"c-1\",\"name\":\"Kanal\",\"notes_md\":\"![g](/api/weekly-reports/images/5)\"}]}}";

        String preview = service.buildWeeklyReportHtml("T", "W", "M", content, false);
        assertThat(preview.toLowerCase(java.util.Locale.ROOT))
                .doesNotContain("href=\"javascript:")
                .doesNotContain("href=\"vbscript:")
                .doesNotContain("href=\"data:");
        assertThat(preview).contains("href=\"https://jira.example.com/x\"")
                .contains("href=\"/api/weekly-reports/images/5\"");

        // Mail yolu: görsel CID'e çevrilir ve sanitizer onu BOŞALTMAZ (commonmark varsayılanı cid: tanımıyor).
        String mail = service.buildWeeklyReportHtml("T", "W", "M", content, true);
        assertThat(mail).contains("cid:img5");
    }

    @Test
    @DisplayName("sendHtml disabled → SKIPPED_DISABLED")
    void sendHtml_disabled_skipped() {
        String result = service.sendHtml(new String[]{"to@test.com"}, new String[]{"cc@test.com"},
                "Konu", "<html/>", null);
        assertThat(result).isEqualTo("SKIPPED_DISABLED");
    }

    @Test
    @DisplayName("sendHtml force=true → mail devre dışıyken bile SKIP etmez, gönderime gider (login-issue mute bypass)")
    void sendHtml_forced_bypassesDisabled() {
        // settingsService varsayılan olarak disabled (setUp'ta settings(false)); force=true isEnabled kısa-devresini atlar.
        JavaMailSenderImpl spySender = spy(new JavaMailSenderImpl());
        doNothing().when(spySender).send(any(MimeMessage.class));
        when(smtpMailService.currentSender()).thenReturn(spySender);

        String result = service.sendHtml(new String[]{"to@test.com"}, null, "Konu", "<html/>", null, true);

        assertThat(result).isEqualTo("SENT");
        verify(spySender).send(any(MimeMessage.class));
    }

    // ── HTML content ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("sendAlert with enabled flag calls mailSender.send")
    void sendAlert_enabled_callsMailSender() throws Exception {
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        jakarta.mail.internet.MimeMessage mockMsg = mock(jakarta.mail.internet.MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        doNothing().when(sender).send(mockMsg);

        String result = service.sendAlert("to@test.com", "Test subject", "Message body");

        assertThat(result).isEqualTo("SENT");
        verify(sender).send(mockMsg);
    }

    @Test
    @DisplayName("sendResolutionAlert with enabled flag calls mailSender.send")
    void sendResolutionAlert_enabled_callsMailSender() throws Exception {
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        jakarta.mail.internet.MimeMessage mockMsg = mock(jakarta.mail.internet.MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        doNothing().when(sender).send(mockMsg);

        String result = service.sendResolutionAlert(
                "to@test.com", "Subject", "example.com", "EXPIRY", "WARNING",
                25, "john.doe", "2026-05-16T10:00:00", "2026-05-01T08:00:00",
                Map.of("revocation_status", "VALID", "chain_status", "VALID",
                        "deployment_status", "OK", "not_after", "2026-06-01T00:00:00"));

        assertThat(result).isEqualTo("SENT");
        verify(sender).send(mockMsg);
    }

    @Test
    @DisplayName("sendAlert returns FAILED when mailSender throws exception")
    void sendAlert_mailSenderThrows_returnsFailed() {
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        when(sender.createMimeMessage()).thenThrow(new RuntimeException("SMTP error"));

        String result = service.sendAlert("to@test.com", "Subject", "Message");

        assertThat(result).startsWith("FAILED:");
    }

    @Test
    @DisplayName("sendResolutionAlert returns FAILED when mailSender throws exception")
    void sendResolutionAlert_mailSenderThrows_returnsFailed() {
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        when(sender.createMimeMessage()).thenThrow(new RuntimeException("SMTP unavailable"));

        String result = service.sendResolutionAlert(
                "to@test.com", "Subject", "example.com", "EXPIRY", "WARNING",
                null, "admin", null, null, null);

        assertThat(result).startsWith("FAILED:");
    }

    // ── 421 retry sonucunun bildirim loguna geri-yazılması ───────────────────────
    // İlk denemede "QUEUED_RETRY" kaydedilen log, async retry'ların terminal sonucuyla
    // (SENT/FAILED) güncellenir — aksi halde "Alarm gönderilemedi" rozeti yanlış çalışır.

    /** mailRetryExecutor'ı, zamanlanan görevi GECİKMESİZ ve aynı thread'de çalıştıracak
     *  şekilde değiştirir → async retry'lar testte deterministik biter. */
    private void runRetriesInline() {
        ScheduledExecutorService inline = mock(ScheduledExecutorService.class);
        when(inline.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(inv -> { ((Runnable) inv.getArgument(0)).run(); return null; });
        ReflectionTestUtils.setField(service, "mailRetryExecutor", inline);
    }

    @Test
    @DisplayName("doSend: 421 retry'ları tükenince QUEUED_RETRY logu FAILED'a geri-yazılır")
    void retryExhausted_writesBackFailed() throws Exception {
        String subject = "[SiteMonitor YÜKSEK] kartfree.com — DNS";
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        MimeMessage mockMsg = mock(MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        when(mockMsg.getSubject()).thenReturn(subject);
        // her gönderim 421 → tüm denemeler tükenir → terminal FAILED
        doThrow(new MailSendException("421 4.4.2 Try again later")).when(sender).send(mockMsg);
        runRetriesInline();
        NotificationLog stuck = new NotificationLog();
        stuck.setEmailStatus("QUEUED_RETRY: 421 4.4.2 Try again later");
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(Optional.of(stuck));

        String result = service.sendAlert("to@test.com", subject, "msg");

        assertThat(result).startsWith("QUEUED_RETRY");          // caller'a ilk denemenin sonucu döner
        assertThat(stuck.getEmailStatus()).startsWith("FAILED:"); // log terminal duruma geri-yazıldı
        verify(notificationLogRepo).save(stuck);
    }

    /**
     * Bellek tavanı (2026-08-20 bellek denetimi). mailRetryExecutor'ın DelayedWorkQueue'su
     * SINIRSIZDIR ve planlanan her görev closure'ıyla TÜM MimeMessage'ı (HTML gövde, gömülü logo,
     * PDF ekleri) canlı tutar. SMTP uzun süre 421 dönerken bekleyen mesaj sayısı kadar tam e-posta
     * bellekte birikirdi. Bu test, görevleri HİÇ çalıştırmayan bir executor ile fan-out'u simüle
     * eder: tavan aşılmamalı ve tavana çarpan gönderim sessizce yutulmayıp FAILED dönmeli.
     */
    @Test
    @DisplayName("421 retry kuyruğu tavana ulaşınca yeni retry PLANLANMAZ ve gönderim FAILED döner (bellek tavanı)")
    void retryQueue_capReached_dropsInsteadOfGrowing() throws Exception {
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        MimeMessage mockMsg = mock(MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        when(mockMsg.getSubject()).thenReturn("[SiteMonitor] tavan testi");
        doThrow(new MailSendException("421 4.4.2 Try again later")).when(sender).send(mockMsg);

        // Görevleri ASLA çalıştırmayan executor → bekleyenler birikir (gerçek 421 fırtınası).
        ScheduledExecutorService neverRuns = mock(ScheduledExecutorService.class);
        when(neverRuns.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenReturn(null);
        ReflectionTestUtils.setField(service, "mailRetryExecutor", neverRuns);

        String lastResult = null;
        for (int i = 0; i < 60; i++) {                       // tavan 50 → son 10 gönderim reddedilmeli
            lastResult = service.sendAlert("to@test.com", "[SiteMonitor] tavan testi", "msg");
        }

        assertThat(service.pendingRetryCount()).isLessThanOrEqualTo(50);
        assertThat(lastResult).isEqualTo("FAILED: retry kuyruğu dolu");
        // Tavana kadar olanlar gerçekten planlandı (sessizce hiç denenmemiş olmasın).
        verify(neverRuns, times(50)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    // ── Çok pod R1 / MP-06 (2026-10-21): kapanışta iptal edilen 421 yeniden denemesi + yetim satırın geç düzeltmesi ──

    @Test
    @DisplayName("MP-06: 421 → yeniden deneme planlandı → pod kapanıyor: iptal edilen görevin QUEUED_RETRY satırı FAILED (sonuç yok) olur, sayaç sıfırlanır")
    void shutdownCancelsPendingRetry_writesFailed() throws Exception {
        String subject = "[SiteMonitor KRİTİK] shutdown.example.com — Erişilebilirlik";
        com.sitemonitor.model.SmtpSettings smtp = settings(true);
        smtp.setRetryDelayMs(60_000);                       // gerçek havuz: görev 60 sn sonra koşacaktı
        when(settingsService.getOrDefaults()).thenReturn(smtp);
        when(smtpMailService.currentSender()).thenReturn(sender);
        MimeMessage mockMsg = mock(MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        when(mockMsg.getSubject()).thenReturn(subject);
        doThrow(new MailSendException("421 4.4.2 Try again later")).when(sender).send(mockMsg);
        NotificationLog stuck = new NotificationLog();
        stuck.setEmailStatus("QUEUED_RETRY: 421 4.4.2 Try again later");
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(Optional.of(stuck));

        assertThat(service.sendAlert("to@test.com", subject, "msg")).startsWith("QUEUED_RETRY");
        assertThat(service.pendingRetryCount()).isEqualTo(1);

        assertThat(service.shutdownRetryExecutor(100)).isEqualTo(1);
        assertThat(stuck.getEmailStatus()).isEqualTo(EmailNotificationService.STATUS_RETRY_CANCELLED_SHUTDOWN);
        assertThat(stuck.getEmailStatus()).as("teknik hata raporu günlüğü bunu 'uygulama içinde yarıda kaldı' okur")
                .startsWith("FAILED: sonuç yok");
        assertThat(service.pendingRetryCount()).isZero();
        verify(notificationLogRepo).save(stuck);

        // Kapanmış havuza yeni 421: "kuyrukta" denmez, dürüst sonuç döner
        assertThat(service.sendAlert("to@test.com", subject, "msg"))
                .isEqualTo(EmailNotificationService.STATUS_RETRY_CANCELLED_SHUTDOWN);
        assertThat(service.pendingRetryCount()).isZero();
    }

    @Test
    @DisplayName("MP-06: yetim sayılıp FAILED yazılmış satırı geç gelen GERÇEK sonuç yine düzeltir (QUEUED_RETRY satırı yoksa)")
    void lateRealResult_correctsOrphanedRow() throws Exception {
        String subject = "[SiteMonitor YÜKSEK] late.example.com — DNS";
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        MimeMessage mockMsg = mock(MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        when(mockMsg.getSubject()).thenReturn(subject);
        doThrow(new MailSendException("421 4.4.2 Try again later")).doNothing().when(sender).send(mockMsg);
        runRetriesInline();
        NotificationLog orphan = new NotificationLog();
        orphan.setEmailStatus(EmailNotificationService.STATUS_RETRY_ORPHANED);
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(Optional.empty());
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject,
                EmailNotificationService.STATUS_RETRY_ORPHANED)).thenReturn(Optional.of(orphan));

        service.sendAlert("to@test.com", subject, "msg");

        assertThat(orphan.getEmailStatus()).isEqualTo("SENT");
        verify(notificationLogRepo).save(orphan);
    }

    @Test
    @DisplayName("MP-06: yeniden deneme zinciri süresi = gecikme × (1 + 2 + 4) — süpürücünün yetim eşiği bundan türer")
    void retryChainDuration() {
        assertThat(EmailNotificationService.retryChainDuration(90_000L)).isEqualTo(java.time.Duration.ofSeconds(630));
        assertThat(EmailNotificationService.retryChainDuration(-5L)).isEqualTo(java.time.Duration.ZERO);
    }

    @Test
    @DisplayName("inceleme D-2: 421 yeniden denemesi kuyrukta yetim eşiğine yaklaşana dek gecikirse GÖNDERİLMEZ — satır 'süresinde başlayamadı' "
            + "FAILED olur (yetim süpürücüsünün 7/24 / rapor yeniden denemesiyle çift posta yok); sınır içinde gecikme gönderir")
    void retryStartingTooLateIsNotSent() throws Exception {
        String subject = "[7/24] KRİTİK · gec.example.com";
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        MimeMessage mockMsg = mock(MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        when(mockMsg.getSubject()).thenReturn(subject);
        doThrow(new MailSendException("421 4.4.2 Try again later")).doNothing().when(sender).send(mockMsg);
        long[] clock = {10_000_000L};
        service.clockMs = () -> clock[0];
        long late = EmailNotificationService.retryStartDeadline(90_000L).toMillis() + 60_000L;
        ScheduledExecutorService delayed = mock(ScheduledExecutorService.class);
        when(delayed.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(inv -> { clock[0] += late; ((Runnable) inv.getArgument(0)).run(); return null; });
        ReflectionTestUtils.setField(service, "mailRetryExecutor", delayed);
        NotificationLog stuck = new NotificationLog();
        stuck.setEmailStatus("QUEUED_RETRY: 421 4.4.2 Try again later");
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(Optional.of(stuck));

        stuck.setRecipientRole(com.sitemonitor.service.noc.NocNotificationService.LOG_ROLE);   // 7/24 — uzlaştırıcı yeniden gönderir

        assertThat(service.sendAlert("to@test.com", subject, "msg")).startsWith("QUEUED_RETRY");
        verify(sender, times(1)).send(mockMsg);
        assertThat(stuck.getEmailStatus()).isEqualTo(EmailNotificationService.STATUS_RETRY_LATE);
        assertThat(EmailNotificationService.retryStartDeadline(90_000L))
                .as("son başlama sınırı yetim eşiğinden önce").isLessThan(EmailNotificationService.orphanAge(90_000L));
        assertThat(EmailNotificationService.STATUS_RETRY_LATE.length()).isLessThanOrEqualTo(255);
    }

    @Test
    @DisplayName("inceleme N4: kimsenin yeniden göndermediği posta (alarm / çözüm …) son başlama sınırını geçse de GÖNDERİLİR "
            + "(eskisi gibi); kanal teknik hata raporu gönderimi düşer (rapor uzlaştırması yeniden gönderir)")
    void lateRetryOnlyDroppedForMailResentElsewhere() throws Exception {
        for (String trigger : new String[]{"INITIAL", com.sitemonitor.service.techerror.TechErrorReportSender.TRIGGER}) {
            org.mockito.Mockito.reset(sender, notificationLogRepo);
            String subject = "[SiteMonitor KRİTİK] gec-" + trigger + ".example.com — Sertifika";
            when(settingsService.getOrDefaults()).thenReturn(settings(true));
            when(smtpMailService.currentSender()).thenReturn(sender);
            MimeMessage mockMsg = mock(MimeMessage.class);
            when(sender.createMimeMessage()).thenReturn(mockMsg);
            when(mockMsg.getAllRecipients()).thenReturn(null);
            when(mockMsg.getSubject()).thenReturn(subject);
            doThrow(new MailSendException("421 4.4.2 Try again later")).doNothing().when(sender).send(mockMsg);
            long[] clock = {10_000_000L};
            service.clockMs = () -> clock[0];
            long late = EmailNotificationService.retryStartDeadline(90_000L).toMillis() + 60_000L;
            ScheduledExecutorService delayed = mock(ScheduledExecutorService.class);
            when(delayed.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                    .thenAnswer(inv -> { clock[0] += late; ((Runnable) inv.getArgument(0)).run(); return null; });
            ReflectionTestUtils.setField(service, "mailRetryExecutor", delayed);
            NotificationLog stuck = new NotificationLog();
            stuck.setEmailStatus("QUEUED_RETRY: 421 4.4.2 Try again later");
            stuck.setRecipientRole("COMBINED");
            stuck.setTrigger(trigger);
            when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                    .thenReturn(Optional.of(stuck));

            assertThat(service.sendAlert("to@test.com", subject, "msg")).startsWith("QUEUED_RETRY");
            if ("INITIAL".equals(trigger)) {
                verify(sender, times(2)).send(mockMsg);
                assertThat(stuck.getEmailStatus()).as("alarm postası geç de olsa gitti").isEqualTo("SENT");
            } else {
                verify(sender, times(1)).send(mockMsg);
                assertThat(stuck.getEmailStatus()).isEqualTo(EmailNotificationService.STATUS_RETRY_LATE);
            }
        }
    }

    @Test
    @DisplayName("inceleme N4: canlılık damgası yalnız bu pod'da BEKLEYEN ve başka yerde uzlaştırılMAYAN yeniden denemelerin satırına yazılır")
    void heartbeatTouchesOnlyPendingRowsNotResentElsewhere() throws Exception {
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        ScheduledExecutorService neverRuns = mock(ScheduledExecutorService.class);
        ReflectionTestUtils.setField(service, "mailRetryExecutor", neverRuns);
        String alarmSubject = "[SiteMonitor KRİTİK] bekleyen.example.com — Sertifika";
        String nocSubject = "[7/24] KRİTİK · bekleyen.example.com";
        for (String subject : new String[]{alarmSubject, nocSubject}) {
            MimeMessage m = mock(MimeMessage.class);
            when(m.getAllRecipients()).thenReturn(null);
            when(m.getSubject()).thenReturn(subject);
            when(sender.createMimeMessage()).thenReturn(m);
            doThrow(new MailSendException("421 4.4.2 Try again later")).when(sender).send(m);
            assertThat(service.sendAlert("to@test.com", subject, "msg")).startsWith("QUEUED_RETRY");
        }
        NotificationLog alarmRow = new NotificationLog();
        alarmRow.setId(11L);
        alarmRow.setEmailStatus("QUEUED_RETRY: 421");
        alarmRow.setTrigger("INITIAL");
        NotificationLog nocRow = new NotificationLog();
        nocRow.setId(12L);
        nocRow.setEmailStatus("QUEUED_RETRY: 421");
        nocRow.setRecipientRole(com.sitemonitor.service.noc.NocNotificationService.LOG_ROLE);
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(alarmSubject, "QUEUED_RETRY"))
                .thenReturn(Optional.of(alarmRow));
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(nocSubject, "QUEUED_RETRY"))
                .thenReturn(Optional.of(nocRow));
        when(notificationLogRepo.touchRetryAlive(anyLong(), anyString())).thenReturn(1);

        assertThat(service.pendingRetryCount()).as("iki bekleyen yeniden deneme").isEqualTo(2);
        assertThat(service.heartbeatPendingRetries("2026-10-22T10:00:00")).isEqualTo(1);
        verify(notificationLogRepo).touchRetryAlive(11L, "2026-10-22T10:00:00");
        verify(notificationLogRepo, never()).touchRetryAlive(eq(12L), anyString());
        assertThat(EmailNotificationService.resentElsewhere(new NotificationLog())).as("rolü / tetiği boş satır").isFalse();
    }

    @Test
    @DisplayName("inceleme D-2: sınırın İÇİNDE geciken 421 yeniden denemesi gönderilir (SENT)")
    void retryDelayedWithinDeadlineIsSent() throws Exception {
        String subject = "[SiteMonitor KRİTİK] sinir.example.com — DNS";
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        MimeMessage mockMsg = mock(MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        when(mockMsg.getSubject()).thenReturn(subject);
        doThrow(new MailSendException("421 4.4.2 Try again later")).doNothing().when(sender).send(mockMsg);
        long[] clock = {10_000_000L};
        service.clockMs = () -> clock[0];
        long within = EmailNotificationService.retryStartDeadline(90_000L).toMillis() - 60_000L;
        ScheduledExecutorService delayed = mock(ScheduledExecutorService.class);
        when(delayed.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(inv -> { clock[0] += within; ((Runnable) inv.getArgument(0)).run(); return null; });
        ReflectionTestUtils.setField(service, "mailRetryExecutor", delayed);
        NotificationLog stuck = new NotificationLog();
        stuck.setEmailStatus("QUEUED_RETRY: 421 4.4.2 Try again later");
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(Optional.of(stuck));

        assertThat(service.sendAlert("to@test.com", subject, "msg")).startsWith("QUEUED_RETRY");
        verify(sender, times(2)).send(mockMsg);
        assertThat(stuck.getEmailStatus()).isEqualTo("SENT");
    }

    @Test
    @DisplayName("doSend: 421 sonrası retry başarılı → QUEUED_RETRY logu SENT'e geri-yazılır")
    void retrySucceeds_writesBackSent() throws Exception {
        String subject = "[SiteMonitor YÜKSEK] genesys.example.com — DNS";
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        MimeMessage mockMsg = mock(MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        when(mockMsg.getSubject()).thenReturn(subject);
        // ilk gönderim 421, ikinci (retry) başarılı
        doThrow(new MailSendException("421 4.4.2 Try again later")).doNothing().when(sender).send(mockMsg);
        runRetriesInline();
        NotificationLog stuck = new NotificationLog();
        stuck.setEmailStatus("QUEUED_RETRY: 421 4.4.2 Try again later");
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(Optional.of(stuck));

        String result = service.sendAlert("to@test.com", subject, "msg");

        assertThat(result).startsWith("QUEUED_RETRY");
        assertThat(stuck.getEmailStatus()).isEqualTo("SENT");   // retry başarılı → log SENT'e geri-yazıldı
        verify(notificationLogRepo).save(stuck);
    }

    @Test
    @DisplayName("inceleme 2026-10-18: aynı konu iki alıcıya ayrı postayla gittiyse (her PO'ya onay isteği) 421 yeniden deneme sonucu ALICISI eşleşen kuyruk satırına yazılır — en yeni satıra değil; alıcı eşleşmezse eski kural (konuya göre en yeni)")
    void retryWriteBackMatchesRecipient() throws Exception {
        String subject = "[Onay bekliyor] Mobil Kanalı Teknik Hata Mesajları - Eylül 2026";
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        MimeMessage mockMsg = mock(MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        when(mockMsg.getSubject()).thenReturn(subject);
        when(mockMsg.getRecipients(jakarta.mail.Message.RecipientType.TO))
                .thenReturn(new jakarta.mail.Address[] { new jakarta.mail.internet.InternetAddress("PO1@example.com") });
        doThrow(new MailSendException("421 4.4.2 Try again later")).doNothing().when(sender).send(mockMsg);
        runRetriesInline();
        NotificationLog po1 = new NotificationLog();
        po1.setRecipientEmail("po1@example.com");
        po1.setEmailStatus("QUEUED_RETRY: 421");
        NotificationLog po2 = new NotificationLog();                  // aynı konu, DAHA YENİ satır (başka PO)
        po2.setRecipientEmail("po2@example.com");
        po2.setEmailStatus("QUEUED_RETRY: 421");
        when(notificationLogRepo.findTop20BySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(java.util.List.of(po2, po1));
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(Optional.of(po2));

        service.sendAlert("po1@example.com", subject, "msg");

        assertThat(po1.getEmailStatus()).isEqualTo("SENT");
        assertThat(po2.getEmailStatus()).as("başka PO'nun satırı").startsWith("QUEUED_RETRY");
        verify(notificationLogRepo).save(po1);
        // Alıcısı eşleşen satır yok (ör. günlükte grup adı): eski kural — konuya göre en yeni
        NotificationLog group = new NotificationLog();
        group.setRecipientEmail("7/24 ekibi");
        when(notificationLogRepo.findTop20BySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(java.util.List.of(group));
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(Optional.of(group));
        assertThat(service.retryRowFor(subject, java.util.Set.of("po1@example.com"))).isSameAs(group);
        assertThat(service.retryRowFor(subject, java.util.Set.of())).isSameAs(group);
        // Tam adres eşleşmesi: "ba@x" "a@x"i içermez; sığdırılmış liste ("… +3") ilk adreslerle eşleşir
        assertThat(EmailNotificationService.recipientMatches("ba@example.com", java.util.Set.of("a@example.com"))).isFalse();
        assertThat(EmailNotificationService.recipientMatches("x@example.com, a@example.com … +3", java.util.Set.of("a@example.com"))).isTrue();
        assertThat(EmailNotificationService.recipientMatches(null, java.util.Set.of("a@example.com"))).isFalse();
    }

    @Test
    @DisplayName("inceleme 2026-10-18: 421 geri yazımı — alıcı sütunu ADRES taşıyıp eşleşmeyen satıra asla yazılmaz (aynı konulu başka PO'nun satırı SENT olmaz; hiçbir şey yazılmaz, bir WARN); konuya göre yedek yalnız karşılaştırılamayan (adressiz) satır için")
    void retryWriteBackNeverHitsAnotherRecipient() throws Exception {
        String subject = "[Onay bekliyor] Mobil Kanalı Teknik Hata Mesajları - Eylül 2026";
        NotificationLog po2 = new NotificationLog();
        po2.setRecipientEmail("po2@example.com");
        po2.setEmailStatus("QUEUED_RETRY: 421");
        when(notificationLogRepo.findTop20BySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(java.util.List.of(po2));
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(Optional.of(po2));
        int warnsBefore = (int) classAppender.list.stream().filter(e -> e.getLevel() == Level.WARN).count();
        assertThat(service.retryRowFor(subject, java.util.Set.of("po1@example.com"))).as("başka PO'nun satırı").isNull();
        assertThat(classAppender.list.stream().filter(e -> e.getLevel() == Level.WARN).count()).isEqualTo(warnsBefore + 1L);
        assertThat(classAppender.list.get(classAppender.list.size() - 1).getFormattedMessage()).contains("yazılmadı").contains(subject);

        // Uçtan uca: 421 sonrası başarılı yeniden deneme po2'nin satırına DOKUNMAZ
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        MimeMessage mockMsg = mock(MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        when(mockMsg.getSubject()).thenReturn(subject);
        when(mockMsg.getRecipients(jakarta.mail.Message.RecipientType.TO))
                .thenReturn(new jakarta.mail.Address[] { new jakarta.mail.internet.InternetAddress("po1@example.com") });
        doThrow(new MailSendException("421 4.4.2 Try again later")).doNothing().when(sender).send(mockMsg);
        runRetriesInline();
        service.sendAlert("po1@example.com", subject, "msg");
        assertThat(po2.getEmailStatus()).startsWith("QUEUED_RETRY");
        verify(notificationLogRepo, never()).save(po2);

        // Karşılaştırılamayan (adressiz) satır eşleşen yoksa yedek olur; adresli satırlar arasında kalsa da
        NotificationLog group = new NotificationLog();
        group.setRecipientEmail("7/24 ekibi");
        when(notificationLogRepo.findTop20BySubjectAndEmailStatusStartingWithOrderByIdDesc(subject, "QUEUED_RETRY"))
                .thenReturn(java.util.List.of(po2, group));
        assertThat(service.retryRowFor(subject, java.util.Set.of("po1@example.com"))).isSameAs(group);
        assertThat(EmailNotificationService.comparableRecipients("a@x.io, b@x.io … +3")).isTrue();
        assertThat(EmailNotificationService.comparableRecipients("7/24 ekibi")).isFalse();
        assertThat(EmailNotificationService.comparableRecipients(null)).isFalse();
        assertThat(EmailNotificationService.comparableRecipients("")).isFalse();
    }

    @Test
    @DisplayName("sendAlert (plain) with enabled flag and REVOKED type includes correct HTML")
    void sendAlert_revokedType_emailEnabled_sends() throws Exception {
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        jakarta.mail.internet.MimeMessage mockMsg = mock(jakarta.mail.internet.MimeMessage.class);
        when(sender.createMimeMessage()).thenReturn(mockMsg);
        when(mockMsg.getAllRecipients()).thenReturn(null);
        doNothing().when(sender).send(mockMsg);

        String result = service.sendAlert(
                "to@test.com", "[SiteMonitor KRİTİK] revoked.com — İptal Edildi",
                "KRİTİK: sertifika iptal edildi.", "revoked.com", "CRITICAL", "REVOKED", null,
                Map.of("revocation_status", "REVOKED", "chain_status", "VALID",
                        "deployment_status", "OK"));

        assertThat(result).isEqualTo("SENT");
    }

    // ── Olay bildirimi HTML — tarihler her zaman Europe/Istanbul (UTC+3) ──────────

    @Test
    @DisplayName("buildIncidentNotificationHtml: UTC tarihler IST'ye çevrilir (+3) + çözüldü eyebrow")
    void incidentHtml_localTime() {
        Map<String, Object> inc = new HashMap<>();
        inc.put("title", "Ödeme servisi kesintisi");
        inc.put("team_name", "Dijital SY");
        inc.put("severity", "CRITICAL");
        inc.put("status", "RESOLVED");
        inc.put("occurred_at", "2026-06-18T10:00:00");  // 10:00 UTC → 13:00 IST
        inc.put("resolved_at", "2026-06-18T12:30:00");  // 12:30 UTC → 15:30 IST

        String html = service.buildIncidentNotificationHtml(inc, "Müdür Bey", "RESOLVED",
                "https://cm.example.com/?tab=incident-history");

        assertThat(html).contains("18.06.2026 13:00");          // occurred_at IST (başlık bandının alt satırı)
        assertThat(html).contains(">15:30</p>");                // resolved_at IST (zaman çizelgesi: gün ve saat ayrı satır)
        assertThat(html).doesNotContain("18.06.2026 10:00");    // ham UTC sızmamalı
        assertThat(html).doesNotContain(">10:00</p>").doesNotContain(">12:30</p>");
        String text = com.sitemonitor.service.mail.MailKit.plainTextFor(html);
        assertThat(text).contains("Oluş: 18.06.2026 13:00\n").contains("Çözülme: 18.06.2026 15:30\n")
                .contains("Çözüm: oluştan 2 sa 30 dk sonra");
        assertThat(html).contains("Olay Çözüldü");              // RESOLVED eyebrow
        assertThat(html).contains("Müdür Bey");
    }

    @Test
    @DisplayName("buildAlertEmailHtml: KEYWORD alarmı kendine özgü şablon — cert alanları YOK")
    void keywordAlert_ownTemplate() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("url", "https://www.example.com/");
        ctx.put("keyword", "Can Demir");
        ctx.put("operator", "GTE");
        ctx.put("match_count", 3);
        ctx.put("occurrences", 1);
        ctx.put("monitor_id", 42);
        ctx.put("http_status", 200);
        ctx.put("first_failure_at", "2026-06-23T12:00:00");
        String html = service.buildAlertEmailHtml("[SiteMonitor KRİTİK] keyword",
                "KRİTİK: kelime bulunamıyor", "https://www.example.com/", "CRITICAL", "KEYWORD", null, ctx);
        assertThat(html).contains("İçerik (Keyword) İzleme");
        assertThat(html).contains("Aranan kelime");
        assertThat(html).contains("Can Demir");
        assertThat(html).contains("en az 3 kez");                 // opPhrase
        assertThat(html).contains("tab=keyword");                 // CTA deep-link (&amp; ile escape'li)
        assertThat(html).contains("monitor=42");
        // cert/expiry şablonundan hiçbir alan sızmamalı
        assertThat(html).doesNotContain("Son Kullanma");
        assertThat(html).doesNotContain("Veren Kurum");
        assertThat(html).doesNotContain("Geçerlilik Başlangıcı");
    }

    @Test
    @DisplayName("buildAlertEmailHtml: PING_DOWN alarmı kendine özgü şablon — cert alanları YOK")
    void pingAlert_ownTemplate() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("host", "10.0.0.1");
        ctx.put("ip_version", "v4");
        ctx.put("packet_loss", 100);
        ctx.put("first_failure_at", "2026-06-23T12:00:00");
        String html = service.buildAlertEmailHtml("[SiteMonitor KRİTİK] ping",
                "KRİTİK: host yanıt vermiyor", "10.0.0.1", "CRITICAL", "PING_DOWN", null, ctx);
        assertThat(html).contains("Ping (ICMP) İzleme");
        assertThat(html).contains("Host Yanıt Vermiyor");
        assertThat(html).contains("10.0.0.1");
        assertThat(html).doesNotContain("Son Kullanma");
        assertThat(html).doesNotContain("Veren Kurum");
    }

    @Test
    @DisplayName("buildResolutionEmailHtml: KEYWORD/PING çözüldü kendine özgü — cert alanları YOK")
    void keywordPingResolved_ownTemplate() {
        String kw = service.buildResolutionEmailHtml("https://www.example.com/", "KEYWORD", "CRITICAL",
                null, "Sistem (otomatik)", "2026-06-23T13:00:00", "2026-06-23T12:00:00", null);
        assertThat(kw).contains("İçerik Doğrulaması Yeniden Başarılı");
        assertThat(kw).doesNotContain("Son Kullanma");
        String pg = service.buildResolutionEmailHtml("10.0.0.1", "PING_DOWN", "CRITICAL",
                null, "Sistem (otomatik)", "2026-06-23T13:00:00", "2026-06-23T12:00:00", null);
        assertThat(pg).contains("Host Yeniden Yanıt Veriyor");
        assertThat(pg).doesNotContain("Son Kullanma");
    }

    @Test
    @DisplayName("buildResolutionEmailHtml (executive): sertifika çözüldü — çözülme tarihi IST insan-okur (+3)")
    void resolutionHtml_localTime() {
        String html = service.buildResolutionEmailHtml(
                "example.com", "EXPIRY", "WARNING", 12,
                "system", "2026-06-18T07:15:00", "2026-06-17T22:00:00", null);

        assertThat(html).contains("example.com").contains("ÇÖZÜLDÜ");
        assertThat(html).contains("18 Haziran 2026 10:15");     // resolvedAt 07:15 UTC → 10:15 IST (+3)
        assertThat(html).doesNotContain("07:15");               // ham UTC sızmamalı
    }

    @Test
    @DisplayName("buildResolutionEmailHtml (domain çözüldü): yenilenen bitiş tarihi + kalan gün + registrar bağlamı gösterilir")
    void resolutionHtml_domainEnriched() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("domain", "kartfree.com");
        ctx.put("expiry_date", "2027-08-06T00:00:00");
        ctx.put("days_remaining", 365);
        ctx.put("registrar", "GoDaddy.com, LLC");
        ctx.put("status_codes", "clientTransferProhibited");
        String html = service.buildResolutionEmailHtml(
                "kartfree.com", "DOMAINMON_EXPIRY", "INFO", 365,
                "Sistem (otomatik)", "2026-07-23T14:58:00", "2026-07-20T09:00:00", ctx);

        assertThat(html).contains("ÇÖZÜLDÜ");
        assertThat(html).contains("Ağustos 2027");         // yenilenen bitiş tarihi (insan-okur)
        assertThat(html).contains("365 gün");              // kalan süre
        assertThat(html).contains("GoDaddy.com, LLC");     // registrar
        assertThat(html).contains("clientTransferProhibited"); // EPP kodu pill

        String text = service.buildResolutionEmailText(
                "kartfree.com", "DOMAINMON_EXPIRY", "Sistem (otomatik)", "2026-07-23T14:58:00",
                "2026-07-20T09:00:00", ctx);
        assertThat(text).contains("Yeni Bitiş Tarihi").contains("Ağustos 2027").contains("365 gün");
    }

    // ── Mail TRACE logging + hata stack izi (com.sitemonitor.mail) ────────────────

    @Test
    @DisplayName("Gönderim başarısız: ERROR'da tam stack + TRACE'te SMTP bağlamı/konu — mail GÖVDESİ loglanmaz")
    void doSend_failure_errorHasStack_traceHasContext_noBody() {
        mailLogger.setLevel(Level.TRACE);
        when(settingsService.getOrDefaults()).thenReturn(settingsEnabledFull());
        JavaMailSenderImpl spySender = spy(new JavaMailSenderImpl());
        doThrow(new MailSendException("550 mailbox unavailable")).when(spySender).send(any(MimeMessage.class));
        when(smtpMailService.currentSender()).thenReturn(spySender);

        String result = service.sendAlert("to@test.com", "KONU-X", "GIZLI-GOVDE-12345");

        assertThat(result).startsWith("FAILED:");

        // ERROR satırına tam stack iliştirildi (TRACE açmaya gerek yok)
        ILoggingEvent err = classAppender.list.stream()
                .filter(e -> e.getFormattedMessage().startsWith("✗ E-posta gönderilemedi"))
                .reduce((a, b) -> b).orElseThrow();
        assertThat(err.getThrowableProxy()).isNotNull();
        assertThat(err.getThrowableProxy().getClassName()).contains("MailSendException");

        // TRACE ayrıntı: SMTP bağlamı + konu var; mail GÖVDESİ asla yok
        String trace = lastMailLine("✗ SMTP hata ayrıntı");
        assertThat(trace).contains("smtp.test:587").contains("konu=KONU-X").contains("timeout(");
        assertThat(trace).doesNotContain("GIZLI-GOVDE-12345");
        // Gönderim-öncesi giriş TRACE'i de basıldı (her gönderimde)
        assertThat(lastMailLine("→ SMTP gönderim")).contains("deneme=1/4").contains("smtp.test:587");
    }

    @Test
    @DisplayName("Gönderim başarılı: TRACE'te '✓ SMTP gönderim OK ... süre=' satırı")
    void doSend_success_tracesOkWithDuration() {
        mailLogger.setLevel(Level.TRACE);
        when(settingsService.getOrDefaults()).thenReturn(settingsEnabledFull());
        JavaMailSenderImpl spySender = spy(new JavaMailSenderImpl());
        doNothing().when(spySender).send(any(MimeMessage.class));
        when(smtpMailService.currentSender()).thenReturn(spySender);

        String result = service.sendAlert("to@test.com", "KONU-X", "mesaj");

        assertThat(result).isEqualTo("SENT");
        assertThat(lastMailLine("✓ SMTP gönderim OK")).contains("süre=").contains("TO=to@test.com");
    }

    @Test
    @DisplayName("TRACE kapalı (INFO): com.sitemonitor.mail'e hiç TRACE satırı düşmez")
    void traceOff_noMailTraceLines() {
        mailLogger.setLevel(Level.INFO);
        when(settingsService.getOrDefaults()).thenReturn(settingsEnabledFull());
        JavaMailSenderImpl spySender = spy(new JavaMailSenderImpl());
        doNothing().when(spySender).send(any(MimeMessage.class));
        when(smtpMailService.currentSender()).thenReturn(spySender);

        service.sendAlert("to@test.com", "KONU-X", "mesaj");

        boolean anyTrace = mailAppender.list.stream().anyMatch(e -> e.getLevel() == Level.TRACE);
        assertThat(anyTrace).isFalse();
    }

    @Test
    @DisplayName("421 rate-limit: WARN + async retry kuyruğu; TRACE'te '⏳ SMTP 421 ayrıntı'")
    void error421_warnsAndQueuesRetry_traceDetail() {
        mailLogger.setLevel(Level.TRACE);
        when(settingsService.getOrDefaults()).thenReturn(settingsEnabledFull());
        JavaMailSenderImpl spySender = spy(new JavaMailSenderImpl());
        doThrow(new MailSendException("421 4.7.0 Too many messages")).when(spySender).send(any(MimeMessage.class));
        when(smtpMailService.currentSender()).thenReturn(spySender);

        String result = service.sendAlert("to@test.com", "KONU-X", "mesaj");

        assertThat(result).startsWith("QUEUED_RETRY");
        boolean warned = classAppender.list.stream()
                .anyMatch(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains("421 rate limit"));
        assertThat(warned).isTrue();
        assertThat(lastMailLine("⏳ SMTP 421 ayrıntı")).contains("smtp.test:587");
    }

    @Test
    @DisplayName("Hazırlık hatası (createMimeMessage atar): ERROR'da tam stack")
    void prepFailure_errorHasStack() {
        when(settingsService.getOrDefaults()).thenReturn(settingsEnabledFull());
        when(smtpMailService.currentSender()).thenReturn(sender);
        when(sender.createMimeMessage()).thenThrow(new RuntimeException("boom-prep"));

        String result = service.sendAlert("to@test.com", "KONU-X", "mesaj");

        assertThat(result).startsWith("FAILED:");
        ILoggingEvent err = classAppender.list.stream()
                .filter(e -> e.getFormattedMessage().startsWith("✗ E-posta hazırlanamadı"))
                .reduce((a, b) -> b).orElseThrow();
        assertThat(err.getThrowableProxy()).isNotNull();
        assertThat(err.getThrowableProxy().getMessage()).contains("boom-prep");
    }

    // ── Login sorun bildirimi mailleri (HTML escape + cid + IP/UA görünürlük + alıcı düzeni) ─────────
    // HTML gövde doğrudan buildLoginIssueHtml (private) üzerinden doğrulanır: send() stub'landığında
    // MimeMessage.saveChanges() çalışmaz → getContent() gövdeyi materyalize etmez. Reflection deterministik.

    @Test
    @DisplayName("Sorun bildirimi (admin) HTML'i: referans, user-değeri escape'li, cid görsel, IP/UA görünür")
    void loginIssueReport_htmlEscapesCidAndShowsIp() {
        EmailNotificationService.InlineImage img =
                new EmailNotificationService.InlineImage("shot0", new byte[]{1, 2, 3}, "image/png");
        String html = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "buildLoginIssueHtml",
                "LIR-2026-000042", "N<script>", "reporter@example.com", "HTTP 423 <b>x</b>", "mesaj & <tag>",
                java.util.List.of(img), "10.1.2.3", "curl/8", "2026-07-24T09:00:00", false);

        assertThat(html).contains("LIR-2026-000042");
        assertThat(html).contains("N&lt;script&gt;").doesNotContain("N<script>");   // XSS: kullanıcı değeri escape'li
        assertThat(html).contains("cid:shot0");                                      // görsel inline referansı
        assertThat(html).contains("10.1.2.3").contains("curl/8");                    // admin varyantı IP/UA gösterir
        assertThat(html).contains("reporter@example.com");                            // admin varyantı bildiren e-postasını gösterir
    }

    @Test
    @DisplayName("Bildiren onay (ACK) HTML'i: referans var; IP/UA satırı GİZLİ (forReporter)")
    void loginIssueAck_htmlHidesIpUa() {
        String html = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "buildLoginIssueHtml",
                "LIR-2026-000042", "N1", "reporter@example.com", "HTTP 423", "mesaj",
                java.util.List.of(), null, null, "2026-07-24T09:00:00", true);

        assertThat(html).contains("LIR-2026-000042");
        assertThat(html).doesNotContain("IP Adresi").doesNotContain("Tarayıcı");   // bildirene IP/UA satırı yok
        assertThat(html).doesNotContain("reporter@example.com");                    // bildirene kendi e-postası satırı gösterilmez
    }

    @Test
    @DisplayName("2026-10-08: kimliksiz login bildirimi NÖTR onayı — yalnız referans + zaman; kullanıcı girdisi ve görsel YOK")
    void loginIssueAckNeutral_carriesNoUserContent() throws Exception {
        String html = service.buildLoginIssueAckNeutralHtml("LIR-2026-000042", "2026-07-24T09:00:00");
        assertThat(html).contains("LIR-2026-000042").contains("Sorun bildiriminiz alındı");
        assertThat(html).doesNotContain("cid:shot").doesNotContain("Ekran Görüntü").doesNotContain("Açıklama").doesNotContain("Hata Mesajı")
                .doesNotContain("Kullanıcı Adı");

        // Gönderim: tek alıcı, ek/inline görsel YOK, konu sunucu üretimi referansı taşır.
        when(settingsService.getOrDefaults()).thenReturn(settingsEnabledFull());
        JavaMailSenderImpl spySender = spy(new JavaMailSenderImpl());
        doNothing().when(spySender).send(any(MimeMessage.class));
        when(smtpMailService.currentSender()).thenReturn(spySender);
        var res = service.sendLoginIssueAckNeutral("bildiren@example.com", "LIR-2026-000042", "2026-07-24T09:00:00", false);
        assertThat(res.subject()).isEqualTo("[Site Monitor] Sorun bildiriminiz alındı — LIR-2026-000042");
        assertThat(res.bodyHtml()).isEqualTo(html);
        assertThat(service.sendLoginIssueAckNeutral(" ", "LIR-1", "2026-07-24T09:00:00", false).status())
                .isEqualTo("SKIPPED_NO_RECIPIENT");
    }

    @Test
    @DisplayName("Çözüldü maili: bildiren To + admin CC; bildiren yoksa admin To olur")
    void loginIssueResolved_recipientArrangement() throws Exception {
        when(settingsService.getOrDefaults()).thenReturn(settingsEnabledFull());
        JavaMailSenderImpl spySender = spy(new JavaMailSenderImpl());
        doNothing().when(spySender).send(any(MimeMessage.class));
        when(smtpMailService.currentSender()).thenReturn(spySender);

        service.sendLoginIssueResolved("reporter@example.com", "admin@example.com", "LIR-2026-000009",
                "N9", "HTTP 423", "giriş yok", "2026-07-24T08:00:00",
                "hesap açıldı", "2026-07-24T10:00:00", java.util.List.of(), false);
        org.mockito.ArgumentCaptor<MimeMessage> cap = org.mockito.ArgumentCaptor.forClass(MimeMessage.class);
        verify(spySender).send(cap.capture());
        MimeMessage msg = cap.getValue();
        assertThat(java.util.Arrays.toString(msg.getRecipients(jakarta.mail.Message.RecipientType.TO)))
                .contains("reporter@example.com");
        assertThat(java.util.Arrays.toString(msg.getRecipients(jakarta.mail.Message.RecipientType.CC)))
                .contains("admin@example.com");
        assertThat(msg.getSubject()).contains("LIR-2026-000009");

        // Bildiren yok → admin To olur (boş To olmasın).
        reset(spySender);
        doNothing().when(spySender).send(any(MimeMessage.class));
        service.sendLoginIssueResolved(null, "admin@example.com", "LIR-2026-000010",
                "N10", null, "msg", "2026-07-24T08:00:00", null, "2026-07-24T10:00:00", java.util.List.of(), false);
        org.mockito.ArgumentCaptor<MimeMessage> cap2 = org.mockito.ArgumentCaptor.forClass(MimeMessage.class);
        verify(spySender).send(cap2.capture());
        assertThat(java.util.Arrays.toString(cap2.getValue().getRecipients(jakarta.mail.Message.RecipientType.TO)))
                .contains("admin@example.com");
    }

    @Test
    @DisplayName("Çözüldü maili ZENGİN: yeşil başlık + bildirim zamanı + hata + açıklama + cid görsel + çözüm notu")
    void loginIssueResolved_enrichedBody() {
        when(settingsService.getOrDefaults()).thenReturn(settingsEnabledFull());
        JavaMailSenderImpl spySender = spy(new JavaMailSenderImpl());
        doNothing().when(spySender).send(any(MimeMessage.class));
        when(smtpMailService.currentSender()).thenReturn(spySender);

        EmailNotificationService.InlineImage img =
                new EmailNotificationService.InlineImage("shot0", new byte[]{1, 2, 3}, "image/png");
        EmailNotificationService.LoginIssueMailResult res = service.sendLoginIssueResolved(
                "reporter@example.com", "admin@example.com", "LIR-2026-000009",
                "N9", "HTTP 423 <b>x</b>", "giriş yapamıyorum", "2026-07-24T08:00:00",
                "hesap açıldı", "2026-07-24T10:00:00", java.util.List.of(img), false);

        assertThat(res.status()).isEqualTo("SENT");
        String html = res.bodyHtml();
        assertThat(html).contains("Sorun çözümlendi").contains("ÇÖZÜMLENDİ");  // başlık + yeşil (success) rozet
        assertThat(html).contains("Bildirim Zamanı");                      // reportedAt satırı eklendi
        assertThat(html).contains("HTTP 423 &lt;b&gt;x&lt;/b&gt;").doesNotContain("HTTP 423 <b>x</b>");  // hata escape'li
        assertThat(html).contains("giriş yapamıyorum");                    // iletilen açıklama
        assertThat(html).contains("cid:shot0");                            // ekran görüntüsü (CID)
        assertThat(html).contains("hesap açıldı");                         // çözüm notu
    }
    // ── Haftalık e-posta: Zayıf Algoritma bandı (2026-09-12) ─────────────────────────────

    private static EmailNotificationService.AvailabilitySummary emptySummary() {
        return new EmailNotificationService.AvailabilitySummary(0, 0, null, null, null, null, null, 0, null);
    }

    @Test
    @DisplayName("2026-09-12: haftalık e-posta 'Zayıf algoritma: 0 (tarandı: N)' bandını taşır; zayıf varsa kırmızı kenar + yenileme notu; null → bant yok")
    void weeklyHtml_weakAlgoBand() {
        String clean = service.buildWeeklyAvailabilityHtml("Takım A", "2026-W37", java.util.List.of(), emptySummary(),
                null, null, null, new EmailNotificationService.WeakAlgoWeekly(0, 212));
        assertThat(clean).contains("Zayıf Algoritma").contains("Zayıf algoritmalı sertifika yok (tarandı: 212 alan)")
                .contains("No weak-algorithm certificates (212 domains scanned)").contains("#16a34a");

        String weak = service.buildWeeklyAvailabilityHtml("Takım A", "2026-W37", java.util.List.of(), emptySummary(),
                null, null, null, new EmailNotificationService.WeakAlgoWeekly(2, 40));
        assertThat(weak).contains("2 sertifika zayıf imza/anahtar kullanıyor (tarandı: 40 alan)").contains("#dc2626");

        String none = service.buildWeeklyAvailabilityHtml("Takım A", "2026-W37", java.util.List.of(), emptySummary(),
                null, null, null);
        assertThat(none).doesNotContain("Zayıf Algoritma");
    }

    @Test
    @DisplayName("2026-09-22 (G): haftalık e-posta 'Alan Adı Bitişleri' bölümü — satırlar, kilitsiz uyarısı, gecikmiş plan; boş pencere yine yazılır; null → bölüm yok")
    void weeklyHtml_domainExpirySection() {
        java.util.List<EmailNotificationService.DomainExpiryWeeklyRow> rows = java.util.List.of(
                new EmailNotificationService.DomainExpiryWeeklyRow("a.example.com", 5, "2026-09-27T00:00:00Z", "Reg A", "NONE", null, false),
                new EmailNotificationService.DomainExpiryWeeklyRow("b.example.com", 40, "2026-11-01", null, "BOTH", "2026-09-01", true),
                new EmailNotificationService.DomainExpiryWeeklyRow("c.example.com", -2, "2026-09-20", "Reg C", "UNKNOWN", null, false));
        String html = service.buildWeeklyAvailabilityHtml("Takım A", "2026-W39", java.util.List.of(), emptySummary(),
                null, null, null, null, new EmailNotificationService.DomainExpiryWeekly(rows, 7, 90, 1));
        assertThat(html).contains("Alan Adı Bitişleri")
                .contains("3 alan adı önümüzdeki 90 günde doluyor (izlenen: 7)")
                .contains("1 alan adında transfer kilidi YOK")
                .contains("3 domains expire within the next 90 days (7 monitored)").contains("1 domain has no transfer lock")
                .contains("a.example.com").contains("5 gün").contains("2026-09-27").contains("Reg A").contains("YOK")
                .contains("registrar+registry").contains("GECİKMİŞ 2026-09-01")
                .contains("2 gün önce doldu").contains("doğrulanamadı")
                .contains("#dc2626");   // ≤30 gün → kırmızı kenar

        String empty = service.buildWeeklyAvailabilityHtml("Takım A", "2026-W39", java.util.List.of(), emptySummary(),
                null, null, null, null, new EmailNotificationService.DomainExpiryWeekly(java.util.List.of(), 4, 90, 0));
        assertThat(empty).contains("Önümüzdeki 90 günde biten alan adı yok (izlenen: 4)").contains("No domain expires within the next 90 days (4 monitored)").contains("#16a34a").doesNotContain("transfer kilidi YOK");

        String none = service.buildWeeklyAvailabilityHtml("Takım A", "2026-W39", java.util.List.of(), emptySummary(),
                null, null, null, null);
        assertThat(none).doesNotContain("Alan Adı Bitişleri");
    }

    @Test
    @DisplayName("B5: fırtına çözüm mailinin DÜZ METİN partı 'hâlâ erişilemeyen' listesinin kırpıldığını da söyler (HTML ile parite)")
    void stormRecoveryText_reportsTruncatedStillDown() {
        java.util.List<String> sample = new java.util.ArrayList<>();
        for (int i = 1; i <= 12; i++) sample.add("host" + i + ".example.com");

        String text = service.buildStormRecoveryText(5, 40, "Takım A",
                "2026-09-23T10:00:00", "2026-09-23T10:40:00",
                java.util.List.of("ok1.example.com"), 0, sample);

        // Liste 12'de kesiliyor (sampleTargets tavanı). Metin partı sabit 0 geçiyordu: düz metne
        // düşen istemcide 12 ad TAM liste sanılıyor, HTML okuyan aynı maili "+28 daha" görüyordu.
        assertThat(text).contains("HÂLÂ ERİŞİLEMEYEN (40)")
                        .contains("... ve 28 monitör daha");
    }

    @Test
    @DisplayName("B5: kırpma yoksa 'daha' satırı BASILMAZ (sayaç uydurmuyor)")
    void stormRecoveryText_noTruncationLine_whenListComplete() {
        String text = service.buildStormRecoveryText(5, 2, "Takım A",
                "2026-09-23T10:00:00", "2026-09-23T10:40:00",
                java.util.List.of("ok1.example.com"), 0,
                java.util.List.of("d1.example.com", "d2.example.com"));

        assertThat(text).contains("HÂLÂ ERİŞİLEMEYEN (2)").doesNotContain("monitör daha");
    }

    // ── Pasif kullanıcı ağı (2026-10-02, kullanıcı kararı): her giden e-posta doSend'den geçer ─────────────

    private void realMessagesWithPassive(String... passiveEmails) {
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        when(smtpMailService.currentSender()).thenReturn(sender);
        when(sender.createMimeMessage()).thenAnswer(i ->
                new jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(new java.util.Properties())));
        com.sitemonitor.repository.AppUserRepository users = mock(com.sitemonitor.repository.AppUserRepository.class);
        java.util.List<Object[]> rows = new java.util.ArrayList<>();
        long id = 500;
        for (String e : passiveEmails) rows.add(new Object[]{id++, e});
        when(users.findInactiveIdsAndEmails()).thenReturn(rows);
        service.setInactiveRecipientGuard(new InactiveRecipientGuard(users));
    }

    @Test
    @DisplayName("Pasif ağı: TÜM alıcılar pasif kullanıcıya aitse SMTP'ye hiç gidilmez → 'SKIPPED: pasif kullanıcı'")
    void doSend_allRecipientsPassive_skipped() throws Exception {
        realMessagesWithPassive("gone@test.com");

        String result = service.sendAlert(new String[]{"gone@test.com"}, "Konu", "Gövde",
                "x.example.com", "HIGH", "EXPIRY", 5, null);

        assertThat(result).isEqualTo(InactiveRecipientGuard.STATUS_SKIPPED);
        verify(sender, never()).send(any(jakarta.mail.internet.MimeMessage.class));
    }

    @Test
    @DisplayName("Pasif ağı: kısmi — pasif adres TO/CC'den düşer, takım kutusu gider (SENT)")
    void doSend_partialPassive_sentToRemaining() throws Exception {
        realMessagesWithPassive("gone@test.com");
        ArgumentCaptor<jakarta.mail.internet.MimeMessage> cap = ArgumentCaptor.forClass(jakarta.mail.internet.MimeMessage.class);
        doNothing().when(sender).send(cap.capture());

        String result = service.sendHtml(new String[]{"team@test.com", "GONE@test.com"}, new String[]{"gone@test.com"},
                "Konu", "<html><body>x</body></html>", null);

        assertThat(result).isEqualTo("SENT");
        jakarta.mail.internet.MimeMessage sent = cap.getValue();
        assertThat(sent.getRecipients(jakarta.mail.Message.RecipientType.TO)).extracting(Object::toString)
                .containsExactly("team@test.com");
        assertThat(sent.getRecipients(jakarta.mail.Message.RecipientType.CC)).isNull();
    }

    @Test
    @DisplayName("Pasif ağı: pasif kullanıcı yokken mesaj aynen gider (bayt bayt bugünkü yol)")
    void doSend_noPassive_unchanged() throws Exception {
        realMessagesWithPassive();
        ArgumentCaptor<jakarta.mail.internet.MimeMessage> cap = ArgumentCaptor.forClass(jakarta.mail.internet.MimeMessage.class);
        doNothing().when(sender).send(cap.capture());

        assertThat(service.sendHtml(new String[]{"a@test.com", "b@test.com"}, null, "Konu", "<html/>", null)).isEqualTo("SENT");
        assertThat(cap.getValue().getRecipients(jakarta.mail.Message.RecipientType.TO)).extracting(Object::toString)
                .containsExactly("a@test.com", "b@test.com");
    }
}
