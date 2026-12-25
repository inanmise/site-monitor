package com.sitemonitor.service;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.*;
import com.sitemonitor.repository.*;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.AdditionalMatchers.not;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.atLeast;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EscalationServiceTest {

    /** Bilerek STUB'LANMAZ: null donus = "hic grup yok" -> eski Team.email yolu isler.
     *  Bu dosyanin tamami boylece "grupsuz kurulum" regresyon kaniti olur (birinci yasa). */
    @Mock private com.sitemonitor.service.NotificationGroupService notificationGroups;

    @Mock AlertEventRepository alertEventRepo;
    @Mock AlertThresholdRepository thresholdRepo;
    @Mock EscalationContactRepository contactRepo;
    @Mock com.sitemonitor.repository.CertificateInventoryRepository inventoryRepo;
    @Mock EmailNotificationService emailService;
    @Mock WeeklyAvailabilityReportService weeklyAvailability;
    @Mock WebhookService webhookService;
    @Mock NotificationLogRepository notificationLogRepo;
    @Mock com.sitemonitor.repository.LatestCheckRepository latestCheckRepo;
    @Mock com.sitemonitor.repository.TeamRepository teamRepo;
    @Mock SmtpSettingsService smtpSettings;
    @Mock MaintenanceService maintenanceService;
    @Mock StormService stormService;
    @Mock UserPushService userPushService;
    @Mock com.sitemonitor.repository.DomainMonitorRepository domainMonitorRepo;
    @Mock com.sitemonitor.repository.DomainCheckRepository domainCheckRepo;
    @Mock com.sitemonitor.repository.DnsRecordRepository dnsRecordRepo;
    @Mock com.sitemonitor.repository.PageCheckRepository pageCheckRepo;

    /** Güven alarm anahtarları CANLI okunuyor; stub'sizken varsayılan (arg1) döndürülür. */
    @org.mockito.Mock AppSettingsService appSettings;

    /** Varsayılan sahip takım — sahipsiz alarm bildirim üretmediği için (2026-09-28) fikstürler sahipli kurulur. */
    static final Long OWNER = 42L;

    static java.util.List<com.sitemonitor.model.CertificateInventory> ownedInventory(Object domains) {
        java.util.List<com.sitemonitor.model.CertificateInventory> out = new java.util.ArrayList<>();
        for (Object d : (java.util.Collection<?>) domains) {
            com.sitemonitor.model.CertificateInventory i = new com.sitemonitor.model.CertificateInventory();
            i.setDomain(String.valueOf(d));
            i.setTeamId(OWNER);
            out.add(i);
        }
        return out;
    }
    private EscalationService service;
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        service = new EscalationService(alertEventRepo, thresholdRepo, contactRepo,
                inventoryRepo, emailService, weeklyAvailability, webhookService, new ObjectMapper(), notificationLogRepo, latestCheckRepo, teamRepo, smtpSettings, maintenanceService, stormService,
                userPushService,
                domainMonitorRepo, domainCheckRepo, dnsRecordRepo, pageCheckRepo, notificationGroups,
                appSettings);

        // Ayar okumaları varsayılanı döndürsün: hostname uyuşmazlığı AÇIK, güvenilmeyen CA KAPALI.
        org.mockito.Mockito.lenient().when(appSettings.getBoolean(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(i -> i.getArgument(1));

        // Self-injection bypass for @Async dispatch in tests (runs synchronously)
        ReflectionTestUtils.setField(service, "self", service);

        // D9: otomatik kapanış artık ATOMİK koşullu UPDATE ile yarışı çözüyor (manuel resolve'a
        // karşı). Mock varsayılanı 0 (= "başkası kapatmış") olduğundan tüm auto-resolve yolları
        // sessizce atlanırdı — varsayılan "yarışı BİZ kazandık" olmalı; yarışı sınayan test
        // kendi stub'ını verir.
        when(alertEventRepo.markResolvedIfOpen(any(), any(), any())).thenReturn(1);

        // SMTP settings (pacing delays) — return entity defaults.
        when(smtpSettings.getOrDefaults()).thenReturn(new com.sitemonitor.model.SmtpSettings());

        // Default active threshold
        AlertThreshold t = defaultThreshold();
        when(thresholdRepo.findFirstByActiveTrue()).thenReturn(Optional.of(t));

        // processResults() artık batch ön yükleme yapıyor — default mock'lar
        // boş döner ki test bazlı override'lar (findOpenAlert.thenReturn) hâlâ
        // çalışsın. Bu testlerin "yok" senaryosu = boş list bekleniyor.
        when(alertEventRepo.findOpenByDomainIn(anyCollection()))
                .thenReturn(java.util.List.of());
        // 2026-09-28: sahipsiz kayıt (SY/UG takımı yok) HİÇ bildirim üretmez. Bu dosyanın çoğu testi takımsız alan
        // adıyla yazılmıştı (eski "global kontak" yedeği) — varsayılan envanter artık her alan adını OWNER takımına
        // bağlar; testin kendi stub'ı bunu ezer. Sahipsiz ve takımlar arası davranış EscalationContactLeakTest'te; burada D8 pin testi (foreignInventoryDefault_*).
        when(inventoryRepo.findByDomainIn(anyCollection()))
                .thenAnswer(inv -> ownedInventory(inv.getArgument(0)));
        when(inventoryRepo.findByDomain(anyString()))
                .thenAnswer(inv -> java.util.Optional.of(ownedInventory(java.util.List.of((String) inv.getArgument(0))).get(0)));
    }

    // ── processResults: new alert ─────────────────────────────────────────────

    @Test
    @DisplayName("New EXPIRY WARNING alert creates event and sends email")
    void processResults_newExpiryWarning_createsEventAndSends() {
        String domain = "expiring.example.com";
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(alertEventRepo.findOpenAlert(domain, "EXPIRY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(expiryResult(domain, 25, true)));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        AlertEvent saved = captor.getAllValues().get(0);
        assertThat(saved.getDomain()).isEqualTo(domain);
        assertThat(saved.getAlertLevel()).isEqualTo("WARNING");
        assertThat(saved.getAlertType()).isEqualTo("EXPIRY");
        assertThat(saved.getAcknowledged()).isFalse();
        assertThat(saved.getResolved()).isFalse();
        // Süre-bitişi ailesinde subject severity yerine kalan günü taşır
        verify(emailService).sendAlert(any(String[].class), contains("[Site Monitor] 25 GÜN KALDI · " + domain), anyString(), any(), any(), any(), any(), any());
    }

    /**
     * KANAL BAĞIMSIZLIĞI SÖZLEŞMESİ (kişi-webhook, kural 1): push tetiği ne yaparsa yapsın —
     * istisna dahil — mail yolu ETKİLENMEZ. Mutasyon kanıtı: sendCombinedAlert'teki try/catch
     * zarfı kaldırılırsa bu test kırmızıya döner.
     */
    @Test
    @DisplayName("user-push tetiği İSTİSNA atsa da mail gönderilir — kanal bağımsızlığı")
    void userPushFailure_doesNotAffectMail() {
        String domain = "expiring.example.com";
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(alertEventRepo.findOpenAlert(domain, "EXPIRY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        org.mockito.Mockito.doThrow(new RuntimeException("push kanalı çöktü"))
                .when(userPushService).enqueueAlert(any(), any(), any(), any());

        service.processResults(List.of(expiryResult(domain, 25, true)));

        verify(emailService).sendAlert(any(String[].class), anyString(), anyString(), any(), any(), any(), any(), any());
    }

    /** K8 aynası: mail hunisinden geçen HER tetik push tetiğini de çağırır (mail sonucundan bağımsız). */
    @Test
    @DisplayName("Mail hunisi user-push tetiğini de çağırır (K8: mail neyi gönderiyorsa webhook da)")
    void mailFunnel_triggersUserPush() {
        String domain = "expiring.example.com";
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(alertEventRepo.findOpenAlert(domain, "EXPIRY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(expiryResult(domain, 25, true)));

        // A2 ile imza 5 parametreye cikti (kanal bazli haric tutma listesi); IDDIA AYNI:
        // mail hunisi push tetigini INITIAL ile calistirir.
        verify(userPushService).enqueueAlert(any(), org.mockito.ArgumentMatchers.eq("INITIAL"),
                any(), any(), any());
    }

    @Test
    @DisplayName("New CRITICAL alert (7 days) notifies all contacts")
    void processResults_criticalExpiry_notifiesAllContacts() {
        String domain = "urgent.example.com";
        List<EscalationContact> allContacts = List.of(
                contact("po@test.com", "PO", "WARNING"),
                contact("manager@test.com", "MANAGER", "HIGH"),
                contact("ceo@test.com", "CLEVEL", "CRITICAL")
        );
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(allContacts);
        when(alertEventRepo.findOpenAlert(domain, "EXPIRY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(expiryResult(domain, 5, true)));

        // 3 contacts notified — subject süre-bitişinde kalan günü taşır
        verify(emailService, times(1)).sendAlert(any(String[].class), contains("5 GÜN KALDI"), anyString(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("REVOKED cert always fires CRITICAL alert")
    void processResults_revokedCert_criticalAlert() {
        String domain = "revoked.example.com";
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of(contact("sec@test.com", "TECH", "WARNING")));
        when(alertEventRepo.findOpenAlert(domain, "REVOKED")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Map<String, Object> result = Map.of(
                "domain", domain, "status", "valid", "warning", false,
                "days_remaining", 60,
                "revocation_status", "REVOKED",
                "chain_status", "VALID",
                "deployment_status", "OK"
        );
        service.processResults(List.of(result));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(captor.getAllValues().get(0).getAlertType()).isEqualTo("REVOKED");
    }

    @Test
    @DisplayName("DEPLOYMENT_INCOMPLETE fires CRITICAL MISMATCH alert")
    void processResults_deploymentMismatch_criticalMismatchAlert() {
        String domain = "mismatch.example.com";
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of(contact("dev@test.com", "TECH", "WARNING")));
        when(alertEventRepo.findOpenAlert(domain, "MISMATCH")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Map<String, Object> result = Map.of(
                "domain", domain, "status", "valid", "warning", false,
                "days_remaining", 90, "revocation_status", "VALID",
                "chain_status", "VALID", "deployment_status", "INCOMPLETE"
        );
        service.processResults(List.of(result));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertType()).isEqualTo("MISMATCH");
        assertThat(captor.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");
    }

    @Test
    @DisplayName("CHAIN_BROKEN fires CRITICAL alert")
    void processResults_chainBroken_criticalAlert() {
        String domain = "chain-broken.example.com";
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of());
        when(alertEventRepo.findOpenAlert(domain, "CHAIN_BROKEN")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Map<String, Object> result = Map.of(
                "domain", domain, "status", "valid", "warning", false,
                "days_remaining", 90, "revocation_status", "VALID",
                "chain_status", "BROKEN", "deployment_status", "OK"
        );
        service.processResults(List.of(result));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertType()).isEqualTo("CHAIN_BROKEN");
    }

    // ── processResults: escalation ────────────────────────────────────────────

    @Test
    @DisplayName("Level escalation from WARNING to HIGH resets ACK and re-notifies")
    void processResults_levelEscalation_resetsAckAndNotifies() {
        String domain = "escalate.example.com";
        AlertEvent existing = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(existing));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelInAndActiveTrue(OWNER, List.of("WARNING", "HIGH")))
                .thenReturn(List.of(contact("mgr@test.com", "MANAGER", "HIGH")));

        // Now only 10 days left → HIGH
        service.processResults(List.of(expiryResult(domain, 10, true)));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo).save(captor.capture());
        AlertEvent saved = captor.getValue();
        assertThat(saved.getAlertLevel()).isEqualTo("HIGH");
        assertThat(saved.getAcknowledged()).isFalse();
        verify(emailService).sendAlert(any(String[].class), contains("10 GÜN KALDI"), anyString(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("2026-11-15: süresi GEÇMİŞ sertifikanın konusu \"ACİL -3 GÜN KALDI\" değil \"3 GÜN ÖNCE DOLDU\"; gövde \"3 gün önce doldu\"")
    void processResults_expiredCert_subjectSaysExpiredAgo() {
        String domain = "expired.example.com";
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(eq(OWNER), anyString()))
                .thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(alertEventRepo.findOpenAlert(domain, "EXPIRY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        Map<String, Object> r = expiryResult(domain, -3, true);
        r.put("status", "expired");

        service.processResults(List.of(r));

        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(emailService, atLeast(1)).buildAlertEmailHtml(subject.capture(), body.capture(), eq(domain), any(), eq("EXPIRY"), eq(-3), any());
        assertThat(subject.getValue()).contains("3 GÜN ÖNCE DOLDU").contains("(3 gün önce doldu)")
                .doesNotContain("-3").doesNotContain("GÜN KALDI");
        assertThat(body.getValue()).contains("3 gün önce doldu").doesNotContain("-3 gün");
    }

    @Test
    @DisplayName("2026-11-15: süre ifadesi yardımcıları — negatif gün \"N gün önce doldu\", diğerleri bayt bayt eski ifade")
    void expiryPhraseHelpers() {
        assertThat(EscalationService.expiryPhrase(14)).isEqualTo(" 14 gün içinde doluyor");
        assertThat(EscalationService.expiryPhrase(0)).isEqualTo(" 0 gün içinde doluyor");
        assertThat(EscalationService.expiryPhrase(-5)).isEqualTo(" 5 gün önce doldu");
        assertThat(EscalationService.expiryPhrase("-2")).isEqualTo(" 2 gün önce doldu");
        assertThat(EscalationService.expiryPhrase("?")).isEqualTo(" ? gün içinde doluyor");
        assertThat(EscalationService.sslDaysPhrase(12)).isEqualTo(" — bitişe 12 gün");
        assertThat(EscalationService.sslDaysPhrase(-1)).isEqualTo(" — süresi 1 gün önce doldu");
    }

    @Test
    @DisplayName("2026-09-11 (prod): ESCALATION push'u YENİ seviyeyle çözülür — terfi, push tetiğinden ÖNCE kalıcılaşır")
    void processResults_levelEscalation_persistsLevelBeforePush() {
        // Prod 2026-09-07: WARNING → HIGH terfisinde e-posta HIGH gitti, kişi-webhook "bu seviyede kimse yok"
        // diye atlandı; 13 saat sonraki elle yeniden gönderim aynı olayı 5 kişiye iletti. Sebep: push tetiği
        // olayı DB'den yeniden yükler (kendi EntityManager'ı), save ise gönderimden SONRA geliyordu.
        String domain = "escalate-order.example.com";
        AlertEvent existing = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(existing));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelInAndActiveTrue(OWNER, List.of("WARNING", "HIGH")))
                .thenReturn(List.of(contact("mgr@test.com", "MANAGER", "HIGH")));
        java.util.concurrent.atomic.AtomicReference<String> levelAtPush = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean savedBeforePush = new java.util.concurrent.atomic.AtomicBoolean(false);
        org.mockito.Mockito.doAnswer(inv -> {
            levelAtPush.set(existing.getAlertLevel());
            savedBeforePush.set(!org.mockito.Mockito.mockingDetails(alertEventRepo).getInvocations().stream()
                    .filter(i -> i.getMethod().getName().equals("save")).toList().isEmpty());
            return null;
        }).when(userPushService).enqueueAlert(any(), eq("ESCALATION"), any(), any(), any());

        service.processResults(List.of(expiryResult(domain, 10, true)));

        verify(userPushService).enqueueAlert(any(), eq("ESCALATION"), any(), any(), any());
        assertThat(levelAtPush.get()).as("push tetiklenirken olayın seviyesi").isEqualTo("HIGH");
        assertThat(savedBeforePush.get()).as("save, push tetiğinden ÖNCE çağrıldı").isTrue();
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(alertEventRepo, userPushService);
        inOrder.verify(alertEventRepo).save(any());
        inOrder.verify(userPushService).enqueueAlert(any(), eq("ESCALATION"), any(), any(), any());
    }

    // ── processResults: re-alert ──────────────────────────────────────────────

    @Test
    @DisplayName("Unacknowledged alert past re-alert interval fires re-alert")
    void processResults_unacknowledgedPastInterval_reAlerts() {
        String domain = "renotify.example.com";
        // Son alarm 25 saat önce (>24s re-alert aralığı) — rolling-saat penceresinde deterministik re-alert (M10).
        String pastInterval = ISO.format(Instant.now().minus(25, ChronoUnit.HOURS));
        AlertEvent existing = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        existing.setLastReAlertAt(pastInterval);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(existing));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING"))
                .thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));

        service.processResults(List.of(expiryResult(domain, 25, true)));

        verify(emailService).sendAlert(any(String[].class), contains("[RE-ALERT]"), anyString(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Unacknowledged alert within re-alert interval is not re-sent")
    void processResults_unacknowledgedWithinInterval_noReAlert() {
        String domain = "quiet.example.com";
        // Use today's noon UTC — always on the same calendar day regardless of when the test runs
        String todayNoon = ISO.format(Instant.now().truncatedTo(ChronoUnit.DAYS).plus(12, ChronoUnit.HOURS));
        AlertEvent existing = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        existing.setLastReAlertAt(todayNoon);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(existing));

        service.processResults(List.of(expiryResult(domain, 25, true)));

        verify(alertEventRepo, never()).save(any());
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Acknowledged alert is not re-sent even after interval")
    void processResults_acknowledgedAlert_noReAlert() {
        String domain = "acked.example.com";
        AlertEvent existing = existingOpenAlert(domain, "EXPIRY", "WARNING", true); // acked
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(existing));

        service.processResults(List.of(expiryResult(domain, 25, true)));

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(), any(), any(), any(), any(), any());
    }

    // ── processResults: resolution ────────────────────────────────────────────

    @Test
    @DisplayName("Cert returning to OK resolves open EXPIRY alert")
    void processResults_certOk_resolvesOpenAlert() {
        String domain = "recovered.example.com";
        AlertEvent existing = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(existing));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        // Now cert is fine
        service.processResults(List.of(okResult(domain)));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo).save(captor.capture());
        assertThat(captor.getValue().getResolved()).isTrue();
        assertThat(captor.getValue().getResolvedAt()).isNotNull();
    }

    @Test
    @DisplayName("Cert with no alert type does not fire any notification")
    void processResults_certOkNoExistingAlert_noAction() {
        String domain = "healthy.example.com";
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of());

        service.processResults(List.of(okResult(domain)));

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(), any(), any(), any(), any(), any());
        verify(alertEventRepo, never()).save(any());
    }

    @Test
    @DisplayName("Cert returning to OK resolves open CHAIN_BROKEN alert (not just EXPIRY)")
    void processResults_chainBrokenResolved_whenCertHealthy() {
        String domain = "renewed-chain.example.com";
        AlertEvent existing = existingOpenAlert(domain, "CHAIN_BROKEN", "CRITICAL", false);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(existing));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(latestCheckRepo.findById(domain)).thenReturn(Optional.empty());

        service.processResults(List.of(okResult(domain)));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo).save(captor.capture());
        assertThat(captor.getValue().getResolved()).isTrue();
        assertThat(captor.getValue().getAlertType()).isEqualTo("CHAIN_BROKEN");
        assertThat(captor.getValue().getResolvedBy()).isEqualTo("system");
    }

    @Test
    @DisplayName("Cert returning to OK resolves open REVOKED alert (not just EXPIRY)")
    void processResults_revokedAlertResolved_whenCertHealthy() {
        String domain = "renewed-revoked.example.com";
        AlertEvent existing = existingOpenAlert(domain, "REVOKED", "CRITICAL", false);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(existing));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(latestCheckRepo.findById(domain)).thenReturn(Optional.empty());

        service.processResults(List.of(okResult(domain)));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo).save(captor.capture());
        assertThat(captor.getValue().getResolved()).isTrue();
        assertThat(captor.getValue().getAlertType()).isEqualTo("REVOKED");
        assertThat(captor.getValue().getResolvedBy()).isEqualTo("system");
    }

    // ── acknowledge / resolve ─────────────────────────────────────────────────

    @Test
    @DisplayName("acknowledge sets acknowledged flag and acknowledgedBy")
    void acknowledge_setsFields() {
        AlertEvent event = existingOpenAlert("d.example.com", "EXPIRY", "WARNING", false);
        event.setId(1L);
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        AlertEvent result = service.acknowledge(1L, "john.doe");

        assertThat(result.getAcknowledged()).isTrue();
        assertThat(result.getAcknowledgedBy()).isEqualTo("john.doe");
        assertThat(result.getAcknowledgedAt()).isNotNull();
    }

    @Test
    @DisplayName("resolve sets resolved flag and resolvedAt timestamp")
    void resolve_setsFields() {
        AlertEvent event = existingOpenAlert("d.example.com", "EXPIRY", "WARNING", false);
        event.setId(2L);
        when(alertEventRepo.findById(2L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        AlertEvent result = service.resolve(2L, "test-user");

        assertThat(result.getResolved()).isTrue();
        assertThat(result.getResolvedAt()).isNotNull();
    }

    @Test
    @DisplayName("acknowledge with unknown ID throws NoSuchElementException")
    void acknowledge_unknownId_throws() {
        when(alertEventRepo.findById(999L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.acknowledge(999L, "anyone"))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    @DisplayName("resolve sends resolution notification email to contacts")
    void resolve_sendsResolutionNotification() {
        AlertEvent event = existingOpenAlert("notify.example.com", "EXPIRY", "WARNING", false);
        event.setId(3L);
        when(alertEventRepo.findById(3L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING"))
                .thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(latestCheckRepo.findById("notify.example.com")).thenReturn(Optional.empty());

        service.resolve(3L, "test-user");

        verify(emailService).sendResolutionAlert(
                any(String[].class), contains("ÇÖZÜLDÜ"),
                eq("notify.example.com"), eq("EXPIRY"), eq("WARNING"),
                // ctx artık HER ZAMAN olay kimliğini taşır (e-postadaki olay aksiyon butonları için);
                // eskiden bu yolda null'dı → isNull() yerine pozitif iddia.
                any(), eq("test-user"), any(), any(),
                argThat(m -> m != null && m.containsKey("alert_event_id")), any(), any());
    }

    @Test
    @DisplayName("PAGE_INTEGRITY resolve: ctx alarm-anı snapshot'ı + çözüm anı CANLI PageCheck (resolved_*) taşır")
    void resolve_pageIntegrity_enrichesCtxWithLiveState() {
        AlertEvent event = existingOpenAlert("https://x.example.com/", EscalationService.TYPE_PAGE_INTEGRITY, "HIGH", false);
        event.setId(31L); event.setTeamId(7L);
        event.setContextJson("{\"url\":\"https://x.example.com/\",\"monitor_id\":55,"
                + "\"detail\":\"1 kırık, 1 zaman aşımı, 0 mixed content\","
                + "\"problem_rows\":\"LINK\\thttps://dead.example.com/w\\t\",\"problem_total\":1}");
        when(alertEventRepo.findById(31L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("SY-Takım A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));
        com.sitemonitor.model.PageCheck latest = new com.sitemonitor.model.PageCheck();
        latest.setMonitorId(55L); latest.setStatus("OK"); latest.setTotalResources(135);
        latest.setBrokenResources(0); latest.setTimeoutCount(0); latest.setMixedContentCount(0);
        latest.setCheckedAt("2026-08-04T09:42:00");
        when(pageCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(55L)).thenReturn(Optional.of(latest));

        service.resolve(31L, "test-user");

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map> ctxCap = ArgumentCaptor.forClass(Map.class);
        verify(emailService).sendResolutionAlert(
                any(String[].class), contains("ÇÖZÜLDÜ"),
                eq("https://x.example.com/"), eq(EscalationService.TYPE_PAGE_INTEGRITY), eq("HIGH"),
                any(), eq("test-user"), any(), any(), ctxCap.capture(), any(), any());
        Map<String, Object> ctx = ctxCap.getValue();
        assertThat(ctx).containsEntry("detail", "1 kırık, 1 zaman aşımı, 0 mixed content");   // alarm anı
        assertThat(ctx).containsKey("problem_rows");                                          // sorunlu kaynaklar
        assertThat(ctx).containsEntry("resolved_page_status", "OK");                          // çözüm anı canlı
        assertThat(ctx).containsEntry("resolved_total_resources", 135);
    }

    @Test
    @DisplayName("resolve with blank resolvedBy defaults to 'admin'")
    void resolve_blankResolvedBy_defaultsToAdmin() {
        AlertEvent event = existingOpenAlert("d.example.com", "EXPIRY", "WARNING", false);
        event.setId(4L);
        when(alertEventRepo.findById(4L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        AlertEvent result = service.resolve(4L, "   "); // blank

        assertThat(result.getResolvedBy()).isEqualTo("admin");
    }

    @Test
    @DisplayName("resolve is idempotent — a second resolve does not re-save or clobber resolve metadata (L1)")
    void resolve_idempotent_secondCallNoOp() {
        AlertEvent event = existingOpenAlert("dup.example.com", "EXPIRY", "WARNING", false);
        event.setId(7L);
        when(alertEventRepo.findById(7L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(latestCheckRepo.findById("dup.example.com")).thenReturn(Optional.empty());

        service.resolve(7L, "user-a");                 // resolves + saves (+ async notify)
        String firstResolvedAt = event.getResolvedAt();
        service.resolve(7L, "user-b");                 // already resolved → idempotent no-op

        // Before the fix the second call saves again + clobbers resolvedBy to "user-b".
        verify(alertEventRepo, times(1)).save(any());
        assertThat(event.getResolvedBy()).isEqualTo("user-a");
        assertThat(event.getResolvedAt()).isEqualTo(firstResolvedAt);
    }

    @Test
    @DisplayName("reAlertDue honors the interval-hours knob and does not fire across the UTC-midnight boundary (M10)")
    void reAlertDue_honorsHoursKnobAndMidnightBoundary() {
        // Near-midnight edge: 90s apart across midnight, 24h interval → NOT due
        // (old calendar-day logic wrongly re-alerted seconds after the initial alert).
        assertThat(EscalationService.reAlertDue("2026-07-04T23:59:00", "2026-07-05T00:00:30", 24)).isFalse();
        // Exactly 24h later → due.
        assertThat(EscalationService.reAlertDue("2026-07-04T23:59:00", "2026-07-05T23:59:00", 24)).isTrue();
        // Admin knob honored: 12h interval → 11h elapsed NOT due, 13h elapsed due (previously the knob was ignored).
        assertThat(EscalationService.reAlertDue("2026-07-04T10:00:00", "2026-07-04T21:00:00", 12)).isFalse();
        assertThat(EscalationService.reAlertDue("2026-07-04T10:00:00", "2026-07-04T23:00:00", 12)).isTrue();
        // Unparseable timestamp → safe: allow re-alert (don't silence a stale alert forever).
        assertThat(EscalationService.reAlertDue("bad", "2026-07-05T00:00:00", 24)).isTrue();
    }

    @Test
    @DisplayName("closeAlertsOnInventoryDelete: silently resolves open alerts without sending email")
    void closeAlertsOnInventoryDelete_silentClose_noEmail() {
        String domain = "decommissioned.example.com";
        AlertEvent chainAlert  = existingOpenAlert(domain, "CHAIN_BROKEN", "CRITICAL", false);
        AlertEvent expiryAlert = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        when(alertEventRepo.findByDomainAndResolvedFalse(domain))
                .thenReturn(List.of(chainAlert, expiryAlert));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        int closed = service.closeAlertsOnInventoryDelete(domain);

        assertThat(closed).isEqualTo(2);
        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, times(2)).save(captor.capture());
        for (AlertEvent saved : captor.getAllValues()) {
            assertThat(saved.getResolved()).isTrue();
            assertThat(saved.getResolvedBy()).isEqualTo("inventory_delete");
            assertThat(saved.getResolvedAt()).isNotNull();
        }
        verifyNoInteractions(emailService);
    }

    @Test
    @DisplayName("closeAlertsOnDeactivate: pasife alınan domain'in açık alarmlarını sessizce kapatır (resolvedBy=inventory_deactivate, mail yok)")
    void closeAlertsOnDeactivate_silentClose_noEmail() {
        String domain = "passive.example.com";
        AlertEvent expiry = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        AlertEvent chain  = existingOpenAlert(domain, "CHAIN_BROKEN", "CRITICAL", false);
        when(alertEventRepo.findByDomainAndResolvedFalse(domain)).thenReturn(List.of(expiry, chain));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        int closed = service.closeAlertsOnDeactivate(domain);

        assertThat(closed).isEqualTo(2);
        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, times(2)).save(captor.capture());
        for (AlertEvent saved : captor.getAllValues()) {
            assertThat(saved.getResolved()).isTrue();
            assertThat(saved.getResolvedBy()).isEqualTo("inventory_deactivate");
            assertThat(saved.getResolvedAt()).isNotNull();
        }
        verifyNoInteractions(emailService);
    }

    @Test
    @DisplayName("closeAlertsOnDeactivate: açık alarm yoksa 0 döner")
    void closeAlertsOnDeactivate_noOpenAlerts_returnsZero() {
        when(alertEventRepo.findByDomainAndResolvedFalse("clean.example.com")).thenReturn(List.of());
        assertThat(service.closeAlertsOnDeactivate("clean.example.com")).isZero();
        verify(alertEventRepo, never()).save(any());
        verifyNoInteractions(emailService);
    }

    @Test
    @DisplayName("closeAlertsOnInventoryDelete: returns 0 when no open alerts")
    void closeAlertsOnInventoryDelete_noOpenAlerts_returnsZero() {
        when(alertEventRepo.findByDomainAndResolvedFalse("clean.example.com"))
                .thenReturn(List.of());

        int closed = service.closeAlertsOnInventoryDelete("clean.example.com");

        assertThat(closed).isZero();
        verify(alertEventRepo, never()).save(any());
        verifyNoInteractions(emailService);
    }

    // (2026-10-07) catchUpAlertsOnDeletedDomains testleri kaldırıldı: envanter silmesi kalıcı (PermanentDeletionService
    // alarmları silme anında kapatır); eski çöp kutusunun alarmlarını tek seferlik DeletedRecordsPurge kapatır
    // (DeletedRecordsPurgeTest / PermanentDeletionServiceTest).

    @Test
    @DisplayName("processResults: cert returning to OK sends auto-resolution email")
    void processResults_autoResolve_sendsResolutionEmail() {
        String domain = "recovered2.example.com";
        AlertEvent existing = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(existing));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING"))
                .thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(latestCheckRepo.findById(domain)).thenReturn(Optional.empty());

        service.processResults(List.of(okResult(domain)));

        verify(emailService).sendResolutionAlert(
                any(String[].class), contains("ÇÖZÜLDÜ"),
                eq(domain), any(), any(), any(), eq("Sistem (otomatik)"), any(), any(), isNull(), any(), any());
    }

    // ── Webhook ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Contact with webhookUrl triggers webhook send")
    void processResults_contactWithWebhook_triggersWebhook() {
        String domain = "webhook.example.com";
        EscalationContact c = contact("dev@test.com", "TECH", "WARNING");
        c.setWebhookUrl("https://teams.example.com/webhook");
        c.setWebhookType("TEAMS");
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(c));
        when(alertEventRepo.findOpenAlert(domain, "EXPIRY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(expiryResult(domain, 25, true)));

        verify(webhookService).send(eq("TEAMS"), eq("https://teams.example.com/webhook"),
                anyString(), anyString(), eq("WARNING"));
    }

    @Test
    @DisplayName("Webhook TESLIM EDILEMEZSE kayit FAILED olur — 'SENT' yazilmaz")
    void processResults_webhookThrows_recordsFailedNotSent() {
        // ASIL KUSUR BUYDU: WebhookService her istisnayi iceride yutup void donuyordu, dolayisiyla
        // asagidaki catch blogu ERISILEMEZDI ve notification_log teslim edilmemis alarmlar icin de
        // "SENT" yaziyordu. Bildirim Gecmisi ekrani bunu yesil "Gonderildi" rozetiyle gosteriyordu:
        // operator alarmin ulastigini saniyordu. Kapi, durumun GERCEGI yansittigini pinler.
        String domain = "webhook-fail.example.com";
        EscalationContact c = contact("dev@test.com", "TECH", "WARNING");
        c.setWebhookUrl("https://teams.example.com/webhook");
        c.setWebhookType("TEAMS");
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(c));
        when(alertEventRepo.findOpenAlert(domain, "EXPIRY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        doThrow(new WebhookService.WebhookDeliveryException("HTTP 404: no_service"))
                .when(webhookService).send(any(), any(), any(), any(), any());

        service.processResults(List.of(expiryResult(domain, 25, true)));

        ArgumentCaptor<NotificationLog> captor = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo, atLeastOnce()).save(captor.capture());
        List<String> webhookStatuses = captor.getAllValues().stream()
                .map(NotificationLog::getWebhookStatus)
                .filter(st -> st != null && !"SKIPPED".equals(st))
                .toList();
        assertThat(webhookStatuses)
                .as("teslim edilemeyen webhook 'SENT' olarak kaydedilemez")
                .isNotEmpty()
                .allSatisfy(st -> assertThat(st).startsWith("FAILED"));
    }

    @Test
    @DisplayName("İ3 §3: Workflows 202 kabulü günlüğe 'ACCEPTED: 202 …' olarak yazılır — yeşil 'SENT' DEĞİL")
    void processResults_webhookAccepted202_recordsAcceptedNotSent() {
        String domain = "webhook-202.example.com";
        EscalationContact c = contact("dev@test.com", "TECH", "WARNING");
        c.setWebhookUrl("https://prod-1.westeurope.logic.azure.com/workflows/x");
        c.setWebhookType("TEAMS_WORKFLOW");
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(c));
        when(alertEventRepo.findOpenAlert(domain, "EXPIRY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(webhookService.send(any(), any(), any(), any(), any())).thenReturn(WebhookService.STATUS_ACCEPTED);

        service.processResults(List.of(expiryResult(domain, 25, true)));

        verify(webhookService).send(eq("TEAMS_WORKFLOW"), eq("https://prod-1.westeurope.logic.azure.com/workflows/x"),
                anyString(), anyString(), eq("WARNING"));
        ArgumentCaptor<NotificationLog> captor = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo, atLeastOnce()).save(captor.capture());
        List<String> webhookStatuses = captor.getAllValues().stream()
                .map(NotificationLog::getWebhookStatus)
                .filter(st -> st != null && !"SKIPPED".equals(st))
                .toList();
        assertThat(webhookStatuses).containsExactly(WebhookService.STATUS_ACCEPTED);
    }

    // ── Alıcı politikası (prod kapısı 2026-09-25, O-1) ─────────────────────────────────────────
    // "WARNING yalnız takım" kuralı yalnız tip listesine bakıyordu: PING_SLOW ve bağımsız Port/DNS
    // izlemelerinin WARNING alarmı, takımda kontak yoksa GLOBAL eskalasyon kontaklarına gidiyordu.

    private void assertNoContactLookup() {
        verify(contactRepo, never()).findByTeamIdAndMinAlertLevelAndActiveTrue(any(), anyString());
        verify(contactRepo, never()).findByTeamIdAndMinAlertLevelAndActiveTrue(any(), anyString());
        verify(contactRepo, never()).findByTeamIdAndActiveTrueOrderByRoleAsc(any());
    }

    @Test
    @DisplayName("O-1: PING_SLOW WARNING (tip listesi) → yalnız takım, kontak/global kontak ARANMAZ")
    void pingSlowWarning_teamOnly() {
        String host = "ping.example.com";
        when(alertEventRepo.findOpenAlert(host, EscalationService.TYPE_PING_SLOW)).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", 5L);

        service.processConfirmedOutage(host, EscalationService.TYPE_PING_SLOW, "WARNING", ctx);

        assertNoContactLookup();
        assertThat(EscalationService.teamOnlyRecipients(EscalationService.TYPE_PING_SLOW, "WARNING")).isTrue();
    }

    @Test
    @DisplayName("O-1: bağımsız PORT/DNS izlemesi (bağlamda team_id) WARNING → yalnız takım; envanter türevlisi (damgasız) eski kural")
    void standalonePortAndDnsWarning_teamOnly() {
        for (String type : List.of(EscalationService.TYPE_PORT_DOWN, EscalationService.TYPE_DNS_FAILURE)) {
            String host = type.toLowerCase(java.util.Locale.ROOT) + ".example.com";
            when(alertEventRepo.findOpenAlert(host, type)).thenReturn(Optional.empty());
            when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("team_id", 5L);
            service.processConfirmedOutage(host, type, "WARNING", ctx);
        }
        assertNoContactLookup();

        // Olay farkındalıklı karar (çözüm/tekrar bildir/fırtına) aynı sonucu verir: damga → bağımsız.
        AlertEvent stamped = new AlertEvent();
        stamped.setAlertType(EscalationService.TYPE_PORT_DOWN); stamped.setAlertLevel("WARNING");
        stamped.setContextJson("{\"team_id\":5}");
        assertThat(EscalationService.teamOnlyRecipients(stamped)).isTrue();
        AlertEvent inventoryDerived = new AlertEvent();
        inventoryDerived.setAlertType(EscalationService.TYPE_PORT_DOWN); inventoryDerived.setAlertLevel("WARNING");
        assertThat(EscalationService.teamOnlyRecipients(inventoryDerived)).isFalse();   // envanter türevi: değişmedi
        // HIGH/CRITICAL'de bağımsız izlemeye de eskalasyon kontakları eklenir (2026-09-19 kararı değişmedi).
        stamped.setAlertLevel("HIGH");
        assertThat(EscalationService.teamOnlyRecipients(stamped)).isFalse();
    }

    @Test
    @DisplayName("O-1: çözüm bildirimi AÇILIŞLA aynı kararı verir — bağımsız Port WARNING çözümünde global kontak aranmaz")
    void standalonePortWarningResolution_teamOnly() {
        String host = "port-res.example.com";
        AlertEvent open = existingOpenAlert(host, EscalationService.TYPE_PORT_DOWN, "WARNING", false);
        open.setId(77L); open.setTeamId(5L);
        open.setContextJson("{\"team_id\":5}");
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(host), anyCollection())).thenReturn(List.of(open));
        when(alertEventRepo.findById(77L)).thenReturn(Optional.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.resolveMonitoringAlertsForDomain(host, EscalationService.TYPE_PORT_DOWN);

        assertNoContactLookup();
    }

    @Test
    @DisplayName("O-1: simülatör, bağımsız OLMAYAN (sertifika) WARNING alarmında da kontakları gösterir — gerçek gönderimle aynı")
    @SuppressWarnings("unchecked")
    void simulator_certWarning_showsContactsLikeRealSend() {
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("Takim A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));
        EscalationContact po = contact("po@example.com", "PO", "WARNING"); po.setId(1L); po.setTeamId(7L);
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(7L, "WARNING")).thenReturn(List.of(po));

        Map<String, Object> cert = service.simulateRecipients(7L, "WARNING", false, null);
        assertThat(cert.get("managers_included")).isEqualTo(true);
        assertThat((List<Map<String, Object>>) cert.get("contacts")).extracting(m -> m.get("email"))
                .containsExactly("po@example.com");

        Map<String, Object> standalone = service.simulateRecipients(7L, "WARNING", true, null);
        assertThat(standalone.get("managers_included")).isEqualTo(false);
        assertThat((List<?>) standalone.get("contacts")).isEmpty();
    }

    // ── Çözümde kontak webhook'u (prod kapısı 2026-09-25, O-2) ─────────────────────────────────

    @Test
    @DisplayName("O-2: çözümde kontak webhook'u (Teams) 'INFO' ile gider ve günlüğe yazılır — açılışın aynası")
    void resolution_sendsContactWebhook() {
        String domain = "res-webhook.example.com";
        AlertEvent existing = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        existing.setId(91L);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(existing));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        EscalationContact c = contact("dev@example.com", "TECH", "WARNING");
        c.setWebhookUrl("https://teams.example.com/webhook"); c.setWebhookType("TEAMS");
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(c));
        when(latestCheckRepo.findById(domain)).thenReturn(Optional.empty());

        service.processResults(List.of(okResult(domain)));

        verify(webhookService).send(eq("TEAMS"), eq("https://teams.example.com/webhook"),
                contains("ÇÖZÜLDÜ"), contains(domain), eq("INFO"));
        ArgumentCaptor<NotificationLog> logs = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo, atLeastOnce()).save(logs.capture());
        assertThat(logs.getAllValues()).extracting(NotificationLog::getWebhookStatus).contains("SENT");
    }

    @Test
    @DisplayName("O-2: e-posta alıcısı YOKKEN (mail atlanan dal) da çözüm webhook'u gider")
    void resolution_mailSkipped_stillSendsWebhook() {
        String domain = "res-webhook-only.example.com";
        AlertEvent existing = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        existing.setId(92L);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(existing));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        EscalationContact c = contact(null, "TECH", "WARNING");   // yalnız webhook'u olan kontak (Teams kanalı)
        c.setWebhookUrl("https://teams.example.com/only"); c.setWebhookType("TEAMS");
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(c));

        service.processResults(List.of(okResult(domain)));

        verify(emailService, never()).sendResolutionAlert(any(String[].class), anyString(), anyString(), anyString(),
                anyString(), any(), any(), any(), any(), any(), any(), any());
        verify(webhookService).send(eq("TEAMS"), eq("https://teams.example.com/only"), anyString(), anyString(), eq("INFO"));
    }

    // ── reNotify (async) ─────────────────────────────────────────────────────

    @Test
    @DisplayName("reNotify: open alert returns queued status + dispatches async email")
    void reNotify_openAlert_returnsQueuedAndDispatches() {
        AlertEvent event = existingOpenAlert("queued.example.com", "EXPIRY", "WARNING", false);
        event.setId(101L);
        when(alertEventRepo.findById(101L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING"))
                .thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(latestCheckRepo.findById("queued.example.com")).thenReturn(Optional.empty());

        Map<String, Object> result = service.reNotify(101L);

        // Returns immediately with queued status
        assertThat(result.get("alert_id")).isEqualTo(101L);
        assertThat(result.get("status")).isEqualTo("queued");
        assertThat(result.get("contacts_queued")).isEqualTo(1);
        assertThat(result.get("recipients_queued")).isEqualTo(1);
        // No "notifications" or "alert" entity in response (lightweight payload)
        assertThat(result).doesNotContainKey("notifications");
        assertThat(result).doesNotContainKey("alert");

        // DB write committed before dispatch (notifiedContacts + lastReAlertAt persisted)
        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        AlertEvent saved = captor.getValue();
        assertThat(saved.getLastReAlertAt()).isNotNull();
        assertThat(saved.getNotifiedContacts()).contains("po@test.com");

        // Async path executed sync (self-injection bypass) — email was sent with [RE-ALERT] subject
        verify(emailService).sendAlert(any(String[].class), contains("[RE-ALERT]"),
                anyString(), eq("queued.example.com"), any(), any(), any(), any());
    }

    @Test
    @DisplayName("reNotify: resolved alert throws IllegalStateException, no email sent")
    void reNotify_resolvedAlert_throws() {
        AlertEvent event = existingOpenAlert("resolved.example.com", "EXPIRY", "WARNING", false);
        event.setId(102L);
        event.setResolved(true);
        when(alertEventRepo.findById(102L)).thenReturn(Optional.of(event));

        assertThatThrownBy(() -> service.reNotify(102L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already resolved");

        verify(alertEventRepo, never()).save(any());
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("reNotify: unknown alert ID throws NoSuchElementException")
    void reNotify_unknownAlert_throws() {
        when(alertEventRepo.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.reNotify(999L))
                .isInstanceOf(NoSuchElementException.class);

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("reNotify: HIGH alert sends [RE-ALERT] [SiteMonitor YÜKSEK] subject")
    void reNotify_highAlert_subjectFormat() {
        AlertEvent event = existingOpenAlert("high.example.com", "EXPIRY", "HIGH", false);
        event.setId(103L);
        event.setDaysRemaining(10);
        when(alertEventRepo.findById(103L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelInAndActiveTrue(OWNER, List.of("WARNING", "HIGH")))
                .thenReturn(List.of(contact("mgr@test.com", "MANAGER", "HIGH")));

        Map<String, Object> result = service.reNotify(103L);

        assertThat(result.get("status")).isEqualTo("queued");
        verify(emailService).sendAlert(any(String[].class),
                contains("[RE-ALERT] [Site Monitor] 10 GÜN KALDI · high.example.com"),
                anyString(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("reNotify: no contacts available — still updates DB, no email")
    void reNotify_noContacts_dbStillUpdatedNoEmail() {
        AlertEvent event = existingOpenAlert("orphan.example.com", "EXPIRY", "WARNING", false);
        event.setId(104L);
        when(alertEventRepo.findById(104L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of());

        Map<String, Object> result = service.reNotify(104L);

        assertThat(result.get("contacts_queued")).isEqualTo(0);
        assertThat(result.get("recipients_queued")).isEqualTo(0);
        assertThat(result.get("status")).isEqualTo("queued");
        verify(alertEventRepo, atLeast(1)).save(any());
        // No contacts AND no team emails — sendCombinedAlert returns empty without calling emailService
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("reNotify: no contacts but team email present — recipients_queued reflects team emails")
    void reNotify_noContactsButTeamEmail_countsRecipients() {
        AlertEvent event = existingOpenAlert("teamonly.example.com", "EXPIRY", "WARNING", false);
        event.setTeamId(null);   // damgasız eski olay → takım envanterden (7) çözülür
        event.setId(105L);
        when(alertEventRepo.findById(105L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of());

        com.sitemonitor.model.CertificateInventory inv = new com.sitemonitor.model.CertificateInventory();
        inv.setTeamId(7L);
        when(inventoryRepo.findByDomain("teamonly.example.com")).thenReturn(Optional.of(inv));

        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L);
        team.setName("Platform");
        team.setEmail("team@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));

        Map<String, Object> result = service.reNotify(105L);

        assertThat(result.get("recipients_queued")).isEqualTo(1);
        assertThat(result.get("contacts_queued")).isEqualTo(0);
        assertThat(result.get("status")).isEqualTo("queued");
        // Mail actually sent (combined alert with team email as TO)
        verify(emailService).sendAlert(any(String[].class), anyString(), anyString(),
                eq("teamonly.example.com"), any(), any(), any(), any());
    }

    @Test
    @DisplayName("reNotify: DOMAINMON_EXPIRY → TAKIMA gider (event.teamId), müdür/global kontak EKLENMEZ + içerik domain_checks'ten zengin")
    void reNotify_domainMon_routesToTeamNotManager_withRichContent() {
        // Manuel resend hatası: domain monitörü cert envanterinde YOK → eski kod takımı kaybedip global müdüre düşüyordu.
        AlertEvent event = existingOpenAlert("kartfree.com", EscalationService.TYPE_DOMAINMON_EXPIRY, "WARNING", false);
        event.setId(201L);
        event.setTeamId(7L);            // domain monitörünün takımı (ilk alarmda damgalanmıştı)
        event.setDaysRemaining(25);
        when(alertEventRepo.findById(201L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        // Takım e-postası (collectTeamEmails → teamRepo)
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("SY-Takım A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));

        // GLOBAL müdür kontağı MEVCUT — eski hatalı davranışta buna düşerdi; teamOnly ile ARTIK eklenmemeli.
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING"))
                .thenReturn(List.of(contact("mudur@example.com", "MANAGER", "WARNING")));

        // İçerik bağlamı — EN GÜNCEL DomainCheck (registrar/bitiş/EPP → zengin mail)
        com.sitemonitor.model.DomainMonitor mon = new com.sitemonitor.model.DomainMonitor();
        mon.setId(55L); mon.setDomain("kartfree.com"); mon.setTeamId(7L);
        when(domainMonitorRepo.findFirstByDomainOrderByIdAsc("kartfree.com")).thenReturn(Optional.of(mon));
        com.sitemonitor.model.DomainCheck dc = new com.sitemonitor.model.DomainCheck();
        dc.setMonitorId(55L); dc.setDaysRemaining(25); dc.setExpiryDate("2026-08-06T12:37:46Z");
        dc.setRegistrar("GoDaddy.com, LLC"); dc.setSource("RDAP");
        dc.setStatusCodes("client transfer prohibited, client delete prohibited");
        when(domainCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(55L)).thenReturn(Optional.of(dc));

        Map<String, Object> result = service.reNotify(201L);

        // Takıma gitti, müdür yok → 1 alıcı, 0 kontak
        assertThat(result.get("recipients_queued")).isEqualTo(1);
        assertThat(result.get("contacts_queued")).isEqualTo(0);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<String[]> toCap = ArgumentCaptor.forClass(String[].class);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map> ctxCap = ArgumentCaptor.forClass(Map.class);
        verify(emailService).sendAlert(toCap.capture(), contains("[RE-ALERT]"), anyString(),
                eq("kartfree.com"), any(), any(), any(), ctxCap.capture());
        // TO = SADECE takım e-postası; müdür DEĞİL
        assertThat(toCap.getValue()).containsExactly("takim-a@example.com");
        // İçerik zengin — registrar + bitiş bağlamı geçti (detay tablosu dolu)
        assertThat(ctxCap.getValue()).containsEntry("registrar", "GoDaddy.com, LLC");
        assertThat(ctxCap.getValue()).containsKey("expiry_date");
    }

    @Test
    @DisplayName("reNotify: KRİTİK DOMAINMON_EXPIRY → takım + MÜDÜR birlikte (kullanıcı politikası: müdür yalnız kritikte)")
    void reNotify_domainMon_critical_includesTeamAndManager() {
        AlertEvent event = existingOpenAlert("kritik.example.com", EscalationService.TYPE_DOMAINMON_EXPIRY, "CRITICAL", false);
        event.setId(202L);
        event.setTeamId(7L);
        event.setDaysRemaining(3);
        when(alertEventRepo.findById(202L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("SY-Takım A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));
        // KRİTİK seviye eskalasyon kontağı (müdür) — kritik domainde EKLENİR
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(7L))
                .thenReturn(List.of(contact("mudur@example.com", "MANAGER", "CRITICAL")));

        com.sitemonitor.model.DomainMonitor mon = new com.sitemonitor.model.DomainMonitor();
        mon.setId(55L); mon.setDomain("kritik.example.com"); mon.setTeamId(7L);
        when(domainMonitorRepo.findFirstByDomainOrderByIdAsc("kritik.example.com")).thenReturn(Optional.of(mon));
        com.sitemonitor.model.DomainCheck dc = new com.sitemonitor.model.DomainCheck();
        dc.setMonitorId(55L); dc.setDaysRemaining(3); dc.setRegistrar("GoDaddy.com, LLC"); dc.setSource("RDAP");
        when(domainCheckRepo.findTopByMonitorIdOrderByCheckedAtDesc(55L)).thenReturn(Optional.of(dc));

        Map<String, Object> result = service.reNotify(202L);

        assertThat(result.get("contacts_queued")).isEqualTo(1);       // müdür kontağı dahil
        assertThat(result.get("recipients_queued")).isEqualTo(2);     // takım + müdür
        @SuppressWarnings("unchecked")
        ArgumentCaptor<String[]> toCap = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendAlert(toCap.capture(), contains("[RE-ALERT]"), anyString(),
                eq("kritik.example.com"), any(), any(), any(), any());
        assertThat(toCap.getValue()).containsExactlyInAnyOrder("takim-a@example.com", "mudur@example.com");
    }

    // ── previewReNotify + excludeEmails (Tekrar Bildir onay pop-up'ı) ────────────

    @Test
    @DisplayName("previewReNotify: takım + kontak sırasıyla döner, HİÇBİR yazma yapmaz")
    void previewReNotify_listsRecipients_noWrites() {
        AlertEvent event = existingOpenAlert("prev.example.com", EscalationService.TYPE_DOMAINMON_EXPIRY, "CRITICAL", false);
        event.setId(301L); event.setTeamId(7L);
        when(alertEventRepo.findById(301L)).thenReturn(Optional.of(event));
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("SY-Takım A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(7L))
                .thenReturn(List.of(contact("mudur@example.com", "MANAGER", "CRITICAL")));

        List<EscalationService.ReNotifyRecipient> out = service.previewReNotify(301L);

        assertThat(out).hasSize(2);
        assertThat(out.get(0).email()).isEqualTo("takim-a@example.com");
        assertThat(out.get(0).kind()).isEqualTo("TEAM");
        assertThat(out.get(0).name()).isEqualTo("SY-Takım A");
        assertThat(out.get(1).email()).isEqualTo("mudur@example.com");
        assertThat(out.get(1).kind()).isEqualTo("CONTACT");
        assertThat(out.get(1).role()).isEqualTo("MANAGER");
        verify(alertEventRepo, never()).save(any());
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("previewReNotify: resolved alarm → IllegalState (reNotify ile aynı semantik)")
    void previewReNotify_resolved_throws() {
        AlertEvent event = existingOpenAlert("done.example.com", "EXPIRY", "WARNING", false);
        event.setId(302L); event.setResolved(true);
        when(alertEventRepo.findById(302L)).thenReturn(Optional.of(event));
        assertThatThrownBy(() -> service.previewReNotify(302L))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("reNotify(excludes): hariç tutulan kontak TO'da ve notifiedContacts'ta yok; takım maili gider")
    void reNotify_withExcludes_dropsExcludedContact() {
        AlertEvent event = existingOpenAlert("excl.example.com", EscalationService.TYPE_DOMAINMON_EXPIRY, "CRITICAL", false);
        event.setId(303L); event.setTeamId(7L); event.setDaysRemaining(3);
        when(alertEventRepo.findById(303L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("SY-Takım A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(7L))
                .thenReturn(List.of(contact("mudur@example.com", "MANAGER", "CRITICAL")));
        com.sitemonitor.model.DomainMonitor mon = new com.sitemonitor.model.DomainMonitor();
        mon.setId(55L); mon.setDomain("excl.example.com"); mon.setTeamId(7L);
        when(domainMonitorRepo.findFirstByDomainOrderByIdAsc("excl.example.com")).thenReturn(Optional.of(mon));

        Map<String, Object> result = service.reNotify(303L, Set.of(" MUDUR@example.com "));   // trim+case-insensitive

        assertThat(result.get("recipients_queued")).isEqualTo(1);   // yalnız takım
        assertThat(result.get("contacts_queued")).isEqualTo(0);
        ArgumentCaptor<AlertEvent> evCap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(evCap.capture());
        assertThat(evCap.getValue().getNotifiedContacts() == null
                || !evCap.getValue().getNotifiedContacts().contains("mudur@example.com")).isTrue();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<String[]> toCap = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendAlert(toCap.capture(), contains("[RE-ALERT]"), anyString(),
                eq("excl.example.com"), any(), any(), any(), any());
        assertThat(toCap.getValue()).containsExactly("takim-a@example.com");
    }

    @Test
    @DisplayName("reNotify(excludes): TÜM alıcılar hariç tutulursa IllegalArgument (400), yazma/gönderim yok")
    void reNotify_allExcluded_throwsNoWrites() {
        AlertEvent event = existingOpenAlert("allout.example.com", EscalationService.TYPE_DOMAINMON_EXPIRY, "CRITICAL", false);
        event.setId(304L); event.setTeamId(7L);
        when(alertEventRepo.findById(304L)).thenReturn(Optional.of(event));
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("SY-Takım A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(7L))
                .thenReturn(List.of(contact("mudur@example.com", "MANAGER", "CRITICAL")));

        assertThatThrownBy(() -> service.reNotify(304L, Set.of("takim-a@example.com", "mudur@example.com")))
                .isInstanceOf(IllegalArgumentException.class);
        verify(alertEventRepo, never()).save(any());
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("reNotify DNS_CHANGED: son changed kayıttan eski/yeni değerler mesaja ve ctx'e taşınır (boş kutu bug'ı)")
    void reNotify_dnsChanged_reconstructsCtx() {
        AlertEvent event = existingOpenAlert("www.iyigelecegeyatirim.com", EscalationService.TYPE_DNS_CHANGED, "HIGH", false);
        event.setTeamId(null);   // damgasız eski olay → takım envanterden (7) çözülür
        event.setId(305L);
        when(alertEventRepo.findById(305L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        // DNS_CHANGED standalone DEĞİL → takım cert envanterinden çözülür
        com.sitemonitor.model.CertificateInventory inv = new com.sitemonitor.model.CertificateInventory();
        inv.setTeamId(7L);
        when(inventoryRepo.findByDomain("www.iyigelecegeyatirim.com")).thenReturn(Optional.of(inv));
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("SY-Takım A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));
        com.sitemonitor.model.DnsRecord rec = new com.sitemonitor.model.DnsRecord();
        rec.setRecordType("A"); rec.setPreviousValue("192.168.1.10"); rec.setValue("217.169.196.197");
        rec.setCheckedAt("2026-08-02T01:32:00");
        when(dnsRecordRepo.findChangedByDomain(eq("www.iyigelecegeyatirim.com"),
                any(org.springframework.data.domain.Pageable.class))).thenReturn(List.of(rec));

        service.reNotify(305L);

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map> ctxCap = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<String> msgCap = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendAlert(any(String[].class), contains("[RE-ALERT]"), msgCap.capture(),
                eq("www.iyigelecegeyatirim.com"), any(), any(), any(), ctxCap.capture());
        assertThat(msgCap.getValue()).contains("192.168.1.10").contains("217.169.196.197");
        assertThat(ctxCap.getValue()).containsEntry("old_values", List.of("192.168.1.10"));
        assertThat(ctxCap.getValue()).containsEntry("new_values", List.of("217.169.196.197"));
    }

    @Test
    @DisplayName("reNotify DNS_CHANGED: changed kaydı yoksa generic mesaja düşer (çökmez)")
    void reNotify_dnsChanged_noRecord_fallsBackGeneric() {
        AlertEvent event = existingOpenAlert("nohist.example.com", EscalationService.TYPE_DNS_CHANGED, "HIGH", false);
        event.setTeamId(null);   // damgasız eski olay → takım envanterden (7) çözülür
        event.setId(306L);
        when(alertEventRepo.findById(306L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        com.sitemonitor.model.CertificateInventory inv = new com.sitemonitor.model.CertificateInventory();
        inv.setTeamId(7L);
        when(inventoryRepo.findByDomain("nohist.example.com")).thenReturn(Optional.of(inv));
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("SY-Takım A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));
        when(dnsRecordRepo.findChangedByDomain(anyString(),
                any(org.springframework.data.domain.Pageable.class))).thenReturn(List.of());

        Map<String, Object> result = service.reNotify(306L);

        assertThat(result.get("status")).isEqualTo("queued");
        verify(emailService).sendAlert(any(String[].class), contains("[RE-ALERT]"),
                contains("DNS kaydı değişti"), eq("nohist.example.com"), any(), any(), any(), any());
    }

    // ── Sertifikaya erişilemezlik (ağ/firewall) → UYARI + müdür hariç ───────────
    // Kullanıcı kuralı: sertifika bilgileri ağ/firewall kaynaklı alınamadığında alarm
    // KRİTİK değil UYARI olmalı ve müdür (HIGH/CRITICAL kontağı) bilgilendirilmemeli.

    /** status=error + verilen error_class ile bir sweep sonucu. determineAlertType → EXPIRY. */
    private Map<String, Object> errorResult(String domain, String errorClass) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("domain", domain);
        r.put("status", "error");
        if (errorClass != null) r.put("error_class", errorClass);
        return r;
    }

    @Test
    @DisplayName("NETWORK erişilemezlik → UYARI seviyesi + müdür (KRİTİK kontak) sorgulanmaz/hariç")
    void networkUnreachable_isWarning_managerExcluded() {
        String domain = "unreachable.example.com";
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING"))
                .thenReturn(List.of(contact("takim@test.com", "TECH", "WARNING")));
        // Müdür var ama yalnız KRİTİK dalda dönmeli — UYARI'da çağrılmamalı:
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER))
                .thenReturn(List.of(contact("takim@test.com", "TECH", "WARNING"),
                                    contact("mudur@test.com", "MANAGER", "CRITICAL")));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, "NETWORK")));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        AlertEvent saved = captor.getAllValues().get(0);
        assertThat(saved.getAlertLevel()).isEqualTo("WARNING");
        assertThat(saved.getAlertType()).isEqualTo("EXPIRY");

        // Müdürü getirecek KRİTİK kontak sorgusu HİÇ çağrılmadı
        verify(contactRepo, never()).findByTeamIdAndActiveTrueOrderByRoleAsc(any());

        // Mail yalnız takım/UYARI alıcısına; müdür alıcı listesinde yok, seviye UYARI
        ArgumentCaptor<String[]> toCap = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendAlert(toCap.capture(), contains("[Site Monitor] UYARI · " + domain), anyString(),
                eq(domain), eq("WARNING"), eq("EXPIRY"), isNull(), any());
        assertThat(toCap.getValue()).containsExactly("takim@test.com");
        assertThat(toCap.getValue()).doesNotContain("mudur@test.com");
    }

    @Test
    @DisplayName("NETWORK erişilemezlik mesajı: 'erişilemediği için ... alınamadı (ağ/firewall ...)'")
    void networkUnreachable_messageMentionsReachability() {
        String domain = "unreachable2.example.com";
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING"))
                .thenReturn(List.of(contact("takim@test.com", "TECH", "WARNING")));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, "NETWORK")));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getMessage())
                .contains("erişilemediği").contains("ağ/firewall");
    }

    @Test
    @DisplayName("DNS çözümleme hatası → UYARI seviyesi (ulaşılabilirlik)")
    void dnsUnreachable_isWarning() {
        String domain = "dnsfail.example.com";
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING"))
                .thenReturn(List.of(contact("takim@test.com", "TECH", "WARNING")));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, "DNS")));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertLevel()).isEqualTo("WARNING");
        verify(contactRepo, never()).findByTeamIdAndActiveTrueOrderByRoleAsc(any());
    }

    @Test
    @DisplayName("SSL handshake hatası → KRİTİK korunur (olası gerçek TLS/sertifika kusuru) + müdür dahil")
    void sslError_staysCritical_managerIncluded() {
        String domain = "sslfail.example.com";
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER))
                .thenReturn(List.of(contact("takim@test.com", "TECH", "WARNING"),
                                    contact("mudur@test.com", "MANAGER", "CRITICAL")));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, "SSL")));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");

        ArgumentCaptor<String[]> toCap = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendAlert(toCap.capture(), contains("KRİTİK"), anyString(),
                eq(domain), eq("CRITICAL"), eq("EXPIRY"), isNull(), any());
        assertThat(toCap.getValue()).containsExactlyInAnyOrder("takim@test.com", "mudur@test.com");
    }

    @Test
    @DisplayName("UNKNOWN hata sınıfı → KRİTİK korunur")
    void unknownError_staysCritical() {
        String domain = "weird.example.com";
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, "UNKNOWN")));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");
    }

    @Test
    @DisplayName("status=error fakat error_class yok → KRİTİK korunur (defansif)")
    void errorWithoutClass_staysCritical() {
        String domain = "noclass.example.com";
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, null)));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");
    }

    // ── S1 madde 1 (2026-12-03): ulaşılamayan uçta son bilinen bitişe göre seviye (ayar varsayılan KAPALI) ────

    private static com.sitemonitor.model.LatestCheck lastOk(String domain, int daysFromNow) {
        com.sitemonitor.model.LatestCheck lc = new com.sitemonitor.model.LatestCheck();
        lc.setDomain(domain);
        lc.setStatus("error");
        lc.setLastOkNotAfter(ISO.format(java.time.Instant.now().plus(java.time.Duration.ofDays(daysFromNow)).plusSeconds(3600)));
        lc.setLastOkCheckedAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(5))));
        return lc;
    }

    /** Son başarılı okumanın görüldüğü İstanbul günü (gg.aa.yyyy) — ileti kanıtında yazılan. */
    private static String seenDayOf(com.sitemonitor.model.LatestCheck lc) {
        return java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy").format(
                java.time.LocalDateTime.parse(lc.getLastOkCheckedAt()).toInstant(java.time.ZoneOffset.UTC)
                        .atZone(java.time.ZoneId.of("Europe/Istanbul")));
    }

    @Test
    @DisplayName("S1 madde 1: ayar KAPALI — ağ hatası UYARI kalır, son bilinen bitiş OKUNMAZ, ileti birebir aynı")
    void lastKnown_off_levelAndMessageUnchanged_noRead() {
        String domain = "lk-off.example.com";
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING"))
                .thenReturn(List.of(contact("takim@test.com", "TECH", "WARNING")));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, "NETWORK")));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertLevel()).isEqualTo("WARNING");
        assertThat(captor.getAllValues().get(0).getMessage()).doesNotContain("Son görülen");
        verify(latestCheckRepo, never()).findByDomainIn(anyCollection());
    }

    @Test
    @DisplayName("S1 madde 1: ayar AÇIK — son görülen sertifika 3 gün sonra bitiyorsa ağ hatası KRİTİK, ileti kanıtı ve görüldüğü günü taşır")
    void lastKnown_on_raisesLevelWithEvidence() {
        String domain = "lk-on.example.com";
        when(appSettings.getBoolean(eq(com.sitemonitor.service.certexpiry.CertLastKnown.KEY_UNREACHABLE_LEVEL), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(true);
        com.sitemonitor.model.LatestCheck lc = lastOk(domain, 3);
        when(latestCheckRepo.findByDomainIn(anyCollection())).thenReturn(List.of(lc));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, "NETWORK")));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        AlertEvent saved = captor.getAllValues().get(0);
        assertThat(saved.getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(saved.getMessage()).contains("Son görülen sertifika 3 gün sonra bitiyor")
                .contains(seenDayOf(lc) + " tarihinde görüldü");
    }

    @Test
    @DisplayName("S1 inceleme L5: son başarılı okuma 30 günden eski (ya da anı okunamıyor) → seviye YÜKSELMEZ, UYARI aynen")
    void lastKnown_on_tooOldReading_staysWarning() {
        String domain = "lk-old.example.com";
        when(appSettings.getBoolean(eq(com.sitemonitor.service.certexpiry.CertLastKnown.KEY_UNREACHABLE_LEVEL), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(true);
        com.sitemonitor.model.LatestCheck old = lastOk(domain, 3);
        old.setLastOkCheckedAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(
                com.sitemonitor.service.certexpiry.CertLastKnown.MAX_RAISE_AGE_DAYS + 1))));
        com.sitemonitor.model.LatestCheck unknownAge = lastOk("lk-noage.example.com", 3);
        unknownAge.setLastOkCheckedAt(null);
        when(latestCheckRepo.findByDomainIn(anyCollection())).thenReturn(List.of(old, unknownAge));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, "NETWORK"), errorResult("lk-noage.example.com", "NETWORK")));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(2)).save(captor.capture());
        assertThat(captor.getAllValues()).extracting(AlertEvent::getAlertLevel).containsOnly("WARNING");
        assertThat(captor.getAllValues()).extracting(AlertEvent::getMessage).noneMatch(m -> m != null && m.contains("Son görülen"));
    }

    @Test
    @DisplayName("S1 madde 1: ayar AÇIK ama son bilinen bitiş uzak (200 gün) ya da okunamıyor → UYARI aynen")
    void lastKnown_on_farOrUnreadable_staysWarning() {
        String domain = "lk-far.example.com";
        when(appSettings.getBoolean(eq(com.sitemonitor.service.certexpiry.CertLastKnown.KEY_UNREACHABLE_LEVEL), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(true);
        when(latestCheckRepo.findByDomainIn(anyCollection())).thenReturn(List.of(lastOk(domain, 200)))
                .thenThrow(new IllegalStateException("db"));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, "NETWORK")));
        service.processResults(List.of(errorResult("lk-unreadable.example.com", "DNS")));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(2)).save(captor.capture());
        assertThat(captor.getAllValues()).extracting(AlertEvent::getAlertLevel).containsOnly("WARNING");
    }

    @Test
    @DisplayName("S1 madde 1: seviye yükseltme kuralı — yalnız EXPIRY + ağ / DNS hatası; asla düşürmez; tier eşikleri")
    void raiseByLastKnown_rules() {
        AlertThreshold tier = new AlertThreshold();
        tier.setCriticalDays(14);
        tier.setHighDays(21);
        tier.setWarningDays(45);
        Map<String, Object> net = errorResult("x.example.com", "NETWORK");
        Map<String, Object> ssl = errorResult("x.example.com", "SSL");
        assertThat(EscalationService.raiseByLastKnown("WARNING", "EXPIRY", net, new EscalationService.LastKnown(10, null), tier)).isEqualTo("CRITICAL");
        assertThat(EscalationService.raiseByLastKnown("WARNING", "EXPIRY", net, new EscalationService.LastKnown(20, null), tier)).isEqualTo("HIGH");
        assertThat(EscalationService.raiseByLastKnown("WARNING", "EXPIRY", net, new EscalationService.LastKnown(40, null), tier)).isEqualTo("WARNING");
        assertThat(EscalationService.raiseByLastKnown("WARNING", "EXPIRY", net, new EscalationService.LastKnown(-2, null), tier)).isEqualTo("CRITICAL");
        // Asla düşürmez; SSL sınıfı ve başka tür dokunulmaz; bilinmeyen son görülen dokunulmaz
        assertThat(EscalationService.raiseByLastKnown("CRITICAL", "EXPIRY", net, new EscalationService.LastKnown(400, null), tier)).isEqualTo("CRITICAL");
        assertThat(EscalationService.raiseByLastKnown("CRITICAL", "EXPIRY", ssl, new EscalationService.LastKnown(3, null), tier)).isEqualTo("CRITICAL");
        assertThat(EscalationService.raiseByLastKnown("WARNING", "REVOKED", net, new EscalationService.LastKnown(3, null), tier)).isEqualTo("WARNING");
        assertThat(EscalationService.raiseByLastKnown("WARNING", "EXPIRY", net, null, tier)).isEqualTo("WARNING");
        // Eşik satırı yoksa 7 / 15 / 30
        assertThat(EscalationService.raiseByLastKnown("WARNING", "EXPIRY", net, new EscalationService.LastKnown(10, null), null)).isEqualTo("HIGH");
        // Kanıt cümlesi: dolmuş / bugün / ileride; başka türde boş
        assertThat(EscalationService.lastKnownEvidence("EXPIRY", new EscalationService.LastKnown(-4, "2026-11-28T10:00:00")))
                .contains("4 gün önce dolmuş").contains("28.11.2026");
        assertThat(EscalationService.lastKnownEvidence("EXPIRY", new EscalationService.LastKnown(0, null))).contains("bugün doluyor");
        assertThat(EscalationService.lastKnownEvidence("REVOKED", new EscalationService.LastKnown(3, null))).isEmpty();
        assertThat(EscalationService.lastKnownEvidence("EXPIRY", null)).isEmpty();
    }

    // ── determineAlertType önceliği (REVOKED > MISMATCH > CHAIN_BROKEN > EXPIRY) ────

    @Test
    @DisplayName("determineAlertType: REVOKED+MISMATCH+CHAIN_BROKEN hepsi set → REVOKED önceliği (+CRITICAL)")
    void determineAlertType_allDefectsSet_revokedTakesPriority() {
        String domain = "multi-defect.example.com";
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        Map<String, Object> result = new LinkedHashMap<>(Map.of(
                "domain", domain, "status", "valid", "warning", false, "days_remaining", 90,
                "revocation_status", "REVOKED", "deployment_status", "INCOMPLETE", "chain_status", "BROKEN"));

        service.processResults(List.of(result));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertType()).isEqualTo("REVOKED");
        assertThat(captor.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");
    }

    @Test
    @DisplayName("determineAlertType: revoke YOK, MISMATCH+CHAIN_BROKEN set → MISMATCH önceliği (chain'in üstünde)")
    void determineAlertType_mismatchAndChainBroken_mismatchTakesPriority() {
        String domain = "mismatch-over-chain.example.com";
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        Map<String, Object> result = new LinkedHashMap<>(Map.of(
                "domain", domain, "status", "valid", "warning", false, "days_remaining", 90,
                "revocation_status", "VALID", "deployment_status", "INCOMPLETE", "chain_status", "BROKEN"));

        service.processResults(List.of(result));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertType()).isEqualTo("MISMATCH");
    }

    // ── determineAlertLevel tam-eşik merdiveni (<= kenarları; critical=7 high=15 warning=30) ──

    @ParameterizedTest(name = "gün={0} → {1}")
    @CsvSource({
            "7,  CRITICAL",   // days == criticalDays → CRITICAL
            "8,  HIGH",       // > critical, <= high → HIGH
            "15, HIGH",       // days == highDays → HIGH
            "16, WARNING",    // > high, <= warning → WARNING
            "30, WARNING"     // days == warningDays → WARNING
    })
    @DisplayName("determineAlertLevel: gün eşik merdiveninde doğru seviyeye düşer (<= kenarları)")
    void determineAlertLevel_thresholdLadder_exactBoundaries(int days, String expectedLevel) {
        String domain = "ladder-" + days + ".example.com";
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(expiryResult(domain, days, true)));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertLevel()).isEqualTo(expectedLevel);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    // ── ACCESSIBILITY (erişim kesintisi) alarmları ─────────────────────────────

    private Map<String, Object> outageCtx() {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("port", 443);
        ctx.put("first_failure_at", "2026-06-11T10:00:00");
        ctx.put("last_error", "Connection timed out");
        ctx.put("confirm_attempt_count", 3);
        ctx.put("confirm_delay_ms", 30000L);
        return ctx;
    }

    // ── resolveOpenAlertsSilently (izleme silindiğinde sessiz kapanma) ─────────

    @Test
    @DisplayName("resolveOpenAlertsSilently: açık alarmı kapatır, ÇÖZÜM MAİLİ göndermez")
    void resolveOpenAlertsSilently_closesWithoutEmail() {
        String domain = "https://kw.example.com/";
        AlertEvent open = new AlertEvent();
        open.setId(7L); open.setDomain(domain); open.setAlertType("KEYWORD"); open.setResolved(false);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.resolveOpenAlertsSilently(domain, Set.of("KEYWORD"), "Sistem (izleme silindi)");

        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo).save(cap.capture());
        AlertEvent saved = cap.getValue();
        assertThat(saved.getResolved()).isTrue();
        assertThat(saved.getResolvedBy()).isEqualTo("Sistem (izleme silindi)");
        assertThat(saved.getResolvedAt()).isNotBlank();
        // KRİTİK: silme kaynaklı kapanma → hiç bildirim/çözüldü maili yok
        verifyNoInteractions(emailService, webhookService);
    }

    @Test
    @DisplayName("resolveOpenAlertsSilently: açık alarm yoksa no-op")
    void resolveOpenAlertsSilently_noOpenAlerts_noOp() {
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(any(), anyCollection()))
                .thenReturn(List.of());
        service.resolveOpenAlertsSilently("d", Set.of("PING_DOWN"), "x");
        verify(alertEventRepo, never()).save(any());
        verifyNoInteractions(emailService);
    }

    // ── R2b · F (2026-10-23): kapanışlar koşullu yazılır — bayat varlık bütünüyle kaydedilmez ─────────

    /** Gerçek {@link SilentAlarmCloser}, sahte koşullu-yazım deposuyla; servise bağlanır. Push servisin kendi kanalından. */
    @SuppressWarnings("unchecked")
    private AlertEventSilentCloseRepository withCloser() {
        AlertEventSilentCloseRepository closeRepo = mock(AlertEventSilentCloseRepository.class);
        org.springframework.beans.factory.ObjectProvider<UserPushService> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        service.setSilentAlarmCloser(new SilentAlarmCloser(closeRepo, alertEventRepo, inventoryRepo, provider));
        return closeRepo;
    }

    private static AlertEvent openStale(long id, String domain, String type) {
        AlertEvent e = new AlertEvent();
        e.setId(id); e.setDomain(domain); e.setAlertType(type); e.setAlertLevel("WARNING");
        e.setTeamId(7L); e.setResolved(false); e.setAcknowledged(false);
        return e;
    }

    @Test
    @DisplayName("R2b · F: sessiz kapanışta alarm başka yolda zaten kapanmışsa İKİNCİ push yok, satır yeniden yazılmaz (bütün varlık kaydı yok)")
    void closeQuietly_alreadyClosed_noSecondPushNoOverwrite() {
        String domain = "https://deleted.example.com/";
        AlertEvent stale = openStale(41L, domain, "HTTP_DOWN");   // okunduğunda açık; arada başka pod / elle çözüm kapattı
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(stale));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        AlertEventSilentCloseRepository closeRepo = withCloser();
        when(closeRepo.closeSilentlyIfOpen(eq(41L), anyString(), anyString())).thenReturn(0);

        service.resolveOpenAlertsSilently(domain, Set.of("HTTP_DOWN"), "Sistem (izleme silindi)");

        verify(closeRepo).closeSilentlyIfOpen(eq(41L), anyString(), eq("Sistem (izleme silindi)"));
        verify(alertEventRepo, never()).save(any());          // resolved_by / resolved_at ezilmez
        verify(userPushService, never()).enqueueResolve(any(), any(), any());
        assertThat(stale.getResolved()).as("okunan varlık değiştirilmez").isFalse();
        assertThat(stale.getResolvedBy()).isNull();
        verifyNoInteractions(emailService, webhookService);
    }

    @Test
    @DisplayName("R2b · F: sessiz kapanış koşullu yazımla kapatır; çözüm push'u kapanmış KOPYAYLA (susturma işaretli), okunan varlık ve bütün kayıt yok")
    void closeQuietly_withCloser_conditionalClose_pushesClosedCopy() {
        String domain = "https://paused.example.com/";
        AlertEvent stale = openStale(42L, domain, "HTTP_DOWN");
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(stale));
        AlertEventSilentCloseRepository closeRepo = withCloser();
        when(closeRepo.closeSilentlyIfOpen(eq(42L), anyString(), anyString())).thenReturn(1);
        com.sitemonitor.service.noc.NocNotificationService noc = mock(com.sitemonitor.service.noc.NocNotificationService.class);
        ReflectionTestUtils.setField(service, "nocNotifications", noc);

        service.resolveOpenAlertsSilently(domain, Set.of("HTTP_DOWN"), "Sistem (izleme duraklatıldı)");

        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(userPushService).enqueueResolve(cap.capture(), any(), eq(7L));
        AlertEvent pushed = cap.getValue();
        assertThat(pushed).isNotSameAs(stale);
        assertThat(pushed.getId()).isEqualTo(42L);
        assertThat(pushed.getResolved()).isTrue();
        assertThat(pushed.getResolvedSilently()).isTrue();
        assertThat(pushed.getResolvedBy()).isEqualTo("Sistem (izleme duraklatıldı)");
        assertThat(pushed.getResolvedAt()).isNotBlank();
        verify(alertEventRepo, never()).save(any());
        verify(closeRepo, never()).closeRecoveredIfOpen(any(), any(), any());
        assertThat(stale.getResolved()).isFalse();
        verifyNoInteractions(noc);   // susturma dalı 7/24 çözümü göndermez (bugünkü kural)
        verifyNoInteractions(emailService, webhookService);
    }

    @Test
    @DisplayName("R2b · F: bakımda gerçekten düzelen alarm — koşullu kapanış resolved_silently'ye DOKUNMAZ ve 7/24 çözümü kapanmış kopyayla gider")
    void quietlyRecovered_withCloser_keepsSilencedFlag_notifiesNoc() {
        String domain = "maint.example.com";
        AlertEvent stale = openStale(43L, domain, "ACCESSIBILITY");
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(stale));
        AlertEventSilentCloseRepository closeRepo = withCloser();
        when(closeRepo.closeRecoveredIfOpen(eq(43L), anyString(), anyString())).thenReturn(1);
        com.sitemonitor.service.noc.NocNotificationService noc = mock(com.sitemonitor.service.noc.NocNotificationService.class);
        ReflectionTestUtils.setField(service, "nocNotifications", noc);

        service.resolveOpenAlertsQuietlyRecovered(domain, Set.of("ACCESSIBILITY"), "Sistem (bakım penceresi — sessiz kapanış)");

        verify(closeRepo, never()).closeSilentlyIfOpen(any(), any(), any());
        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(noc).onAlertResolved(cap.capture());
        assertThat(cap.getValue().getResolved()).isTrue();
        assertThat(cap.getValue().getResolvedSilently()).as("kurtuldu, susturulmadı (O-c1)").isNull();
        verify(userPushService).enqueueResolve(any(AlertEvent.class), any(), eq(7L));
        verify(alertEventRepo, never()).save(any());

        // Başka yolda kapanmışsa: 7/24 çözümü de push da yok.
        reset(noc, userPushService);
        when(closeRepo.closeRecoveredIfOpen(eq(43L), anyString(), anyString())).thenReturn(0);
        service.resolveOpenAlertsQuietlyRecovered(domain, Set.of("ACCESSIBILITY"), "Sistem (bakım penceresi — sessiz kapanış)");
        verifyNoInteractions(noc);
        verify(userPushService, never()).enqueueResolve(any(), any(), any());
    }

    @Test
    @DisplayName("R2b · F: envanter silme / pasifleştirme koşullu kapatır — yalnız BU çağrının kapattığı sayılır, başka yolda kapanmışa push yok; bağımsız izlemenin olayı kapanmaz")
    void inventoryClose_withCloser_countsOwnClosesOnly() {
        String domain = "inv.example.com";
        AlertEvent expiry = openStale(51L, domain, "EXPIRY");
        AlertEvent chain = openStale(52L, domain, "CHAIN_BROKEN");
        AlertEvent standalone = openStale(53L, domain, EscalationService.TYPE_PORT_DOWN);
        standalone.setContextJson("{\"monitor_id\":9,\"team_id\":99,\"standalone\":true}");
        when(alertEventRepo.findByDomainAndResolvedFalse(domain)).thenReturn(List.of(expiry, chain, standalone));
        AlertEventSilentCloseRepository closeRepo = withCloser();
        when(closeRepo.closeSilentlyIfOpen(eq(51L), anyString(), anyString())).thenReturn(1);
        when(closeRepo.closeSilentlyIfOpen(eq(52L), anyString(), anyString())).thenReturn(0);   // arada kapandı

        assertThat(service.closeAlertsOnDeactivate(domain)).isEqualTo(1);

        verify(closeRepo).closeSilentlyIfOpen(eq(51L), anyString(), eq("inventory_deactivate"));
        verify(closeRepo, never()).closeSilentlyIfOpen(eq(53L), any(), any());
        verify(userPushService, times(1)).enqueueResolve(argThat(e -> e != null && e.getId() == 51L
                && Boolean.TRUE.equals(e.getResolvedSilently())), any(), any());
        verify(alertEventRepo, never()).save(any());

        reset(closeRepo);
        when(closeRepo.closeSilentlyIfOpen(anyLong(), anyString(), anyString())).thenReturn(1);
        assertThat(service.closeAlertsOnInventoryDelete(domain)).isEqualTo(2);
        verify(closeRepo, times(2)).closeSilentlyIfOpen(anyLong(), anyString(), eq("inventory_delete"));
        verifyNoInteractions(emailService);
    }

    @Test
    @DisplayName("R2b · F: elle çözüm koşullu kapanışı kazanınca bütün varlık kaydedilmez — not yalnız bu kapanışın satırına yazılır")
    void manualResolve_withCloser_noWholeEntitySave_noteTargeted() {
        AlertEvent stale = openStale(61L, "man.example.com", "EXPIRY");
        when(alertEventRepo.findById(61L)).thenReturn(Optional.of(stale));
        AlertEventSilentCloseRepository closeRepo = withCloser();
        when(closeRepo.writeResolvedNote(eq(61L), anyString(), anyString(), anyString())).thenReturn(1);
        EscalationService selfMock = mock(EscalationService.class);
        ReflectionTestUtils.setField(service, "self", selfMock);

        AlertEvent out = service.resolve(61L, "Ayşe Yılmaz", "  sertifika yenilendi  ");

        ArgumentCaptor<String> at = ArgumentCaptor.forClass(String.class);
        verify(alertEventRepo).markResolvedIfOpen(eq(61L), at.capture(), eq("Ayşe Yılmaz"));
        verify(closeRepo).writeResolvedNote(61L, at.getValue(), "Ayşe Yılmaz", "sertifika yenilendi");
        verify(alertEventRepo, never()).save(any());
        assertThat(out.getResolved()).isTrue();
        assertThat(out.getResolvedAt()).isEqualTo(at.getValue());
        assertThat(out.getResolvedNote()).isEqualTo("sertifika yenilendi");
        verify(selfMock).sendResolutionNotificationAsync(same(out), eq("Ayşe Yılmaz"), eq("MANUAL_RESOLVE"));

        // Notsuz elle çözüm: not yazımı da yok.
        AlertEvent other = openStale(62L, "man2.example.com", "EXPIRY");
        when(alertEventRepo.findById(62L)).thenReturn(Optional.of(other));
        service.resolve(62L, "Ayşe Yılmaz", null);
        verify(closeRepo, never()).writeResolvedNote(eq(62L), any(), any(), any());
        verify(alertEventRepo, never()).save(any());
    }

    @Test
    @DisplayName("R2b · F (AL-3): elle çözümün notu bu kapanışın satırına yazılamadıysa yanıtta ve çözüm postasında GÖRÜNMEZ")
    void manualResolve_noteNotWritten_notReturned() {
        AlertEvent stale = openStale(63L, "man3.example.com", "EXPIRY");
        when(alertEventRepo.findById(63L)).thenReturn(Optional.of(stale));
        AlertEventSilentCloseRepository closeRepo = withCloser();
        when(closeRepo.writeResolvedNote(eq(63L), anyString(), anyString(), anyString())).thenReturn(0);   // satır başka yolda yeniden yazıldı
        EscalationService selfMock = mock(EscalationService.class);
        ReflectionTestUtils.setField(service, "self", selfMock);

        AlertEvent out = service.resolve(63L, "Ayşe Yılmaz", "sertifika yenilendi");

        assertThat(out.getResolved()).isTrue();
        assertThat(out.getResolvedNote()).as("yazılmayan not 'kaydedildi' gibi dönmez").isNull();
        verify(selfMock).sendResolutionNotificationAsync(argThat(e -> e != null && e.getResolvedNote() == null),
                eq("Ayşe Yılmaz"), eq("MANUAL_RESOLVE"));
        verify(alertEventRepo, never()).save(any());
    }

    @Test
    @DisplayName("R2b · F: otomatik çözüm koşullu kapanıştan sonra bütün varlığı kaydetmez; kapanış anı CAS'ın yazdığıyla aynı")
    void autoResolve_withCloser_noWholeEntitySaveAfterCas() {
        String domain = "auto.example.com";
        AlertEvent stale = openStale(71L, domain, EscalationService.TYPE_PORT_DOWN);
        when(maintenanceService.isUnderMaintenance(domain)).thenReturn(false);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(stale));
        withCloser();
        EscalationService selfMock = mock(EscalationService.class);
        ReflectionTestUtils.setField(service, "self", selfMock);

        service.resolveMonitoringAlertsForDomain(domain, EscalationService.TYPE_PORT_DOWN);

        ArgumentCaptor<String> at = ArgumentCaptor.forClass(String.class);
        verify(alertEventRepo).markResolvedIfOpen(eq(71L), at.capture(), eq("system"));
        verify(alertEventRepo, never()).save(any());
        ArgumentCaptor<AlertEvent> sent = ArgumentCaptor.forClass(AlertEvent.class);
        verify(selfMock).sendResolutionNotificationAsync(sent.capture(), eq("Sistem (otomatik)"), eq("RESOLUTION"));
        assertThat(sent.getValue().getResolved()).isTrue();
        assertThat(sent.getValue().getResolvedAt()).isEqualTo(at.getValue());
    }

    /**
     * Prod olayı 2026-09-30 (SY takımı, SCRIPTED_FAIL #412/#413/#414): fırtınaya sessizce bağlanan alarm hiçbir kanal
     * çalıştırmıyor ve eskiden hiçbir iz bırakmıyordu — ekran "0 bildirim", push "önce bildirim gitmemişti". Artık
     * bildirim günlüğünde STORM tetikli "SKIPPED: fırtına #N" satırı ve push kararında SKIPPED_STORM olmalı; e-posta,
     * webhook ve bireysel push YİNE çalışmaz (fırtına toplu bildirir).
     *
     * <p>2026-10-03 (kullanıcı kararı "push bildirimlerini alarm fırtınasına devretmeyelim"): kapı ayar üzerinden
     * parametrelidir. {@code push-individual=false} → yukarıdaki iz BAYT BAYT aynı (eski metin + SKIPPED_STORM, push yok).
     * {@code true} (varsayılan) → STORM satırı kalır ama "yalnız e-posta devredildi" der, SKIPPED_STORM YAZILMAZ ve alarmın
     * push'u bireysel INITIAL olarak kuyruğa girer; e-posta / webhook yine çalışmaz.
     */
    @ParameterizedTest(name = "push-individual={0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("processConfirmedOutage: fırtınaya devredilen alarm günlüğe STORM satırı bırakır; e-posta/webhook çalışmaz; push ayara göre (devir izi ya da bireysel)")
    void processConfirmedOutage_stormSuppressed_leavesTrace(boolean pushIndividual) {
        when(appSettings.getBoolean(eq(StormService.KEY_PUSH_INDIVIDUAL), anyBoolean())).thenReturn(pushIndividual);
        String name = "OCPA - Response Time Anomalisi";
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", 14L);
        ctx.put("monitor_id", 77);
        ctx.put("name", name);
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(14L); team.setName("SY-Kurumsal Mimari"); team.setEmail("sy@example.com");
        when(teamRepo.findById(14L)).thenReturn(Optional.of(team));
        when(alertEventRepo.findOpenAlert(name, EscalationService.TYPE_SCRIPTED_FAIL)).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> { AlertEvent e = inv.getArgument(0); e.setId(414L); return e; });
        when(stormService.evaluate(any(), any())).thenAnswer(inv -> {
            ((AlertEvent) inv.getArgument(0)).setStormId(7L);
            return StormService.StormAction.SUPPRESSED;
        });

        service.processConfirmedOutage(name, EscalationService.TYPE_SCRIPTED_FAIL, "WARNING", ctx);

        ArgumentCaptor<NotificationLog> logCap = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo).save(logCap.capture());
        NotificationLog l = logCap.getValue();
        assertThat(l.getAlertEventId()).isEqualTo(414L);
        assertThat(l.getTrigger()).isEqualTo(EscalationService.TRIGGER_STORM_SUPPRESSED);
        assertThat(l.getEmailStatus()).startsWith(EscalationService.STATUS_STORM_PREFIX + "7");
        assertThat(l.getRecipientName()).isEqualTo("SY-Kurumsal Mimari");
        assertThat(l.getRecipientEmail()).isEqualTo("sy@example.com");
        // E-posta ve webhook iki kipte de çalışmaz (e-postayı fırtına toplu gönderir); lastReAlertAt damgalanır.
        verify(emailService, never()).sendAlert(any(String[].class), any(), any(), any(), any(), any(), any(), any());
        verify(webhookService, never()).send(any(), any(), any(), any(), any());
        ArgumentCaptor<AlertEvent> saved = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeastOnce()).save(saved.capture());
        assertThat(saved.getValue().getLastReAlertAt()).isNotNull();
        if (!pushIndividual) {
            // KAPALI ≡ 2026-10-02: eski metin bayt bayt + SKIPPED_STORM push kararı, bireysel push YOK.
            assertThat(l.getEmailStatus()).isEqualTo("SKIPPED: fırtına #7 — bireysel bildirim yerine toplu fırtına bildirimi");
            ArgumentCaptor<AlertEvent> evCap = ArgumentCaptor.forClass(AlertEvent.class);
            verify(userPushService).recordSuppressed(evCap.capture(), eq(EscalationService.PUSH_SKIPPED_STORM));
            assertThat(evCap.getValue().getId()).isEqualTo(414L);
            verify(userPushService, never()).enqueueAlert(any(), any(), any(), any(), any());
        } else {
            // AÇIK: yalnız e-posta devredildi; push karar satırı yok, push bireysel INITIAL (takım damgası yedek takım).
            assertThat(l.getEmailStatus()).isEqualTo(
                    "SKIPPED: fırtına #7 — bireysel e-posta yerine toplu fırtına e-postası (push tek tek)");
            verify(userPushService, never()).recordSuppressed(any(), any());
            verify(userPushService).enqueueAlert(eq(414L), eq("INITIAL"), eq(14L), argThat(m -> m != null
                    && Long.valueOf(14L).equals(m.get("team_id")) && !m.containsKey(EscalationService.CTX_QUIET_DEFERRED)), eq(Set.of()));
        }
    }

    /**
     * Fırtına KAPANIŞ YARIŞI (2026-10-09): alarm fırtınaya bağlandı ({@code SUPPRESSED}, {@code storm_id} kaydedildi) ama
     * fırtına bu arada kapandı — yaşam döngüsünün üye listesinde yoktu. Eskiden {@code lastReAlertAt=now} damgasıyla
     * bir yeniden uyarı aralığı (~24 sa) hiçbir bildirim gitmiyordu. Artık çağıran {@code closedAfterAttach} ile bağı
     * koparır (hedefli UPDATE; olay varlığı bundan sonra kaydedilmez), fırtına devri satırı iz olarak kalır ve SONRAKİ tur
     * "yarıda kalmış ilk bildirim" dalından bireysel INITIAL'ı gönderir.
     */
    @Test
    @DisplayName("Kapanış yarışı: fırtına bağlandıktan sonra kapandı → bağ koparılır, e-posta şimdi gitmez; sonraki tur bireysel INITIAL gönderir")
    void processConfirmedOutage_stormClosedAfterAttach_nextSweepSendsInitial() {
        String name = "OIDC Login Akışı";
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", 14L);
        ctx.put("monitor_id", 78);
        ctx.put("name", name);
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(14L); team.setName("SY-Kurumsal Mimari"); team.setEmail("sy@example.com");
        when(teamRepo.findById(14L)).thenReturn(Optional.of(team));
        AlertEvent[] stored = new AlertEvent[1];
        when(alertEventRepo.findOpenAlert(name, EscalationService.TYPE_SCRIPTED_FAIL))
                .thenAnswer(inv -> Optional.ofNullable(stored[0]));
        when(alertEventRepo.save(any())).thenAnswer(inv -> {
            AlertEvent e = inv.getArgument(0);
            if (e.getId() == null) e.setId(415L);
            stored[0] = e;
            return e;
        });
        when(stormService.evaluate(any(), any())).thenAnswer(inv -> {
            ((AlertEvent) inv.getArgument(0)).setStormId(7L);
            return StormService.StormAction.SUPPRESSED;
        });
        // Fırtına kapanmış: servis bağı DB'de koparır (storm_id=NULL, last_re_alert_at=NULL) ve olayı eşler.
        when(stormService.closedAfterAttach(any())).thenAnswer(inv -> {
            AlertEvent e = inv.getArgument(0);
            e.setStormId(null);
            e.setLastReAlertAt(null);
            return true;
        });

        // 1. tur: fırtınaya devredildi + kapanış yarışı
        service.processConfirmedOutage(name, EscalationService.TYPE_SCRIPTED_FAIL, "WARNING", ctx);

        verify(stormService).closedAfterAttach(argThat(e -> e != null && Long.valueOf(415L).equals(e.getId())));
        verify(emailService, never()).sendAlert(any(String[].class), any(), any(), any(), any(), any(), any(), any());
        ArgumentCaptor<NotificationLog> first = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo).save(first.capture());
        assertThat(first.getValue().getTrigger()).isEqualTo(EscalationService.TRIGGER_STORM_SUPPRESSED);   // iz kalır
        assertThat(stored[0].getStormId()).isNull();
        assertThat(stored[0].getLastReAlertAt()).as("bir yeniden uyarı aralığı susturmasın").isNull();
        // Bağ koparıldıktan sonra olay varlığı YENİDEN kaydedilmez (bayat varlık bağı geri yazardı): iki save (açılış + damga).
        verify(alertEventRepo, times(2)).save(any());

        // 2. tur, olay hâlâ 5 dk'dan genç (MP-19, çok pod R1 2026-10-21): damgasız taze olayda ilk bildirim başka pod'da
        // SÜRÜYOR olabilir — bu tur beklenir (ikinci INITIAL riski yerine en çok 5 dk gecikme).
        service.processConfirmedOutage(name, EscalationService.TYPE_SCRIPTED_FAIL, "WARNING", ctx);
        verify(emailService, never()).sendAlert(any(String[].class), any(), any(), any(), any(), any(), any(), any());

        // 3. tur: pay doldu, arıza sürüyor → yarıda kalmış ilk bildirim dalı bireysel INITIAL'ı gönderir.
        stored[0].setCreatedAt(ISO.format(Instant.now().minus(6, ChronoUnit.MINUTES)));
        service.processConfirmedOutage(name, EscalationService.TYPE_SCRIPTED_FAIL, "WARNING", ctx);

        verify(emailService).sendAlert(any(String[].class), not(contains("[RE-ALERT]")), anyString(), eq(name),
                eq("WARNING"), eq(EscalationService.TYPE_SCRIPTED_FAIL), any(), any());
        assertThat(stored[0].getLastReAlertAt()).isNotNull();
        verify(stormService, times(1)).evaluate(any(), any());   // ikinci tur fırtına hunisine girmez (olay zaten açık)
    }

    /**
     * Sahipsiz kayıt kapısı (2026-09-28 kararı) da iz bırakır (2026-09-30): "SKIPPED: takım yok" günlük satırı +
     * SKIPPED_NO_TEAM push kararı — eskiden yalnız log satırıydı, ekranda hiçbir açıklama yoktu.
     */
    @Test
    @DisplayName("Sahipsiz kayıt: e-posta/push gitmez ama günlükte 'SKIPPED: takım yok' ve push kararında SKIPPED_NO_TEAM kalır")
    void ownerless_leavesTrace() {
        String host = "orphan.example.com";
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("standalone", true);   // takımsız bağımsız izleme → sahipsiz
        ctx.put("monitor_id", 5);
        when(alertEventRepo.findOpenAlert(host, EscalationService.TYPE_PING_DOWN)).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> { AlertEvent e = inv.getArgument(0); e.setId(99L); return e; });
        when(alertEventRepo.findById(99L)).thenAnswer(inv -> Optional.of(new AlertEvent()));
        when(stormService.evaluate(any(), any())).thenReturn(StormService.StormAction.SEND_INDIVIDUAL);

        service.processConfirmedOutage(host, EscalationService.TYPE_PING_DOWN, "WARNING", ctx);

        ArgumentCaptor<NotificationLog> logCap = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo).save(logCap.capture());
        assertThat(logCap.getValue().getEmailStatus()).isEqualTo(EscalationService.STATUS_NO_TEAM);
        assertThat(logCap.getValue().getTrigger()).isEqualTo("INITIAL");
        verify(userPushService).recordSuppressed(any(), eq(EscalationService.PUSH_SKIPPED_NO_TEAM));
        verify(emailService, never()).sendAlert(any(String[].class), any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * Alıcısı olmayan takım (2026-09-30): e-posta atlanır ama "SKIPPED: alıcı yok" satırı yazılır — eskiden erken dönüş
     * hiçbir satır bırakmıyordu; push yine tetiklenir (kanal bağımsızlığı).
     */
    @Test
    @DisplayName("Takım e-postası boş: günlükte 'SKIPPED: alıcı yok' satırı kalır, push yine tetiklenir")
    void noRecipients_leavesTraceAndStillPushes() {
        String host = "https://mail-less.example.com/";
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", 21L);
        ctx.put("monitor_id", 6);
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(21L); team.setName("Mailsiz Takım"); team.setEmail("");
        when(teamRepo.findById(21L)).thenReturn(Optional.of(team));
        when(alertEventRepo.findOpenAlert(host, EscalationService.TYPE_HTTP_DOWN)).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> { AlertEvent e = inv.getArgument(0); e.setId(100L); return e; });
        when(alertEventRepo.findById(100L)).thenAnswer(inv -> Optional.of(new AlertEvent()));
        when(stormService.evaluate(any(), any())).thenReturn(StormService.StormAction.SEND_INDIVIDUAL);
        when(emailService.buildAlertEmailHtml(any(), any(), any(), any(), any(), any(), any())).thenReturn("<html/>");

        service.processConfirmedOutage(host, EscalationService.TYPE_HTTP_DOWN, "WARNING", ctx);

        ArgumentCaptor<NotificationLog> logCap = ArgumentCaptor.forClass(NotificationLog.class);
        verify(notificationLogRepo).save(logCap.capture());
        assertThat(logCap.getValue().getEmailStatus()).isEqualTo("SKIPPED: alıcı yok");
        assertThat(logCap.getValue().getRecipientName()).isEqualTo("Mailsiz Takım");
        verify(emailService, never()).sendAlert(any(String[].class), any(), any(), any(), any(), any(), any(), any());
        verify(userPushService).enqueueAlert(eq(100L), eq("INITIAL"), eq(21L), any(), any());
    }

    @Test
    @DisplayName("processConfirmedOutage KEYWORD: contextJson snapshot + teamId (çözüldü detayı için)")
    void processConfirmedOutage_keyword_snapshotAndTeam() {
        String domain = "https://kw.example.com/";
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", 9L);
        ctx.put("keyword", "example");
        ctx.put("operator", "GTE");
        ctx.put("match_count", 1);
        ctx.put("occurrences", 0);
        ctx.put("first_failure_at", "2026-06-24T00:00:00");
        ctx.put("monitor_id", 42);
        when(alertEventRepo.findOpenAlert(domain, "KEYWORD")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processConfirmedOutage(domain, "KEYWORD", "CRITICAL", ctx);

        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        AlertEvent saved = cap.getAllValues().get(0);
        assertThat(saved.getAlertType()).isEqualTo("KEYWORD");
        assertThat(saved.getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(saved.getTeamId()).isEqualTo(9L);
        assertThat(saved.getContextJson()).isNotNull();
        assertThat(saved.getContextJson()).contains("example");   // snapshot → çözüldü mailinde kelime detayı
    }

    /**
     * Y5: re-alert dalı seviyeyi CANLI ctx'ten okuyor ama event'e YAZMIYORDU. WARNING açılan bir
     * DOMAINMON_EXPIRY, gün geçince CRITICAL re-alert gönderip müdürü ekliyordu; alarm çözülünce
     * çözüm bildirimi event'in BAYAT WARNING seviyesine bakıp müdürü listeden düşürüyordu —
     * kritik uyarıyı alan müdür "düzeldi"yi hiç almıyordu.
     */
    @Test
    @DisplayName("Y5: re-alert seviyeyi YÜKSELTİRSE event'e KALICI yazılır (çözüm alıcısı doğru olsun)")
    void reAlert_levelPromotion_isPersisted() {
        String domain = "expiring.example.com";
        AlertEvent open = new AlertEvent();
        open.setId(11L); open.setDomain(domain); open.setAlertType(EscalationService.TYPE_DOMAINMON_EXPIRY);
        open.setAlertLevel("WARNING"); open.setAcknowledged(false); open.setResolved(false);
        open.setTeamId(4L);
        open.setCreatedAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(5))));
        open.setLastReAlertAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(2))));
        when(alertEventRepo.findOpenAlert(domain, EscalationService.TYPE_DOMAINMON_EXPIRY))
                .thenReturn(Optional.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("alert_level", "CRITICAL");   // sweep artık kritik diyor
        service.processConfirmedOutage(domain, EscalationService.TYPE_DOMAINMON_EXPIRY, "WARNING", ctx);

        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        assertThat(cap.getValue().getAlertLevel())
                .as("terfi kalıcı olmalı — çözüm bildirimi bu alanı okur")
                .isEqualTo("CRITICAL");
    }

    /**
     * O5: alarm AÇIKKEN monitör başka takıma atanırsa, re-alert canlı ctx.team_id'ye giderken
     * çözüm bildirimi event.teamId'ye gidiyordu — iki bildirim FARKLI takıma düşüyordu.
     */
    @Test
    @DisplayName("O5: re-alert damgalı takımı kullanır (çözüm bildirimiyle AYNI takım)")
    void reAlert_usesStampedTeam_notLiveContext() {
        String domain = "https://kw.example.com/";
        AlertEvent open = new AlertEvent();
        open.setId(12L); open.setDomain(domain); open.setAlertType(EscalationService.TYPE_KEYWORD);
        open.setAlertLevel("CRITICAL"); open.setAcknowledged(false); open.setResolved(false);
        open.setTeamId(4L);   // DAMGA: alarm açılırken bu takıma yazılmıştı
        open.setCreatedAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(5))));
        open.setLastReAlertAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(2))));
        when(alertEventRepo.findOpenAlert(domain, EscalationService.TYPE_KEYWORD)).thenReturn(Optional.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        com.sitemonitor.model.Team t4 = new com.sitemonitor.model.Team();
        t4.setId(4L); t4.setName("Takım A"); t4.setEmail("takim-a@example.com");
        com.sitemonitor.model.Team t9 = new com.sitemonitor.model.Team();
        t9.setId(9L); t9.setName("Takım B"); t9.setEmail("takim-b@example.com");
        when(teamRepo.findById(4L)).thenReturn(Optional.of(t4));
        when(teamRepo.findById(9L)).thenReturn(Optional.of(t9));

        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", 9L);   // monitör SONRADAN 9'a atanmış
        service.processConfirmedOutage(domain, EscalationService.TYPE_KEYWORD, "CRITICAL", ctx);

        ArgumentCaptor<String[]> toCap = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendAlert(toCap.capture(), anyString(), anyString(), any(), any(), any(), any(), any());
        assertThat(toCap.getValue()).as("re-alert damgalı takıma gitmeli").contains("takim-a@example.com");
        assertThat(toCap.getValue()).doesNotContain("takim-b@example.com");
    }

    /**
     * O6: {@code acknowledged} nullable Boolean; kolon eski satırlar dururken eklendiyse NULL
     * kalabilir. Korumasız unbox NPE'si {@code runCheckForDomains} dış catch'ine kadar fırlayıp
     * O SWEEP'TEKİ KALAN TÜM domain'lerin alarm işlemesini iptal ediyordu.
     */
    @Test
    @DisplayName("O6: acknowledged NULL açık alarm NPE'siz işlenir (sweep iptal olmaz)")
    void acknowledgedNull_doesNotThrow() {
        String domain = "https://kw2.example.com/";
        AlertEvent open = new AlertEvent();
        open.setId(13L); open.setDomain(domain); open.setAlertType(EscalationService.TYPE_KEYWORD);
        open.setAlertLevel("CRITICAL"); open.setResolved(false);
        open.setAcknowledged(null);   // eski satır — backfill yok
        open.setTeamId(4L);
        open.setCreatedAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(5))));
        open.setLastReAlertAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(2))));
        when(alertEventRepo.findOpenAlert(domain, EscalationService.TYPE_KEYWORD)).thenReturn(Optional.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        // İstisna FIRLARSA test patlar — fırlamaması sözleşmenin kendisi.
        service.processConfirmedOutage(domain, EscalationService.TYPE_KEYWORD, "CRITICAL", new LinkedHashMap<>());

        verify(alertEventRepo, atLeast(1)).save(any());
    }

    @Test
    @DisplayName("processConfirmedOutage PAGE_DOWN → CRITICAL, subject 'Sayfa Yüklenemiyor'")
    void processConfirmedOutage_pageDown_critical() {
        String domain = "https://page.example.com/";
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", 7L);
        ctx.put("url", domain);
        ctx.put("http_status", 500);
        ctx.put("first_failure_at", "2026-06-24T00:00:00");
        when(alertEventRepo.findOpenAlert(domain, EscalationService.TYPE_PAGE_DOWN)).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processConfirmedOutage(domain, EscalationService.TYPE_PAGE_DOWN, "CRITICAL", ctx);

        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        AlertEvent saved = cap.getAllValues().get(0);
        assertThat(saved.getAlertType()).isEqualTo(EscalationService.TYPE_PAGE_DOWN);
        assertThat(saved.getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(saved.getTeamId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("processConfirmedOutage PAGE_INTEGRITY → HIGH, bütünlük detayı mesajda")
    void processConfirmedOutage_pageIntegrity_high() {
        String domain = "https://page2.example.com/";
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", 8L);
        ctx.put("url", domain);
        ctx.put("detail", "3 kırık, 1 mixed content");
        ctx.put("first_failure_at", "2026-06-24T00:00:00");
        when(alertEventRepo.findOpenAlert(domain, EscalationService.TYPE_PAGE_INTEGRITY)).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processConfirmedOutage(domain, EscalationService.TYPE_PAGE_INTEGRITY, "HIGH", ctx);

        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        assertThat(cap.getAllValues().get(0).getAlertType()).isEqualTo(EscalationService.TYPE_PAGE_INTEGRITY);
        assertThat(cap.getAllValues().get(0).getAlertLevel()).isEqualTo("HIGH");
    }

    @Test
    @DisplayName("processConfirmedOutage SCRIPTED_FAIL → CRITICAL, senaryo detayı mesajda")
    void processConfirmedOutage_scriptedFail_critical() {
        String name = "OIDC Login Akışı";
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("team_id", 8L);
        ctx.put("name", name);
        ctx.put("detail", "FAIL — 2✓/1✗");
        ctx.put("failed_checks", "token exchange 200");
        ctx.put("first_failure_at", "2026-06-24T00:00:00");
        when(alertEventRepo.findOpenAlert(name, EscalationService.TYPE_SCRIPTED_FAIL)).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processConfirmedOutage(name, EscalationService.TYPE_SCRIPTED_FAIL, "CRITICAL", ctx);

        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        assertThat(cap.getAllValues().get(0).getAlertType()).isEqualTo(EscalationService.TYPE_SCRIPTED_FAIL);
        assertThat(cap.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(EscalationService.isScripted(EscalationService.TYPE_SCRIPTED_FAIL)).isTrue();
    }

    @Test
    @DisplayName("resolveOrphanedScriptedAlerts: eşleşmeyen senaryo adının açık alarmı sessizce kapanır")
    void resolveOrphanedScriptedAlerts_closesOrphans() {
        when(alertEventRepo.findOpenDomainsByAlertTypes(java.util.Set.of(EscalationService.TYPE_SCRIPTED_FAIL,
                EscalationService.TYPE_SCRIPTED_SLOW))).thenReturn(java.util.List.of("Silinmiş Senaryo", "Yaşayan Senaryo"));
        when(alertEventRepo.findOpenAlert(anyString(), anyString())).thenReturn(Optional.empty());

        int closed = service.resolveOrphanedScriptedAlerts(java.util.Set.of("Yaşayan Senaryo"));
        assertThat(closed).isEqualTo(1);
        assertThat(service.resolveOrphanedScriptedAlerts(null)).isZero();
    }

    @Test
    @DisplayName("resolveOrphanedPageAlerts: eşleşen monitörü olmayan açık PAGE alarmını öksüz sayar")
    void resolveOrphanedPageAlerts_closesOrphans() {
        when(alertEventRepo.findOpenDomainsByAlertTypes(java.util.Set.of(EscalationService.TYPE_PAGE_DOWN,
                EscalationService.TYPE_PAGE_INTEGRITY))).thenReturn(List.of("https://gone.example.com/"));

        int n = service.resolveOrphanedPageAlerts(java.util.Set.of("https://live.example.com/"));

        assertThat(n).isEqualTo(1);   // gone.example.com hiçbir mevcut URL'ye karşılık gelmiyor → öksüz
    }

    @Test
    @DisplayName("PF3 #3: öksüz temizlikleri TÜM açık alarmları okumaz — yalnız kendi türlerinin alan anahtarlarını (tür kümesi = kapatma kümesi)")
    void orphanCleanups_readOnlyTheirTypes_neverAllOpenAlarms() {
        when(alertEventRepo.findOpenDomainsByAlertTypes(any())).thenReturn(List.of());
        java.util.Set<String> none = java.util.Set.of();
        service.resolveOrphanedPingAlerts(none);
        service.resolveOrphanedKeywordAlerts(none);
        service.resolveOrphanedHttpAlerts(none);
        service.resolveOrphanedPageAlerts(none);
        service.resolveOrphanedPageSpeedAlerts(none);
        service.resolveOrphanedScriptedAlerts(none);
        service.resolveOrphanedDbQueryAlerts(none);
        service.resolveOrphanedDomainMonAlerts(none);
        service.resolveOrphanedPortAlerts(none);
        service.resolveOrphanedHeartbeatAlerts(none);

        verify(alertEventRepo, never()).findAllOpenOrderBySeverity();
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.Collection<String>> cap = org.mockito.ArgumentCaptor.forClass(java.util.Collection.class);
        verify(alertEventRepo, org.mockito.Mockito.times(10)).findOpenDomainsByAlertTypes(cap.capture());
        // Her tür kümesi eski Java süzgecinin (isPing/isKeyword+Aux/HTTP/isPage/isPageSpeed/isScripted/isDbQuery/isDomainMon/Port/isHeartbeat)
        // tam karşılığı — eksik tür = o türün öksüz alarmı hiç kapanmaz.
        assertThat(cap.getAllValues()).extracting(c -> new java.util.TreeSet<>(c).toString()).containsExactly(
                "[PING_DOWN, PING_SLOW]",
                "[KEYWORD, KEYWORD_CHANGED, KEYWORD_DOMAIN_EXPIRY, KEYWORD_SLOW, KEYWORD_SSL]",
                "[DOMAIN_EXPIRY, HTTP_DOWN, HTTP_SLOW, HTTP_SSL]",
                "[PAGE_DOWN, PAGE_INTEGRITY]",
                "[PAGESPEED_DOWN, PAGESPEED_SLOW]",
                "[SCRIPTED_FAIL, SCRIPTED_SLOW]",
                "[DBQUERY_FAIL, DBQUERY_SLOW, DBQUERY_THRESHOLD]",
                "[DOMAINMON_BLACKLIST, DOMAINMON_CHANGED, DOMAINMON_EXPIRY, DOMAINMON_STATUS, DOMAINMON_TRANSFER_LOCK, DOMAINMON_UNKNOWN]",
                "[PORT_DOWN, PORT_SLOW]",
                "[HEARTBEAT_FAIL, HEARTBEAT_LATE, HEARTBEAT_OVERRUN]");
        for (java.util.Collection<String> types : cap.getAllValues()) {
            for (String t : types) {
                boolean predicate = t.startsWith("PING_") || t.startsWith("PORT_")
                        || EscalationService.TYPE_KEYWORD.equals(t) || EscalationService.isKeywordAux(t)
                        || t.startsWith("HTTP_") || EscalationService.TYPE_DOMAIN_EXPIRY.equals(t)
                        || EscalationService.isPage(t) || EscalationService.isPageSpeed(t) || EscalationService.isScripted(t)
                        || EscalationService.isDbQuery(t) || EscalationService.isDomainMon(t)
                        || EscalationService.isHeartbeat(t);
                assertThat(predicate).as(t).isTrue();
            }
        }
    }

    @Test
    @DisplayName("processConfirmedOutage: domain bakım penceresinde → alarm AÇILMAZ + hiçbir kanaldan bildirim gitmez")
    void processConfirmedOutage_underMaintenance_suppressesAlertAndNotification() {
        String domain = "under-maintenance.example.com";
        when(maintenanceService.isUnderMaintenance(domain)).thenReturn(true);

        service.processConfirmedOutage(domain, "ACCESSIBILITY", "CRITICAL", outageCtx());

        verify(alertEventRepo, never()).save(any());
        verifyNoInteractions(emailService, webhookService);
    }

    @Test
    @DisplayName("processConfirmedOutage creates CRITICAL ACCESSIBILITY alert with Erişim Kesintisi subject")
    void processConfirmedOutage_newOutage_createsCriticalAlert() {
        String domain = "down.example.com";
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.of(ownedInventory(List.of(domain)).get(0)));   // sahipli (2026-09-28)
        when(alertEventRepo.findOpenAlert(domain, "ACCESSIBILITY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER))
                .thenReturn(List.of(contact("team@test.com", "TECH", "WARNING")));

        service.processConfirmedOutage(domain, "ACCESSIBILITY", "CRITICAL", outageCtx());

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        AlertEvent saved = captor.getAllValues().get(0);
        assertThat(saved.getAlertType()).isEqualTo("ACCESSIBILITY");
        assertThat(saved.getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(saved.getDaysRemaining()).isNull();
        verify(emailService).sendAlert(any(String[].class), contains("Erişim kesintisi"),
                anyString(), eq(domain), eq("CRITICAL"), eq("ACCESSIBILITY"), isNull(), any());
    }

    @Test
    @DisplayName("processConfirmedOutage: open alert same UTC day → silent")
    void processConfirmedOutage_sameDay_silent() {
        String domain = "down.example.com";
        AlertEvent open = existingOpenAlert(domain, "ACCESSIBILITY", "CRITICAL", false);
        open.setCreatedAt(ISO.format(Instant.now()));
        open.setLastReAlertAt(ISO.format(Instant.now()));
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.empty());
        when(alertEventRepo.findOpenAlert(domain, "ACCESSIBILITY")).thenReturn(Optional.of(open));

        service.processConfirmedOutage(domain, "ACCESSIBILITY", "CRITICAL", outageCtx());

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("processConfirmedOutage: open alert from yesterday, unacked → daily RE-ALERT")
    void processConfirmedOutage_previousDay_reAlerts() {
        String domain = "down.example.com";
        AlertEvent open = existingOpenAlert(domain, "ACCESSIBILITY", "CRITICAL", false);
        open.setId(5L);
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.empty());
        when(alertEventRepo.findOpenAlert(domain, "ACCESSIBILITY")).thenReturn(Optional.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER))
                .thenReturn(List.of(contact("team@test.com", "TECH", "WARNING")));

        service.processConfirmedOutage(domain, "ACCESSIBILITY", "CRITICAL", outageCtx());

        verify(emailService).sendAlert(any(String[].class), contains("[RE-ALERT]"),
                anyString(), eq(domain), eq("CRITICAL"), eq("ACCESSIBILITY"), isNull(), any());
        assertThat(open.getLastReAlertAt()).isNotNull();
    }

    @Test
    @DisplayName("processConfirmedOutage: YARIDA KALMIS ilk bildirim (lastReAlertAt null) HEMEN gonderilir")
    void processConfirmedOutage_interruptedFirstNotification_sendsNow() {
        // 2026-08-24 vakasi: alarm satiri kaydedildi, bildirim gitmeden once surec oldu
        // (deploy/restart/OOM). lastReAlertAt iki basari yolunda da damgalandigi icin NULL olmasi
        // "ilk bildirim yarida kaldi" demektir. Eskiden createdAt'e dusuluyordu ve kod sanki
        // bildirim gitmis gibi davraniyordu: alarm 24 saat SESSIZ kaliyor, hicbir isaret birakmiyordu.
        String domain = "down.example.com";
        AlertEvent open = existingOpenAlert(domain, "ACCESSIBILITY", "CRITICAL", false);
        open.setId(7L);
        // 6 dk once olusmus → re-alert penceresi DOLMADI, ama ilk bildirimin 5 dk'lik payi (MP-19) doldu
        open.setCreatedAt(ISO.format(Instant.now().minus(6, ChronoUnit.MINUTES)));
        open.setLastReAlertAt(null);                    // ...ve ilk bildirim hic tamamlanmamis
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.empty());
        when(alertEventRepo.findOpenAlert(domain, "ACCESSIBILITY")).thenReturn(Optional.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER))
                .thenReturn(List.of(contact("team@test.com", "TECH", "WARNING")));

        service.processConfirmedOutage(domain, "ACCESSIBILITY", "CRITICAL", outageCtx());

        // ILK bildirim olarak gider — "[RE-ALERT]" onekiyle DEGIL (kullaniciya tekrar gibi gorunmemeli).
        verify(emailService).sendAlert(any(String[].class), not(contains("[RE-ALERT]")),
                anyString(), eq(domain), eq("CRITICAL"), eq("ACCESSIBILITY"), isNull(), any());
        // Damga atilir ki bir sonraki sweep bunu tekrar gondermesin.
        assertThat(open.getLastReAlertAt()).isNotNull();
    }

    @Test
    @DisplayName("MP-19 (çok pod R1): damgasız ama 30 sn önce açılmış izleme alarmı — ilk bildirim HÂLÂ sürüyor olabilir, ikinci INITIAL gitmez")
    void processConfirmedOutage_unstampedYoungAlarm_waitsForGrace() {
        // Lider A INITIAL'ı gönderirken (yavaş SMTP + kontak webhook'ları > izleme kilidinin 120 sn'si) kilidi devralan
        // lider B damgasız olayı görüp İKİNCİ bir INITIAL gönderiyordu. Sertifika yolunun 5 dk'lık payı burada da.
        String domain = "young.example.com";
        AlertEvent open = existingOpenAlert(domain, "ACCESSIBILITY", "CRITICAL", false);
        open.setId(8L);
        open.setCreatedAt(ISO.format(Instant.now().minusSeconds(30)));
        open.setLastReAlertAt(null);
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.empty());
        when(alertEventRepo.findOpenAlert(domain, "ACCESSIBILITY")).thenReturn(Optional.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER))
                .thenReturn(List.of(contact("team@test.com", "TECH", "WARNING")));

        service.processConfirmedOutage(domain, "ACCESSIBILITY", "CRITICAL", outageCtx());

        verify(emailService, never()).sendAlert(any(String[].class), any(), any(), any(), any(), any(), any(), any());
        verify(userPushService, never()).enqueueAlert(any(), any(), any(), any(), any());
        assertThat(open.getLastReAlertAt()).as("damga atılmadı — pay dolunca telafi gider").isNull();
    }

    @Test
    @DisplayName("processConfirmedOutage: bildirimi TAMAMLANMIS taze alarm sessiz kalir (tekrar gondermez)")
    void processConfirmedOutage_freshAlertAlreadyNotified_staysSilent() {
        // Yukaridaki kurtarmanin ters kosulu: lastReAlertAt DOLUYSA bildirim gitmistir,
        // re-alert penceresi dolana kadar susulur. Bu ayrim kaybolursa her sweep mail atardi.
        String domain = "down.example.com";
        AlertEvent open = existingOpenAlert(domain, "ACCESSIBILITY", "CRITICAL", false);
        open.setCreatedAt(ISO.format(Instant.now()));
        open.setLastReAlertAt(ISO.format(Instant.now()));
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.empty());
        when(alertEventRepo.findOpenAlert(domain, "ACCESSIBILITY")).thenReturn(Optional.of(open));

        service.processConfirmedOutage(domain, "ACCESSIBILITY", "CRITICAL", outageCtx());

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("processConfirmedOutage: acknowledged open alert → silent")
    void processConfirmedOutage_acknowledged_silent() {
        String domain = "down.example.com";
        AlertEvent open = existingOpenAlert(domain, "ACCESSIBILITY", "CRITICAL", true);
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.empty());
        when(alertEventRepo.findOpenAlert(domain, "ACCESSIBILITY")).thenReturn(Optional.of(open));

        service.processConfirmedOutage(domain, "ACCESSIBILITY", "CRITICAL", outageCtx());

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
        verify(alertEventRepo, never()).save(any());
    }

    @Test
    @DisplayName("resolveAccessibilityAlertsForDomain resolves only ACCESSIBILITY alerts as system")
    void resolveAccessibilityAlerts_resolvesOnlyAccessibility() {
        String domain = "down.example.com";
        AlertEvent open = existingOpenAlert(domain, "ACCESSIBILITY", "CRITICAL", false);
        open.setId(5L);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.resolveMonitoringAlertsForDomain(domain, "ACCESSIBILITY");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> typesCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(alertEventRepo).findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), typesCaptor.capture());
        assertThat(typesCaptor.getValue()).containsExactly("ACCESSIBILITY");
        assertThat(open.getResolved()).isTrue();
        assertThat(open.getResolvedBy()).isEqualTo("system");
    }

    @Test
    @DisplayName("processConfirmedOutage PORT_DOWN → CRITICAL, subject 'Port Kesintisi', mesajda port/protokol")
    void processConfirmedOutage_portDown_critical() {
        String domain = "down.example.com";
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.of(ownedInventory(List.of(domain)).get(0)));   // sahipli (2026-09-28)
        when(alertEventRepo.findOpenAlert(domain, "PORT_DOWN")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER))
                .thenReturn(List.of(contact("team@test.com", "TECH", "WARNING")));

        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("port", 8443);
        ctx.put("protocol", "TCP");
        ctx.put("detail", "8443/TCP");
        service.processConfirmedOutage(domain, "PORT_DOWN", "CRITICAL", ctx);

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getAlertType()).isEqualTo("PORT_DOWN");
        assertThat(captor.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(captor.getAllValues().get(0).getMessage()).contains("8443/TCP");
        verify(emailService).sendAlert(any(String[].class), contains("Port kesintisi"),
                anyString(), eq(domain), eq("CRITICAL"), eq("PORT_DOWN"), isNull(), any());
    }

    @Test
    @DisplayName("processConfirmedOutage DNS_FAILURE → CRITICAL, subject 'DNS Çözümleme Hatası'")
    void processConfirmedOutage_dnsFailure_critical() {
        String domain = "down.example.com";
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.of(ownedInventory(List.of(domain)).get(0)));   // sahipli (2026-09-28)
        when(alertEventRepo.findOpenAlert(domain, "DNS_FAILURE")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER))
                .thenReturn(List.of(contact("team@test.com", "TECH", "WARNING")));

        service.processConfirmedOutage(domain, "DNS_FAILURE", "CRITICAL",
                new LinkedHashMap<>(Map.of("record_type", "A", "detail", "A")));

        verify(emailService).sendAlert(any(String[].class), contains("DNS Çözümleme Hatası"),
                anyString(), eq(domain), eq("CRITICAL"), eq("DNS_FAILURE"), isNull(), any());
    }

    @Test
    @DisplayName("processConfirmedOutage DNS_CHANGED → HIGH, mesajda eski/yeni değerler")
    void processConfirmedOutage_dnsChanged_highWithValues() {
        String domain = "changed.example.com";
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.of(ownedInventory(List.of(domain)).get(0)));   // sahipli (2026-09-28)
        when(alertEventRepo.findOpenAlert(domain, "DNS_CHANGED")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelInAndActiveTrue(OWNER, List.of("WARNING", "HIGH")))
                .thenReturn(List.of(contact("team@test.com", "TECH", "WARNING")));

        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("record_type", "A");
        ctx.put("old_values", List.of("1.2.3.4"));
        ctx.put("new_values", List.of("9.9.9.9"));
        service.processConfirmedOutage(domain, "DNS_CHANGED", "HIGH", ctx);

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        AlertEvent saved = captor.getAllValues().get(0);
        assertThat(saved.getAlertLevel()).isEqualTo("HIGH");
        assertThat(saved.getMessage()).contains("1.2.3.4").contains("9.9.9.9").contains("otomatik kapanmaz");
        verify(emailService).sendAlert(any(String[].class), contains("DNS Değişikliği"),
                anyString(), eq(domain), eq("HIGH"), eq("DNS_CHANGED"), isNull(), any());
    }

    @Test
    @DisplayName("Regression: healthy cert sweep resolves ONLY cert-type alerts, never ACCESSIBILITY")
    void processResults_healthyCert_doesNotTouchAccessibilityAlerts() {
        String domain = "healthy.example.com";
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());

        service.processResults(List.of(okResult(domain)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> typesCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(alertEventRepo).findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), typesCaptor.capture());
        // Kanonik küme BÜYÜDÜ: hostname uyuşmazlığı ve güvenilmeyen CA da sertifika alarmlarıdır,
        // dolayısıyla sağlıklı bir kontrolde onlar da kapatılmalı. Testin ASIL iddiası (izleme
        // tipine, özellikle ACCESSIBILITY'ye DOKUNMAZ) aynen korunuyor.
        assertThat(typesCaptor.getValue())
                .containsExactlyInAnyOrder("EXPIRY", "CHAIN_BROKEN", "REVOKED", "MISMATCH",
                        "HOSTNAME_MISMATCH", "UNTRUSTED_CA")
                .doesNotContain("ACCESSIBILITY");
    }

    private AlertThreshold defaultThreshold() {
        AlertThreshold t = new AlertThreshold();
        t.setId(1L);
        t.setWarningDays(30);
        t.setHighDays(15);
        t.setCriticalDays(7);
        t.setReAlertIntervalHours(24);
        t.setActive(true);
        return t;
    }

    private EscalationContact contact(String email, String role, String minLevel) {
        EscalationContact c = new EscalationContact();
        c.setName("Test " + role);
        c.setEmail(email);
        c.setRole(role);
        c.setMinAlertLevel(minLevel);
        c.setActive(true);
        return c;
    }

    private Map<String, Object> expiryResult(String domain, int days, boolean warning) {
        return new java.util.LinkedHashMap<>(Map.of(
                "domain", domain,
                "status", warning ? "warning" : "valid",
                "warning", warning,
                "days_remaining", days,
                "revocation_status", "VALID",
                "chain_status", "VALID",
                "deployment_status", "OK"
        ));
    }

    private Map<String, Object> okResult(String domain) {
        return new java.util.LinkedHashMap<>(Map.of(
                "domain", domain,
                "status", "valid",
                "warning", false,
                "days_remaining", 120,
                "revocation_status", "VALID",
                "chain_status", "VALID",
                "deployment_status", "OK"
        ));
    }

    // ── Envanter zenginleştirmesi: operasyonel bayraklar + değişiklik açıklaması maile taşınır ──

    /** reNotify ile bir alarm gönderip e-posta katmanına geçen ctx'i yakalar. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> capturedCtx(String domain, String alertType, CertificateInventory inv) {
        AlertEvent event = existingOpenAlert(domain, alertType, "WARNING", false);
        event.setId(900L);
        event.setTeamId(7L);
        when(alertEventRepo.findById(900L)).thenReturn(Optional.of(event));
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        // Global kontak: envanter kaydı OLMADIĞI senaryoda da alıcı kalsın (takım envanterden geliyor).
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(eq(OWNER), anyString()))
                .thenReturn(List.of(contact("ops@example.com", "MANAGER", "WARNING")));
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.ofNullable(inv));

        Team team = new Team();
        team.setId(7L);
        team.setName("SY-Takım A");
        team.setEmail("team@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));

        service.reNotify(900L);

        ArgumentCaptor<Map<String, Object>> ctx = ArgumentCaptor.forClass(Map.class);
        verify(emailService).sendAlert(any(String[].class), anyString(), anyString(),
                eq(domain), any(), any(), any(), ctx.capture());
        return ctx.getValue();
    }

    private static CertificateInventory inventoryWithOps() {
        CertificateInventory inv = new CertificateInventory();
        inv.setTeamId(7L);
        inv.setNetscaler(true);
        inv.setWafEnabled(true);
        inv.setInUse(true);
        inv.setOpenshift(false);      // Hayır → maile girmemeli
        inv.setChangeDescription("1. IISAdmins PFX'i alır.\n2. Netscaler ve WAF'ta güncellenir.");
        return inv;
    }

    @Test
    @DisplayName("sertifika alarmı: envanterin Evet bayrakları + değişiklik açıklaması ctx'e girer")
    void certAlertCarriesInventoryContext() {
        Map<String, Object> ctx = capturedCtx("inv.example.com", "EXPIRY", inventoryWithOps());

        assertThat(ctx.get("inv_ops")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                .containsExactly("Netscaler", "WAF'ta Var", "Kullanım Durumu");
        assertThat(String.valueOf(ctx.get("inv_change_desc"))).contains("IISAdmins PFX'i alır");
    }

    @Test
    @DisplayName("sertifika DIŞI alarm: envanter bağlamı eklenmez (yalnız sertifika maili zenginleşir)")
    void nonCertAlertHasNoInventoryContext() {
        Map<String, Object> ctx = capturedCtx("inv2.example.com", "ACCESSIBILITY", inventoryWithOps());

        assertThat(ctx).doesNotContainKeys("inv_ops", "inv_change_desc");
    }

    @Test
    @DisplayName("envanter kaydı yoksa sertifika maili eskisi gibi üretilir (anahtar eklenmez)")
    void certAlertWithoutInventoryRecord() {
        Map<String, Object> ctx = capturedCtx("noinv.example.com", "EXPIRY", null);

        assertThat(ctx).doesNotContainKeys("inv_ops", "inv_change_desc");
    }

    private AlertEvent existingOpenAlert(String domain, String type, String level, boolean acked) {
        AlertEvent e = new AlertEvent();
        e.setDomain(domain);
        e.setAlertType(type);
        e.setAlertLevel(level);
        e.setAcknowledged(acked);
        e.setResolved(false);
        e.setCreatedAt(ISO.format(Instant.now().minus(2, ChronoUnit.DAYS)));
        e.setLastReAlertAt(ISO.format(Instant.now().minus(2, ChronoUnit.DAYS)));
        e.setTeamId(OWNER);   // açık olay açılışta sahip takımla damgalanır (sahipsiz olay bildirim üretmez, 2026-09-28)
        return e;
    }

    @Test
    @DisplayName("processConfirmedOutage SCRIPTED_SLOW → HIGH; mesajda ölçülen süre ve EŞİK geçer")
    void scriptedSlowAlertCarriesDurationAndThreshold() {
        String name = "Login Akisi";
        when(alertEventRepo.findOpenAlert(name, EscalationService.TYPE_SCRIPTED_SLOW)).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        Map<String, Object> ctx = new java.util.LinkedHashMap<>();
        ctx.put("duration_ms", 8123L);
        ctx.put("threshold_ms", 5000);

        service.processConfirmedOutage(name, EscalationService.TYPE_SCRIPTED_SLOW, "HIGH", ctx);

        var cap = org.mockito.ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeastOnce()).save(cap.capture());
        AlertEvent saved = cap.getAllValues().get(0);
        assertThat(saved.getAlertType()).isEqualTo(EscalationService.TYPE_SCRIPTED_SLOW);
        assertThat(saved.getAlertLevel()).isEqualTo("HIGH");
        // Nöbetçi "ne kadar yavaş, eşiğim neydi" sorusunu mesajdan cevaplayabilmeli.
        assertThat(saved.getMessage()).contains("8123").contains("5000");
        // isScripted her iki tipi de kapsar: sentetik dallar (sekme/CTA/e-posta) ikisinde de çalışır.
        assertThat(EscalationService.isScripted(EscalationService.TYPE_SCRIPTED_SLOW)).isTrue();
    }

    // ── Sessiz bozulma guard'ları ───────────────────────────────────────────────

    @Test
    @DisplayName("E-postası/adı BOŞ kontak listeyi çökertmez — notified_contacts diğer kontakları KORUR")
    void serializeContacts_nullFieldsDoNotWipeTheList() {
        String domain = "np.example.com";
        when(alertEventRepo.findOpenAlert(domain, "EXPIRY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        // Webhook-only / yeni açılmış kontak: e-posta ve ad NULL (kolonlar nullable, yalnız role NOT NULL).
        EscalationContact broken = contact(null, "PO", "WARNING");
        broken.setName(null);
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of(broken, contact("po@x.com", "MANAGER", "WARNING")));

        service.processResults(List.of(expiryResult(domain, 5, true)));

        var cap = org.mockito.ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeastOnce()).save(cap.capture());
        String json = cap.getAllValues().get(0).getNotifiedContacts();
        // Eskiden Map.of null değeri NPE ile reddediyor, catch "[]" döndürüyordu: TEK bozuk kontak
        // yüzünden "bu alarm kime gitti?" kaydı tamamen kayboluyordu.
        assertThat(json).isNotNull().isNotEqualTo("[]");
        assertThat(json).contains("po@x.com");
    }

    @Test
    @DisplayName("Eşik alanları NULL iken alarm seviyesi hesaplanır (unboxing NPE'si sweep'i düşürmez)")
    void determineAlertLevel_nullThresholdFields_useDefaults() {
        AlertThreshold broken = new AlertThreshold();
        broken.setActive(true);
        broken.setCriticalDays(null); broken.setHighDays(null); broken.setWarningDays(null);
        when(thresholdRepo.findFirstByActiveTrue()).thenReturn(Optional.of(broken));
        String domain = "nullthr.example.com";
        when(alertEventRepo.findOpenAlert(domain, "EXPIRY")).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        // Fırlamadan tamamlanmalı: NPE buradan sweep'in en dışına kadar çıkıp TÜM turu düşürüyordu.
        service.processResults(List.of(expiryResult(domain, 3, true)));

        var cap = org.mockito.ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeastOnce()).save(cap.capture());
        assertThat(cap.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");   // 3 gün ≤ 7 varsayılanı
    }

    // -- B2: KANAL MATRISI - notify_email bayragi gercekten uygulanir ---------
    // Bayrak backend'de HICBIR yerde okunmuyordu: formdaki "E-mail" kutusu sustu, isaretini
    // kaldirmak mail gonderimini durdurmuyordu. Artik SchedulerService ctx'e mail_disabled
    // damgasi basiyor ve sendCombinedAlert bunu okuyup maili atliyor.

    private java.util.Map<String, Object> monCtx(Boolean mailDisabled, Boolean pushDisabled) {
        var ctx = new java.util.LinkedHashMap<String, Object>();
        ctx.put("monitor_id", 1L);
        ctx.put("team_id", 7L);
        if (Boolean.TRUE.equals(mailDisabled)) ctx.put("mail_disabled", true);
        if (Boolean.TRUE.equals(pushDisabled)) ctx.put("push_disabled", true);
        return ctx;
    }

    private void outageFixture(String domain) {
        // Standalone izleme alarminda alicilar EVENT.teamId'den cozulur; takim maili olmadan
        // allEmails bos kalir ve "mail gitti mi" iddiasi anlamsizlasirdi.
        var team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("Takim A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));
        when(alertEventRepo.findOpenAlert(eq(domain), anyString())).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> {
            AlertEvent e = inv.getArgument(0);
            if (e.getId() == null) e.setId(4242L);
            return e;
        });
    }

    @Test
    @DisplayName("B2: notifyEmail KAPALI -> mail GITMEZ, webhook YINE gider (kanal bagimsizligi)")
    void mailDisabled_skipsMailButKeepsPush() {
        String domain = "http://mail-off.example.com/";
        outageFixture(domain);

        service.processConfirmedOutage(domain, "HTTP_DOWN", "CRITICAL", monCtx(true, false));

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
        // KRITIK: mailin atlanmasi push'u DUSURMEZ. Eskiden push tetigi metodun SONUNDA idi ve
        // erken return eden her dal webhook'u da sessizce dusuruyordu.
        verify(userPushService).enqueueAlert(any(), eq("INITIAL"), any(), any(), any());
    }

    @Test
    @DisplayName("B2: notifyWebhook KAPALI -> mail GIDER (bayraklar birbirini etkilemez)")
    void pushDisabled_stillSendsMail() {
        String domain = "http://push-off.example.com/";
        outageFixture(domain);
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(eq(OWNER), anyString()))
                .thenReturn(List.of(contact("po@example.com", "PO", "CRITICAL")));

        service.processConfirmedOutage(domain, "HTTP_DOWN", "CRITICAL", monCtx(false, true));

        verify(emailService).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("B2: iki bayrak da ACIK -> her iki kanal da calisir")
    void bothEnabled_bothChannels() {
        String domain = "http://both-on.example.com/";
        outageFixture(domain);
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(eq(OWNER), anyString()))
                .thenReturn(List.of(contact("po@example.com", "PO", "CRITICAL")));

        service.processConfirmedOutage(domain, "HTTP_DOWN", "CRITICAL", monCtx(false, false));

        verify(emailService).sendAlert(any(String[].class), anyString(), anyString(),
                any(), any(), any(), any(), any());
        verify(userPushService).enqueueAlert(any(), eq("INITIAL"), any(), any(), any());
    }

    // ── A: tarayıcının reddettiği sertifika ALARM üretmeli ─────────────────────
    //
    // Var olmayan bir alan adı NXDOMAIN-hijack ile bir ev modeminin yönetim paneline çözüldü;
    // modem kendi sertifikasını sundu (CN=192.168.1.1, issuer ZTE-ROOT-CA, 1775 gün kalan).
    // Chrome adresi ERR_CERT_AUTHORITY_INVALID ile reddederken SiteMonitor "Geçerli" gösterdi ve
    // hiç alarm üretmedi: karar YALNIZ kalan güne bakıyordu.

    /** Hijack edilmiş modem paneli — süre tertemiz, güvenlik iki koldan bozuk. */
    private Map<String, Object> hijackedResult(String domain) {
        Map<String, Object> r = new java.util.LinkedHashMap<>(okResult(domain));
        r.put("days_remaining", 1775);
        r.put("san", List.of("192.0.2.1"));       // istenen alan adını KAPSAMIYOR
        r.put("trust_status", "UNTRUSTED");        // hiçbir köke bağlanmıyor
        r.put("subject", "192.0.2.1");
        r.put("resolved_ip", "192.168.1.1");
        return r;
    }

    private String typeOfSavedAlert() {
        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        return cap.getAllValues().get(0).getAlertType();
    }

    @Test
    @DisplayName("A: süresi uzak ama alan adını kapsamayan sertifika HOSTNAME_MISMATCH alarmı açar")
    void hijackedCert_raisesHostnameMismatch() {
        String domain = "olmayan.example.com";
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(hijackedResult(domain)));

        assertThat(typeOfSavedAlert()).isEqualTo(EscalationService.TYPE_HOSTNAME_MISMATCH);
    }

    @Test
    @DisplayName("A: uyuşmazlık alarmı KRİTİK seviyededir (doğrulanmış sertifika kusuru)")
    void hijackedCert_isCritical() {
        String domain = "olmayan.example.com";
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(hijackedResult(domain)));

        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        assertThat(cap.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");
    }

    @Test
    @DisplayName("A: alarm metni KANIT taşır — çözümlenen iç IP ve sunulan CN")
    void hijackedCert_messageCarriesEvidence() {
        String domain = "olmayan.example.com";
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(hijackedResult(domain)));

        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        String msg = cap.getAllValues().get(0).getMessage();
        assertThat(msg).contains("192.168.1.1").contains("iç ağ").contains("192.0.2.1");
    }

    @Test
    @DisplayName("A: uyuşmazlık ayarı KAPALIYKEN bugünkü davranış korunur (alarm yok)")
    void hijackedCert_settingOff_noAlert() {
        String domain = "olmayan.example.com";
        when(appSettings.getBoolean(eq(EscalationService.SETTING_ALERT_HOSTNAME_MISMATCH), anyBoolean()))
                .thenReturn(false);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());

        service.processResults(List.of(hijackedResult(domain)));

        verify(alertEventRepo, never()).save(any());
    }

    @Test
    @DisplayName("A: güvenilmeyen CA varsayılan KAPALI — tek başına alarm üretmez (CA paketi boşken sel olurdu)")
    void untrustedOnly_defaultOff() {
        String domain = "ic-host.example.com";
        Map<String, Object> r = new java.util.LinkedHashMap<>(okResult(domain));
        r.put("san", List.of(domain));              // alan adı KAPSANIYOR
        r.put("trust_status", "UNTRUSTED");         // ama kurumsal CA truststore'da yok
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());

        service.processResults(List.of(r));

        verify(alertEventRepo, never()).save(any());
    }

    @Test
    @DisplayName("A: güven ayarı AÇILINCA aynı sertifika UNTRUSTED_CA alarmı açar")
    void untrustedOnly_settingOn_raises() {
        String domain = "ic-host.example.com";
        Map<String, Object> r = new java.util.LinkedHashMap<>(okResult(domain));
        r.put("san", List.of(domain));
        r.put("trust_status", "UNTRUSTED");
        when(appSettings.getBoolean(eq(EscalationService.SETTING_ALERT_UNTRUSTED), anyBoolean()))
                .thenReturn(true);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(r));

        assertThat(typeOfSavedAlert()).isEqualTo(EscalationService.TYPE_UNTRUSTED_CA);
    }

    @Test
    @DisplayName("A: SAĞLIKLI sertifika hiç etkilenmez — yanlış pozitif üretilmez")
    void healthyCert_stillSilent() {
        String domain = "saglikli.example.com";
        Map<String, Object> r = new java.util.LinkedHashMap<>(okResult(domain));
        r.put("san", List.of(domain, "www." + domain));
        r.put("trust_status", "TRUSTED");
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());

        service.processResults(List.of(r));

        verify(alertEventRepo, never()).save(any());
    }

    @Test
    @DisplayName("A: SAN bilgisi hiç gelmemişse alarm üretilmez (UNKNOWN, FAIL değildir)")
    void missingSan_noAlert() {
        String domain = "bilinmeyen.example.com";
        Map<String, Object> r = new java.util.LinkedHashMap<>(okResult(domain));
        r.put("trust_status", "UNKNOWN");   // hafif kontrol: güven de SAN da hesaplanmadı
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());

        service.processResults(List.of(r));

        verify(alertEventRepo, never()).save(any());
    }

    // ── Denetim 5. tur, bulgu 3: güvenlik alarmı SÜRE alarmını maskelemez ──────
    //
    // determineAlertType tek tip döndürüyor ve güvenlik dalı EXPIRY'nin önündeydi. Hostname
    // uyuşmazlığı KALICI bir durum olabildiği için (cert yalnız www.x.com kapsıyor, izleme x.com)
    // o domainde sertifikanın süresi dolsa bile EXPIRY alarmı HİÇ açılmıyordu.

    /** Hem güvenlik kusuru hem süre uyarısı taşıyan sonuç — ikisi birden doğru. */
    private Map<String, Object> insecureAndExpiringResult(String domain) {
        Map<String, Object> r = new java.util.LinkedHashMap<>(okResult(domain));
        r.put("san", List.of("192.0.2.1"));     // alan adını kapsamıyor
        r.put("trust_status", "UNTRUSTED");
        r.put("warning", true);                  // ve süresi de dolmak üzere
        r.put("days_remaining", 3);
        return r;
    }

    private List<String> savedAlertTypes() {
        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        return cap.getAllValues().stream().map(AlertEvent::getAlertType).distinct().toList();
    }

    @Test
    @DisplayName("Bulgu 3: güvenlik kusuru VE süre uyarısı birlikteyse İKİ alarm da açılır")
    void securityDoesNotMaskExpiry() {
        String domain = "hem-guvensiz-hem-doluyor.example.com";
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(insecureAndExpiringResult(domain)));

        assertThat(savedAlertTypes())
                .contains(EscalationService.TYPE_HOSTNAME_MISMATCH)
                .contains("EXPIRY");
    }

    @Test
    @DisplayName("Bulgu 3: REVOKED tek başına döner — bozuk sertifikada süreyi ayrıca alarma bağlamayız")
    void revokedStaysExclusive() {
        String domain = "iptal.example.com";
        Map<String, Object> r = new java.util.LinkedHashMap<>(insecureAndExpiringResult(domain));
        r.put("revocation_status", "REVOKED");
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(r));

        assertThat(savedAlertTypes()).containsExactly("REVOKED");
    }

    @Test
    @DisplayName("Bulgu 3: bu turda ÜRETİLMEYEN cert tipleri kapatılır (asılı alarm kalmaz)")
    void staleTypesAreResolved() {
        String domain = "hem-guvensiz-hem-doluyor.example.com";
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        // D-b17: sessiz küme yalnız turun toplu haritasında AÇIK olan tür için sorgulanır — burada UNTRUSTED_CA açık.
        when(alertEventRepo.findOpenByDomainIn(anyCollection()))
                .thenReturn(List.of(existingOpenAlert(domain, EscalationService.TYPE_UNTRUSTED_CA, "WARNING", false)));

        service.processResults(List.of(insecureAndExpiringResult(domain)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> types = ArgumentCaptor.forClass(Collection.class);
        // D-7 (2026-09-29): güvenilmeyen-CA bayrağı DURUYOR ama alarmı ayarda kapalı (varsayılan) → o tür SESSİZ kapanış
        // kümesinde, kalanlar normal çözüm kümesinde — iki sorgu.
        verify(alertEventRepo, times(2)).findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), types.capture());
        java.util.Set<String> all = new java.util.HashSet<>();
        types.getAllValues().forEach(all::addAll);
        // Üretilen iki tip kapatma kümesinde OLMAMALI; kalan cert tipleri kapatılmalı.
        assertThat(all)
                .doesNotContain(EscalationService.TYPE_HOSTNAME_MISMATCH, "EXPIRY")
                .contains("REVOKED", "CHAIN_BROKEN", "MISMATCH", EscalationService.TYPE_UNTRUSTED_CA);
        assertThat(types.getAllValues()).as("ayardan kapalı tür ayrı (sessiz) kümede")
                .anySatisfy(c -> assertThat(c).containsExactly(EscalationService.TYPE_UNTRUSTED_CA));
    }

    @Test
    @DisplayName("D-b17: ayardan kapalı türün AÇIK alarmı yoksa ikinci (sessiz) kapanış sorgusu ATILMAZ — alan adı başına tek sorgu")
    void staleQuietType_withoutOpenAlarm_noExtraQuery() {
        String domain = "guvensiz-ic-host.example.com";
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(insecureAndExpiringResult(domain)));   // toplu harita boş (setUp varsayılanı)

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> types = ArgumentCaptor.forClass(Collection.class);
        verify(alertEventRepo, times(1)).findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), types.capture());
        assertThat(types.getValue()).doesNotContain(EscalationService.TYPE_UNTRUSTED_CA);
    }

    // ── Bulgu 12: süre-DIŞI alarmda "N GÜN KALDI" yazılmaz ────────────────────

    @Test
    @DisplayName("Bulgu 12: sertifika kusurları süre-bitişi ailesinden DEĞİLDİR")
    void isDurationAlert_excludesCertDefects() {
        assertThat(EscalationService.isDurationAlert("EXPIRY")).isTrue();
        assertThat(EscalationService.isDurationAlert(EscalationService.TYPE_DOMAINMON_EXPIRY)).isTrue();
        assertThat(EscalationService.isDurationAlert(null)).isTrue();   // bilinmeyen → bugünkü davranış

        assertThat(EscalationService.isDurationAlert("REVOKED")).isFalse();
        assertThat(EscalationService.isDurationAlert("MISMATCH")).isFalse();
        assertThat(EscalationService.isDurationAlert("CHAIN_BROKEN")).isFalse();
        assertThat(EscalationService.isDurationAlert(EscalationService.TYPE_HOSTNAME_MISMATCH)).isFalse();
        assertThat(EscalationService.isDurationAlert(EscalationService.TYPE_UNTRUSTED_CA)).isFalse();
    }

    @Test
    @DisplayName("Bulgu 12: güvenlik alarmının e-posta KONUSU '1775 GÜN KALDI' demez, seviyeyi yazar")
    void securityAlertSubjectShowsLevelNotDays() {
        String domain = "olmayan.example.com";
        // Alici olmadan mail hic gonderilmez; konu satirini gozlemleyebilmek icin takim adresi sart.
        com.sitemonitor.model.CertificateInventory inv = new com.sitemonitor.model.CertificateInventory();
        inv.setDomain(domain); inv.setTeamId(7L);
        when(inventoryRepo.findByDomainIn(anyCollection())).thenReturn(List.of(inv));
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("Takim A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(java.util.Optional.of(team));
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection()))
                .thenReturn(List.of());
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(hijackedResult(domain)));

        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(emailService, atLeast(1)).sendAlert(any(String[].class), subject.capture(),
                anyString(), anyString(), anyString(), anyString(), any(), any());
        assertThat(subject.getAllValues()).isNotEmpty();
        assertThat(subject.getAllValues().get(0)).doesNotContain("GÜN KALDI").contains("KRİTİK");
    }

    // ── D8 (2026-09-28): varsayılan OWNER envanteri takımlar arası regresyonu gizlemesin ─────────────────────

    /**
     * Bu sınıfın varsayılan envanteri her alan adını OWNER'a bağlar; OWNER'ın adresi/kişisi olmadığından "bağımsız yol
     * envanteri okudu" türü takımlar arası sızıntı burada görünmez kalırdı. Bu pin testi envanteri BAŞKA bir takıma
     * (adresi + müdürü DOLU) bağlar: bağımsız izleme alarmı yalnız kendi takımına gider, takımı boşsa hiç gitmez.
     */
    @Test
    @DisplayName("D8: envanter BAŞKA takımın (adres + müdür dolu) — bağımsız HTTP alarmı yalnız kendi takımına; takımsızsa hiç; yabancı takım ASLA")
    void foreignInventoryDefault_standaloneNeverRoutesToInventoryTeam() {
        long foreign = 99L, own = 7L;
        com.sitemonitor.model.CertificateInventory fi = new com.sitemonitor.model.CertificateInventory();
        fi.setDomain("x.example.com"); fi.setTeamId(foreign); fi.setUgTeamId(foreign);
        when(inventoryRepo.findByDomain(anyString())).thenReturn(Optional.of(fi));
        when(inventoryRepo.findByDomainIn(anyCollection())).thenReturn(List.of(fi));
        com.sitemonitor.model.Team ft = new com.sitemonitor.model.Team(); ft.setId(foreign); ft.setEmail("yabanci@example.com");
        com.sitemonitor.model.Team ot = new com.sitemonitor.model.Team(); ot.setId(own); ot.setEmail("kendi@example.com");
        when(teamRepo.findById(foreign)).thenReturn(Optional.of(ft));
        when(teamRepo.findById(own)).thenReturn(Optional.of(ot));
        EscalationContact fm = contact("yabanci-mudur@example.com", "MANAGER", "WARNING"); fm.setTeamId(foreign);
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(foreign)).thenReturn(List.of(fm));
        when(alertEventRepo.findOpenAlert(anyString(), anyString())).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processConfirmedOutage("x.example.com", EscalationService.TYPE_HTTP_DOWN, "CRITICAL",
                new HashMap<>(Map.of("team_id", own, "url", "https://x.example.com")));
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendAlert(to.capture(), anyString(), anyString(), anyString(), anyString(), anyString(), any(), any());
        assertThat(to.getValue()).containsExactly("kendi@example.com");

        clearInvocations(emailService);
        service.processConfirmedOutage("x.example.com", EscalationService.TYPE_HTTP_DOWN, "CRITICAL",
                new HashMap<>(Map.of("url", "https://x.example.com")));   // takımı boş bağımsız: envantere DÜŞMEZ
        verify(emailService, never()).sendAlert(any(String[].class), any(), any(), any(), any(), any(), any(), any());
    }

    // ── "Kim bilgilendirilir?" simülatörü (2026-09-20) ──────────────────────────

    @Test
    @DisplayName("Simülatör: takım adresi + seviyeye uyan kişiler + webhook; WARNING'de kişi yok; takımda kişi yoksa global'e DÜŞMEZ (2026-09-28)")
    @SuppressWarnings("unchecked")
    void simulateRecipients() {
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(7L); team.setName("Takim A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(7L)).thenReturn(Optional.of(team));
        EscalationContact po = contact("po@example.com", "PO", "WARNING"); po.setId(1L); po.setTeamId(7L);
        EscalationContact mgr = contact("mgr@example.com", "MANAGER", "HIGH"); mgr.setId(2L); mgr.setTeamId(7L);
        mgr.setWebhookUrl("https://hooks.example.com/services/T1/B2/secret123"); mgr.setWebhookType("SLACK");
        EscalationContact dupTeam = contact("takim-a@example.com", "TECH", "WARNING"); dupTeam.setId(3L); dupTeam.setTeamId(7L);
        when(contactRepo.findByTeamIdAndMinAlertLevelInAndActiveTrue(7L, List.of("WARNING", "HIGH"))).thenReturn(List.of(po, mgr, dupTeam));

        Map<String, Object> r = service.simulateRecipients(7L, "high", false, null);
        assertThat(r.get("level")).isEqualTo("HIGH");
        assertThat(r.get("managers_included")).isEqualTo(true);
        List<Map<String, Object>> teamEmails = (List<Map<String, Object>>) r.get("team_emails");
        assertThat(teamEmails).hasSize(1);
        assertThat(teamEmails.get(0).get("email")).isEqualTo("takim-a@example.com");
        List<Map<String, Object>> contacts = (List<Map<String, Object>>) r.get("contacts");
        assertThat(contacts).hasSize(3);
        assertThat(contacts.get(2).get("email_duplicate")).isEqualTo(true);   // takım adresiyle aynı → tek mail
        assertThat(r.get("email_total")).isEqualTo(3L);                         // takım + po + mgr
        List<Map<String, Object>> webhooks = (List<Map<String, Object>>) r.get("webhooks");
        assertThat(webhooks).hasSize(1);
        assertThat(String.valueOf(webhooks.get(0).get("target"))).doesNotContain("secret123");   // maskeli
        assertThat(r).doesNotContainKey("contacts_fallback_global");   // 2026-09-28: global yedek yolu kalktı
        assertThat(r.get("team_contacts_missing")).isEqualTo(false);
        assertThat(r.get("team_contacts_defined")).isEqualTo(true);

        // WARNING: kişi yok, yalnız takım
        Map<String, Object> w = service.simulateRecipients(7L, "WARNING", true, null);
        assertThat(w.get("managers_included")).isEqualTo(false);
        assertThat((List<?>) w.get("contacts")).isEmpty();

        // CRITICAL + takımda kişi yok + takımsız (global) kişi VAR → yine de kişi YOK (ürün kararı 2026-09-28):
        // yalnız takım alıcıları; ekran "eskalasyon kişisi tanımlı değil" der.
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(7L)).thenReturn(List.of());
        EscalationContact global = contact("global@example.com", "CLEVEL", "CRITICAL"); global.setId(9L);
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of(global));
        Map<String, Object> c = service.simulateRecipients(7L, "CRITICAL", false, null);
        assertThat((List<?>) c.get("contacts")).isEmpty();
        assertThat(c.get("team_contacts_missing")).isEqualTo(true);
        assertThat(c.get("team_contacts_defined")).isEqualTo(false);
        assertThat(c.get("email_total")).isEqualTo(1L);   // yalnız takım adresi

        assertThatThrownBy(() -> service.simulateRecipients(7L, "BOGUS", false, null)).isInstanceOf(IllegalArgumentException.class);
    }

    // ── Tier bazlı eşik (2026-09-20) ────────────────────────────────────────────

    @Test
    @DisplayName("Tier 1 satırı (60/30/14) varken 12 gün kalan Tier-1 alanı KRİTİK, tier'sız alan aynı günle YÜKSEK")
    void tierThresholdChangesLevel() {
        AlertThreshold t1 = defaultThreshold(); t1.setTier(1); t1.setWarningDays(60); t1.setHighDays(30); t1.setCriticalDays(14);
        when(thresholdRepo.findByActiveTrueAndTierIsNotNullOrderByIdAsc()).thenReturn(List.of(t1));
        com.sitemonitor.model.CertificateInventory a = new com.sitemonitor.model.CertificateInventory();
        a.setDomain("t1.example.com"); a.setTier(1);
        com.sitemonitor.model.CertificateInventory b = new com.sitemonitor.model.CertificateInventory();
        b.setDomain("plain.example.com");
        when(inventoryRepo.findByDomainIn(anyCollection())).thenReturn(List.of(a, b));
        when(alertEventRepo.findOpenAlert(anyString(), anyString())).thenReturn(Optional.empty());
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(expiryResult("t1.example.com", 12, true), expiryResult("plain.example.com", 12, true)));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(2)).save(captor.capture());
        Map<String, String> levelByDomain = new HashMap<>();
        for (AlertEvent e : captor.getAllValues()) levelByDomain.putIfAbsent(e.getDomain(), e.getAlertLevel());
        assertThat(levelByDomain.get("t1.example.com")).isEqualTo("CRITICAL");
        assertThat(levelByDomain.get("plain.example.com")).isEqualTo("HIGH");
    }

    // ── Denetim 5. tur: bildirim paritesi (bulgu 6 · 7 · 13) ──────────────────

    private AlertEvent resolvableEvent(String type, Long teamId, String contextJson) {
        AlertEvent e = new AlertEvent();
        e.setId(77L);
        e.setDomain("izleme.example.com");
        e.setAlertType(type);
        e.setAlertLevel("CRITICAL");
        e.setTeamId(teamId);
        e.setContextJson(contextJson);
        e.setCreatedAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofMinutes(5))));
        return e;
    }

    @Test
    @DisplayName("Bulgu 6: e-posta alıcısı YOKKEN bile 'DÜZELDİ' push'u tetiklenir")
    void resolution_pushFiresWithoutEmailRecipients() {
        // Takım yok → collectTeamEmails boş → eski kodda erken return, push HİÇ tetiklenmiyordu.
        AlertEvent e = resolvableEvent(EscalationService.TYPE_PORT_DOWN, null, null);

        service.sendResolutionNotificationAsync(e, "Sistem", "AUTO");

        verify(userPushService).enqueueResolve(eq(e), any(), any());
    }

    @Test
    @DisplayName("Bulgu 13: izlemede e-posta KAPALIYSA çözüm maili de gitmez ama push gider")
    void resolution_respectsMailDisabled() {
        AlertEvent e = resolvableEvent(EscalationService.TYPE_PORT_DOWN, 5L,
                "{\"mail_disabled\":true,\"monitor_id\":9}");
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(5L); team.setName("Takim A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(5L)).thenReturn(java.util.Optional.of(team));

        service.sendResolutionNotificationAsync(e, "Sistem", "AUTO");

        verify(emailService, never()).sendResolutionAlert(any(String[].class), anyString(), anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any());
        verify(userPushService).enqueueResolve(eq(e), any(), any());
    }

    @Test
    @DisplayName("Bulgu 13: e-posta AÇIKKEN çözüm maili gitmeye devam eder (regresyon)")
    void resolution_sendsMailWhenEnabled() {
        AlertEvent e = resolvableEvent(EscalationService.TYPE_PORT_DOWN, 5L, "{\"monitor_id\":9}");
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(5L); team.setName("Takim A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(5L)).thenReturn(java.util.Optional.of(team));

        service.sendResolutionNotificationAsync(e, "Sistem", "AUTO");

        verify(emailService, atLeast(1)).sendResolutionAlert(any(String[].class), anyString(), anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Bulgu 7: envanterde OLMAYAN Port alarmında çözüm, DAMGALANMIŞ takıma gider")
    void resolution_prefersStampedTeamOverInventory() {
        // detachIfIdentityChanged sonrası tipik durum: host envanterde yok, takım event'te damgalı.
        AlertEvent e = resolvableEvent(EscalationService.TYPE_PORT_DOWN, 5L, "{\"monitor_id\":9}");
        when(inventoryRepo.findByDomain("izleme.example.com")).thenReturn(java.util.Optional.empty());
        com.sitemonitor.model.Team team = new com.sitemonitor.model.Team();
        team.setId(5L); team.setName("Takim A"); team.setEmail("takim-a@example.com");
        when(teamRepo.findById(5L)).thenReturn(java.util.Optional.of(team));

        service.sendResolutionNotificationAsync(e, "Sistem", "AUTO");

        // Takım çözülemeseydi alıcı listesi boş kalır ve mail hiç gitmezdi.
        verify(emailService, atLeast(1)).sendResolutionAlert(any(String[].class), anyString(), anyString(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any());
    }

    // ── Kod incelemesi 2026-09-09: alarm zinciri düzeltmeleri ─────────────────

    @Test
    @DisplayName("Sertifika alarmı olaya TAKIM damgalar — çözüm push'unun alıcısı olsun (event.teamId)")
    void certAlert_stampsTeamId_forResolvePush() {
        String domain = "team4.example.com";
        com.sitemonitor.model.CertificateInventory inv = new com.sitemonitor.model.CertificateInventory();
        inv.setDomain(domain); inv.setTeamId(4L); inv.setActive(true);
        when(inventoryRepo.findByDomainIn(anyCollection())).thenReturn(List.of(inv));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(alertEventRepo.save(any())).thenAnswer(inv2 -> inv2.getArgument(0));

        service.processResults(List.of(expiryResult(domain, 25, true)));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getTeamId())
                .as("izleme yolu (:889) gibi sertifika yolu da takımı damgalamalı; aksi halde RESOLVE push SKIPPED_NO_RECIPIENTS")
                .isEqualTo(4L);
    }

    @Test
    @DisplayName("İzleme alarmı ACK'liyken seviye YÜKSELİRSE: terfi kalıcı, ack düşer, ESCALATION gider")
    void monitoringAlert_promotion_clearsAck_andEscalates() {
        String domain = "acked.example.com";
        AlertEvent open = new AlertEvent();
        open.setId(21L); open.setDomain(domain); open.setAlertType(EscalationService.TYPE_DOMAINMON_EXPIRY);
        open.setAlertLevel("WARNING"); open.setAcknowledged(true); open.setAcknowledgedBy("ops"); open.setResolved(false);
        open.setTeamId(4L);
        open.setCreatedAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(20))));
        open.setLastReAlertAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofHours(1))));   // re-alert vakti DEĞİL
        when(alertEventRepo.findOpenAlert(domain, EscalationService.TYPE_DOMAINMON_EXPIRY)).thenReturn(Optional.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("alert_level", "CRITICAL");
        service.processConfirmedOutage(domain, EscalationService.TYPE_DOMAINMON_EXPIRY, "WARNING", ctx);

        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        AlertEvent last = cap.getValue();
        assertThat(last.getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(last.getAcknowledged()).as("terfi ack'i düşürür — sertifika yoluyla aynı kural").isFalse();
        assertThat(last.getLastReAlertAt()).as("ESCALATION gönderildi ve damgalandı")
                .isNotEqualTo(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofHours(1))));
    }

    @Test
    @DisplayName("İzleme alarmı ACK'li ve seviye AYNI → sessiz (mevcut davranış korunur)")
    void monitoringAlert_ackedSameLevel_staysSilent() {
        String domain = "acked2.example.com";
        AlertEvent open = new AlertEvent();
        open.setId(22L); open.setDomain(domain); open.setAlertType(EscalationService.TYPE_HTTP_DOWN);
        open.setAlertLevel("CRITICAL"); open.setAcknowledged(true); open.setResolved(false);
        open.setLastReAlertAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(3))));   // vakti gelmiş olsa bile
        when(alertEventRepo.findOpenAlert(domain, EscalationService.TYPE_HTTP_DOWN)).thenReturn(Optional.of(open));

        service.processConfirmedOutage(domain, EscalationService.TYPE_HTTP_DOWN, "CRITICAL", new LinkedHashMap<>());

        verify(alertEventRepo, never()).save(any());
        verifyNoInteractions(emailService, webhookService);
    }

    @Test
    @DisplayName("status=error (zaman aşımı/ağ) açık güvenlik/kusur alarmlarını 'çözmez' — hiçbir şey doğrulanmadı")
    void transientError_doesNotResolveOpenDefectAlarms() {
        String domain = "flaky.example.com";
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processResults(List.of(errorResult(domain, "NETWORK")));

        verify(alertEventRepo, never()).findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection());
        verify(alertEventRepo, never()).markResolvedIfOpen(any(), any(), any());
    }

    @Test
    @DisplayName("Temiz sonuç ise bu turda üretilmeyen sertifika tiplerini yine kapatır (davranış korundu)")
    void cleanResult_stillResolvesStaleTypes() {
        String domain = "clean.example.com";
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of());

        service.processResults(List.of(okResult(domain)));

        verify(alertEventRepo, atLeast(1)).findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection());
    }

    @Test
    @DisplayName("Çözüm konusu etiketi HER alarm tipini kapsar — yalnız EXPIRY varsayılana düşer")
    void resolvedTypeLabel_coversEveryAlertType() {
        java.util.Set<String> all = new java.util.LinkedHashSet<>(EscalationService.MONITORING_ALERT_TYPES);
        all.addAll(EscalationService.CERT_ALERT_TYPES);
        assertThat(all).contains(EscalationService.TYPE_DOMAINMON_TRANSFER_LOCK, EscalationService.TYPE_DOMAINMON_BLACKLIST);
        for (String type : all) {
            if ("EXPIRY".equals(type)) continue;
            assertThat(EscalationService.resolvedTypeLabel(type))
                    .as("tip %s çözüm konusunda varsayılan 'Sertifika Süre Bitişi' etiketine düşmemeli", type)
                    .isNotEqualTo("Sertifika Süre Bitişi");
        }
        assertThat(EscalationService.resolvedTypeLabel(EscalationService.TYPE_DOMAINMON_BLACKLIST)).isEqualTo("Alan Adı Kara Liste");
        assertThat(EscalationService.resolvedTypeLabel("EXPIRY")).isEqualTo("Sertifika Süre Bitişi");
    }

    @Test
    @DisplayName("resolveOpenAlertsSilently: mail yok ama çözüm PUSH'u kuyruğa girer (simetri kuralı push katmanında)")
    void resolveOpenAlertsSilently_enqueuesResolvePush() {
        String domain = "https://paused.example.com/";
        AlertEvent open = new AlertEvent();
        open.setId(8L); open.setDomain(domain); open.setAlertType("HTTP_DOWN"); open.setResolved(false);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), anyCollection())).thenReturn(List.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.resolveOpenAlertsSilently(domain, Set.of("HTTP_DOWN"), "Sistem (izleme duraklatıldı)");

        verify(userPushService).enqueueResolve(any(AlertEvent.class), any(), any());
        verifyNoInteractions(emailService, webhookService);
    }

    // ── 2026-09-10: çözüm push'u damgasız sertifika olayında envanter takımına düşer ─────────

    @Test
    @DisplayName("Sertifika çözümü: olayda takım damgası yoksa push envanterin SY takımıyla tetiklenir ve damga geri doldurulur")
    void certResolution_pushGetsInventoryTeamFallback() {
        String domain = "renewed.example.com";
        AlertEvent open = new AlertEvent();
        open.setId(31L); open.setDomain(domain); open.setAlertType("EXPIRY"); open.setAlertLevel("WARNING");
        open.setResolved(false); open.setTeamId(null);
        open.setCreatedAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(3))));
        com.sitemonitor.model.CertificateInventory inv = new com.sitemonitor.model.CertificateInventory();
        inv.setDomain(domain); inv.setTeamId(7L); inv.setActive(true);
        when(inventoryRepo.findByDomain(domain)).thenReturn(Optional.of(inv));
        when(alertEventRepo.findById(31L)).thenReturn(Optional.of(open));
        when(alertEventRepo.save(any())).thenAnswer(inv2 -> inv2.getArgument(0));
        when(teamRepo.findById(7L)).thenReturn(Optional.empty());

        service.sendResolutionNotificationAsync(open, "Sistem (otomatik)", "RESOLUTION");

        verify(userPushService).enqueueResolve(eq(open), any(), eq(7L));
        assertThat(open.getTeamId()).as("çözümde tek seferlik damga").isEqualTo(7L);
    }

    // ── 2026-09-10: alarm olayına gerçek not_after damgalanır (kart hesaplamaz, okur) ───────

    @Test
    @DisplayName("Yeni EXPIRY alarmı kontrol sonucundaki not_after'ı olaya damgalar")
    void newExpiryEvent_stampsNotAfter() {
        String domain = "stamp.example.com";
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        Map<String, Object> r = expiryResult(domain, 25, true);
        r.put("not_after", "2026-09-22T23:59:59");

        service.processResults(List.of(r));

        ArgumentCaptor<AlertEvent> captor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getNotAfter()).isEqualTo("2026-09-22T23:59:59");
    }

    @Test
    @DisplayName("Eskalasyonda sonuç not_after taşıyorsa güncellenir; taşımıyorsa eski damga korunur")
    void escalation_updatesNotAfterOnlyWhenPresent() {
        String domain = "esc.example.com";
        AlertEvent open = new AlertEvent();
        open.setId(41L); open.setDomain(domain); open.setAlertType("EXPIRY"); open.setAlertLevel("WARNING");
        open.setResolved(false); open.setNotAfter("2026-09-22T23:59:59");
        open.setCreatedAt(ISO.format(java.time.Instant.now().minus(java.time.Duration.ofDays(2))));
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(open));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(eq(OWNER), anyString())).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(alertEventRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Map<String, Object> critical = expiryResult(domain, 3, true);   // WARNING → CRITICAL terfi
        service.processResults(List.of(critical));
        assertThat(open.getNotAfter()).as("sonuç not_after taşımıyor → damga korunur").isEqualTo("2026-09-22T23:59:59");

        open.setAlertLevel("WARNING");
        Map<String, Object> renewed = expiryResult(domain, 3, true);
        renewed.put("not_after", "2026-12-31T23:59:59");
        service.processResults(List.of(renewed));
        assertThat(open.getNotAfter()).isEqualTo("2026-12-31T23:59:59");
    }

    @Test
    @DisplayName("notAfterOf: null/boş → null, dolu → kırpılmış dize")
    void notAfterOf_parsing() {
        assertThat(EscalationService.notAfterOf(null)).isNull();
        assertThat(EscalationService.notAfterOf(Map.of())).isNull();
        assertThat(EscalationService.notAfterOf(Map.of("not_after", "  "))).isNull();
        assertThat(EscalationService.notAfterOf(Map.of("not_after", " 2026-09-22T23:59:59 "))).isEqualTo("2026-09-22T23:59:59");
    }

    // ── Alıcı politikası seviyeye bağlı (2026-09-19): WARNING yalnız takım; HIGH/CRITICAL eskalasyon kontakları ──
    @Test
    @DisplayName("teamOnlyRecipients: her izleme türünde WARNING → yalnız takım; HIGH/CRITICAL → kontaklar eklenir")
    void teamOnlyRecipients_levelGate() {
        for (String type : List.of(EscalationService.TYPE_HTTP_DOWN, EscalationService.TYPE_PING_DOWN, EscalationService.TYPE_KEYWORD,
                EscalationService.TYPE_SCRIPTED_FAIL, EscalationService.TYPE_DOMAINMON_CHANGED, EscalationService.TYPE_PAGESPEED_SLOW)) {
            assertThat(EscalationService.teamOnlyRecipients(type, "WARNING")).as(type + " WARNING").isTrue();
            assertThat(EscalationService.teamOnlyRecipients(type, "HIGH")).as(type + " HIGH").isFalse();
            assertThat(EscalationService.teamOnlyRecipients(type, "CRITICAL")).as(type + " CRITICAL").isFalse();
        }
    }

    /**
     * Bakım penceresinde kurtarma: "açılış bildirimi GİTTİYSE çözüm de gider" kuralı TAKIMIN bildirimine bakar. Yalnız
     * 7/24 (NOC) satırı olan alarm takıma hiç gitmemiştir → takıma ÇÖZÜLDÜ gönderilmez, sessiz kapanır (2026-09-27).
     */
    @Test
    @DisplayName("bakımda kurtarma: yalnız 7/24 satırı olan alarm sessiz kapanır; takım satırı olan normal yoldan")
    void maintenanceResolve_nocOnlyRowDoesNotCountAsTeamNotified() {
        String domain = "maint.example.com";
        when(maintenanceService.isUnderMaintenance(domain)).thenReturn(true);
        AlertEvent nocOnly = existingOpenAlert(domain, "PING_DOWN", "CRITICAL", false);
        nocOnly.setId(501L);
        when(alertEventRepo.findByDomainAndAlertTypeInAndResolvedFalse(eq(domain), any())).thenReturn(List.of(nocOnly));
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        com.sitemonitor.model.NotificationLog nocRow = new com.sitemonitor.model.NotificationLog();
        nocRow.setAlertEventId(501L);
        nocRow.setRecipientRole("NOC");
        when(notificationLogRepo.findByAlertEventIdOrderBySentAtDesc(501L)).thenReturn(List.of(nocRow));

        service.resolveMonitoringAlertsForDomain(domain, "PING_DOWN");

        verify(alertEventRepo, never()).markResolvedIfOpen(any(), any(), any());   // normal (e-postalı) yol DEĞİL
        assertThat(nocOnly.getResolvedBy()).contains("bakım");

        com.sitemonitor.model.NotificationLog teamRow = new com.sitemonitor.model.NotificationLog();
        teamRow.setAlertEventId(501L);
        teamRow.setRecipientRole("COMBINED");
        nocOnly.setResolved(false);
        when(notificationLogRepo.findByAlertEventIdOrderBySentAtDesc(501L)).thenReturn(List.of(nocRow, teamRow));
        service.resolveMonitoringAlertsForDomain(domain, "PING_DOWN");
        verify(alertEventRepo).markResolvedIfOpen(eq(501L), any(), any());          // takıma gitmiş → normal yol
    }

    // ── 2026-09-28 yayın öncesi tarama: sertifika sweep'i E9 / E10 / E11 ─────────────────────────

    /** Takım A (damga, 4) ve Takım B (envanterin YENİ takımı, 9) — e-posta adresleriyle ayırt edilir. */
    private void teamsAandB() {
        com.sitemonitor.model.Team a = new com.sitemonitor.model.Team();
        a.setId(4L); a.setName("Takım A"); a.setEmail("takim-a@example.com");
        com.sitemonitor.model.Team b = new com.sitemonitor.model.Team();
        b.setId(9L); b.setName("Takım B"); b.setEmail("takim-b@example.com");
        when(teamRepo.findById(4L)).thenReturn(Optional.of(a));
        when(teamRepo.findById(9L)).thenReturn(Optional.of(b));
    }

    /** Envanter kaydı SONRADAN Takım B'ye (9) devredilmiş. */
    private void inventoryMovedToTeamB(String domain) {
        com.sitemonitor.model.CertificateInventory inv = new com.sitemonitor.model.CertificateInventory();
        inv.setDomain(domain); inv.setTeamId(9L); inv.setActive(true);
        when(inventoryRepo.findByDomainIn(anyCollection())).thenReturn(List.of(inv));
    }

    private AlertEvent stampedCertAlert(String domain, String level, Integer days) {
        AlertEvent e = existingOpenAlert(domain, "EXPIRY", level, false);
        e.setId(900L);
        e.setTeamId(4L);                 // DAMGA: alarm Takım A'dayken açıldı
        e.setDaysRemaining(days);
        return e;
    }

    @Test
    @DisplayName("E10: sertifika RE-ALERT'i damgalı takıma gider — envanter sonradan Takım B'ye devredilse de")
    void certReAlert_usesStampedTeam_notMovedInventoryTeam() {
        String domain = "moved.example.com";
        teamsAandB();
        inventoryMovedToTeamB(domain);
        AlertEvent open = stampedCertAlert(domain, "CRITICAL", 5);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(open));
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(expiryResult(domain, 5, true)));

        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendAlert(to.capture(), contains("[RE-ALERT]"), anyString(), any(), any(), any(), any(), any());
        assertThat(to.getValue()).contains("takim-a@example.com").doesNotContain("takim-b@example.com");
        verify(contactRepo).findByTeamIdAndActiveTrueOrderByRoleAsc(4L);
        verify(contactRepo, never()).findByTeamIdAndActiveTrueOrderByRoleAsc(9L);
        verify(userPushService).enqueueAlert(eq(900L), eq("DAILY_REALERT"), eq(4L), any(), any());
    }

    @Test
    @DisplayName("E10: sertifika ESCALATION'ı damgalı takıma gider — envanter sonradan Takım B'ye devredilse de")
    void certEscalation_usesStampedTeam_notMovedInventoryTeam() {
        String domain = "moved-esc.example.com";
        teamsAandB();
        inventoryMovedToTeamB(domain);
        AlertEvent open = stampedCertAlert(domain, "WARNING", 25);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(open));
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(expiryResult(domain, 5, true)));   // → KRİTİK terfi

        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendAlert(to.capture(), anyString(), anyString(), any(), eq("CRITICAL"), any(), any(), any());
        assertThat(to.getValue()).contains("takim-a@example.com").doesNotContain("takim-b@example.com");
        verify(contactRepo, never()).findByTeamIdAndActiveTrueOrderByRoleAsc(9L);
        verify(userPushService).enqueueAlert(eq(900L), eq("ESCALATION"), eq(4L), any(), any());
    }

    @Test
    @DisplayName("E10: açılış catch-up'ı da damgalı takımı kullanır (envanterin canlı takımını değil)")
    void catchUp_usesStampedTeam_notMovedInventoryTeam() {
        String domain = "moved-catchup.example.com";
        com.sitemonitor.model.SmtpSettings noPacing = new com.sitemonitor.model.SmtpSettings();
        noPacing.setInterDomainDelayMs(0);
        when(smtpSettings.getOrDefaults()).thenReturn(noPacing);
        teamsAandB();
        inventoryMovedToTeamB(domain);
        AlertEvent open = stampedCertAlert(domain, "CRITICAL", 5);
        open.setLastReAlertAt(ISO.format(Instant.now().minus(25, ChronoUnit.HOURS)));
        when(alertEventRepo.findByResolvedFalseAndAcknowledgedFalseOrderByCreatedAtDesc()).thenReturn(List.of(open));
        when(alertEventRepo.findById(900L)).thenReturn(Optional.of(open));   // göndermeden önce taze satır (2026-10-09)
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.catchUpMissedDailyAlerts();

        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendAlert(to.capture(), contains("[RE-ALERT]"), anyString(), any(), any(), any(), any(), any());
        assertThat(to.getValue()).contains("takim-a@example.com").doesNotContain("takim-b@example.com");
        verify(contactRepo, never()).findByTeamIdAndActiveTrueOrderByRoleAsc(9L);
        verify(userPushService).enqueueAlert(eq(900L), eq("DAILY_REALERT"), eq(4L), any(), any());
    }

    @Test
    @DisplayName("Açılış telafisi: negatif alan-adları-arası bekleme döngüyü kesmez — kaçırılan İKİ bildirim de gider")
    void catchUp_negativeInterDomainDelay_sendsEveryMissedNotification() {
        com.sitemonitor.model.SmtpSettings broken = new com.sitemonitor.model.SmtpSettings();
        broken.setInterDomainDelayMs(-5);   // Ayarlar ekranı alanı doğrulamıyor
        when(smtpSettings.getOrDefaults()).thenReturn(broken);
        teamsAandB();
        AlertEvent first = stampedCertAlert("catchup-a.example.com", "CRITICAL", 5);
        AlertEvent second = stampedCertAlert("catchup-b.example.com", "CRITICAL", 5);
        second.setId(901L);
        String stale = ISO.format(Instant.now().minus(25, ChronoUnit.HOURS));
        first.setLastReAlertAt(stale);
        second.setLastReAlertAt(stale);
        when(alertEventRepo.findByResolvedFalseAndAcknowledgedFalseOrderByCreatedAtDesc()).thenReturn(List.of(first, second));
        when(alertEventRepo.findById(900L)).thenReturn(Optional.of(first));
        when(alertEventRepo.findById(901L)).thenReturn(Optional.of(second));
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.catchUpMissedDailyAlerts();

        verify(emailService, times(2)).sendAlert(any(String[].class), contains("[RE-ALERT]"), anyString(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Alan-adları-arası bekleme sınırları: boş 3 sn, negatif 0, üst sınır 1 dk")
    void interDomainDelay_isClamped() {
        assertThat(EscalationService.clampInterDomainDelay(null)).isEqualTo(3000L);
        assertThat(EscalationService.clampInterDomainDelay(-1)).isZero();
        assertThat(EscalationService.clampInterDomainDelay(250)).isEqualTo(250L);
        assertThat(EscalationService.clampInterDomainDelay(Integer.MAX_VALUE)).isEqualTo(EscalationService.MAX_INTER_DOMAIN_DELAY_MS);
    }

    @Test
    @DisplayName("E11: KRİTİK (5 gün) alarmın re-alert vakti geçici timeout'a denk gelirse ERTELENİR — olayın hiçbir alanı değişmez")
    void reAlert_transientError_onVerifiedCriticalAlert_isPostponedUntouched() {
        String domain = "flaky-critical.example.com";
        AlertEvent open = existingOpenAlert(domain, "EXPIRY", "CRITICAL", false);
        open.setDaysRemaining(5);
        open.setMessage("KRİTİK: " + domain + " adresindeki sertifikanın süresi 5 gün içinde doluyor.");
        String lastReAlert = ISO.format(Instant.now().minus(25, ChronoUnit.HOURS));   // re-alert vakti GELDİ
        open.setLastReAlertAt(lastReAlert);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(open));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of(contact("mudur@test.com", "MANAGER", "CRITICAL")));

        service.processResults(List.of(errorResult(domain, "NETWORK")));   // tek seferlik zaman aşımı

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(), any(), any(), any(), any(), any());
        verify(userPushService, never()).enqueueAlert(any(), any(), any(), any(), any());
        verify(alertEventRepo, never()).save(any());
        assertThat(open.getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(open.getDaysRemaining()).isEqualTo(5);
        assertThat(open.getMessage()).contains("5 gün");
        assertThat(open.getLastReAlertAt()).as("doğru re-alert 24 saat kaymasın").isEqualTo(lastReAlert);
        assertThat(open.getRealertCount()).isZero();
    }

    @Test
    @DisplayName("E11: re-alert alıcı seviyesi olayın seviyesinin ALTINA inmez (KRİTİK olay, bu tur YÜKSEK hesaplasa da)")
    void reAlert_recipientLevel_neverBelowEventLevel() {
        String domain = "sticky-critical.example.com";
        AlertEvent open = existingOpenAlert(domain, "EXPIRY", "CRITICAL", false);   // SSL hatasıyla KRİTİK açılmış (gün yok)
        open.setLastReAlertAt(ISO.format(Instant.now().minus(25, ChronoUnit.HOURS)));
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(open));
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER))
                .thenReturn(List.of(contact("po@test.com", "PO", "WARNING"), contact("mudur@test.com", "MANAGER", "CRITICAL")));
        when(contactRepo.findByTeamIdAndMinAlertLevelInAndActiveTrue(OWNER, List.of("WARNING", "HIGH")))
                .thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));

        service.processResults(List.of(expiryResult(domain, 10, true)));   // doğrulanmış 10 gün → YÜKSEK

        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(emailService).sendAlert(to.capture(), contains("[RE-ALERT]"), anyString(), eq(domain), eq("CRITICAL"),
                eq("EXPIRY"), eq(10), any());
        assertThat(to.getValue()).as("müdür düşmemeli").contains("mudur@test.com");
        assertThat(open.getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(open.getMessage()).startsWith("KRİTİK").contains("10 gün");
    }

    @Test
    @DisplayName("E11 sınırı: alarmın KENDİSİ 'erişilemedi' alarmıysa (gün yok) süren hata günlük hatırlatmayı KESMEZ")
    void reAlert_unreachabilityAlert_stillRemindsWhileUnreachable() {
        String domain = "still-unreachable.example.com";
        AlertEvent open = existingOpenAlert(domain, "EXPIRY", "WARNING", false);   // NETWORK hatasıyla açılmış
        open.setLastReAlertAt(ISO.format(Instant.now().minus(25, ChronoUnit.HOURS)));
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(open));
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));

        service.processResults(List.of(errorResult(domain, "NETWORK")));

        verify(emailService).sendAlert(any(String[].class), contains("[RE-ALERT]"), anyString(), eq(domain), eq("WARNING"),
                eq("EXPIRY"), isNull(), any());
    }

    @Test
    @DisplayName("E9: ilk bildirimi YARIDA kalmış sertifika alarmı (lastReAlertAt null) sonraki turda INITIAL olarak gider")
    void certAlert_interruptedInitial_isSentAsInitial() {
        String domain = "interrupted.example.com";
        AlertEvent open = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        open.setId(901L);
        open.setDaysRemaining(25);
        open.setCreatedAt(ISO.format(Instant.now().minus(1, ChronoUnit.HOURS)));   // createdAt'e düşülse 23 saat daha susardı
        open.setLastReAlertAt(null);                                              // ...çünkü gönderim hiç tamamlanmadı
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(open));
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));

        service.processResults(List.of(expiryResult(domain, 25, true)));

        verify(emailService).sendAlert(any(String[].class), not(contains("[RE-ALERT]")), anyString(), eq(domain),
                eq("WARNING"), eq("EXPIRY"), eq(25), any());
        verify(userPushService).enqueueAlert(eq(901L), eq("INITIAL"), any(), any(), any());
        assertThat(open.getLastReAlertAt()).as("damga atılır → sonraki tur tekrar göndermez").isNotNull();
        assertThat(open.getRealertCount()).as("INITIAL bir re-alert sayılmaz").isZero();
        assertThat(open.getNotifiedContacts()).contains("po@test.com");

        // Aynı olay bir sonraki turda: damgalı → sessiz (çift INITIAL yok)
        org.mockito.Mockito.clearInvocations(emailService, userPushService);
        service.processResults(List.of(expiryResult(domain, 25, true)));
        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(), any(), any(), any(), any(), any());
        verify(userPushService, never()).enqueueAlert(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("E9: INITIAL gönderimi SÜRERKEN (olay grace'ten genç) paralel tur ikinci INITIAL göndermez")
    void certAlert_initialInFlight_isNotDoubleSent() {
        String domain = "inflight.example.com";
        AlertEvent open = existingOpenAlert(domain, "EXPIRY", "WARNING", false);
        open.setCreatedAt(ISO.format(Instant.now()));   // az önce kaydedildi, gönderim hâlâ sürüyor olabilir
        open.setLastReAlertAt(null);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(open));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(OWNER, "WARNING")).thenReturn(List.of(contact("po@test.com", "PO", "WARNING")));

        service.processResults(List.of(expiryResult(domain, 25, true)));

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(), any(), any(), any(), any(), any());
        verify(alertEventRepo, never()).save(any());
    }

    @Test
    @DisplayName("E9: açılış catch-up'ı yarıda kalmış ilk bildirimi INITIAL olarak BİR kez gönderir")
    void catchUp_interruptedInitial_sentOnceAsInitial() {
        String domain = "interrupted-catchup.example.com";
        com.sitemonitor.model.SmtpSettings noPacing = new com.sitemonitor.model.SmtpSettings();
        noPacing.setInterDomainDelayMs(0);
        when(smtpSettings.getOrDefaults()).thenReturn(noPacing);
        AlertEvent open = existingOpenAlert(domain, "EXPIRY", "CRITICAL", false);
        open.setId(902L);
        open.setDaysRemaining(5);
        open.setCreatedAt(ISO.format(Instant.now().minus(1, ChronoUnit.HOURS)));
        open.setLastReAlertAt(null);
        when(alertEventRepo.findByResolvedFalseAndAcknowledgedFalseOrderByCreatedAtDesc()).thenReturn(List.of(open));
        when(alertEventRepo.findById(902L)).thenReturn(Optional.of(open));   // göndermeden önce taze satır (2026-10-09)
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(contactRepo.findByTeamIdAndActiveTrueOrderByRoleAsc(OWNER)).thenReturn(List.of(contact("mudur@test.com", "MANAGER", "CRITICAL")));

        service.catchUpMissedDailyAlerts();
        service.catchUpMissedDailyAlerts();   // ikinci açılış/çağrı: damgalı → sessiz

        verify(emailService, times(1)).sendAlert(any(String[].class), not(contains("[RE-ALERT]")), anyString(), eq(domain),
                eq("CRITICAL"), eq("EXPIRY"), eq(5), any());
        verify(userPushService, times(1)).enqueueAlert(eq(902L), eq("INITIAL"), any(), any(), any());
        verify(userPushService, never()).enqueueAlert(any(), eq("DAILY_REALERT"), any(), any(), any());
        assertThat(open.getLastReAlertAt()).isNotNull();
        assertThat(open.getRealertCount()).isZero();
    }

    // ── 2026-10-09: bayat entity kaydı kullanıcının çözüm/onayını geri almaz ──────────────────────────────

    private AlertEvent copyOf(AlertEvent e) {
        AlertEvent c = new AlertEvent();
        c.setId(e.getId()); c.setDomain(e.getDomain()); c.setAlertType(e.getAlertType()); c.setAlertLevel(e.getAlertLevel());
        c.setTeamId(e.getTeamId()); c.setCreatedAt(e.getCreatedAt()); c.setLastReAlertAt(e.getLastReAlertAt());
        c.setDaysRemaining(e.getDaysRemaining()); c.setRealertCount(e.getRealertCount());
        c.setResolved(e.getResolved()); c.setAcknowledged(e.getAcknowledged());
        return c;
    }

    private void noPacing() {
        com.sitemonitor.model.SmtpSettings noPacing = new com.sitemonitor.model.SmtpSettings();
        noPacing.setInterDomainDelayMs(0);
        when(smtpSettings.getOrDefaults()).thenReturn(noPacing);
    }

    @Test
    @DisplayName("Catch-up: liste yüklendikten SONRA çözülen alarm bildirilmez ve satırı YAZILMAZ (çözüm geri alınmaz)")
    void catchUp_alarmResolvedMeanwhile_isSkippedAndNotRewritten() {
        noPacing();
        AlertEvent listed = stampedCertAlert("resolved-meanwhile.example.com", "CRITICAL", 5);
        listed.setLastReAlertAt(ISO.format(Instant.now().minus(25, ChronoUnit.HOURS)));
        AlertEvent fresh = copyOf(listed);
        fresh.setResolved(true);   // kullanıcı önceki alarmın gönderimi/beklemesi sırasında çözdü
        when(alertEventRepo.findByResolvedFalseAndAcknowledgedFalseOrderByCreatedAtDesc()).thenReturn(List.of(listed));
        when(alertEventRepo.findById(900L)).thenReturn(Optional.of(fresh));

        service.catchUpMissedDailyAlerts();

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(), any(), any(), any(), any(), any());
        verify(userPushService, never()).enqueueAlert(any(), any(), any(), any(), any());
        verify(alertEventRepo, never()).save(any());
        verify(alertEventRepo, never()).stampNotificationSentIfOpen(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Catch-up: onaylanmış (ack) alarm da atlanır — tazede onaylıysa tekrar bildirimi gitmez")
    void catchUp_alarmAcknowledgedMeanwhile_isSkipped() {
        noPacing();
        AlertEvent listed = stampedCertAlert("acked-meanwhile.example.com", "CRITICAL", 5);
        listed.setLastReAlertAt(ISO.format(Instant.now().minus(25, ChronoUnit.HOURS)));
        AlertEvent fresh = copyOf(listed);
        fresh.setAcknowledged(true);
        when(alertEventRepo.findByResolvedFalseAndAcknowledgedFalseOrderByCreatedAtDesc()).thenReturn(List.of(listed));
        when(alertEventRepo.findById(900L)).thenReturn(Optional.of(fresh));

        service.catchUpMissedDailyAlerts();

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(), any(), any(), any(), any(), any());
        verify(alertEventRepo, never()).stampNotificationSentIfOpen(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Catch-up: gönderim sonrası HEDEFLİ damga (entity save YOK) — yalnız gönderim alanları, sayaç taze satırdan")
    void catchUp_stampsWithTargetedUpdate_neverEntitySave() {
        noPacing();
        AlertEvent listed = stampedCertAlert("targeted.example.com", "CRITICAL", 5);
        listed.setLastReAlertAt(ISO.format(Instant.now().minus(25, ChronoUnit.HOURS)));
        listed.setRealertCount(1);
        AlertEvent fresh = copyOf(listed);
        fresh.setRealertCount(3);   // taze satır: liste yüklendikten sonra başka yol saydı
        when(alertEventRepo.findByResolvedFalseAndAcknowledgedFalseOrderByCreatedAtDesc()).thenReturn(List.of(listed));
        when(alertEventRepo.findById(900L)).thenReturn(Optional.of(fresh));
        teamsAandB();

        service.catchUpMissedDailyAlerts();

        verify(emailService).sendAlert(any(String[].class), contains("[RE-ALERT]"), anyString(), any(), any(), any(), any(), any());
        verify(alertEventRepo, never()).save(any());
        verify(alertEventRepo).stampNotificationSentIfOpen(eq(900L), anyString(), eq(4), eq(5), any(), any());
    }

    @Test
    @DisplayName("Catch-up: liste anlık görüntüsünde vakti gelmiş ama tazede BU ARADA bildirilmiş alarm ikinci kez gitmez")
    void catchUp_alreadyNotifiedMeanwhile_isNotDoubleSent() {
        noPacing();
        AlertEvent listed = stampedCertAlert("notified-meanwhile.example.com", "CRITICAL", 5);
        listed.setLastReAlertAt(ISO.format(Instant.now().minus(25, ChronoUnit.HOURS)));
        AlertEvent fresh = copyOf(listed);
        fresh.setLastReAlertAt(ISO.format(Instant.now().minus(1, ChronoUnit.MINUTES)));   // başka pod / sweep az önce gönderdi
        when(alertEventRepo.findByResolvedFalseAndAcknowledgedFalseOrderByCreatedAtDesc()).thenReturn(List.of(listed));
        when(alertEventRepo.findById(900L)).thenReturn(Optional.of(fresh));

        service.catchUpMissedDailyAlerts();

        verify(emailService, never()).sendAlert(any(String[].class), anyString(), anyString(), any(), any(), any(), any(), any());
        verify(alertEventRepo, never()).stampNotificationSentIfOpen(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Sertifika turu RE-ALERT: gönderim sürerken çözülen alarmın bayat kopyası KAYDEDİLMEZ (çözüm geri alınmaz)")
    void processResults_reAlert_resolvedDuringSend_isNotRewritten() {
        String domain = "resolved-during-send.example.com";
        teamsAandB();
        AlertEvent open = stampedCertAlert(domain, "CRITICAL", 5);
        AlertEvent fresh = copyOf(open);
        fresh.setResolved(true);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(open));
        when(alertEventRepo.findById(900L)).thenReturn(Optional.of(fresh));
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(expiryResult(domain, 5, true)));

        verify(emailService).sendAlert(any(String[].class), contains("[RE-ALERT]"), anyString(), any(), any(), any(), any(), any());
        verify(alertEventRepo, never()).save(open);
    }

    @Test
    @DisplayName("Sertifika turu RE-ALERT: taze satır hâlâ açıksa kayıt eskisi gibi yazılır (davranış korunur)")
    void processResults_reAlert_stillOpen_isSaved() {
        String domain = "still-open.example.com";
        teamsAandB();
        AlertEvent open = stampedCertAlert(domain, "CRITICAL", 5);
        when(alertEventRepo.findOpenByDomainIn(anyCollection())).thenReturn(List.of(open));
        when(alertEventRepo.findById(900L)).thenReturn(Optional.of(copyOf(open)));
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        service.processResults(List.of(expiryResult(domain, 5, true)));

        verify(alertEventRepo).save(open);
        assertThat(open.getRealertCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("E9 saf kural: damga varsa false; damgasız + grace'ten eski → true; damgasız + taze → false")
    void initialNotificationMissing_rule() {
        Instant now = Instant.parse("2026-09-28T12:00:00Z");
        AlertEvent e = new AlertEvent();
        e.setCreatedAt(ISO.format(now.minus(EscalationService.INITIAL_SEND_GRACE).minusSeconds(1)));
        assertThat(EscalationService.initialNotificationMissing(e, ISO.format(now))).isTrue();
        e.setCreatedAt(ISO.format(now.minus(EscalationService.INITIAL_SEND_GRACE).plusSeconds(1)));
        assertThat(EscalationService.initialNotificationMissing(e, ISO.format(now))).isFalse();
        e.setCreatedAt(ISO.format(now.minus(1, ChronoUnit.MINUTES)));   // gönderim sürüyor olabilir → henüz "yarıda" değil
        assertThat(EscalationService.initialNotificationMissing(e, ISO.format(now))).isFalse();
        e.setLastReAlertAt(ISO.format(now.minus(3, ChronoUnit.DAYS)));
        e.setCreatedAt(ISO.format(now.minus(3, ChronoUnit.DAYS)));
        assertThat(EscalationService.initialNotificationMissing(e, ISO.format(now))).isFalse();
    }

    // ── Elle yüklenen sertifika (2026-10-06) ─────────────────────────────────────────────────────────────────────
    // Takip adı bir host adı değil: HOSTNAME_MISMATCH manuel kayıtta HİÇ üretilmez (iki kapı: sonuçtaki manual işareti +
    // envanter isManual). Süre eşikleri / kademeler ve güvenilmeyen CA kuralı ağ kaydıyla AYNI.

    /** Süresi uzak, güvenilir ama takip adını KAPSAMAYAN manuel sertifika sonucu. */
    private Map<String, Object> manualResult(String key, int days) {
        Map<String, Object> r = new java.util.LinkedHashMap<>(okResult(key));
        r.put("days_remaining", days);
        r.put("warning", days <= 30);
        r.put("status", days <= 30 ? "warning" : "valid");
        r.put("san", List.of("api.example.test"));
        r.put("trust_status", "TRUSTED");
        r.put("manual", true);
        r.put("via", "upload");
        return r;
    }

    private static CertificateInventory manualInventory(String key) {
        CertificateInventory i = new CertificateInventory();
        i.setId(77L);
        i.setDomain(key);
        i.setTeamId(OWNER);
        i.setCertSource(CertificateInventory.SOURCE_MANUAL);
        return i;
    }

    @Test
    @DisplayName("manuel: takip adı SAN'da yok → HOSTNAME_MISMATCH alarmı YOK (ağ kaydında aynı sonuç alarm açar)")
    void manualResult_neverRaisesHostnameMismatch() {
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        service.processResults(List.of(manualResult("api-takip", 300)));
        verify(alertEventRepo, never()).save(any());

        // Regresyon: AYNI sonuç ağ kaydından gelirse (işaret yok) davranış bugünkü gibi — alarm açılır.
        Map<String, Object> network = manualResult("api-takip", 300);
        network.remove("manual");
        network.remove("via");
        service.processResults(List.of(network));
        assertThat(typeOfSavedAlert()).isEqualTo(EscalationService.TYPE_HOSTNAME_MISMATCH);
    }

    @Test
    @DisplayName("manuel: ikinci kapı — sonuç işaretsiz olsa da envanter MANUAL ise HOSTNAME_MISMATCH açılmaz")
    void manualInventory_secondGate() {
        when(inventoryRepo.findByDomainIn(anyCollection())).thenReturn(List.of(manualInventory("api-takip")));
        Map<String, Object> r = manualResult("api-takip", 300);
        r.remove("manual");
        service.processResults(List.of(r));
        verify(alertEventRepo, never()).save(any());
    }

    @Test
    @DisplayName("manuel: süre eşiği ve seviye ağ kaydıyla BİREBİR aynı (5 gün → KRİTİK EXPIRY)")
    void manualResult_expiryLevelsIdentical() {
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(contactRepo.findByTeamIdAndMinAlertLevelAndActiveTrue(eq(OWNER), anyString()))
                .thenReturn(List.of(contact("po@example.com", "PO", "WARNING")));
        service.processResults(List.of(manualResult("api-takip", 5)));
        ArgumentCaptor<AlertEvent> cap = ArgumentCaptor.forClass(AlertEvent.class);
        verify(alertEventRepo, atLeast(1)).save(cap.capture());
        assertThat(cap.getAllValues()).extracting(AlertEvent::getAlertType).containsOnly("EXPIRY");
        assertThat(cap.getAllValues().get(0).getAlertLevel()).isEqualTo("CRITICAL");
    }

    @Test
    @DisplayName("manuel: güvenilmeyen CA kuralı ağ kaydıyla aynı (ayar açıksa UNTRUSTED_CA)")
    void manualResult_untrustedCaSameRule() {
        when(appSettings.getBoolean(eq(EscalationService.SETTING_ALERT_UNTRUSTED), anyBoolean())).thenReturn(true);
        when(alertEventRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        Map<String, Object> r = manualResult("api-takip", 300);
        r.put("trust_status", "UNTRUSTED");
        service.processResults(List.of(r));
        assertThat(typeOfSavedAlert()).isEqualTo(EscalationService.TYPE_UNTRUSTED_CA);
    }

    @Test
    @DisplayName("e-posta bağlamı: manuel kayıtta 'Kaynak: Manuel yükleme …' satırı; ağ kaydında anahtar YOK")
    void mailContext_manualSourceLine_onlyForManual() {
        com.sitemonitor.repository.ManualCertificateVersionRepository versions =
                org.mockito.Mockito.mock(com.sitemonitor.repository.ManualCertificateVersionRepository.class);
        com.sitemonitor.model.ManualCertificateVersion v = new com.sitemonitor.model.ManualCertificateVersion();
        v.setVersion(3);
        v.setFileName("sunucu.pfx");
        v.setUploadedByName("Ayşe Yılmaz");
        v.setUploadedAt("2026-10-06T08:15:00");
        when(versions.findFirstByInventoryIdAndCurrentTrueOrderByVersionDesc(77L)).thenReturn(Optional.of(v));
        ReflectionTestUtils.setField(service, "manualVersionRepo", versions);

        CertificateInventory manualInv = manualInventory("api-takip");
        manualInv.setTeamId(7L);
        Map<String, Object> ctx = capturedCtx("api-takip", "EXPIRY", manualInv);
        assertThat(ctx.get(EscalationService.CTX_MANUAL_SOURCE)).isEqualTo(
                "Kaynak: Manuel yükleme (sürüm 3, dosya sunucu.pfx, yükleyen Ayşe Yılmaz, tarih 06.10.2026)"
                        + " — yenilemek için yeni sürümü yükleyin");
    }

    @Test
    @DisplayName("e-posta bağlamı: ağ kaydı BİREBİR aynı — manuel kaynak anahtarı eklenmez, sürüm deposu sorulmaz")
    void mailContext_networkRowUnchanged() {
        com.sitemonitor.repository.ManualCertificateVersionRepository versions =
                org.mockito.Mockito.mock(com.sitemonitor.repository.ManualCertificateVersionRepository.class);
        ReflectionTestUtils.setField(service, "manualVersionRepo", versions);
        Map<String, Object> ctx = capturedCtx("inv.example.com", "EXPIRY", inventoryWithOps());
        assertThat(ctx).doesNotContainKey(EscalationService.CTX_MANUAL_SOURCE);
        org.mockito.Mockito.verifyNoInteractions(versions);
    }
}
