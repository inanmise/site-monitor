package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.AlertThreshold;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.AlertThresholdRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.DnsRecordRepository;
import com.sitemonitor.repository.DomainCheckRepository;
import com.sitemonitor.repository.DomainMonitorRepository;
import com.sitemonitor.repository.EscalationContactRepository;
import com.sitemonitor.repository.LatestCheckRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.PageCheckRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.noise.AlertNoiseSettings;
import com.sitemonitor.service.noise.FlapBrake;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * İ2 bildirim yolları (EscalationService): otomatik seviye yükseltme (§8) ve titreşim freni açılış / çözüm dalları (§14).
 * Ayar kapalıyken akış bugünküyle aynı (aday sorgusu yok, fren kararı yok).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EscalationNoiseTest {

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

    private EscalationService service;
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Instant NOW = Instant.parse("2026-12-03T10:00:00Z");
    private int raiseMinutes;

    @BeforeEach
    void setUp() {
        service = new EscalationService(alertEventRepo, thresholdRepo, contactRepo, inventoryRepo, emailService,
                weeklyAvailability, webhookService, new ObjectMapper(), notificationLogRepo, latestCheckRepo, teamRepo,
                smtpSettings, maintenanceService, stormService, userPushService, domainMonitorRepo, domainCheckRepo,
                dnsRecordRepo, pageCheckRepo, notificationGroups, appSettings);
        ReflectionTestUtils.setField(service, "self", service);
        raiseMinutes = 0;
        when(appSettings.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
        when(appSettings.getInt(anyString(), anyInt())).thenAnswer(i ->
                AlertNoiseSettings.KEY_RAISE_MINUTES.equals(i.getArgument(0)) ? raiseMinutes : (Object) i.getArgument(1));
        when(appSettings.getString(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        when(smtpSettings.getOrDefaults()).thenReturn(new com.sitemonitor.model.SmtpSettings());
        AlertThreshold t = new AlertThreshold();
        t.setActive(true);
        when(thresholdRepo.findFirstByActiveTrue()).thenReturn(Optional.of(t));
        Team team = new Team();
        team.setId(14L);
        team.setName("SY-Kurumsal Mimari");
        team.setEmail("sy@example.com");
        when(teamRepo.findById(14L)).thenReturn(Optional.of(team));
        when(emailService.sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any())).thenReturn("SENT");
        when(alertEventRepo.save(any())).thenAnswer(i -> {
            AlertEvent a = i.getArgument(0);
            if (a.getId() == null) a.setId(900L);   // yeni olay kimlik alır (gerçek depodaki gibi)
            return a;
        });
    }

    private AlertEvent openAlarm(Long id, String level, Long teamId) {
        AlertEvent e = new AlertEvent();
        e.setId(id);
        e.setDomain("https://odeme.example.com/saglik");
        e.setAlertType(EscalationService.TYPE_HTTP_DOWN);
        e.setAlertLevel(level);
        e.setMessage("HTTP 503");
        e.setTeamId(teamId);
        e.setCreatedAt(ISO.format(NOW.minusSeconds(7200)));
        e.setLastReAlertAt(ISO.format(NOW.minusSeconds(7200)));
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", teamId);
        ctx.put("monitor_id", 9);
        e.setContextJson("{\"team_id\":" + teamId + ",\"monitor_id\":9}");
        return e;
    }

    // ── §8 otomatik seviye yükseltme ──────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("§8 kapalı (0 dk): aday sorgusu HİÇ yok, hiçbir şey gönderilmez")
    void autoRaiseOffNoQuery() {
        EscalationService.AutoRaiseResult r = service.autoRaiseDue(NOW);
        assertThat(r.candidates()).isZero();
        verify(alertEventRepo, never()).findAutoRaiseCandidates(any(), any(), any(), any(), any(), any());
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("§8 açık: onaysız WARNING kesinti alarmı HIGH'a yükselir, konu öneki ile bildirilir, seviye yazılır")
    void autoRaiseRaisesAndNotifies() {
        raiseMinutes = 60;
        AlertEvent e = openAlarm(501L, "WARNING", 14L);
        when(alertEventRepo.findAutoRaiseCandidates(any(), any(), any(), any(), any(), any())).thenReturn(List.of(e));
        EscalationService.AutoRaiseResult r = service.autoRaiseDue(NOW);
        assertThat(r.raised()).isEqualTo(1);
        assertThat(e.getAlertLevel()).isEqualTo("HIGH");
        assertThat(e.getMessage()).contains("60 dakikadır onaylanmadığı için seviye otomatik olarak YÜKSEK");
        verify(emailService).sendAlert(any(String[].class), startsWith("[OTOMATİK YÜKSELTME] "), any(), any(), eq("HIGH"),
                any(), any(), any());
        ArgumentCaptor<NotificationLog> logs = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo, atLeastOnce()).save(logs.capture());
        assertThat(logs.getAllValues()).anyMatch(l -> "ESCALATION".equals(l.getTrigger()));
        // aday sorgusu: hedefin altındaki seviyeler (HIGH hedef → yalnız WARNING) ve kesinti türleri
        verify(alertEventRepo).findAutoRaiseCandidates(eq(EscalationService.DOWN_ALERT_TYPES), eq(List.of("WARNING")),
                eq(ISO.format(NOW.minusSeconds(3600))), eq(""), eq(0L), any());
    }

    @Test
    @DisplayName("§8 sahiplenme kaybı (başka pod / sweep önce yazdı) → gönderim yok, seviye değişmez")
    void autoRaiseClaimLost() {
        raiseMinutes = 60;
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(eq(EscalationService.SQL_AUTO_RAISE_CLAIM), any(Object[].class))).thenReturn(0);
        service.setJdbcTemplate(jdbc);
        AlertEvent e = openAlarm(502L, "WARNING", 14L);
        when(alertEventRepo.findAutoRaiseCandidates(any(), any(), any(), any(), any(), any())).thenReturn(List.of(e));
        assertThat(service.autoRaiseDue(NOW).raised()).isZero();
        assertThat(e.getAlertLevel()).isEqualTo("WARNING");
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("§8 aktif fırtına üyesi / sahipsiz / bakımda: yükseltme yok, alarm × durum başına BİR karar satırı")
    void autoRaiseSkipsOncePerStatus() {
        raiseMinutes = 60;
        AlertEvent storm = openAlarm(503L, "WARNING", 14L);
        storm.setStormId(7L);
        when(stormService.isActive(7L)).thenReturn(true);
        AlertEvent ownerless = openAlarm(504L, "WARNING", null);
        ownerless.setContextJson("{}");
        when(alertEventRepo.findAutoRaiseCandidates(any(), any(), any(), any(), any(), any())).thenReturn(List.of(storm, ownerless));
        when(notificationLogRepo.existsByAlertEventIdAndTriggerAndEmailStatus(anyLong(), anyString(), anyString()))
                .thenReturn(false, false, true, true);
        assertThat(service.autoRaiseDue(NOW).skipped()).isEqualTo(2);
        service.autoRaiseDue(NOW.plusSeconds(60));
        ArgumentCaptor<NotificationLog> logs = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo, times(2)).save(logs.capture());
        assertThat(logs.getAllValues()).extracting(NotificationLog::getTrigger).containsOnly(EscalationService.TRIGGER_AUTO_RAISE);
        assertThat(logs.getAllValues()).extracting(NotificationLog::getEmailStatus)
                .containsExactlyInAnyOrder(EscalationService.STATUS_AUTO_RAISE_STORM, EscalationService.STATUS_AUTO_RAISE_OWNERLESS);
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any());
        assertThat(storm.getAlertLevel()).isEqualTo("WARNING");
    }

    @Test
    @DisplayName("§8 ilk bildirimi yarım (damga NULL) ya da frenli kararlılık beklemesindeki alarm aday değildir")
    void autoRaiseIgnoresPendingAndFlapHold() {
        raiseMinutes = 60;
        AlertEvent pending = openAlarm(505L, "WARNING", 14L);
        pending.setLastReAlertAt(null);
        AlertEvent holding = openAlarm(506L, "WARNING", 14L);
        holding.setFlapHealthySince(ISO.format(NOW.minusSeconds(60)));
        when(alertEventRepo.findAutoRaiseCandidates(any(), any(), any(), any(), any(), any())).thenReturn(List.of(pending, holding));
        EscalationService.AutoRaiseResult r = service.autoRaiseDue(NOW);
        assertThat(r.raised()).isZero();
        assertThat(r.skipped()).isZero();
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("§8 gönderim düşerse yükseltme geri alınır (sonraki tur yeniden dener)")
    void autoRaiseRevertedOnSendFailure() {
        raiseMinutes = 60;
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);   // sahiplenme + koşullu geri alma kazanır
        service.setJdbcTemplate(jdbc);
        AlertEvent e = openAlarm(507L, "WARNING", 14L);
        when(alertEventRepo.findAutoRaiseCandidates(any(), any(), any(), any(), any(), any())).thenReturn(List.of(e));
        when(emailService.sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("smtp çöktü"));
        EscalationService.AutoRaiseResult r = service.autoRaiseDue(NOW);
        assertThat(r.raised()).isZero();
        assertThat(e.getAlertLevel()).isEqualTo("WARNING");
        assertThat(e.getLastReAlertAt()).isEqualTo(ISO.format(NOW.minusSeconds(7200)));
        verify(jdbc).update(startsWith("UPDATE alert_events SET alert_level = ?, message = ?"), any(Object[].class));
    }

    @Test
    @DisplayName("§8 yükseltme cümlesi: seviye adı Türkçe")
    void autoRaiseSentence() {
        assertThat(EscalationService.autoRaiseSentence(30, "CRITICAL")).contains("30 dakikadır").contains("KRİTİK");
        assertThat(EscalationService.autoRaiseSentence(45, "HIGH")).contains("YÜKSEK");
    }

    // ── §14 titreşim freni — çözüm dalı ───────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("§14 açılışı tek tek bildirilmemiş (SUPPRESSED) ve hiç teslim edilmemiş alarmın çözüm postası GİTMEZ, iz kalır")
    void flapSuppressedResolutionSkipped() {
        AlertEvent e = openAlarm(601L, "HIGH", 14L);
        e.setFlapBrake(FlapBrake.SUPPRESSED);
        e.setResolved(true);
        e.setResolvedBy("Sistem (otomatik)");
        e.setResolvedAt(ISO.format(NOW));
        when(notificationLogRepo.findByAlertEventIdOrderBySentAtDesc(601L)).thenReturn(List.of());
        service.sendResolutionNotificationAsync(e, "Sistem (otomatik)", "RESOLUTION");
        ArgumentCaptor<NotificationLog> logs = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo).save(logs.capture());
        assertThat(logs.getValue().getEmailStatus()).isEqualTo(EscalationService.STATUS_FLAP_RESOLUTION_SKIPPED);
        verify(emailService, never()).sendResolutionAlert(any(String[].class), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("§14 frensiz alarmın çözüm dalı bugünkü gibi (fren satırı yazılmaz)")
    void plainResolutionUnchanged() {
        AlertEvent e = openAlarm(602L, "HIGH", 14L);
        e.setResolved(true);
        e.setResolvedBy("Sistem (otomatik)");
        e.setResolvedAt(ISO.format(NOW));
        service.sendResolutionNotificationAsync(e, "Sistem (otomatik)", "RESOLUTION");
        ArgumentCaptor<NotificationLog> logs = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo, atLeastOnce()).save(logs.capture());
        assertThat(logs.getAllValues()).noneMatch(l -> EscalationService.STATUS_FLAP_RESOLUTION_SKIPPED.equals(l.getEmailStatus()));
    }

    @Test
    @DisplayName("§14 'teslim' sayılmayan tetikler: sahiplenme bildirimi, ulaşmayan alarm ağı, titreşim özeti")
    void notTeamDeliveryTriggers() {
        assertThat(EscalationService.NOT_TEAM_DELIVERY_TRIGGERS).contains("UNREACHED_NET", "FLAP_DIGEST");
        NotificationLog digest = new NotificationLog();
        digest.setTrigger("FLAP_DIGEST");
        digest.setEmailStatus("SENT");
        when(notificationLogRepo.findByAlertEventIdOrderBySentAtDesc(700L)).thenReturn(List.of(digest));
        assertThat(service.anyDeliveredNotification(700L)).isFalse();
        NotificationLog initial = new NotificationLog();
        initial.setTrigger("INITIAL");
        initial.setEmailStatus("SENT");
        when(notificationLogRepo.findByAlertEventIdOrderBySentAtDesc(701L)).thenReturn(List.of(initial));
        assertThat(service.anyDeliveredNotification(701L)).isTrue();
    }

    @Test
    @DisplayName("prod kapısı 2026-12-24: Teams Workflows 202 ACCEPTED webhook satırı teslim sayılır")
    void acceptedWebhookCountsAsDelivered() {
        NotificationLog accepted = new NotificationLog();
        accepted.setTrigger("INITIAL");
        accepted.setEmailStatus("SKIPPED: alıcı yok");
        accepted.setWebhookStatus(WebhookService.STATUS_ACCEPTED);
        when(notificationLogRepo.findByAlertEventIdOrderBySentAtDesc(702L)).thenReturn(List.of(accepted));
        assertThat(service.anyDeliveredNotification(702L)).isTrue();
        NotificationLog failed = new NotificationLog();
        failed.setTrigger("INITIAL");
        failed.setEmailStatus("SKIPPED: alıcı yok");
        failed.setWebhookStatus("FAILED: HTTP 500");
        when(notificationLogRepo.findByAlertEventIdOrderBySentAtDesc(703L)).thenReturn(List.of(failed));
        assertThat(service.anyDeliveredNotification(703L)).isFalse();
    }

    // ── §14 titreşim freni — açılış dalı ──────────────────────────────────────────────────────────────────

    private Map<String, Object> httpCtx() {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", 14L);
        ctx.put("monitor_id", 9);
        ctx.put("detail", "HTTP 503");
        return ctx;
    }

    @Test
    @DisplayName("§14 fren yok / NONE: açılış bugünkü gibi gönderilir, öneksiz konu")
    void flapNoneSendsAsToday() {
        FlapBrake brake = mock(FlapBrake.class);
        when(brake.decide(any())).thenReturn(new FlapBrake.Verdict(FlapBrake.Decision.NONE, 2, 2));
        service.setFlapBrake(brake);
        String domain = "https://odeme.example.com/saglik";
        when(alertEventRepo.findOpenAlert(domain, EscalationService.TYPE_HTTP_DOWN)).thenReturn(Optional.empty());
        service.processConfirmedOutage(domain, EscalationService.TYPE_HTTP_DOWN, "HIGH", httpCtx());
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendAlert(any(String[].class), subject.capture(), any(), any(), any(), any(), any(), any());
        assertThat(subject.getValue()).doesNotStartWith(FlapBrake.SUBJECT_PREFIX);
        verify(brake, never()).record(any(), any());
    }

    @Test
    @DisplayName("§14 SUPPRESSED: tek tek posta / push yok; INITIAL SKIPPED izi + push karar satırı; damga yazılır")
    void flapSuppressedLeavesTrace() {
        FlapBrake brake = mock(FlapBrake.class);
        FlapBrake.Verdict v = new FlapBrake.Verdict(FlapBrake.Decision.SUPPRESSED, 6, 2);
        when(brake.decide(any())).thenReturn(v);
        service.setFlapBrake(brake);
        String domain = "https://odeme.example.com/saglik";
        when(alertEventRepo.findOpenAlert(domain, EscalationService.TYPE_HTTP_DOWN)).thenReturn(Optional.empty());
        service.processConfirmedOutage(domain, EscalationService.TYPE_HTTP_DOWN, "HIGH", httpCtx());
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any());
        verify(brake).record(any(), eq(FlapBrake.Decision.SUPPRESSED));
        verify(userPushService).recordSuppressed(any(), eq(EscalationService.PUSH_SKIPPED_FLAP));
        ArgumentCaptor<NotificationLog> logs = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo, atLeastOnce()).save(logs.capture());
        assertThat(logs.getAllValues()).anyMatch(l -> "INITIAL".equals(l.getTrigger())
                && FlapBrake.suppressedStatus(v).equals(l.getEmailStatus()));
        ArgumentCaptor<AlertEvent> saved = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeastOnce()).save(saved.capture());
        assertThat(saved.getAllValues().get(saved.getAllValues().size() - 1).getLastReAlertAt()).isNotNull();
    }

    @Test
    @DisplayName("§14 NOTICE: posta [TİTREŞİYOR] önekiyle gider, iletiye fren cümlesi eklenir")
    void flapNoticePrefixAndSentence() {
        FlapBrake brake = mock(FlapBrake.class);
        FlapBrake.Verdict v = new FlapBrake.Verdict(FlapBrake.Decision.NOTICE, 4, 2);
        when(brake.decide(any())).thenReturn(v);
        service.setFlapBrake(brake);
        String domain = "https://odeme.example.com/saglik";
        when(alertEventRepo.findOpenAlert(domain, EscalationService.TYPE_HTTP_DOWN)).thenReturn(Optional.empty());
        service.processConfirmedOutage(domain, EscalationService.TYPE_HTTP_DOWN, "HIGH", httpCtx());
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendAlert(any(String[].class), subject.capture(), message.capture(), any(), any(), any(), any(), any());
        assertThat(subject.getValue()).startsWith(FlapBrake.SUBJECT_PREFIX);
        assertThat(message.getValue()).contains(FlapBrake.noticeSentence(v).trim());
        verify(brake).record(any(), eq(FlapBrake.Decision.NOTICE));
    }


    // ── inceleme 2026-12-03 düzeltmeleri ─────────────────────────────────────────────────────────────────

    private TeamQuietHoursService quiet(TeamQuietHoursService.Hold hold) {
        TeamQuietHoursService q = mock(TeamQuietHoursService.class);
        when(q.isConfigured(14L)).thenReturn(true);
        when(q.raiseHold(eq(14L), anyString(), any(), any())).thenReturn(hold);
        ReflectionTestUtils.setField(service, "quietHours", q);
        return q;
    }

    @Test
    @DisplayName("YÜKSEK-1: takımın sessiz saati alarmın özgün seviyesini erteliyorken yükseltme YOK, bir kez SKIPPED izi")
    void autoRaiseSkipsDuringQuietWindow() {
        raiseMinutes = 60;
        quiet(new TeamQuietHoursService.Hold(true, NOW.plusSeconds(3600)));
        AlertEvent e = openAlarm(520L, "WARNING", 14L);
        when(alertEventRepo.findAutoRaiseCandidates(any(), any(), any(), any(), any(), any())).thenReturn(List.of(e));
        EscalationService.AutoRaiseResult r = service.autoRaiseDue(NOW);
        assertThat(r.raised()).isZero();
        assertThat(r.skipped()).isEqualTo(1);
        assertThat(e.getAlertLevel()).isEqualTo("WARNING");
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any());
        ArgumentCaptor<NotificationLog> logs = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo).save(logs.capture());
        assertThat(logs.getValue().getEmailStatus()).isEqualTo(EscalationService.STATUS_AUTO_RAISE_QUIET);
        assertThat(logs.getValue().getTrigger()).isEqualTo(EscalationService.TRIGGER_AUTO_RAISE);
    }

    @Test
    @DisplayName("YÜKSEK-1: pencere N dakikadan yakın zamanda bittiyse bekler (iz yok), sessiz saat yoksa yükseltir")
    void autoRaiseWaitsAfterQuietWindowEnd() {
        raiseMinutes = 60;
        TeamQuietHoursService q = quiet(new TeamQuietHoursService.Hold(false, NOW.minusSeconds(600)));
        AlertEvent e = openAlarm(521L, "WARNING", 14L);
        when(alertEventRepo.findAutoRaiseCandidates(any(), any(), any(), any(), any(), any())).thenReturn(List.of(e));
        EscalationService.AutoRaiseResult r = service.autoRaiseDue(NOW);
        assertThat(r.raised()).isZero();
        assertThat(r.skipped()).isZero();
        verify(notificationLogRepo, never()).save(any());
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any());
        // onaysız süre pencere bitişinden sayılır: "since" = N dk önce
        verify(q).raiseHold(eq(14L), eq("WARNING"), eq(NOW), eq(NOW.minusSeconds(3600)));
        // sessiz saat bu seviyeyi ertelemiyorsa (raiseHold null) bugünkü gibi yükselir
        when(q.raiseHold(eq(14L), anyString(), any(), any())).thenReturn(null);
        assertThat(service.autoRaiseDue(NOW.plusSeconds(60)).raised()).isEqualTo(1);
        assertThat(e.getAlertLevel()).isEqualTo("HIGH");
    }

    @Test
    @DisplayName("ORTA-2: onay süresi N dakika içinde dolduysa (karar satırı var) yükseltme bekler")
    void autoRaiseWaitsAfterAckExpiry() {
        raiseMinutes = 60;
        AlertEvent e = openAlarm(522L, "WARNING", 14L);
        when(alertEventRepo.findAutoRaiseCandidates(any(), any(), any(), any(), any(), any())).thenReturn(List.of(e));
        when(notificationLogRepo.existsByAlertEventIdAndTriggerAndSentAtGreaterThanEqual(eq(522L),
                eq(EscalationService.TRIGGER_ACK_EXPIRED), eq(ISO.format(NOW.minusSeconds(3600))))).thenReturn(true);
        assertThat(service.autoRaiseDue(NOW).raised()).isZero();
        assertThat(e.getAlertLevel()).isEqualTo("WARNING");
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("ORTA-2: son bildirim damgası N dakikadan yeni (sorgu sonrası yarış) → yükseltme yok; aday sorgusu damgayı süzer")
    void autoRaiseSkipsRecentStamp() {
        raiseMinutes = 60;
        AlertEvent e = openAlarm(523L, "WARNING", 14L);
        e.setLastReAlertAt(ISO.format(NOW.minusSeconds(120)));   // onay süresi iki dakika önce doldu, hatırlatma gitti
        when(alertEventRepo.findAutoRaiseCandidates(any(), any(), any(), any(), any(), any())).thenReturn(List.of(e));
        assertThat(service.autoRaiseDue(NOW).raised()).isZero();
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("ORTA-3: sistem bakımı susturması bitti ama telafisi sürüyor (held) → yükseltme yok, SKIPPED izi")
    void autoRaiseWaitsForCatchUp() {
        raiseMinutes = 60;
        SystemMaintenanceService sm = mock(SystemMaintenanceService.class);
        when(sm.notificationsMuted()).thenReturn(false);
        when(sm.notificationsHeld()).thenReturn(true);
        service.setSystemMaintenance(sm);
        AlertEvent e = openAlarm(524L, "WARNING", 14L);
        when(alertEventRepo.findAutoRaiseCandidates(any(), any(), any(), any(), any(), any())).thenReturn(List.of(e));
        assertThat(service.autoRaiseDue(NOW).skipped()).isEqualTo(1);
        assertThat(e.getAlertLevel()).isEqualTo("WARNING");
        ArgumentCaptor<NotificationLog> logs = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo).save(logs.capture());
        assertThat(logs.getValue().getEmailStatus()).isEqualTo(EscalationService.STATUS_AUTO_RAISE_MUTED);
    }

    private NotificationLog digestRow(String status, String sentAt) {
        NotificationLog n = new NotificationLog();
        n.setTrigger("FLAP_DIGEST");
        n.setEmailStatus(status);
        n.setSentAt(sentAt);
        return n;
    }

    @Test
    @DisplayName("ORTA-5: frenli alarm saatlik özette AÇIK listelenip teslim edildiyse çözüm GİDER")
    void flapSuppressedButShownOpenInDigestResolves() {
        AlertEvent e = openAlarm(610L, "HIGH", 14L);
        e.setFlapBrake(FlapBrake.SUPPRESSED);
        e.setResolved(true);
        e.setResolvedBy("Sistem (otomatik)");
        e.setResolvedAt(ISO.format(NOW));
        when(notificationLogRepo.findByAlertEventIdOrderBySentAtDesc(610L))
                .thenReturn(List.of(digestRow("SENT", ISO.format(NOW.minusSeconds(900)))));
        assertThat(service.flapDigestShowedOpen(e)).isTrue();
        service.sendResolutionNotificationAsync(e, "Sistem (otomatik)", "RESOLUTION");
        ArgumentCaptor<NotificationLog> logs = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo, atLeastOnce()).save(logs.capture());
        assertThat(logs.getAllValues()).noneMatch(l -> EscalationService.STATUS_FLAP_RESOLUTION_SKIPPED.equals(l.getEmailStatus()));
    }

    @Test
    @DisplayName("ORTA-5: özette yer almayan (işaretli), gitmeyen ya da kapanıştan SONRA giden özet sayılmaz")
    void flapDigestRowRules() {
        AlertEvent e = openAlarm(611L, "HIGH", 14L);
        e.setResolvedAt(ISO.format(NOW));
        when(notificationLogRepo.findByAlertEventIdOrderBySentAtDesc(611L)).thenReturn(List.of(
                digestRow("SENT" + com.sitemonitor.service.noise.FlapDigestJob.UNLISTED_MARK, ISO.format(NOW.minusSeconds(60))),
                digestRow("FAILED: smtp", ISO.format(NOW.minusSeconds(60))),
                digestRow("SKIPPED: alıcı yok", ISO.format(NOW.minusSeconds(60))),
                digestRow("SENT", ISO.format(NOW.plusSeconds(60)))));
        assertThat(service.flapDigestShowedOpen(e)).isFalse();
    }

    private static NotificationLog row(String trigger, String role, String status) {
        NotificationLog n = new NotificationLog();
        n.setTrigger(trigger);
        n.setRecipientRole(role);
        n.setEmailStatus(status);
        return n;
    }

    @Test
    @DisplayName("ŞÜPHELİ-5: bakımdaki çözüm kararında 7/24, otomatik yükseltme kararı, güvenlik ağı ve listelenmemiş özet sayılmaz")
    void teamOpeningNoticeRule() {
        assertThat(EscalationService.countsAsTeamOpeningNotice(row("INITIAL", "TEAM", "SENT"))).isTrue();
        assertThat(EscalationService.countsAsTeamOpeningNotice(row("INITIAL", "NOC", "SENT"))).isFalse();
        assertThat(EscalationService.countsAsTeamOpeningNotice(
                row(EscalationService.TRIGGER_AUTO_RAISE, "-", EscalationService.STATUS_AUTO_RAISE_QUIET))).isFalse();
        assertThat(EscalationService.countsAsTeamOpeningNotice(row("UNREACHED_NET", "LEADER", "SENT"))).isFalse();
        assertThat(EscalationService.countsAsTeamOpeningNotice(row("FLAP_DIGEST", "TEAM", "SENT"))).isTrue();
        assertThat(EscalationService.countsAsTeamOpeningNotice(
                row("FLAP_DIGEST", "TEAM", "SENT" + com.sitemonitor.service.noise.FlapDigestJob.UNLISTED_MARK))).isFalse();
        assertThat(EscalationService.countsAsTeamOpeningNotice(row("FLAP_DIGEST", "TEAM", "SKIPPED: alıcı yok"))).isFalse();
        assertThat(EscalationService.countsAsTeamOpeningNotice(null)).isFalse();
    }
}
