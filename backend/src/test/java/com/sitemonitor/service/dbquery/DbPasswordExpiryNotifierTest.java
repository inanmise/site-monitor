package com.sitemonitor.service.dbquery;

import com.sitemonitor.model.DbConnectionProfile;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.DbConnectionProfileRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V-A parola bitiş bildirimi (gerçek H2 bağlantı satırı): eşik başına bitiş değeri başına bir kez (iki pod aynı anda koşsa
 * da), 14 → 3 → 1 sıkılaşınca yeniden, yeni bitiş değeri sayacı sıfırlar; bakım susturmasında sahiplenme yok (bekler);
 * yarıda kalan SENDING → UNKNOWN + tek iz, yeniden gönderilmez; pasif takım / alıcısız takım izli SKIPPED; her karar bir
 * {@code notification_logs} satırı; e-postada hesap kullanıcı adı / parola yok.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DbPasswordExpiryNotifierTest {

    private static final Instant NOW = Instant.parse("2026-12-24T08:00:00Z");

    @Autowired DbConnectionProfileRepository repo;

    AppSettingsService settings;
    EscalationService escalation;
    EmailNotificationService email;
    NotificationLogRepository logRepo;
    TeamRepository teamRepo;
    UserPushService push;
    SystemMaintenanceService maintenance;
    final List<NotificationLog> logs = Collections.synchronizedList(new ArrayList<>());
    final List<String> mailBodies = Collections.synchronizedList(new ArrayList<>());
    boolean teamActive = true;

    @BeforeEach
    void setUp() {
        repo.deleteAll();
        settings = mock(AppSettingsService.class);
        when(settings.getString(eq("site.monitor.app.base-url"), anyString())).thenReturn("https://sm.example.com");
        escalation = mock(EscalationService.class);
        when(escalation.teamEmailsForMonitor(7L, null)).thenReturn(List.of("dba@example.com"));
        email = mock(EmailNotificationService.class);
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), anyBoolean(), any()))
                .thenAnswer(inv -> { mailBodies.add(inv.getArgument(3) + "\n" + inv.getArgument(4)); return "SENT"; });
        logRepo = mock(NotificationLogRepository.class);
        when(logRepo.save(any(NotificationLog.class))).thenAnswer(inv -> { logs.add(inv.getArgument(0)); return inv.getArgument(0); });
        teamRepo = mock(TeamRepository.class);
        when(teamRepo.findById(anyLong())).thenAnswer(inv -> {
            Team t = new Team();
            t.setId(inv.getArgument(0));
            t.setName("Veri Ekibi");
            t.setActive(teamActive);
            return Optional.of(t);
        });
        push = mock(UserPushService.class);
        when(push.enqueueTeamNoticeLocalized(anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(Map.of("queued", 2));
        maintenance = mock(SystemMaintenanceService.class);
    }

    @AfterEach
    void tearDown() {
        repo.deleteAll();
    }

    private DbPasswordExpiryNotifier notifier() {
        @SuppressWarnings("unchecked")
        ObjectProvider<SchedulerService> provider = mock(ObjectProvider.class);
        DbPasswordExpiryNotifier n = new DbPasswordExpiryNotifier(repo, settings, escalation, email, logRepo, teamRepo, provider);
        n.setPush(push);
        n.setSystemMaintenance(maintenance);
        return n;
    }

    private long profile(String expiresAt) {
        DbConnectionProfile p = new DbConnectionProfile();
        p.setTeamId(7L); p.setName("Sipariş DB"); p.setDbType("MSSQL");
        p.setHost("sql01.internal"); p.setPort(1433); p.setDatabaseName("orders"); p.setUsername("svc_ro_monitor");
        p.setConnectTimeoutMs(10_000);
        long id = repo.save(p).getId();
        repo.recordPasswordExpiry(id, DbPasswordExpiry.EXPIRES, expiresAt, "2026-12-24T07:00:00");
        return id;
    }

    private DbConnectionProfile row(long id) {
        return repo.findById(id).orElseThrow();
    }

    @Test
    @DisplayName("14 gün içinde: e-posta + takım push'u bir kez; aynı eşik ikinci turda denenmez; e-postada kullanıcı adı yok")
    void sendsOncePerThreshold() {
        long id = profile("2027-01-03T21:00:00");
        DbPasswordExpiryNotifier.Result r = notifier().runOnce(NOW);
        assertThat(r.claimed()).isEqualTo(1);
        assertThat(r.sent()).isEqualTo(1);
        DbConnectionProfile p = row(id);
        assertThat(p.getPwNoticeState()).isEqualTo(DbPasswordExpiryNotifier.ST_SENT);
        assertThat(p.getPwNoticeThreshold()).isEqualTo(14);
        assertThat(p.getPwNoticeExpiresAt()).isEqualTo("2027-01-03T21:00:00");
        verify(push).enqueueTeamNoticeLocalized(eq(7L), eq(DbPasswordExpiryNotifier.TRIGGER), eq("WARNING"), eq("DBQUERY"),
                eq("Sipariş DB"), any(), eq("dbpw:" + id + ":2027-01-03T21:00:00:14"), any());
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getTrigger()).isEqualTo(DbPasswordExpiryNotifier.TRIGGER);
        assertThat(logs.get(0).getEmailStatus()).isEqualTo("SENT · push 2");
        assertThat(logs.get(0).getAlertEventId()).isZero();
        assertThat(mailBodies.get(0)).contains("Sipariş DB").contains("sql01.internal").doesNotContain("svc_ro_monitor");

        DbPasswordExpiryNotifier.Result again = notifier().runOnce(NOW.plusSeconds(3600));
        assertThat(again.claimed()).isZero();
        verify(email, times(1)).sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("eşik sıkılaşınca (14 → 3 → 1) yeniden; yeni bitiş değeri (parola yenilendi, yeniden yaklaşıyor) baştan")
    void thresholdEscalationAndNewExpiry() {
        long id = profile("2027-01-03T21:00:00");
        DbPasswordExpiryNotifier n = notifier();
        n.runOnce(NOW);
        n.runOnce(Instant.parse("2027-01-01T08:00:00Z"));
        assertThat(row(id).getPwNoticeThreshold()).isEqualTo(3);
        verify(push).enqueueTeamNoticeLocalized(anyLong(), anyString(), eq("HIGH"), anyString(), anyString(), any(),
                eq("dbpw:" + id + ":2027-01-03T21:00:00:3"), any());
        n.runOnce(Instant.parse("2027-01-03T08:00:00Z"));
        assertThat(row(id).getPwNoticeThreshold()).isEqualTo(1);
        n.runOnce(Instant.parse("2027-01-03T10:00:00Z"));
        verify(email, times(3)).sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), anyBoolean(), any());

        // parola yenilendi; yeni bitiş yaklaşınca 14 günlük uyarı yeniden
        repo.recordPasswordExpiry(id, DbPasswordExpiry.EXPIRES, "2027-04-01T21:00:00", "2027-03-20T07:00:00");
        n.runOnce(Instant.parse("2027-03-20T08:00:00Z"));
        assertThat(row(id).getPwNoticeThreshold()).isEqualTo(14);
        assertThat(row(id).getPwNoticeExpiresAt()).isEqualTo("2027-04-01T21:00:00");
        verify(email, times(4)).sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("iki pod aynı anda koşar: bildirim yalnız bir kez gönderilir")
    void twoPodsOneNotice() throws Exception {
        profile("2027-01-03T21:00:00");
        DbPasswordExpiryNotifier a = notifier(), b = notifier();
        ExecutorService ex = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<DbPasswordExpiryNotifier.Result>> fs = new ArrayList<>();
        for (DbPasswordExpiryNotifier n : List.of(a, b)) {
            fs.add(ex.submit(() -> { go.await(10, TimeUnit.SECONDS); return n.runOnce(NOW); }));
        }
        go.countDown();
        int claimed = 0;
        for (Future<DbPasswordExpiryNotifier.Result> f : fs) claimed += f.get(30, TimeUnit.SECONDS).claimed();
        ex.shutdownNow();
        assertThat(claimed).isEqualTo(1);
        verify(email, times(1)).sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("bakım susturması: sahiplenme yok (bekler); susturma bitince gönderilir")
    void maintenanceWaits() {
        long id = profile("2027-01-03T21:00:00");
        when(maintenance.notificationsMuted()).thenReturn(true);
        DbPasswordExpiryNotifier.Result r = notifier().runOnce(NOW);
        assertThat(r.muted()).isTrue();
        assertThat(row(id).getPwNoticeState()).isNull();
        assertThat(logs).isEmpty();
        when(maintenance.notificationsMuted()).thenReturn(false);
        when(maintenance.notificationsHeld()).thenReturn(true);
        assertThat(notifier().runOnce(NOW).muted()).as("telafi sürerken de bekler").isTrue();
        when(maintenance.notificationsHeld()).thenReturn(false);
        assertThat(notifier().runOnce(NOW).claimed()).isEqualTo(1);
    }

    @Test
    @DisplayName("yarıda kalan SENDING (15 dk) → UNKNOWN + tek iz; yeniden gönderilmez")
    void staleSendingBecomesUnknownOnce() {
        long id = profile("2027-01-03T21:00:00");
        assertThat(repo.claimPasswordNotice(id, "2027-01-03T21:00:00", 14, "2026-12-24T07:30:00")).isEqualTo(1);
        DbPasswordExpiryNotifier a = notifier(), b = notifier();
        DbPasswordExpiryNotifier.Result r1 = a.runOnce(NOW);
        DbPasswordExpiryNotifier.Result r2 = b.runOnce(NOW);
        assertThat(r1.stale() + r2.stale()).isEqualTo(1);
        assertThat(row(id).getPwNoticeState()).isEqualTo(DbPasswordExpiryNotifier.ST_UNKNOWN);
        assertThat(logs).extracting(NotificationLog::getEmailStatus)
                .containsExactly(DbPasswordExpiryNotifier.STATUS_RESULT_UNKNOWN);
        verify(email, never()).sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), anyBoolean(), any());

        // taze SENDING (başka pod gönderiyor) dokunulmaz
        long other = profile("2027-01-03T21:00:00");
        repo.claimPasswordNotice(other, "2027-01-03T21:00:00", 14, "2026-12-24T07:55:00");
        assertThat(notifier().runOnce(NOW).stale()).isZero();
        assertThat(row(other).getPwNoticeState()).isEqualTo("SENDING");
    }

    @Test
    @DisplayName("pasif takım / alıcısız takım izli SKIPPED; push yine denenir (alıcı yok ama push gitti = SENT)")
    void passiveTeamAndNoRecipient() {
        teamActive = false;
        long id = profile("2027-01-03T21:00:00");
        notifier().runOnce(NOW);
        assertThat(row(id).getPwNoticeState()).isEqualTo(DbPasswordExpiryNotifier.ST_SKIPPED);
        assertThat(logs).extracting(NotificationLog::getEmailStatus).containsExactly(DbPasswordExpiryNotifier.SKIP_TEAM_INACTIVE);
        verify(push, never()).enqueueTeamNoticeLocalized(anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString(), any());

        teamActive = true;
        logs.clear();
        when(escalation.teamEmailsForMonitor(7L, null)).thenReturn(List.of());
        long id2 = profile("2027-01-03T21:00:00");
        notifier().runOnce(NOW);
        assertThat(row(id2).getPwNoticeState()).isEqualTo(DbPasswordExpiryNotifier.ST_SENT);
        assertThat(logs).extracting(NotificationLog::getEmailStatus)
                .containsExactly(DbPasswordExpiryNotifier.SKIP_NO_RECIPIENT + " · push 2");

        // alıcılar okunamadı + push hatası → FAILED (yeniden denenmez)
        logs.clear();
        when(escalation.teamEmailsForMonitor(7L, null)).thenThrow(new IllegalStateException("db"));
        when(push.enqueueTeamNoticeLocalized(anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenThrow(new IllegalStateException("push"));
        long id3 = profile("2027-01-03T21:00:00");
        notifier().runOnce(NOW);
        assertThat(row(id3).getPwNoticeState()).isEqualTo(DbPasswordExpiryNotifier.ST_FAILED);
        assertThat(logs).extracting(NotificationLog::getEmailStatus)
                .containsExactly(DbPasswordExpiryNotifier.RECIPIENTS_UNREADABLE + " · push hatası");
    }

    @Test
    @DisplayName("14 günden uzak, süresiz ya da bilinmeyen hesaplar aday değildir")
    void farOrNeverIsNotCandidate() {
        long far = profile("2027-02-20T21:00:00");
        long never = profile("2027-01-03T21:00:00");
        repo.recordPasswordExpiry(never, DbPasswordExpiry.NEVER, null, "2026-12-24T07:00:00");
        DbPasswordExpiryNotifier.Result r = notifier().runOnce(NOW);
        assertThat(r.claimed()).isZero();
        assertThat(row(far).getPwNoticeState()).isNull();
        assertThat(logs).isEmpty();
    }
    @Test
    @DisplayName("inceleme 2026-12-24: en sıkı eşiği bildirilmiş 600 dolmuş satır + bu eşiği zaten bildirilmiş 520 satır, "
            + "büyük kimlikli yeni adayın önünü kesmez (SQL dışlar, sınır yalnız sahiplenme denemesini sayar)")
    void oldNotifiedRowsDoNotStarveNewCandidate() {
        for (int i = 0; i < 600; i++) {
            long id = profile("2026-11-01T21:00:00");
            assertThat(repo.claimPasswordNotice(id, "2026-11-01T21:00:00", 1, "2026-11-01T08:00:00")).isEqualTo(1);
            repo.finishPasswordNotice(id, "2026-11-01T08:00:00", DbPasswordExpiryNotifier.ST_SENT);
        }
        for (int i = 0; i < 520; i++) {
            long id = profile("2027-01-03T21:00:00");
            assertThat(repo.claimPasswordNotice(id, "2027-01-03T21:00:00", 14, "2026-12-23T08:00:00")).isEqualTo(1);
            repo.finishPasswordNotice(id, "2026-12-23T08:00:00", DbPasswordExpiryNotifier.ST_SENT);
        }
        long fresh = profile("2026-12-26T21:00:00");
        // en sıkı eşiği bildirilmiş dolmuş satırlar sorguda hiç dönmez
        assertThat(repo.findPasswordNoticeCandidates("2027-01-08T08:00:00", 0L,
                org.springframework.data.domain.PageRequest.of(0, 2000))).hasSize(521);

        DbPasswordExpiryNotifier.Result r = notifier().runOnce(NOW);

        assertThat(r.claimed()).isEqualTo(1);
        assertThat(r.alreadyClaimed()).isZero();
        assertThat(row(fresh).getPwNoticeThreshold()).isEqualTo(3);
        assertThat(row(fresh).getPwNoticeState()).isEqualTo(DbPasswordExpiryNotifier.ST_SENT);
        verify(email, times(1)).sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), anyBoolean(), any());
    }
}
