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
import com.sitemonitor.service.noise.FlapBrake;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.Invocation;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/**
 * İ2 varsayılan KAPALI ≡ bugünkü davranış (inceleme 2026-12-03, DÜŞÜK-5): aynı senaryo iki "dünyada" koşar — İ2 bileşenleri
 * HİÇ yokken ve varken (titreşim freni bağlı, tüm İ2 ayarları varsayılan = kapalı). Yan etki taşıyan her bağımlılığın
 * (e-posta, webhook, push, bildirim günlüğü, alarm deposu, fırtına, kişiler, takımlar) çağrı dökümü BİREBİR aynı olmalı.
 * Ayar okumaları (salt okuma) karşılaştırılmaz; zaman damgaları ve nesne kimlikleri normalize edilir.
 */
class EscalationNoiseOffTranscriptTest {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final String DOMAIN = "https://odeme.example.com/saglik";

    /** Bir dünya: taze sahteler + servis. {@code withNoise} = İ2 bileşenleri bağlı (ayarlar kapalı). */
    static final class World {
        final NotificationGroupService groups = mock(NotificationGroupService.class);
        final AlertEventRepository alerts = mock(AlertEventRepository.class);
        final AlertThresholdRepository thresholds = mock(AlertThresholdRepository.class);
        final EscalationContactRepository contacts = mock(EscalationContactRepository.class);
        final CertificateInventoryRepository inventory = mock(CertificateInventoryRepository.class);
        final EmailNotificationService email = mock(EmailNotificationService.class);
        final WeeklyAvailabilityReportService weekly = mock(WeeklyAvailabilityReportService.class);
        final WebhookService webhook = mock(WebhookService.class);
        final NotificationLogRepository logs = mock(NotificationLogRepository.class);
        final LatestCheckRepository latest = mock(LatestCheckRepository.class);
        final TeamRepository teams = mock(TeamRepository.class);
        final SmtpSettingsService smtp = mock(SmtpSettingsService.class);
        final MaintenanceService maintenance = mock(MaintenanceService.class);
        final StormService storm = mock(StormService.class);
        final UserPushService push = mock(UserPushService.class);
        final DomainMonitorRepository domainMonitors = mock(DomainMonitorRepository.class);
        final DomainCheckRepository domainChecks = mock(DomainCheckRepository.class);
        final DnsRecordRepository dns = mock(DnsRecordRepository.class);
        final PageCheckRepository pageChecks = mock(PageCheckRepository.class);
        final AppSettingsService settings = mock(AppSettingsService.class);
        final EscalationService service;

        World(boolean withNoise) {
            service = new EscalationService(alerts, thresholds, contacts, inventory, email, weekly, webhook, new ObjectMapper(),
                    logs, latest, teams, smtp, maintenance, storm, push, domainMonitors, domainChecks, dns, pageChecks,
                    groups, settings);
            ReflectionTestUtils.setField(service, "self", service);
            when(settings.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
            when(settings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
            when(settings.getString(anyString(), any())).thenAnswer(i -> i.getArgument(1));
            when(smtp.getOrDefaults()).thenReturn(new com.sitemonitor.model.SmtpSettings());
            AlertThreshold t = new AlertThreshold();
            t.setActive(true);
            when(thresholds.findFirstByActiveTrue()).thenReturn(Optional.of(t));
            Team team = new Team();
            team.setId(14L);
            team.setName("SY-Kurumsal Mimari");
            team.setEmail("sy@example.com");
            when(teams.findById(14L)).thenReturn(Optional.of(team));
            when(email.sendAlert(any(String[].class), anyString(), any(), any(), any(), any(), any(), any())).thenReturn("SENT");
            when(alerts.save(any())).thenAnswer(i -> {
                AlertEvent a = i.getArgument(0);
                if (a.getId() == null) a.setId(900L);
                return a;
            });
            if (withNoise) service.setFlapBrake(new FlapBrake(alerts, settings));
        }

        /** Yan etki taşıyan bağımlılıkların normalize edilmiş çağrı dökümü (ayar servisi hariç — salt okuma). */
        List<String> transcript() {
            List<String> out = new ArrayList<>();
            for (Object m : List.of(email, webhook, push, logs, alerts, storm, contacts, teams, groups, maintenance, inventory)) {
                for (Invocation inv : mockingDetails(m).getInvocations()) {
                    out.add(inv.getMock().getClass().getSimpleName().replaceAll("\\$MockitoMock\\$.*", "") + "."
                            + inv.getMethod().getName() + normalize(Arrays.deepToString(inv.getArguments())));
                }
            }
            return out;
        }
    }

    static String normalize(String s) {
        return s.replaceAll("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z?", "<ts>")
                .replaceAll("@[0-9a-f]{3,}", "@x");
    }

    private static AlertEvent openAlarm(Long id) {
        AlertEvent e = new AlertEvent();
        e.setId(id);
        e.setDomain(DOMAIN);
        e.setAlertType(EscalationService.TYPE_HTTP_DOWN);
        e.setAlertLevel("HIGH");
        e.setMessage("HTTP 503");
        e.setTeamId(14L);
        Instant at = Instant.parse("2026-12-03T08:00:00Z");
        e.setCreatedAt(ISO.format(at));
        e.setLastReAlertAt(ISO.format(at));
        e.setResolved(false);
        e.setContextJson("{\"team_id\":14,\"monitor_id\":9}");
        return e;
    }

    private static List<String> run(boolean withNoise, Consumer<World> stubs, Consumer<EscalationService> scenario) {
        World w = new World(withNoise);
        stubs.accept(w);
        scenario.accept(w.service);
        return w.transcript();
    }

    private static void assertSame(Consumer<World> stubs, Consumer<EscalationService> scenario) {
        List<String> plain = run(false, stubs, scenario);
        List<String> noiseOff = run(true, stubs, scenario);
        assertThat(plain).as("senaryo en az bir yan etki üretmeli (boş döküm hiçbir şey kanıtlamaz)").isNotEmpty();
        assertThat(noiseOff).containsExactlyElementsOf(plain);
    }

    @Test
    @DisplayName("Teyitli kesinti açılışı (processConfirmedOutage): İ2 bağlı + kapalı ≡ İ2 yok")
    void confirmedOutageTranscriptUnchanged() {
        assertSame(w -> when(w.alerts.findOpenAlert(DOMAIN, EscalationService.TYPE_HTTP_DOWN)).thenReturn(Optional.empty()),
                svc -> {
                    Map<String, Object> ctx = new LinkedHashMap<>();
                    ctx.put("team_id", 14L);
                    ctx.put("monitor_id", 9);
                    ctx.put("detail", "HTTP 503");
                    svc.processConfirmedOutage(DOMAIN, EscalationService.TYPE_HTTP_DOWN, "HIGH", ctx);
                });
    }

    @Test
    @DisplayName("Kendiliğinden kapanış (resolveOpenAlertsForDomain): İ2 bağlı + kapalı ≡ İ2 yok")
    void recoveryTranscriptUnchanged() {
        assertSame(w -> when(w.alerts.findByDomainAndAlertTypeInAndResolvedFalse(any(), any()))
                        .thenReturn(List.of(openAlarm(701L))),
                svc -> svc.resolveMonitoringAlertsForDomain(DOMAIN, EscalationService.TYPE_HTTP_DOWN));
    }

    @Test
    @DisplayName("Bakım penceresinde kapanış (açılışı takıma gitmiş alarm): İ2 bağlı + kapalı ≡ İ2 yok")
    void maintenanceRecoveryTranscriptUnchanged() {
        assertSame(w -> {
                    when(w.maintenance.isUnderMaintenance(DOMAIN)).thenReturn(true);
                    when(w.alerts.findByDomainAndAlertTypeInAndResolvedFalse(any(), any())).thenReturn(List.of(openAlarm(702L)));
                    NotificationLog initial = new NotificationLog();
                    initial.setTrigger("INITIAL");
                    initial.setRecipientRole("TEAM");
                    initial.setEmailStatus("SENT");
                    when(w.logs.findByAlertEventIdOrderBySentAtDesc(702L)).thenReturn(List.of(initial));
                },
                svc -> svc.resolveMonitoringAlertsForDomain(DOMAIN, EscalationService.TYPE_HTTP_DOWN));
    }

    @Test
    @DisplayName("Süresi dolan onay (expireDueAcknowledgements + hatırlatma): İ2 bağlı + kapalı ≡ İ2 yok")
    void ackExpiryTranscriptUnchanged() {
        assertSame(w -> {
                    List<Object[]> due = new ArrayList<>();
                    due.add(new Object[]{703L, "2026-12-03T09:00:00", "2026-12-03T08:00:00"});
                    when(w.alerts.findDueAckExpiries(anyString(), anyInt())).thenReturn(due);
                    when(w.alerts.expireAck(anyLong(), anyString(), anyString())).thenReturn(1);
                    when(w.alerts.findById(703L)).thenReturn(Optional.of(openAlarm(703L)));
                },
                svc -> svc.expireDueAcknowledgements(Instant.parse("2026-12-03T10:00:00Z")));
    }
}
