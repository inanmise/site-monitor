package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.QuietDigestItem;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.QuietDigestItemRepository;
import com.sitemonitor.repository.TeamRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Sessiz saat özeti (2026-10-01, onaylı öneri 15): pencere bitince takım başına TEK e-posta; açık / pencerede çözülmüş
 * ayrımı; tam bir kez (sahiplenme belirteci — ikinci tur/pod göndermez); kilit; hâlâ açık alarmların yeniden uyarı damgası;
 * geçersizleşmiş ve e-postası kapalı kayıtlar özete girmez; farklı bildirim grubu damgası ayrı alıcı kümesi.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class QuietDigestServiceTest {

    @Mock QuietDigestItemRepository itemRepo;
    @Mock AlertEventRepository alertEventRepo;
    @Mock TeamRepository teamRepo;
    @Mock NotificationLogRepository notificationLogRepo;
    @Mock EmailNotificationService emailService;
    @Mock EscalationService escalationService;
    @Mock SchedulerService schedulerService;

    static final long TEAM = 42L;
    /** 2026-10-02 07:01 Istanbul — pencere (22:00–07:00) bitti. */
    static final Instant AFTER = QuietHoursTest.ist("2026-10-02T07:01:00");

    QuietDigestService service;
    final Map<Long, QuietDigestItem> db = new LinkedHashMap<>();
    final Map<Long, AlertEvent> events = new HashMap<>();
    final List<NotificationLog> logs = new ArrayList<>();

    @BeforeEach
    void setUp() {
        service = new QuietDigestService(itemRepo, alertEventRepo, teamRepo, notificationLogRepo, emailService,
                escalationService, schedulerService);
        service.clock = Clock.fixed(AFTER, ZoneOffset.UTC);
        Team t = new Team();
        t.setId(TEAM);
        t.setName("Ödeme");
        when(teamRepo.findAllById(any())).thenReturn(List.of(t));
        when(alertEventRepo.findAllById(any())).thenAnswer(i -> {
            List<AlertEvent> out = new ArrayList<>();
            for (Object id : (Iterable<?>) i.getArgument(0)) if (events.containsKey(id)) out.add(events.get(id));
            return out;
        });
        when(escalationService.teamEmailsForMonitor(TEAM, null)).thenReturn(List.of("team@x.com"));
        when(emailService.buildQuietDigestHtml(anyString(), anyString(), anyList())).thenReturn("<html>özet</html>");
        when(emailService.sendHtml(any(String[].class), any(), anyString(), anyString(), any())).thenReturn("SENT");
        // Depo taklidi: findDue → bekleyen + vakti gelmiş; claim → yalnız hâlâ bekleyenlere belirteç; findByDigestStatus.
        when(itemRepo.findDue(anyString())).thenAnswer(i -> db.values().stream()
                .filter(x -> x.getDigestSentAt() == null && x.getWindowEnd().compareTo(i.getArgument(0)) <= 0).toList());
        when(itemRepo.claim(anyCollection(), anyString(), anyString())).thenAnswer(i -> {
            int n = 0;
            for (Object id : (Collection<?>) i.getArgument(0)) {
                QuietDigestItem x = db.get(id);
                if (x != null && x.getDigestSentAt() == null) {
                    x.setDigestSentAt(i.getArgument(1));
                    x.setDigestStatus(i.getArgument(2));
                    n++;
                }
            }
            return n;
        });
        when(itemRepo.findByDigestStatus(anyString())).thenAnswer(i -> db.values().stream()
                .filter(x -> i.getArgument(0).equals(x.getDigestStatus())).toList());
        when(itemRepo.markStatus(anyCollection(), anyString())).thenAnswer(i -> {
            for (Object id : (Collection<?>) i.getArgument(0)) db.get(id).setDigestStatus(i.getArgument(1));
            return 1;
        });
        when(notificationLogRepo.saveAll(anyList())).thenAnswer(i -> { logs.addAll(i.getArgument(0)); return i.getArgument(0); });
        when(notificationLogRepo.save(any())).thenAnswer(i -> { logs.add(i.getArgument(0)); return i.getArgument(0); });
    }

    private AlertEvent event(long id, String level, boolean resolved) {
        AlertEvent e = new AlertEvent();
        e.setId(id);
        e.setDomain("svc" + id + ".example.com");
        e.setAlertType("HTTP_DOWN");
        e.setAlertLevel(level);
        e.setTeamId(TEAM);
        e.setCreatedAt("2026-10-01T20:0" + id + ":00");
        e.setResolved(resolved);
        if (resolved) e.setResolvedAt("2026-10-01T21:00:00");
        events.put(id, e);
        return e;
    }

    private QuietDigestItem item(long id, long eventId) {
        QuietDigestItem i = new QuietDigestItem();
        i.setId(id);
        i.setAlertEventId(eventId);
        i.setTeamId(TEAM);
        i.setWindowKey("2026-10-01T22:00");
        i.setWindowEnd("2026-10-02T04:00:00");   // 07:00 IST
        i.setDeferredAt("2026-10-01T20:00:00");
        i.setOpeningDeferred(true);
        db.put(id, i);
        return i;
    }

    @SuppressWarnings("unchecked")
    private List<EmailNotificationService.QuietDigestRow> digestRows() {
        ArgumentCaptor<List<EmailNotificationService.QuietDigestRow>> c = ArgumentCaptor.forClass(List.class);
        verify(emailService).buildQuietDigestHtml(eq("Ödeme"), anyString(), c.capture());
        return c.getValue();
    }

    @Test
    @DisplayName("Pencere bitti: takıma TEK e-posta; açık/çözülmüş ayrımı; alarm başına QUIET_DIGEST satırı; açık alarm damgası")
    void digest_sentOnce_withOpenResolvedSplit() {
        event(1, "WARNING", false);
        event(2, "WARNING", true);
        item(10, 1);
        item(11, 2);

        QuietDigestService.RunResult r = service.run(AFTER);

        assertThat(r).isEqualTo(new QuietDigestService.RunResult(2, 1, 1));
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(emailService, times(1)).sendHtml(to.capture(), isNull(), subject.capture(), anyString(), isNull());
        assertThat(to.getValue()).containsExactly("team@x.com");
        assertThat(subject.getValue()).contains("Sessiz saat özeti").contains("Ödeme").contains("2 alarm").contains("1 açık");
        List<EmailNotificationService.QuietDigestRow> rows = digestRows();
        assertThat(rows).extracting(EmailNotificationService.QuietDigestRow::alertId).containsExactly(1L, 2L);   // açık önce
        assertThat(rows).extracting(EmailNotificationService.QuietDigestRow::resolved).containsExactly(false, true);
        assertThat(db.values()).allSatisfy(i -> assertThat(i.getDigestStatus()).isEqualTo("SENT"));
        assertThat(logs).hasSize(2).allSatisfy(l -> {
            assertThat(l.getTrigger()).isEqualTo(EscalationService.TRIGGER_QUIET_DIGEST);
            assertThat(l.getEmailStatus()).isEqualTo("SENT");
            assertThat(l.getRecipientEmail()).isEqualTo("team@x.com");
        });
        // Yalnız HÂLÂ AÇIK alarm "bildirilmiş" sayılır — günlük hatırlatma kadansı özet anından başlar.
        verify(alertEventRepo).stampNotifiedByQuietDigest(eq(Set.of(1L)), eq("2026-10-02T04:01:00"));
    }

    @Test
    @DisplayName("İ3 §9: postanın gittiği grubun kanalına kısa özet (hedef + tür, adres yok) ve alarm başına kanal satırı; kanal yoksa hiçbir şey")
    void digest_groupChannel() {
        NotificationGroupService groups = mock(NotificationGroupService.class);
        WebhookService webhooks = mock(WebhookService.class);
        service.setGroupWebhook(groups, webhooks);
        event(1, "WARNING", false);
        event(2, "WARNING", true);
        item(10, 1);
        item(11, 2);
        String url = "https://hooks.slack.com/services/T/B/GIZLI";
        when(groups.anyWebhookConfigured()).thenReturn(true);
        when(groups.webhookFor(TEAM, null)).thenReturn(
                new NotificationGroupService.GroupWebhook(5L, "Ödeme-Nöbet", TEAM, url, "SLACK", List.of("team@x.com")));
        when(webhooks.send(any(), any(), any(), any(), any())).thenReturn("SENT");

        service.run(AFTER);

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(webhooks, times(1)).send(eq("SLACK"), eq(url), anyString(), text.capture(), eq("WARNING"));
        assertThat(text.getValue()).contains("Sessiz saat özeti — Ödeme: 2 alarm, 1 açık.").contains("svc1.example.com");
        List<NotificationLog> channel = logs.stream()
                .filter(l -> l.getRecipientName().startsWith(EscalationService.GROUP_WEBHOOK_NAME_PREFIX)).toList();
        assertThat(channel).hasSize(2).allSatisfy(l -> {
            assertThat(l.getWebhookStatus()).isEqualTo("SENT");
            assertThat(l.getEmailStatus()).isEqualTo("SKIPPED");
            assertThat(l.getRecipientEmail()).isEmpty();
            assertThat(l.getTrigger()).isEqualTo(EscalationService.TRIGGER_QUIET_DIGEST);
        });
        assertThat(logs).allSatisfy(l -> assertThat(String.valueOf(l.getMessage()) + l.getWebhookStatus()).doesNotContain("GIZLI"));
    }

    @Test
    @DisplayName("İ3 inceleme #13: posta GİTMEDİYSE (FAILED / SKIPPED) kanal da gitmez; 421 kuyruğu (QUEUED_RETRY) gitmiş sayılır")
    void digest_groupChannel_onlyWhenMailDelivered() {
        NotificationGroupService groups = mock(NotificationGroupService.class);
        WebhookService webhooks = mock(WebhookService.class);
        service.setGroupWebhook(groups, webhooks);
        when(groups.anyWebhookConfigured()).thenReturn(true);
        when(groups.webhookFor(TEAM, null)).thenReturn(new NotificationGroupService.GroupWebhook(5L, "Ödeme-Nöbet", TEAM,
                "https://hooks.slack.com/services/T/B/GIZLI", "SLACK", List.of("team@x.com")));
        when(webhooks.send(any(), any(), any(), any(), any())).thenReturn("SENT");
        when(emailService.sendHtml(any(String[].class), any(), anyString(), anyString(), any())).thenReturn("FAILED: 550 mailbox");
        event(1, "WARNING", false);
        item(10, 1);

        service.run(AFTER);

        verifyNoInteractions(webhooks);
        assertThat(logs).noneMatch(l -> l.getRecipientName().startsWith(EscalationService.GROUP_WEBHOOK_NAME_PREFIX));

        // 421 kuyruğu: posta teslim sürecinde → kanal gider
        assertThat(EscalationService.mailDelivered("QUEUED_RETRY: 421")).isTrue();
        assertThat(EscalationService.mailDelivered("SKIPPED: alıcı yok")).isFalse();
        assertThat(EscalationService.mailDelivered("FAILED: x")).isFalse();
    }

    @Test
    @DisplayName("İ3 §9: kapı kapalı → kanal sorulmaz, özet bugünkü gibi (kanal satırı yok)")
    void digest_groupChannel_gateOff() {
        NotificationGroupService groups = mock(NotificationGroupService.class);
        WebhookService webhooks = mock(WebhookService.class);
        service.setGroupWebhook(groups, webhooks);
        event(1, "WARNING", false);
        item(10, 1);

        service.run(AFTER);

        verify(groups, never()).webhookFor(any(), any());
        verifyNoInteractions(webhooks);
        assertThat(logs).hasSize(1);
    }

    @Test
    @DisplayName("Tam bir kez: ikinci tur (ya da ikinci pod) aynı kayıtları göndermez")
    void secondRun_doesNotResend() {
        event(1, "WARNING", false);
        item(10, 1);

        service.run(AFTER);
        service.run(AFTER.plusSeconds(60));

        verify(emailService, times(1)).sendHtml(any(String[].class), any(), anyString(), anyString(), any());
        assertThat(logs).hasSize(1);
    }

    @Test
    @DisplayName("Yarış: kayıtları başka pod sahiplendiyse (claim=0) bu tur hiçbir şey göndermez")
    void claimLost_sendsNothing() {
        event(1, "WARNING", false);
        item(10, 1);
        when(itemRepo.claim(anyCollection(), anyString(), anyString())).thenReturn(0);

        assertThat(service.run(AFTER)).isEqualTo(QuietDigestService.RunResult.EMPTY);
        verifyNoInteractions(emailService);
        verify(alertEventRepo, never()).stampNotifiedByQuietDigest(any(), any());
    }

    @Test
    @DisplayName("Pencere bitmeden özet yok (window_end gelecekte)")
    void notDueYet_nothingSent() {
        event(1, "WARNING", false);
        item(10, 1).setWindowEnd("2026-10-02T05:00:00");

        assertThat(service.run(AFTER)).isEqualTo(QuietDigestService.RunResult.EMPTY);
        verifyNoInteractions(emailService);
    }

    @Test
    @DisplayName("Kilit: vakti gelen kayıt varsa iş 'quiet-digest' scheduler_lock altında koşar; yoksa kilit bile alınmaz")
    void scheduledRun_usesLock_onlyWhenDue() {
        when(itemRepo.existsByDigestSentAtIsNullAndWindowEndLessThanEqual(anyString())).thenReturn(false);
        service.scheduledRun();
        verifyNoInteractions(schedulerService);

        when(itemRepo.existsByDigestSentAtIsNullAndWindowEndLessThanEqual(anyString())).thenReturn(true);
        service.scheduledRun();
        verify(schedulerService).runWithSchedulerLock(eq(QuietDigestService.LOCK_NAME), any());
    }

    @Test
    @DisplayName("Pencerede ertelenmeyen bildirim almış (superseded) ve izlemede e-postası kapalı alarm özete girmez")
    void supersededAndMailOff_excluded() {
        event(1, "WARNING", false);
        AlertEvent off = event(2, "WARNING", false);
        off.setContextJson("{\"mail_disabled\":true}");
        event(3, "WARNING", false);
        item(10, 1).setSupersededAt("2026-10-01T23:00:00");
        item(11, 2);
        item(12, 3);

        service.run(AFTER);

        assertThat(digestRows()).extracting(EmailNotificationService.QuietDigestRow::alertId).containsExactly(3L);
        assertThat(db.get(10L).getDigestStatus()).isEqualTo(QuietDigestService.STATUS_SUPERSEDED);
        assertThat(db.get(11L).getDigestStatus()).isEqualTo(QuietDigestService.STATUS_MAIL_OFF);
        assertThat(db.get(12L).getDigestStatus()).isEqualTo("SENT");
        assertThat(logs).extracting(NotificationLog::getAlertEventId).containsExactlyInAnyOrder(2L, 3L);
    }

    @Test
    @DisplayName("Alıcısı olmayan takım: e-posta yok, kayıt ve günlük 'SKIPPED: alıcı yok' (sessiz değil)")
    void noRecipients_skippedWithTrace() {
        event(1, "WARNING", false);
        item(10, 1);
        when(escalationService.teamEmailsForMonitor(TEAM, null)).thenReturn(List.of());

        service.run(AFTER);

        verify(emailService, never()).sendHtml(any(String[].class), any(), anyString(), anyString(), any());
        assertThat(db.get(10L).getDigestStatus()).isEqualTo(QuietDigestService.STATUS_NO_RECIPIENT);
        assertThat(logs).singleElement().extracting(NotificationLog::getEmailStatus).isEqualTo(QuietDigestService.STATUS_NO_RECIPIENT);
        verify(alertEventRepo, never()).stampNotifiedByQuietDigest(any(), any());
    }

    @Test
    @DisplayName("Farklı bildirim grubuna damgalı alarmlar ayrı alıcı kümesi → küme başına bir e-posta (grup sınırı aşılmaz)")
    void differentGroupStamps_separateMails() {
        event(1, "WARNING", false);
        event(2, "WARNING", false).setNotificationGroupId(9L);
        item(10, 1);
        item(11, 2);
        when(escalationService.teamEmailsForMonitor(TEAM, 9L)).thenReturn(List.of("vendor@x.com"));

        service.run(AFTER);

        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(emailService, times(2)).sendHtml(to.capture(), any(), anyString(), anyString(), any());
        assertThat(to.getAllValues()).extracting(a -> String.join(",", a)).containsExactlyInAnyOrder("team@x.com", "vendor@x.com");
    }

    @Test
    @DisplayName("Pencere etiketi: '01.10.2026 22:00–07:00' (Istanbul)")
    void windowLabel() {
        assertThat(QuietDigestService.windowLabel(List.of(item(10, 1)))).isEqualTo("01.10.2026 22:00–07:00");
    }

    // ── MP-46 (2026-10-23, çok pod R2a · D2): yarıda kalan sahiplenme son duruma geçer, iz bırakır, yeniden gönderilmez ──

    /** Belirteç-koşullu kapanış ve yarım sahiplenme okuması (depo taklidi, {@code db} üstünde). */
    private void wireClaimRecovery() {
        when(itemRepo.markStatusIfToken(anyString(), anyString())).thenAnswer(i -> {
            int n = 0;
            for (QuietDigestItem x : db.values()) {
                if (i.getArgument(0).equals(x.getDigestStatus())) { x.setDigestStatus(i.getArgument(1)); n++; }
            }
            return n;
        });
        when(itemRepo.findStaleClaims(anyString(), anyString())).thenAnswer(i -> staleIn(i.getArgument(0), i.getArgument(1)));
        when(itemRepo.countStaleClaims(anyString(), anyString())).thenAnswer(i -> (long) staleIn(i.getArgument(0), i.getArgument(1)).size());
    }

    private List<QuietDigestItem> staleIn(String since, String cutoff) {
        return db.values().stream()
                .filter(x -> x.getDigestStatus() != null && x.getDigestStatus().startsWith("SENDING:") && x.getDigestSentAt() != null
                        && x.getDigestSentAt().compareTo(since) >= 0 && x.getDigestSentAt().compareTo(cutoff) < 0)
                .toList();
    }

    @Test
    @DisplayName("İnceleme J-1: vakti gelen YENİ kayıt yokken de dakikalık iş yarım sahiplenmeyi kapatır (kilit altında, posta yok)")
    void scheduledRun_noDueItem_stillClosesStaleClaim() {
        wireClaimRecovery();
        event(1, "WARNING", false);
        QuietDigestItem stale = item(10, 1);
        stale.setDigestStatus("SENDING:deadpod00000");
        stale.setDigestSentAt("2026-10-02T03:40:00");
        doAnswer(i -> { ((Runnable) i.getArgument(1)).run(); return null; })
                .when(schedulerService).runWithSchedulerLock(eq(QuietDigestService.LOCK_NAME), any());
        // existsByDigestSentAtIsNullAndWindowEndLessThanEqual taklitte false (vakti gelen yeni kayıt yok)

        service.scheduledRun();

        verify(schedulerService).runWithSchedulerLock(eq(QuietDigestService.LOCK_NAME), any());
        assertThat(stale.getDigestStatus()).isEqualTo(QuietDigestService.STATUS_STALE);
        assertThat(logs).hasSize(1);
        verify(itemRepo, never()).findDue(anyString());
        verify(emailService, never()).sendHtml(any(String[].class), any(), anyString(), anyString(), any());

        clearInvocations(schedulerService);
        service.scheduledRun();   // artık yarım sahiplenme yok, vakti gelen kayıt yok → kilit de alınmaz
        verify(schedulerService, never()).runWithSchedulerLock(anyString(), any());
    }

    @Test
    @DisplayName("MP-46: sahiplenmeden sonra hata → kayıtlar FAILED (yarıda kaldı), alarm başına QUIET_DIGEST izi, posta yok")
    void exceptionAfterClaim_failedWithTrace() {
        wireClaimRecovery();
        event(1, "WARNING", false);
        event(2, "HIGH", false);
        item(10, 1);
        item(11, 2);
        doThrow(new IllegalStateException("db okunamadı")).when(alertEventRepo).findAllById(any());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.run(AFTER)).isInstanceOf(IllegalStateException.class);

        assertThat(db.values()).allSatisfy(i -> assertThat(i.getDigestStatus())
                .startsWith(QuietDigestService.STATUS_INTERRUPTED).contains("IllegalStateException"));
        assertThat(logs).hasSize(2).allSatisfy(l -> {
            assertThat(l.getTrigger()).isEqualTo(EscalationService.TRIGGER_QUIET_DIGEST);
            assertThat(l.getEmailStatus()).startsWith("FAILED: özet turu yarıda kaldı");
        });
        assertThat(logs).extracting(NotificationLog::getAlertEventId).containsExactlyInAnyOrder(1L, 2L);
        verify(emailService, never()).sendHtml(any(String[].class), any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("MP-46: ölen pod'un 15 dk'dan eski SENDING sahiplenmesi bir sonraki turda kapanır — iz BİR kez, yeniden gönderim yok")
    void staleSendingClaim_failedWithTraceOnce() {
        wireClaimRecovery();
        event(1, "WARNING", false);
        QuietDigestItem stale = item(10, 1);
        stale.setDigestStatus("SENDING:deadpod00000");
        stale.setDigestSentAt("2026-10-02T03:40:00");   // AFTER = 04:01 UTC → 21 dk önce
        QuietDigestItem fresh = item(11, 1);
        fresh.setDigestStatus("SENDING:livepod00000");
        fresh.setDigestSentAt("2026-10-02T03:55:00");   // 6 dk önce — sahibi yaşıyor olabilir

        service.run(AFTER);
        service.run(AFTER.plusSeconds(60));

        assertThat(stale.getDigestStatus()).isEqualTo(QuietDigestService.STATUS_STALE);
        assertThat(fresh.getDigestStatus()).isEqualTo("SENDING:livepod00000");
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getAlertEventId()).isEqualTo(1L);
        assertThat(logs.get(0).getEmailStatus()).isEqualTo(QuietDigestService.STATUS_STALE);
        assertThat(logs.get(0).getRecipientName()).isEqualTo("Ödeme");
        verify(emailService, never()).sendHtml(any(String[].class), any(), anyString(), anyString(), any());
    }
}
