package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.UserPushDelivery;
import com.sitemonitor.repository.*;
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
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Sahiplenme bildirimi (İ1 madde 4, 2026-12-03): ayar VARSAYILAN KAPALI (kapalı = hiçbir sorgu, satır, push); açıkken
 * yalnız bu alarmın push'unu daha önce ALMIŞ diğer kişilere kısa push, sahiplenen hariç; not push'a girmez; tekilleştirme
 * {@code ACK:<onay anı>}; her karar (OFF hariç) TEK {@code notification_logs} satırı; aynı kişinin yeniden onayı yeni bildirim
 * üretmez.
 */
class AckNoticeTest {

    static final String ACK_AT = "2026-12-03T08:15:00";

    static AlertEvent acked(String by) {
        AlertEvent e = new AlertEvent();
        e.setId(77L);
        e.setTeamId(3L);
        e.setAlertType(EscalationService.TYPE_HTTP_DOWN);
        e.setAlertLevel("CRITICAL");
        e.setDomain("https://shop.example.com");
        e.setAcknowledged(true);
        e.setAcknowledgedBy(by);
        e.setAcknowledgedAt(ACK_AT);
        e.setAcknowledgedNote("gizli not: veritabanı parolası değişti");
        return e;
    }

    static UserPushDelivery sent(String user, String trigger, String status) {
        UserPushDelivery d = new UserPushDelivery();
        d.setUsername(user);
        d.setTrigger(trigger);
        d.setStatus(status);
        d.setAlertEventId(77L);
        return d;
    }

    // ── UserPushService.enqueueAck ─────────────────────────────────────────────────────────────────────────────────────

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
        final List<UserPushDelivery> store = new ArrayList<>();
        boolean noticeOn = true;
        boolean channelOn = true;

        @BeforeEach
        void setUp() {
            service = new UserPushService(appSettings, deliveryRepo, scopeRepo, resolver,
                    alertEventRepo, secretCipher, trustEvaluator, caAutoPinService);
            when(appSettings.getString(anyString(), any())).thenAnswer(i -> i.getArgument(1));
            when(appSettings.getBoolean(anyString(), any(Boolean.class))).thenAnswer(i -> {
                String k = i.getArgument(0);
                if (UserPushService.ACK_NOTICE_KEY.equals(k)) return noticeOn;
                if ("site.monitor.userpush.enabled".equals(k)) return channelOn;
                return i.getArgument(1);
            });
            when(appSettings.getInt(anyString(), any(Integer.class))).thenAnswer(i -> i.getArgument(1));
            when(appSettings.getCsv(anyString(), anyString())).thenReturn(List.of("1"));
            when(scopeRepo.findByScopeTypeAndScopeKey(anyString(), anyString())).thenReturn(Optional.empty());
            when(deliveryRepo.save(any())).thenAnswer(i -> { store.add(i.getArgument(0)); return i.getArgument(0); });
            when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());
            when(deliveryRepo.existsByAlertEventIdAndDedupeKeyAndUsername(anyLong(), anyString(), anyString())).thenReturn(false);
            when(deliveryRepo.countRecentForUser(anyString(), anyString())).thenReturn(0L);
        }

        private List<UserPushDelivery> ackRows() {
            return store.stream().filter(d -> UserPushService.TRIGGER_ACK.equals(d.getTrigger())).toList();
        }

        @Test
        @DisplayName("ayar KAPALI: OFF döner, hiçbir sorgu ve satır yok (bugünkü davranış)")
        void offDoesNothing() {
            noticeOn = false;
            UserPushService.AckNoticeOutcome o = service.enqueueAck(acked("Ali Veli"), "ali");
            assertThat(o.decision()).isEqualTo("OFF");
            verifyNoInteractions(deliveryRepo, resolver);
            assertThat(store).isEmpty();
        }

        @Test
        @DisplayName("yalnız alarmın push'unu ALMIŞ diğer kişiler; sahiplenen, başarısız / çözüm satırları ve sistem satırı hariç; not girmez")
        void onlyPriorRecipientsExceptAcker() {
            when(deliveryRepo.findByAlertEventIdOrderByIdAsc(77L)).thenReturn(List.of(
                    sent("ayse", "OPEN", "SENT"), sent("ali", "OPEN", "SENT"), sent("mehmet", "ESCALATION", "SENT"),
                    sent("zeynep", "OPEN", "FAILED"), sent("can", "RESOLVE", "SENT"), sent("-", "OPEN", "SENT"),
                    sent("ayse", "RE_ALERT", "SENT"), sent("eski", "ACK", "SENT")));
            when(resolver.resolveAckNotice(anyList(), anyString(), any())).thenAnswer(i -> {
                List<String> names = i.getArgument(0);
                return names.stream().map(n -> "mehmet".equals(n)
                        ? new UserPushRecipientResolver.Recipient(n, "Mehmet", "SKIPPED_USER_LEVEL")
                        : new UserPushRecipientResolver.Recipient(n, "Ayşe", null)).toList();
            });

            UserPushService.AckNoticeOutcome o = service.enqueueAck(acked("Ali Veli"), "ali");

            ArgumentCaptor<List<String>> names = ArgumentCaptor.forClass(List.class);
            verify(resolver).resolveAckNotice(names.capture(), eq("CRITICAL"), any());
            assertThat(names.getValue()).containsExactly("ayse", "mehmet");
            assertThat(o.decision()).isEqualTo("QUEUED");
            assertThat(o.queued()).isEqualTo(1);
            assertThat(o.skipped()).isEqualTo(1);
            List<UserPushDelivery> rows = ackRows();
            assertThat(rows).extracting(UserPushDelivery::getUsername).containsExactly("ayse", "mehmet");
            assertThat(rows).allSatisfy(r -> {
                assertThat(r.getDedupeKey()).isEqualTo("ACK:" + ACK_AT);
                assertThat(r.getAlertEventId()).isEqualTo(77L);
                assertThat(r.getMessage()).contains("sahiplenildi").contains("Ali Veli").doesNotContain("parola").doesNotContain("http://localhost");
            });
            assertThat(rows.get(0).getStatus()).isEqualTo("PENDING");
            assertThat(rows.get(1).getStatus()).isEqualTo("SKIPPED_USER_LEVEL");
        }

        @Test
        @DisplayName("push'u yalnız sahiplenen almışsa NO_PRIOR; kanal kapalıysa CHANNEL_OFF (satır yazılmaz)")
        void noPriorAndChannelOff() {
            when(deliveryRepo.findByAlertEventIdOrderByIdAsc(77L)).thenReturn(List.of(sent("ali", "OPEN", "SENT")));
            assertThat(service.enqueueAck(acked("Ali Veli"), "ali").decision()).isEqualTo("NO_PRIOR");
            verifyNoInteractions(resolver);
            channelOn = false;
            assertThat(service.enqueueAck(acked("Ali Veli"), "ali").decision()).isEqualTo("CHANNEL_OFF");
            assertThat(store).isEmpty();
        }

        @Test
        @DisplayName("tekilleştirme: aynı onay anının satırı zaten varsa yeniden yazılmaz (iki pod / çift çağrı)")
        void dedupeSameAckMoment() {
            when(deliveryRepo.findByAlertEventIdOrderByIdAsc(77L)).thenReturn(List.of(sent("ayse", "OPEN", "SENT")));
            when(resolver.resolveAckNotice(anyList(), anyString(), any()))
                    .thenReturn(List.of(new UserPushRecipientResolver.Recipient("ayse", "Ayşe", null)));
            when(deliveryRepo.existsByAlertEventIdAndDedupeKeyAndUsername(77L, "ACK:" + ACK_AT, "ayse")).thenReturn(true);
            UserPushService.AckNoticeOutcome o = service.enqueueAck(acked("Ali Veli"), "ali");
            assertThat(o.decision()).isEqualTo("NO_RECIPIENTS");
            assertThat(ackRows()).isEmpty();
        }

        @Test
        @DisplayName("metin push'a güvenli ve canlı tavana sığar (çok uzun hedef adı kırpılır); İngilizce alıcıya İngilizce")
        void textSafeAndFitted() {
            AlertEvent e = acked("Ali Veli — Ağ Ekibi");
            e.setDomain("https://" + "uzun-alt-alan-adi.".repeat(20) + "example.com/yol");
            when(deliveryRepo.findByAlertEventIdOrderByIdAsc(77L)).thenReturn(List.of(sent("ayse", "OPEN", "SENT"), sent("john", "OPEN", "SENT")));
            when(resolver.resolveAckNotice(anyList(), anyString(), any())).thenReturn(List.of(
                    new UserPushRecipientResolver.Recipient("ayse", "Ayşe", null, "tr"),
                    new UserPushRecipientResolver.Recipient("john", "John", null, "en")));
            service.enqueueAck(e, "ali");
            int max = service.maxMessageChars();
            List<UserPushDelivery> rows = ackRows();
            assertThat(rows).hasSize(2);
            assertThat(rows).allSatisfy(r -> {
                assertThat(r.getMessage().length()).isLessThanOrEqualTo(max);
                assertThat(r.getMessage()).isEqualTo(PushText.pushSafe(r.getMessage()));
            });
            assertThat(rows.get(0).getMessage()).contains("sahiplenildi");
            assertThat(rows.get(1).getMessage()).contains("acknowledged");
        }
    }

    // ── EscalationService: karar satırı + aynı kişinin yeniden onayı ───────────────────────────────────────────────────

    @Nested
    @ExtendWith(MockitoExtension.class)
    @MockitoSettings(strictness = Strictness.LENIENT)
    class Decisions {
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
        @Mock EmailNotificationService emailService;
        @Mock AlertEventFieldWriter writer;

        EscalationService service;

        @BeforeEach
        void setUp() {
            service = new EscalationService(alertEventRepo, thresholdRepo, contactRepo, inventoryRepo, emailService, weeklyAvailability,
                    webhookService, new ObjectMapper(), notificationLogRepo, latestCheckRepo, teamRepo, smtpSettings,
                    maintenanceService, stormService, userPushService, domainMonitorRepo, domainCheckRepo, dnsRecordRepo,
                    pageCheckRepo, notificationGroups, appSettings);
            service.setFieldWriter(writer);
            when(writer.writeValues(anyLong(), anyMap(), eq(true))).thenReturn(1);
        }

        private AlertEvent open(Boolean ackd, String by) {
            AlertEvent e = acked(by);
            e.setAcknowledged(ackd);
            e.setAcknowledgedBy(ackd ? by : null);
            e.setAcknowledgedAt(ackd ? ACK_AT : null);
            e.setAcknowledgedNote(null);
            when(alertEventRepo.findById(77L)).thenReturn(Optional.of(e));
            return e;
        }

        private List<NotificationLog> rows() {
            ArgumentCaptor<NotificationLog> c = ArgumentCaptor.forClass(NotificationLog.class);
            verify(notificationLogRepo, atLeast(0)).save(c.capture());
            return c.getAllValues().stream().filter(l -> EscalationService.TRIGGER_ACK_NOTICE.equals(l.getTrigger())).toList();
        }

        @Test
        @DisplayName("ayar kapalı (OFF): karar satırı YAZILMAZ — günlük bugünkü gibi")
        void offWritesNoRow() {
            open(false, null);
            when(userPushService.enqueueAck(any(), any())).thenReturn(UserPushService.AckNoticeOutcome.of("OFF"));
            service.acknowledge(77L, "Ali Veli", "baktım");
            verify(userPushService).enqueueAck(any(), any());
            assertThat(rows()).isEmpty();
        }

        @Test
        @DisplayName("her karar TEK satır: kuyruğa alındı / önceki alıcı yok / kanal kapalı — e-posta SKIPPED, alıcı yok, tetik ACK_NOTICE")
        void everyDecisionOneRow() {
            open(false, null);
            when(userPushService.enqueueAck(any(), any())).thenReturn(new UserPushService.AckNoticeOutcome("QUEUED", 2, 1, null));
            service.acknowledge(77L, "Ali Veli", "baktım");
            List<NotificationLog> r = rows();
            assertThat(r).hasSize(1);
            NotificationLog l = r.get(0);
            assertThat(l.getAlertEventId()).isEqualTo(77L);
            assertThat(l.getRecipientRole()).isEqualTo("PUSH");
            assertThat(l.getEmailStatus()).startsWith("SKIPPED:").contains("2 kişiye").contains("1 kişi");
            assertThat(l.getSubject()).contains("https://shop.example.com");

            for (String d : List.of("NO_PRIOR", "NO_RECIPIENTS", "CHANNEL_OFF", "ERROR")) {
                clearInvocations(notificationLogRepo);
                open(false, null);
                when(userPushService.enqueueAck(any(), any())).thenReturn(UserPushService.AckNoticeOutcome.of(d));
                service.acknowledge(77L, "Ali Veli", "baktım");
                assertThat(rows()).as(d).hasSize(1);
                assertThat(rows().get(0).getEmailStatus()).as(d).startsWith("SKIPPED");
            }
        }

        @Test
        @DisplayName("aynı kişinin yeniden onayı (not / süre değişikliği) yeni bildirim üretmez; başka kişinin onayı üretir")
        void sameOwnerReAckIsSilent() {
            open(true, "Ali Veli");
            service.acknowledge(77L, "Ali Veli", "notu düzelttim");
            verify(userPushService, never()).enqueueAck(any(), any());

            open(true, "Ali Veli");
            when(userPushService.enqueueAck(any(), any())).thenReturn(UserPushService.AckNoticeOutcome.of("NO_PRIOR"));
            service.acknowledge(77L, "Ayşe Yılmaz", "devraldım");
            ArgumentCaptor<AlertEvent> ev = ArgumentCaptor.forClass(AlertEvent.class);
            verify(userPushService).enqueueAck(ev.capture(), any());
            assertThat(ev.getValue().getAcknowledgedBy()).isEqualTo("Ayşe Yılmaz");
        }

        @Test
        @DisplayName("bildirim hatası sahiplenmeyi ASLA etkilemez (servis fırlatsa da onay döner)")
        void failureNeverBreaksAck() {
            open(false, null);
            when(userPushService.enqueueAck(any(), any())).thenThrow(new IllegalStateException("boom"));
            AlertEvent out = service.acknowledge(77L, "Ali Veli", "baktım");
            assertThat(out.getAcknowledged()).isTrue();
            doReturn(new UserPushService.AckNoticeOutcome("QUEUED", 1, 0, null)).when(userPushService).enqueueAck(any(), any());   // stub fırlatıyor — when() onu çağırırdı
            when(notificationLogRepo.save(any())).thenThrow(new RuntimeException("db"));
            open(false, null);
            assertThat(service.acknowledge(77L, "Ali Veli", "baktım").getAcknowledged()).isTrue();
        }
    }
}
