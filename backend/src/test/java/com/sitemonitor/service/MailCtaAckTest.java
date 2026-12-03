package com.sitemonitor.service;

import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.mail.MailKit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * "Alarmı aç ve üstlen" (2026-12-03, D1 günlük akış): AÇIK alarm postalarında ikinci buton
 * {@code ?tab=alerthistory&alert=<id>&act=ack}; çözüm postalarında YOK; HTML = düz metin paritesi.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MailCtaAckTest {

    @Mock SmtpSettingsService settingsService;
    @Mock SmtpMailService smtpMailService;
    @Mock NotificationLogRepository notificationLogRepo;
    @Mock AppSettingsService appSettings;

    private EmailNotificationService service;
    private EmailTemplateBuilder builder;

    @BeforeEach
    void setUp() {
        when(appSettings.getString(eq("site.monitor.app.base-url"), any())).thenAnswer(inv -> inv.getArgument(1));
        builder = new EmailTemplateBuilder(appSettings);
        ReflectionTestUtils.setField(builder, "appBaseUrl", "https://sm.example.com/");
        service = new EmailNotificationService(settingsService, smtpMailService, notificationLogRepo, appSettings, builder);
    }

    @Test
    @DisplayName("yardımcılar: kimlik doğrulanır, taban adresin sonundaki / kırpılır, kimlik yoksa boş")
    void helpers() {
        assertThat(MailCta.alarmAckUrl("https://x.example.com//", 42L))
                .isEqualTo("https://x.example.com/?tab=alerthistory&alert=42&act=ack");
        assertThat(MailCta.alarmAckUrl("https://x.example.com", "0")).isEmpty();
        assertThat(MailCta.alarmAckUrl("https://x.example.com", "null")).isEmpty();
        assertThat(MailCta.alarmAckUrl("https://x.example.com", "12&x=1")).isEmpty();
        assertThat(MailCta.alarmAckUrl(" ", 5L)).isEmpty();
        assertThat(MailCta.openAlarmButtons("https://x.example.com", null)).isEmpty();
        var btns = MailCta.openAlarmButtons("https://x.example.com", 7L);
        assertThat(btns).hasSize(3);
        assertThat(btns.get(0).label()).isEqualTo(MailCta.LABEL_ACK);
        assertThat(btns.get(0).variant()).isEqualTo(MailKit.Variant.OUTLINE);
        assertThat(btns.get(1).label()).isEqualTo(MailCta.LABEL_DETAILS);
        assertThat(MailCta.openAlarmActionText("https://x.example.com", 7L))
                .startsWith("\nAlarmı aç ve üstlen: https://x.example.com/?tab=alerthistory&alert=7&act=ack\n")
                .contains("Olay detayı: https://x.example.com/?tab=incidents&incident=7")
                .contains("Yorum yap:");
        assertThat(MailCta.openAlarmActionText("https://x.example.com", null)).isEmpty();
    }

    @Test
    @DisplayName("izleme alarm postaları (erişilebilirlik, port, DNS, keyword, ping, DNS değişikliği): buton HTML'de ve düz metinde")
    void monitoringOpenAlarmMailsCarryAckButton() {
        for (String type : new String[]{ "ACCESSIBILITY", "PORT_DOWN", "DNS_FAILURE", "KEYWORD", "PING_DOWN", "DNS_CHANGED", "KEYWORD_CHANGED" }) {
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("alert_event_id", 4812L);
            ctx.put("record_type", "A");
            String html = service.buildAlertEmailHtml("subj", "mesaj", "x.example.com", "CRITICAL", type, null, ctx);
            String text = service.buildAlertEmailText("subj", "mesaj", "x.example.com", "CRITICAL", type, null, ctx);
            assertThat(html).as(type).contains("Alarmı aç ve üstlen")
                    .contains("tab=alerthistory&amp;alert=4812&amp;act=ack");
            assertThat(text).as(type).contains("Alarmı aç ve üstlen: ")
                    .contains("tab=alerthistory&alert=4812&act=ack");
        }
    }

    @Test
    @DisplayName("sertifika / alan adı alarmı (şablon oluşturucu): HTML ve düz metin aynı bağlantıyı taşır")
    void certificateOpenAlarmHtmlTextParity() {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("alert_event_id", 4242L);
        ctx.put("not_after", "2027-01-01T00:00:00");
        var m = new EmailTemplateBuilder.AlertMail("EXPIRY", "HIGH", "cert.example.com",
                "Sertifika süresi doluyor.", 10, ctx, "Takım A");
        String html = builder.buildHtml(m);
        String text = builder.buildText(m);
        assertThat(html).contains("Alarmı aç ve üstlen")
                .contains("https://sm.example.com/?tab=alerthistory&amp;alert=4242&amp;act=ack");
        assertThat(text).contains("Alarmı aç ve üstlen: https://sm.example.com/?tab=alerthistory&alert=4242&act=ack");
        // Sıra: önce üstlen, sonra olay detayı (ikinci buton = üstlen; birinci büyük buton "Site Monitor'de Görüntüle")
        assertThat(html.indexOf("Alarmı aç ve üstlen")).isLessThan(html.indexOf("Olay detayını görüntüle"));
    }

    @Test
    @DisplayName("çözüm postaları üstlen butonu TAŞIMAZ (olay detayı / yorum kalır)")
    void resolutionMailsHaveNoAckButton() {
        for (String type : new String[]{ "ACCESSIBILITY", "KEYWORD", "PING_DOWN", "KEYWORD_CHANGED", "EXPIRY" }) {
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("alert_event_id", 77L);
            String html = service.buildResolutionEmailHtml("x.example.com", type, "CRITICAL", null,
                    "Sistem (otomatik)", "2026-06-11T12:00:00", "2026-06-11T10:00:00", ctx, "SY-Test", null);
            assertThat(html).as(type).doesNotContain("act=ack").doesNotContain("Alarmı aç ve üstlen");
        }
    }

    @Test
    @DisplayName("kimlik yoksa (fırtına / eski bağlam) hiçbir buton yok — çıktı bugünküyle aynı")
    void noEventIdNoButtons() {
        String html = service.buildAlertEmailHtml("subj", "mesaj", "x.example.com", "CRITICAL", "ACCESSIBILITY", null, null);
        assertThat(html).doesNotContain("act=ack").doesNotContain("Alarmı aç ve üstlen");
        var m = new EmailTemplateBuilder.AlertMail("EXPIRY", "HIGH", "cert.example.com", "x", 10, new LinkedHashMap<>(), "Takım A");
        assertThat(builder.buildText(m)).doesNotContain("act=ack");
    }
}
