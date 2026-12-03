package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.EscalationContact;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.SmtpSettings;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.*;
import com.sitemonitor.service.alarmfeed.AlarmFeedRows;
import com.sitemonitor.service.alarmfeed.AlarmFeedSettings;
import com.sitemonitor.service.failure.FailureClassText;
import com.sitemonitor.service.mail.FailureClassNote;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.noc.NocMailComposer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Bildirimde arıza sınıfı + ilk adım (İ1 madde 6, 2026-12-03). Taahhüt: ayar KAPALIYKEN ya da neden kodu bilinmiyorken
 * e-posta, webhook, push, 7/24 postası ve alarm akışı BAYT BAYT bugünkü gibi; açıkken e-postaya "Arıza sınıfı" kartı
 * ("Hata türü" + "İlk adım"), push'a tavana sığan kısa sonek, 7/24 postasına ve akışa "Hata türü" satırı; Teams / Slack gövdesi
 * hiç değişmez; anahtar kelime / sorgu alarmları kendi neden satırını taşır, kart eklenmez.
 */
class FailureClassNotificationTest {

    static final Long TEAM = 9L;
    static final String URL = "https://shop.example.com/";
    static final String TS = "\\d{2}\\.\\d{2}\\.\\d{4} \\d{2}:\\d{2}(:\\d{2})?";

    // ── E-posta + webhook (gerçek EmailNotificationService / EscalationService) ───────────────────────────────────────

    @Nested
    @ExtendWith(MockitoExtension.class)
    @MockitoSettings(strictness = Strictness.LENIENT)
    class Mail {
        @Mock NotificationGroupService notificationGroups;
        @Mock AlertEventRepository alertEventRepo;
        @Mock AlertThresholdRepository thresholdRepo;
        @Mock EscalationContactRepository contactRepo;
        @Mock CertificateInventoryRepository inventoryRepo;
        @Mock WeeklyAvailabilityReportService weeklyAvailability;
        @Mock WebhookService webhookService;
        @Mock NotificationLogRepository notificationLogRepo;
        @Mock LatestCheckRepository latestCheckRepo;
        @Mock TeamRepository teamRepo;
        @Mock SmtpSettingsService smtpSettings;
        @Mock MaintenanceService maintenanceService;
        @Mock StormService stormService;
        @Mock UserPushService userPushService;
        @Mock DomainMonitorRepository domainMonitorRepo;
        @Mock DomainCheckRepository domainCheckRepo;
        @Mock DnsRecordRepository dnsRecordRepo;
        @Mock PageCheckRepository pageCheckRepo;
        @Mock AppSettingsService appSettings;
        @Mock SmtpMailService smtpMailService;

        EscalationService service;
        boolean on;

        @BeforeEach
        void setUp() {
            when(appSettings.getString(any(), any())).thenAnswer(inv -> inv.getArgument(1));
            when(appSettings.getBoolean(anyString(), anyBoolean())).thenAnswer(inv ->
                    FailureClassText.KEY.equals(inv.getArgument(0)) ? on : inv.getArgument(1));
            EmailTemplateBuilder tb = new EmailTemplateBuilder(appSettings);
            ReflectionTestUtils.setField(tb, "appBaseUrl", "https://sitemonitor.example.com");
            SmtpSettings smtp = new SmtpSettings();
            smtp.setEnabled(false);
            when(smtpSettings.getOrDefaults()).thenReturn(smtp);
            EmailNotificationService email = new EmailNotificationService(smtpSettings, smtpMailService, notificationLogRepo, appSettings, tb);
            ReflectionTestUtils.setField(email, "appBaseUrl", "https://sitemonitor.example.com");
            service = new EscalationService(alertEventRepo, thresholdRepo, contactRepo, inventoryRepo, email, weeklyAvailability,
                    webhookService, new ObjectMapper(), notificationLogRepo, latestCheckRepo, teamRepo, smtpSettings,
                    maintenanceService, stormService, userPushService, domainMonitorRepo, domainCheckRepo, dnsRecordRepo,
                    pageCheckRepo, notificationGroups, appSettings);
            ReflectionTestUtils.setField(service, "self", service);
            when(alertEventRepo.findOpenAlert(anyString(), anyString())).thenReturn(Optional.empty());
            when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            Team team = new Team();
            team.setId(TEAM);
            team.setName("Takım 9");
            team.setEmail("takim9@example.com");
            when(teamRepo.findById(TEAM)).thenReturn(Optional.of(team));
            EscalationContact c = new EscalationContact();
            c.setName("Kişi T"); c.setEmail("kisi.t@example.com"); c.setRole("TECH"); c.setMinAlertLevel("WARNING");
            c.setActive(true); c.setTeamId(TEAM); c.setWebhookType("TEAMS"); c.setWebhookUrl("https://teams.example.com/hook/abc");
            when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(TEAM)).thenReturn(List.of(c));
        }

        private Map<String, Object> ctx(String reason) {
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("team_id", TEAM);
            ctx.put("standalone", true);
            ctx.put("monitor_name", "Mağaza");
            ctx.put("monitor_id", 42);
            ctx.put("url", URL);
            ctx.put("error", "PKIX path building failed");
            if (reason != null) {
                ctx.put("failure_reason", reason);
                ctx.put("failure_detail", "{\"phase\":\"TLS\"}");
            }
            return ctx;
        }

        record Sent(List<String> rows, List<String> webhookMessages) {}

        private Sent fire(String type, Map<String, Object> ctx) {
            clearInvocations(notificationLogRepo, webhookService);
            service.processConfirmedOutage(URL, type, "CRITICAL", ctx);
            ArgumentCaptor<NotificationLog> logs = ArgumentCaptor.forClass(NotificationLog.class);
            verify(notificationLogRepo, atLeastOnce()).save(logs.capture());
            List<String> rows = new ArrayList<>();
            for (NotificationLog l : logs.getAllValues())
                rows.add(String.join(" | ", l.getRecipientName(), String.valueOf(l.getRecipientEmail()), l.getSubject(),
                        String.valueOf(l.getMessage()).replaceAll(TS, "<TS>"), l.getEmailStatus(), l.getWebhookStatus(), l.getTrigger()));
            ArgumentCaptor<String> msg = ArgumentCaptor.forClass(String.class);
            verify(webhookService, atLeast(0)).send(anyString(), anyString(), anyString(), msg.capture(), anyString());
            return new Sent(rows, msg.getAllValues());
        }

        @Test
        @DisplayName("ayar KAPALI: bağlamda neden kodu olsa da e-posta + webhook bayt bayt kodsuzla aynı; kart yok")
        void offIsByteIdentical() {
            on = false;
            Sent noReason = fire(EscalationService.TYPE_HTTP_DOWN, ctx(null));
            Sent withReason = fire(EscalationService.TYPE_HTTP_DOWN, ctx("TLS_TRUST"));
            assertThat(withReason.rows()).isNotEmpty().containsExactlyElementsOf(noReason.rows());
            assertThat(withReason.webhookMessages()).containsExactlyElementsOf(noReason.webhookMessages());
            assertThat(String.join("\n", withReason.rows())).doesNotContain(FailureClassNote.TITLE);
        }

        @Test
        @DisplayName("ayar AÇIK + bilinmeyen kod: çıktı kapalıyla bayt bayt aynı")
        void unknownCodeIsByteIdentical() {
            on = false;
            Sent off = fire(EscalationService.TYPE_HTTP_DOWN, ctx(null));
            on = true;
            Sent unknown = fire(EscalationService.TYPE_HTTP_DOWN, ctx(null));
            assertThat(unknown.rows()).containsExactlyElementsOf(off.rows());
            Map<String, Object> c = ctx(null);
            c.put("failure_reason", "NOT_A_CODE");
            Sent bad = fire(EscalationService.TYPE_HTTP_DOWN, c);
            assertThat(bad.rows()).containsExactlyElementsOf(off.rows());
        }

        @Test
        @DisplayName("ayar AÇIK + bilinen kod: e-postada 'Arıza sınıfı' kartı (Hata türü + İlk adım, HTML ve düz metin); Teams gövdesi değişmez")
        void onAddsCardOnlyToMail() {
            on = false;
            Sent off = fire(EscalationService.TYPE_HTTP_DOWN, ctx("TLS_TRUST"));
            on = true;
            Sent onS = fire(EscalationService.TYPE_HTTP_DOWN, ctx("TLS_TRUST"));
            FailureClassText.Text t = FailureClassText.of("TLS_TRUST", null, "tr");
            String all = String.join("\n", onS.rows());
            assertThat(all).contains(FailureClassNote.TITLE).contains("Hata türü").contains(t.label()).contains("İlk adım");
            // Kart yalnız eklenir: aynı satır sayısı (aynı alıcılar / kanallar)
            assertThat(onS.rows()).hasSameSizeAs(off.rows());
            assertThat(onS.webhookMessages()).containsExactlyElementsOf(off.webhookMessages());
            assertThat(String.join("\n", onS.webhookMessages())).doesNotContain("Hata türü");
        }

        @Test
        @DisplayName("anahtar kelime alarmı kendi neden satırını taşır: ayar açık + kod olsa da kart eklenmez")
        void keywordSkipped() {
            on = false;
            Sent off = fire(EscalationService.TYPE_KEYWORD, ctx("TLS_TRUST"));
            on = true;
            Sent onS = fire(EscalationService.TYPE_KEYWORD, ctx("TLS_TRUST"));
            assertThat(onS.rows()).containsExactlyElementsOf(off.rows());
            assertThat(EscalationService.failureClassType("KEYWORD_SLOW")).isFalse();
            assertThat(EscalationService.failureClassType("DBQUERY_FAIL")).isFalse();
            assertThat(EscalationService.failureClassType(EscalationService.TYPE_PORT_DOWN)).isTrue();
            assertThat(EscalationService.failureClassType(null)).isFalse();
        }
    }

    // ── Push soneki ──────────────────────────────────────────────────────────────────────────────────────────────────

    @Nested
    @ExtendWith(MockitoExtension.class)
    @MockitoSettings(strictness = Strictness.LENIENT)
    class Push {
        @Mock AppSettingsService appSettings;
        @Mock UserPushDeliveryRepository deliveryRepo;
        @Mock UserPushScopeRepository scopeRepo;
        @Mock UserPushRecipientResolver resolver;
        @Mock AlertEventRepository alertEventRepo;
        @Mock SecretCipher secretCipher;
        @Mock TrustEvaluator trustEvaluator;
        @Mock CaAutoPinService caAutoPinService;

        UserPushService service;
        boolean on = true;
        int limit = 160;

        @BeforeEach
        void setUp() {
            service = new UserPushService(appSettings, deliveryRepo, scopeRepo, resolver,
                    alertEventRepo, secretCipher, trustEvaluator, caAutoPinService);
            when(appSettings.getString(anyString(), any())).thenAnswer(i -> i.getArgument(1));
            when(appSettings.getBoolean(anyString(), anyBoolean())).thenAnswer(i ->
                    FailureClassText.KEY.equals(i.getArgument(0)) ? on : i.getArgument(1));
            when(appSettings.getInt(anyString(), anyInt())).thenAnswer(i ->
                    "site.monitor.userpush.max-message-chars".equals(i.getArgument(0)) ? limit : i.getArgument(1));
        }

        private static AlertEvent ev(String type) {
            AlertEvent e = new AlertEvent();
            e.setId(7L); e.setTeamId(3L); e.setAlertType(type); e.setAlertLevel("CRITICAL"); e.setDomain(URL);
            e.setMessage("KRİTİK: " + URL + " bağlantı zaman aşımı"); e.setCreatedAt("2026-10-04T11:05:00");
            return e;
        }

        private static Map<String, Object> ctx(String code) {
            Map<String, Object> m = new LinkedHashMap<>();
            if (code != null) m.put("failure_reason", code);
            return m;
        }

        @Test
        @DisplayName("ayar kapalı / kod yok / bilinmeyen kod / RESOLVE / ACK / anahtar kelime → metin AYNEN")
        void unchangedCases() {
            AlertEvent e = ev(EscalationService.TYPE_HTTP_DOWN);
            String raw = service.rawMessage(e, "OPEN", ctx("TLS_TRUST"), "tr");
            on = false;
            assertThat(service.phaseMessage(e, "OPEN", ctx("TLS_TRUST"), "tr")).isEqualTo(raw);
            on = true;
            assertThat(service.phaseMessage(e, "OPEN", ctx(null), "tr")).isEqualTo(service.rawMessage(e, "OPEN", ctx(null), "tr"));
            assertThat(service.phaseMessage(e, "OPEN", ctx("NOPE"), "tr")).isEqualTo(service.rawMessage(e, "OPEN", ctx("NOPE"), "tr"));
            assertThat(service.withFailureClassSuffix("x", e, "RESOLVE", ctx("TLS_TRUST"), "tr")).isEqualTo("x");
            assertThat(service.withFailureClassSuffix("x", e, UserPushService.TRIGGER_ACK, ctx("TLS_TRUST"), "tr")).isEqualTo("x");
            assertThat(service.withFailureClassSuffix("x", ev(EscalationService.TYPE_KEYWORD), "OPEN", ctx("TLS_TRUST"), "tr")).isEqualTo("x");
            assertThat(service.withFailureClassSuffix("x", e, "OPEN", null, "tr")).isEqualTo("x");
        }

        @Test
        @DisplayName("ayar açık + bilinen kod → ' · <etiket>' soneki, alıcının dilinde; bağlantı / serbest metin yok")
        void suffixAdded() {
            AlertEvent e = ev(EscalationService.TYPE_HTTP_DOWN);
            String tr = service.phaseMessage(e, "OPEN", ctx("CONNECT_REFUSED"), "tr");
            assertThat(tr).endsWith(" · " + PushText.pushSafe(FailureClassText.of("CONNECT_REFUSED", null, "tr").label()));
            String en = service.phaseMessage(e, "OPEN", ctx("CONNECT_REFUSED"), "en");
            assertThat(en).endsWith(" · " + PushText.pushSafe(FailureClassText.of("CONNECT_REFUSED", null, "en").label()));
            assertThat(tr).isEqualTo(PushText.pushSafe(tr));
            assertThat(tr.substring(tr.lastIndexOf(" · "))).doesNotContain("://");
        }

        @Test
        @DisplayName("canlı tavan: gövde önce kısaltılır, sonek sığar; tavan sonek + 20'ye yetmiyorsa sonek eklenmez")
        void fitsLimit() {
            AlertEvent e = ev(EscalationService.TYPE_HTTP_DOWN);
            String longMsg = "KRİTİK: " + "çok-uzun-alt-alan.".repeat(30) + "example.com yanıt vermiyor";
            for (int lim : new int[]{80, 120, 160, 320}) {
                limit = lim;
                String out = service.withFailureClassSuffix(longMsg, e, "OPEN", ctx("TLS_TRUST"), "tr");
                assertThat(out.length()).as("tavan " + lim).isLessThanOrEqualTo(service.maxMessageChars());
                assertThat(out).endsWith(PushText.pushSafe(FailureClassText.of("TLS_TRUST", null, "tr").label()));
            }
            limit = 80;
            // En uzun etiket ("{timeouts} kaynak zaman aşımında", değer 40'ta kırpılır) 80 tavanında gövdeye 20 karakter bırakmaz
            String longLabel = service.withFailureClassSuffix("kısa metin", e, "OPEN",
                    Map.of("failure_reason", "RESOURCES_TIMEOUT", "timeout_count", "x".repeat(70)), "tr");
            assertThat(longLabel).isEqualTo("kısa metin");
        }
    }

    // ── 7/24 postası + alarm akışı ───────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("7/24 postası: arıza sınıfı yoksa 13 alanlı eski kurucuyla bayt bayt aynı; varsa 'Hata türü' satırı")
    void nocMailRow() {
        NocMailComposer.TeamBlock team = new NocMailComposer.TeamBlock("Takım A", List.of(), false, null, List.of());
        NocMailComposer.AlarmInfo legacy = new NocMailComposer.AlarmInfo("CRITICAL", "HTTP / Web", "HTTP/Web erişilemez",
                "www.example.com", "Portal", "2026-01-10T21:05:00", "connect timed out", team, null,
                null, null, null, List.of());
        NocMailComposer.AlarmInfo none = new NocMailComposer.AlarmInfo("CRITICAL", "HTTP / Web", "HTTP/Web erişilemez",
                "www.example.com", "Portal", "2026-01-10T21:05:00", "connect timed out", team, null,
                null, null, null, List.of(), null);
        MailDoc.Mail a = NocMailComposer.open(legacy), b = NocMailComposer.open(none);
        assertThat(b.html()).isEqualTo(a.html());
        assertThat(b.text()).isEqualTo(a.text());
        assertThat(a.text()).doesNotContain("Hata türü");
        NocMailComposer.AlarmInfo with = new NocMailComposer.AlarmInfo("CRITICAL", "HTTP / Web", "HTTP/Web erişilemez",
                "www.example.com", "Portal", "2026-01-10T21:05:00", "connect timed out", team, null,
                null, null, null, List.of(), "Bağlantı reddedildi (Bağlantı aşaması)");
        MailDoc.Mail c = NocMailComposer.open(with);
        assertThat(c.text()).contains("Hata türü").contains("Bağlantı reddedildi (Bağlantı aşaması)");
        assertThat(c.html()).contains("Hata türü");
    }

    @Test
    @DisplayName("alarm akışı gövdesi: arıza sınıfı yoksa 17 alanlı eski kurucuyla aynı; varsa 'Hata türü:' satırı")
    void feedBodyLine() {
        AlarmFeedSettings.Config def = AlarmFeedSettings.defaults();
        AlarmFeedRows.TeamInfo t = new AlarmFeedRows.TeamInfo(3L, "Takım A", List.of("a@example.com"));
        AlarmFeedRows.Alarm legacy = new AlarmFeedRows.Alarm(11L, "HTTP_DOWN", "HIGH", "api.example.com", "erişilemiyor", null,
                "2026-10-30T10:55:00", false, null, null, false, null, null, "API", t, null, List.of());
        AlarmFeedRows.Alarm none = new AlarmFeedRows.Alarm(11L, "HTTP_DOWN", "HIGH", "api.example.com", "erişilemiyor", null,
                "2026-10-30T10:55:00", false, null, null, false, null, null, "API", t, null, List.of(), null);
        Map<String, Object> ra = AlarmFeedRows.openRow(legacy, def, "https://sm.example.com");
        Map<String, Object> rb = AlarmFeedRows.openRow(none, def, "https://sm.example.com");
        assertThat(rb).isEqualTo(ra);
        assertThat(String.valueOf(ra.get("BODY"))).doesNotContain("Hata türü");
        AlarmFeedRows.Alarm with = new AlarmFeedRows.Alarm(11L, "HTTP_DOWN", "HIGH", "api.example.com", "erişilemiyor", null,
                "2026-10-30T10:55:00", false, null, null, false, null, null, "API", t, null, List.of(), "DNS zaman aşımı (Ad çözümleme)");
        assertThat(String.valueOf(AlarmFeedRows.openRow(with, def, "https://sm.example.com").get("BODY")))
                .contains("Hata türü: DNS zaman aşımı (Ad çözümleme)");
    }
}
