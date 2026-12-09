package com.sitemonitor.service;

import com.sitemonitor.model.*;
import com.sitemonitor.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * İ3 §9 (2026-12-03): bildirim grubunun Teams / Slack kanalı — takım postasının gittiği her yerde (açılış, yeniden uyarı,
 * elle gönderim, çözüm) grubun kanalına da gönderim; kişi webhook'larıyla aynı adreste tek mesaj; her karar tek
 * {@code notification_logs} satırı; adres hiçbir satıra yazılmaz. Kanal yokken (kapı kapalı) hiçbir sorgu / satır yok.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EscalationGroupWebhookTest {

    @Mock NotificationGroupService notificationGroups;
    @Mock AlertEventRepository alertEventRepo;
    @Mock AlertThresholdRepository thresholdRepo;
    @Mock EscalationContactRepository contactRepo;
    @Mock CertificateInventoryRepository inventoryRepo;
    @Mock EmailNotificationService emailService;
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

    static final long TEAM = 7L;
    static final String GROUP_MAIL = "odeme-nobet@example.com";
    static final String CHANNEL = "https://prod-1.westeurope.logic.azure.com/workflows/abc/triggers/manual/paths/invoke?sig=GIZLI-imza";
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    EscalationService service;

    @BeforeEach
    void setUp() {
        service = new EscalationService(alertEventRepo, thresholdRepo, contactRepo, inventoryRepo, emailService,
                weeklyAvailability, webhookService, new ObjectMapper(), notificationLogRepo, latestCheckRepo, teamRepo,
                smtpSettings, maintenanceService, stormService, userPushService, domainMonitorRepo, domainCheckRepo,
                dnsRecordRepo, pageCheckRepo, notificationGroups, appSettings);
        ReflectionTestUtils.setField(service, "self", service);
        when(appSettings.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
        when(smtpSettings.getOrDefaults()).thenReturn(new SmtpSettings());
        AlertThreshold t = new AlertThreshold();
        t.setWarningDays(30); t.setHighDays(15); t.setCriticalDays(7); t.setReAlertIntervalHours(24);
        when(thresholdRepo.findFirstByActiveTrue()).thenReturn(Optional.of(t));
        when(alertEventRepo.markResolvedIfOpen(any(), any(), any())).thenReturn(1);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of());
        when(alertEventRepo.findOpenAlert(anyString(), anyString())).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(i -> {
            AlertEvent e = i.getArgument(0);
            if (e.getId() == null) e.setId(100L);
            return e;
        });
        when(stormService.evaluate(any(), any())).thenReturn(StormService.StormAction.SEND_INDIVIDUAL);
        when(emailService.sendAlert(any(String[].class), anyString(), anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn("SENT");
        Team team = new Team();
        team.setId(TEAM); team.setName("Ödeme"); team.setEmail("odeme@example.com");
        when(teamRepo.findById(TEAM)).thenReturn(Optional.of(team));
        // Takım postası grubun adresine gider (bugünkü zincir): kanal bu grubun kanalıdır.
        when(notificationGroups.overrideFor(eq(TEAM), any())).thenReturn(new NotificationGroupService.Override(
                List.of(GROUP_MAIL), NotificationGroupService.Source.TEAM_DEFAULT_GROUP, 31L, "Ödeme-Nöbet"));
        when(notificationGroups.anyWebhookConfigured()).thenReturn(true);
        when(notificationGroups.webhookFor(eq(TEAM), any())).thenReturn(channel(CHANNEL));
        when(webhookService.send(any(), any(), any(), any(), any())).thenReturn(WebhookService.STATUS_ACCEPTED);
    }

    private static NotificationGroupService.GroupWebhook channel(String url) {
        return new NotificationGroupService.GroupWebhook(31L, "Ödeme-Nöbet", TEAM, url, "TEAMS_WORKFLOW", List.of(GROUP_MAIL));
    }

    private static String ago(long minutes) { return ISO.format(Instant.now().minus(minutes, ChronoUnit.MINUTES)); }

    private Map<String, Object> ctx() {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", TEAM);
        ctx.put("alert_level", "CRITICAL");
        return ctx;
    }

    private List<NotificationLog> logs() {
        ArgumentCaptor<NotificationLog> cap = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo, atLeastOnce()).save(cap.capture());
        return cap.getAllValues();
    }

    private List<NotificationLog> channelRows() {
        return logs().stream().filter(l -> l.getRecipientName() != null
                && l.getRecipientName().startsWith(EscalationService.GROUP_WEBHOOK_NAME_PREFIX)).toList();
    }

    private void assertNoSecretAnywhere() {
        for (NotificationLog l : logs()) {
            for (String v : new String[]{ l.getRecipientName(), l.getRecipientEmail(), l.getMessage(), l.getEmailStatus(),
                    l.getWebhookStatus(), l.getSubject() }) {
                assertThat(v == null ? "" : v).doesNotContain("GIZLI-imza").doesNotContain("/workflows/abc/triggers");
            }
        }
    }

    @Test
    @DisplayName("açılış: grubun kanalına gönderilir (tür, seviye) ve TEK satır yazılır — 202 'ACCEPTED', gönderildi DEĞİL; adres satırda yok")
    void opening_sendsToGroupChannel_oneRow() {
        service.processConfirmedOutage("https://a.example.com/", EscalationService.TYPE_HTTP_DOWN, "CRITICAL", ctx());

        verify(webhookService).send(eq("TEAMS_WORKFLOW"), eq(CHANNEL), anyString(), anyString(), eq("CRITICAL"));
        List<NotificationLog> rows = channelRows();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getRecipientName()).isEqualTo("Takım kanalı: Ödeme-Nöbet");
        assertThat(rows.get(0).getWebhookStatus()).isEqualTo(WebhookService.STATUS_ACCEPTED);
        assertThat(rows.get(0).getEmailStatus()).isEqualTo("SKIPPED");
        assertThat(rows.get(0).getTrigger()).isEqualTo("INITIAL");
        assertNoSecretAnywhere();
    }

    @Test
    @DisplayName("kanal YOK (kapı kapalı): grubun kanalı hiç sorulmaz, webhook gitmez, 'Takım kanalı' satırı yok — bugünkü akış")
    void gateOff_noLookupNoRow() {
        when(notificationGroups.anyWebhookConfigured()).thenReturn(false);

        service.processConfirmedOutage("https://a.example.com/", EscalationService.TYPE_HTTP_DOWN, "CRITICAL", ctx());

        verify(notificationGroups, never()).webhookFor(any(), any());
        verify(webhookService, never()).send(any(), any(), any(), any(), any());
        assertThat(channelRows()).isEmpty();
    }

    @Test
    @DisplayName("grubun kanalı yok (webhookFor null): webhook gitmez, satır yok")
    void groupWithoutChannel_noRow() {
        when(notificationGroups.webhookFor(eq(TEAM), any())).thenReturn(null);

        service.processConfirmedOutage("https://a.example.com/", EscalationService.TYPE_HTTP_DOWN, "CRITICAL", ctx());

        verify(webhookService, never()).send(any(), any(), any(), any(), any());
        assertThat(channelRows()).isEmpty();
    }

    @Test
    @DisplayName("izlemede e-posta kapalı: takım postası gitmez → grubun kanalı da gitmez, 'SKIPPED: e-posta kanalı kapalı' satırı")
    void mailDisabled_skippedWithRow() {
        Map<String, Object> ctx = ctx();
        ctx.put("mail_disabled", true);

        service.processConfirmedOutage("https://a.example.com/", EscalationService.TYPE_HTTP_DOWN, "CRITICAL", ctx);

        verify(webhookService, never()).send(any(), eq(CHANNEL), any(), any(), any());
        assertThat(channelRows()).singleElement()
                .satisfies(l -> assertThat(l.getWebhookStatus()).isEqualTo(EscalationService.STATUS_GROUP_WEBHOOK_MAIL_OFF));
    }

    @Test
    @DisplayName("İ3 inceleme #14: izlemenin e-postası kapalı → grup kanalı (takım postasının parçası) GİTMEZ, kişi webhook'u GİDER")
    void mailDisabled_groupChannelSkipped_contactWebhookStillSent() {
        String contactUrl = "https://contoso.webhook.office.com/webhookb2/kisi";
        EscalationContact c = new EscalationContact();
        c.setId(6L); c.setName("Müdür Kanalı"); c.setEmail("mudur@example.com"); c.setRole("MANAGER");
        c.setMinAlertLevel("WARNING"); c.setActive(true); c.setTeamId(TEAM);
        c.setWebhookUrl(contactUrl); c.setWebhookType("TEAMS");
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(TEAM)).thenReturn(List.of(c));
        Map<String, Object> ctx = ctx();
        ctx.put("mail_disabled", true);

        service.processConfirmedOutage("https://a.example.com/", EscalationService.TYPE_HTTP_DOWN, "CRITICAL", ctx);

        verify(webhookService, never()).send(any(), eq(CHANNEL), any(), any(), any());
        verify(webhookService, times(1)).send(any(), eq(contactUrl), any(), any(), any());
        assertThat(channelRows()).singleElement()
                .satisfies(l -> assertThat(l.getWebhookStatus()).isEqualTo(EscalationService.STATUS_GROUP_WEBHOOK_MAIL_OFF));
    }

    @Test
    @DisplayName("kişi webhook'u AYNI adres: tek mesaj; grubun satırı 'SKIPPED: aynı webhook'")
    void sameUrlAsContact_sentOnce() {
        EscalationContact c = new EscalationContact();
        c.setId(5L); c.setName("Nöbet Kanalı"); c.setEmail("kisi@example.com"); c.setRole("TECH");
        c.setMinAlertLevel("WARNING"); c.setActive(true); c.setTeamId(TEAM);
        c.setWebhookUrl(CHANNEL); c.setWebhookType("TEAMS_WORKFLOW");
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(TEAM)).thenReturn(List.of(c));

        service.processConfirmedOutage("https://a.example.com/", EscalationService.TYPE_HTTP_DOWN, "CRITICAL", ctx());

        verify(webhookService, times(1)).send(any(), eq(CHANNEL), any(), any(), any());
        assertThat(channelRows()).singleElement()
                .satisfies(l -> assertThat(l.getWebhookStatus()).isEqualTo(EscalationService.STATUS_GROUP_WEBHOOK_DUPLICATE));
    }

    @Test
    @DisplayName("adres çözülemedi (anahtar değişmiş): gönderim yok, 'FAILED: kanal adresi okunamadı' satırı")
    void unreadable_failedRow() {
        when(notificationGroups.webhookFor(eq(TEAM), any())).thenReturn(channel(null));

        service.processConfirmedOutage("https://a.example.com/", EscalationService.TYPE_HTTP_DOWN, "CRITICAL", ctx());

        verify(webhookService, never()).send(any(), any(), any(), any(), any());
        assertThat(channelRows()).singleElement()
                .satisfies(l -> assertThat(l.getWebhookStatus()).isEqualTo(EscalationService.STATUS_GROUP_WEBHOOK_UNREADABLE));
    }

    @Test
    @DisplayName("gönderim hatası adresi içerse bile satıra / günlüğe adres yazılmaz (maskelenir)")
    void failureMessageNeverLeaksUrl() {
        when(webhookService.send(any(), any(), any(), any(), any()))
                .thenThrow(new WebhookService.WebhookDeliveryException("Bağlanılamadı: " + CHANNEL));

        service.processConfirmedOutage("https://a.example.com/", EscalationService.TYPE_HTTP_DOWN, "CRITICAL", ctx());

        assertThat(channelRows()).singleElement().satisfies(l -> {
            assertThat(l.getWebhookStatus()).startsWith("FAILED: Bağlanılamadı: ").contains("logic.azure.com/…");
        });
        assertNoSecretAnywhere();
        assertThat(EscalationService.groupWebhookError(new RuntimeException("x".repeat(500)), CHANNEL)).hasSize(201);
        assertThat(EscalationService.groupWebhookError(new IllegalStateException(), CHANNEL)).isEqualTo("IllegalStateException");
    }

    private AlertEvent openAlarm501() {
        AlertEvent e = new AlertEvent();
        e.setId(501L); e.setDomain("https://a.example.com/"); e.setAlertType(EscalationService.TYPE_HTTP_DOWN);
        e.setAlertLevel("CRITICAL"); e.setTeamId(TEAM); e.setResolved(false); e.setAcknowledged(false);
        e.setCreatedAt(ago(60 * 24)); e.setLastReAlertAt(ago(60));
        e.setContextJson("{\"team_id\":7}"); e.setMessage("KRİTİK: düştü.");
        when(alertEventRepo.findById(501L)).thenReturn(Optional.of(e));
        return e;
    }

    @Test
    @DisplayName("İ3 inceleme #2: önizleme = gönderim — kanal satırı (tür + ana makine, ADRES YOK) önizlemede; çıkarılırsa gitmez, "
            + "çıkarılmazsa e-postalar çıkarılsa da gider")
    void manual_previewEqualsSend_channelRow() {
        openAlarm501();
        when(notificationGroups.webhookFor(eq(TEAM), any())).thenReturn(new NotificationGroupService.GroupWebhook(
                31L, "Ödeme-Nöbet", TEAM, CHANNEL, "TEAMS_WORKFLOW", List.of(GROUP_MAIL), "prod-1.westeurope.logic.azure.com"));

        List<EscalationService.ReNotifyChannel> preview = service.previewReNotifyChannels(501L);
        assertThat(preview).singleElement().satisfies(c -> {
            assertThat(c.groupId()).isEqualTo(31L);
            assertThat(c.type()).isEqualTo("TEAMS_WORKFLOW");
            assertThat(c.host()).isEqualTo("prod-1.westeurope.logic.azure.com");
            assertThat(c.toString()).doesNotContain("GIZLI").doesNotContain("/workflows/");
        });

        // kanal satırı çıkarıldı → gitmez ("SKIPPED: kanal seçilmedi")
        service.reNotify(501L, Set.of(), Set.of(), Set.of(31L));
        verify(webhookService, never()).send(any(), eq(CHANNEL), any(), any(), any());
        assertThat(channelRows()).singleElement()
                .satisfies(l -> assertThat(l.getWebhookStatus()).isEqualTo(EscalationService.STATUS_GROUP_WEBHOOK_DESELECTED));

        // grubun e-postaları çıkarıldı ama kanal satırı seçili → kanal GİDER (satır neyi gösteriyorsa o)
        clearInvocations(notificationLogRepo, webhookService);
        service.reNotify(501L, Set.of(GROUP_MAIL), Set.of());
        verify(webhookService).send(any(), eq(CHANNEL), any(), any(), any());
    }

    @Test
    @DisplayName("İ3 inceleme #2: 'her şey çıkarıldı' reddi kanalı sayar — e-posta + push yok ama kanal seçili → kabul; kanal da çıkarıldı → 400")
    void manual_refusalCountsChannel() {
        openAlarm501();
        when(userPushService.preview(anyLong(), any(), anyList())).thenReturn(new UserPushService.PushPreview(true, null, List.of()));

        Map<String, Object> ok = service.reNotify(501L, Set.of(GROUP_MAIL, "odeme@example.com"), Set.of());
        assertThat(ok).containsEntry("status", "queued");

        assertThatThrownBy(() -> service.reNotify(501L, Set.of(GROUP_MAIL, "odeme@example.com"), Set.of(), Set.of(31L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("İ3 inceleme L5: adresi okunamayan kanal önizlemede readable=false ve 'kalan alıcı' SAYILMAZ — tek kalan oysa 400")
    void manual_unreadableChannelIsNotALeftRecipient() {
        openAlarm501();
        when(userPushService.preview(anyLong(), any(), anyList())).thenReturn(new UserPushService.PushPreview(true, null, List.of()));
        when(notificationGroups.webhookFor(eq(TEAM), any())).thenReturn(channel(null));

        assertThat(service.previewReNotifyChannels(501L)).singleElement()
                .satisfies(c -> assertThat(c.readable()).isFalse());
        assertThatThrownBy(() -> service.reNotify(501L, Set.of(GROUP_MAIL, "odeme@example.com"), Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("İ3 inceleme L2: yalnız kanal satırı çıkarıldıysa e-posta satırı 'alıcı seçilmedi' DEMEZ (kanal belirteci e-posta değil)")
    void manual_onlyChannelRemoved_mailRowNotDeselected() {
        openAlarm501();
        // takımın e-posta adresi yok, grup yok → posta gerçekten "alıcı yok"; push alıcısı kalır (red yok)
        when(notificationGroups.overrideFor(eq(TEAM), any())).thenReturn(null);
        Team noMail = new Team();
        noMail.setId(TEAM); noMail.setName("Ödeme");
        when(teamRepo.findById(TEAM)).thenReturn(Optional.of(noMail));
        when(userPushService.preview(anyLong(), any(), anyList())).thenReturn(new UserPushService.PushPreview(true, null,
                List.of(new UserPushService.PushPreviewRow("N1", "Kişi", "PENDING"))));

        service.reNotify(501L, Set.of(), Set.of(), Set.of(31L));

        assertThat(logs()).noneMatch(l -> EscalationService.STATUS_SKIPPED_EMAIL_DESELECTED.equals(l.getEmailStatus()));
    }

    @Test
    @DisplayName("İ3 inceleme #2: izlemede e-posta kapalı → önizlemede kanal satırı YOK (gönderimde de SKIPPED)")
    void manual_mailOff_noChannelRow() {
        AlertEvent e = openAlarm501();
        e.setContextJson("{\"team_id\":7,\"mail_disabled\":true}");
        assertThat(service.previewReNotifyChannels(501L)).isEmpty();
    }

    @Test
    @DisplayName("çözüm: açılışla aynı grubun kanalına 'INFO' çözüm mesajı + satır; kişi webhook'u yoksa da gider")
    void resolution_sendsToGroupChannel() {
        AlertEvent e = new AlertEvent();
        e.setId(77L); e.setDomain("https://a.example.com/"); e.setAlertType(EscalationService.TYPE_HTTP_DOWN);
        e.setAlertLevel("CRITICAL"); e.setTeamId(TEAM); e.setNotificationGroupId(31L);
        e.setContextJson("{\"team_id\":7}"); e.setCreatedAt(ago(5)); e.setResolved(true); e.setResolvedAt(ago(0));

        service.sendResolutionNotificationAsync(e, "Sistem", "RESOLUTION");

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(webhookService).send(eq("TEAMS_WORKFLOW"), eq(CHANNEL), anyString(), text.capture(), eq("INFO"));
        assertThat(text.getValue()).contains("sorunu giderildi");
        verify(notificationGroups, atLeastOnce()).webhookFor(TEAM, 31L);
        assertThat(channelRows()).singleElement()
                .satisfies(l -> assertThat(l.getTrigger()).isEqualTo("RESOLUTION"));
        assertNoSecretAnywhere();
    }

    @Test
    @DisplayName("SY + UG: SY'nin grubu alarmın DAMGASIYLA, UG'ninki damgasız sorulur (takım postası zinciri); aynı adres tek mesaj")
    void syUsesStamp_ugUsesItsOwnDefault() {
        long ug = 8L;
        when(notificationGroups.webhookFor(eq(ug), any())).thenReturn(
                new NotificationGroupService.GroupWebhook(41L, "UG-Nöbet", ug, CHANNEL, "TEAMS_WORKFLOW", List.of("ug@example.com")));
        java.util.Set<String> sent = new java.util.HashSet<>();

        ReflectionTestUtils.invokeMethod(service, "sendGroupWebhooks", 900L, TEAM, ug, 31L, false, null, sent,
                "konu", "metin", "CRITICAL", "INITIAL");

        verify(notificationGroups).webhookFor(TEAM, 31L);
        verify(notificationGroups).webhookFor(ug, null);
        verify(notificationGroups, never()).webhookFor(ug, 31L);
        verify(webhookService, times(1)).send(any(), eq(CHANNEL), any(), any(), any());
        assertThat(channelRows()).extracting(NotificationLog::getWebhookStatus)
                .containsExactly(WebhookService.STATUS_ACCEPTED, EscalationService.STATUS_GROUP_WEBHOOK_DUPLICATE);
        assertNoSecretAnywhere();
    }

    @Test
    @DisplayName("çözüm, e-posta kapalı: kanal da gitmez (satır 'SKIPPED: e-posta kanalı kapalı')")
    void resolution_mailDisabled_skipped() {
        AlertEvent e = new AlertEvent();
        e.setId(78L); e.setDomain("https://a.example.com/"); e.setAlertType(EscalationService.TYPE_HTTP_DOWN);
        e.setAlertLevel("CRITICAL"); e.setTeamId(TEAM);
        e.setContextJson("{\"team_id\":7,\"mail_disabled\":true}"); e.setCreatedAt(ago(5)); e.setResolved(true); e.setResolvedAt(ago(0));

        service.sendResolutionNotificationAsync(e, "Sistem", "RESOLUTION");

        verify(webhookService, never()).send(any(), eq(CHANNEL), any(), any(), any());
        assertThat(channelRows()).singleElement()
                .satisfies(l -> assertThat(l.getWebhookStatus()).isEqualTo(EscalationService.STATUS_GROUP_WEBHOOK_MAIL_OFF));
    }
}
