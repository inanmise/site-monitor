package com.sitemonitor.service.adsync;

import com.sitemonitor.model.AdAccountSyncRun;
import com.sitemonitor.model.LdapSettings;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.AdAccountSyncRunRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.LdapDirectoryService;
import com.sitemonitor.service.LdapDirectoryService.AccountPresence;
import com.sitemonitor.service.LdapDirectoryService.AccountSession;
import com.sitemonitor.service.LdapDirectoryService.DirectoryUnavailableException;
import com.sitemonitor.service.LdapDirectoryService.SyncEntry;
import com.sitemonitor.service.LdapSettingsService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.userlife.UserImpactService;
import com.sitemonitor.service.userlife.UserLifecycleQueries;
import com.sitemonitor.service.userlife.UserLifecycleQueries.SyncCandidate;
import com.sitemonitor.service.userlife.UserLifecycleQueries.UserRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Gece AD hesap eşitlemesi (Y2): sahte dizin oturumuyla tur gövdesi. Kritik korumalar — AD okunamazsa HİÇ kimse pasife
 * alınmaz; eşik aşılırsa tur durur; yerel / bootstrap hesap asla değişmez; kuru koşu yazmaz.
 */
class AdAccountSyncServiceTest {

    static final Instant NOW = Instant.parse("2026-12-03T02:30:00Z");

    AppSettingsService settings;
    LdapSettingsService ldapSettings;
    LdapDirectoryService ldap;
    UserLifecycleQueries q;
    UserService users;
    AuditService audit;
    AdAccountSyncRunRepository runs;
    EmailNotificationService email;
    NotificationLogRepository logs;
    UserImpactService impact;
    AdAccountSyncService svc;
    FakeSession session;
    AtomicInteger opened;
    Map<Long, UserRow> rows;
    List<AdAccountSyncRun> saved;

    static final class FakeSession implements AccountSession {
        final Map<String, SyncEntry> entries = new HashMap<>();
        final Set<String> failOn = new HashSet<>();
        final List<String> looked = new ArrayList<>();
        boolean closed;

        @Override public SyncEntry lookup(String username) {
            looked.add(username);
            if (failOn.contains(username)) throw new DirectoryUnavailableException("AD okunamadı", null);
            return entries.getOrDefault(username, new SyncEntry(AccountPresence.FOUND, "512", "0", Map.of()));
        }
        @Override public Instant bindPasswordExpiresAt() { return null; }
        @Override public void close() { closed = true; }
    }

    static SyncCandidate cand(long id, String username) {
        return new SyncCandidate(id, username, "Kişi " + id, username.toLowerCase() + "@x.com", null, null, null, null, 7L);
    }

    @BeforeEach
    void setUp() {
        settings = mock(AppSettingsService.class);
        when(settings.getBoolean(eq(UserLifecycleSettings.KEY_ENABLED), anyBoolean())).thenReturn(true);
        when(settings.getInt(eq(UserLifecycleSettings.KEY_MAX_PCT), anyInt())).thenReturn(10);
        when(settings.getInt(eq(UserLifecycleSettings.KEY_MAX_MIN), anyInt())).thenReturn(5);
        when(settings.getString(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        ldapSettings = mock(LdapSettingsService.class);
        LdapSettings ls = new LdapSettings();
        ls.setEnabled(true);
        ls.setHost("ldap.corp");
        ls.setBaseDn("DC=corp,DC=local");
        when(ldapSettings.getOrDefaults()).thenReturn(ls);
        ldap = mock(LdapDirectoryService.class);
        q = mock(UserLifecycleQueries.class);
        users = mock(UserService.class);
        audit = mock(AuditService.class);
        runs = mock(AdAccountSyncRunRepository.class);
        saved = new ArrayList<>();
        when(runs.save(any())).thenAnswer(inv -> {
            AdAccountSyncRun r = inv.getArgument(0);
            if (r.getId() == null) r.setId(41L + saved.size());
            saved.add(r);
            return r;
        });
        when(runs.claimNotify(anyLong())).thenReturn(1);
        email = mock(EmailNotificationService.class);
        when(email.sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any())).thenReturn("SENT");
        logs = mock(NotificationLogRepository.class);
        impact = mock(UserImpactService.class);
        svc = new AdAccountSyncService(settings, ldapSettings, ldap, q, users, audit, runs, email, logs, impact);
        svc.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        svc.setBootstrapUsername("admin");
        session = new FakeSession();
        opened = new AtomicInteger();
        svc.setSessionOpener(() -> {
            opened.incrementAndGet();
            return session;
        });
        rows = new HashMap<>();
        when(q.users(anyCollection())).thenAnswer(inv -> {
            Collection<Long> ids = inv.getArgument(0);
            List<UserRow> out = new ArrayList<>();
            for (Long id : ids) if (rows.containsKey(id)) out.add(rows.get(id));
            return out;
        });
    }

    /** {@code n} LDAP adayı (N1..Nn), hepsi etkin LDAP satırı. */
    List<SyncCandidate> population(int n) {
        List<SyncCandidate> l = new ArrayList<>();
        for (long i = 1; i <= n; i++) {
            l.add(cand(i, "N" + i));
            rows.put(i, new UserRow(i, "N" + i, "Kişi " + i, "n" + i + "@x.com", "USER", "LDAP", true, 7L, null, null, null, null));
        }
        when(q.activeLdapUsers(anyInt())).thenReturn(l);
        return l;
    }

    static SyncEntry disabled() { return new SyncEntry(AccountPresence.FOUND, "514", "0", Map.of()); }

    static SyncEntry notFound() { return new SyncEntry(AccountPresence.NOT_FOUND, null, null, Map.of()); }

    static SyncEntry expired() {
        return new SyncEntry(AccountPresence.FOUND, "512", AdAccountSyncRulesTest.fileTime(NOW.minusSeconds(86_400)), Map.of());
    }

    void verifyDeactivated(long id) {
        verify(users).updateUser(eq(id), any(), any(), any(), any(), any(), eq(false), any());
    }

    void verifyNobodyDeactivated() {
        verify(users, never()).updateUser(anyLong(), any(), any(), any(), any(), any(), any(Boolean.class), any());
        verify(audit, never()).recordSystemEvent(eq("USER_AD_SYNC_DEACTIVATE"), any(), any(), any());
    }

    @Test
    void disabledNotFoundAndExpiredAreDeactivated_othersUntouched() {
        population(60);
        session.entries.put("N3", disabled());
        session.entries.put("N10", notFound());
        session.entries.put("N20", expired());

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.status()).isEqualTo(AdAccountSyncRun.DONE);
        assertThat(r.outcome()).isEqualTo(AdAccountSyncService.OUT_OK);
        assertThat(r.affected()).isEqualTo(3);
        assertThat(r.deactivated()).isEqualTo(3);
        verifyDeactivated(3);
        verifyDeactivated(10);
        verifyDeactivated(20);
        verify(users, times(3)).updateUser(anyLong(), any(), any(), any(), any(), any(), eq(false), any());
        verify(audit, times(3)).recordSystemEvent(eq("USER_AD_SYNC_DEACTIVATE"), eq("USER"), any(), any());
        assertThat(session.looked).hasSize(60);
        assertThat(session.closed).isTrue();
    }

    @Test
    void directoryUnreadableMidRound_nobodyDeactivated() {
        population(60);
        session.entries.put("N2", disabled());     // ÖNCE bir aday bulunmuş olsa da
        session.entries.put("N4", notFound());
        session.failOn.add("N30");

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.status()).isEqualTo(AdAccountSyncRun.ABORTED);
        assertThat(r.outcome()).isEqualTo(AdAccountSyncService.OUT_UNREADABLE);
        verifyNobodyDeactivated();
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        assertThat(session.closed).isTrue();
    }

    @Test
    void everyAccountMissingInAd_treatedAsUnreadable_nobodyDeactivated() {
        // 3 hesaplık küçük kurum (oran eşiğinin en az 5 kişisinin altında): arama tabanı yanlış / okuma yetkisi yok →
        // hepsi "bulunamadı" döner. Bu bir okuma sonucu değildir; hiç kimse pasife alınmaz.
        population(3);
        for (int i = 1; i <= 3; i++) session.entries.put("N" + i, notFound());

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.status()).isEqualTo(AdAccountSyncRun.ABORTED);
        assertThat(r.outcome()).isEqualTo(AdAccountSyncService.OUT_UNREADABLE);
        verifyNobodyDeactivated();
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void someAccountsMissing_othersFound_missingOnesAreDeactivated() {
        population(3);
        session.entries.put("N1", notFound());

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.status()).isEqualTo(AdAccountSyncRun.DONE);
        verifyDeactivated(1);
        verify(users, times(1)).updateUser(anyLong(), any(), any(), any(), any(), any(), eq(false), any());
    }

    @Test
    void sessionCannotBeOpened_nobodyDeactivated() {
        population(10);
        svc.setSessionOpener(() -> { throw new DirectoryUnavailableException("bind başarısız", null); });

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.status()).isEqualTo(AdAccountSyncRun.ABORTED);
        assertThat(r.outcome()).isEqualTo(AdAccountSyncService.OUT_UNREADABLE);
        verifyNobodyDeactivated();
    }

    @Test
    void thresholdExceeded_roundStopsWithoutChanges_adminsWarned() {
        population(20);
        for (int i = 1; i <= 6; i++) session.entries.put("N" + i, disabled());   // %30 ve ≥ 5
        rows.put(900L, new UserRow(900L, "admin", "Yönetici", "admin@x.com", "ADMIN", "LOCAL", true, null, null, null, null, null));
        when(q.allUsers()).thenReturn(List.of(rows.get(900L)));

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.status()).isEqualTo(AdAccountSyncRun.ABORTED);
        assertThat(r.outcome()).isEqualTo(AdAccountSyncService.OUT_THRESHOLD);
        assertThat(r.affected()).isEqualTo(6);
        verifyNobodyDeactivated();
        verify(audit).recordSystemEvent(eq("USER_AD_SYNC_ABORT"), eq("AD_SYNC"), any(), any());
        verify(email).sendHtml(any(), any(), eq(com.sitemonitor.service.mail.AdAccountSyncMail.subjectAborted()), any(), any(),
                any(), anyBoolean(), any());
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logs, atLeastOnce()).save(log.capture());
        assertThat(log.getAllValues()).anySatisfy(n -> {
            assertThat(n.getTrigger()).isEqualTo(AdAccountSyncService.TRIGGER);
            assertThat(n.getEmailStatus()).startsWith("SENT");
        });
    }

    @Test
    void dryRun_listsButChangesNothing() {
        population(60);
        session.entries.put("N5", disabled());

        AdAccountSyncService.RunResult r = svc.run("MANUAL", "ali", true);

        assertThat(r.status()).isEqualTo(AdAccountSyncRun.DRY_RUN);
        assertThat(r.affected()).isEqualTo(1);
        verifyNobodyDeactivated();
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        assertThat(saved.get(saved.size() - 1).getCandidatesJson()).contains("\"N5\"").contains("DISABLED");
    }

    @Test
    void bootstrapAdminIsNeverLookedUpOrDeactivated() {
        List<SyncCandidate> l = new ArrayList<>(population(60));
        l.add(new SyncCandidate(99, " Admin ", "Kurulum", "a@x.com", null, null, null, null, null));
        when(q.activeLdapUsers(anyInt())).thenReturn(l);
        session.entries.put(" Admin ", disabled());
        session.entries.put("Admin", disabled());

        svc.run("SCHEDULED", "system", false);

        assertThat(session.looked).doesNotContain(" Admin ", "Admin");
        verify(users, never()).updateUser(eq(99L), any(), any(), any(), any(), any(), any(Boolean.class), any());
    }

    @Test
    void localOrAlreadyPassiveAccountIsRecheckedAndSkipped() {
        population(60);
        session.entries.put("N7", disabled());
        session.entries.put("N8", disabled());
        rows.put(7L, new UserRow(7L, "N7", "Kişi 7", null, "USER", "LOCAL", true, 7L, null, null, null, null));   // arada yerele döndü
        rows.put(8L, new UserRow(8L, "N8", "Kişi 8", null, "USER", "LDAP", false, 7L, null, null, null, null));   // zaten pasif

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.affected()).isEqualTo(2);
        assertThat(r.deactivated()).isZero();
        verifyNobodyDeactivated();
    }

    @Test
    void notConfigured_skipsWithoutOpeningDirectory() {
        LdapSettings off = new LdapSettings();
        off.setEnabled(false);
        when(ldapSettings.getOrDefaults()).thenReturn(off);

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.status()).isEqualTo(AdAccountSyncRun.SKIPPED);
        assertThat(r.outcome()).isEqualTo(AdAccountSyncService.OUT_NOT_CONFIGURED);
        assertThat(opened.get()).isZero();
        verify(q, never()).activeLdapUsers(anyInt());
    }

    @Test
    void settingOff_scheduledRoundSkips() {
        when(settings.getBoolean(eq(UserLifecycleSettings.KEY_ENABLED), anyBoolean())).thenReturn(false);

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.outcome()).isEqualTo(AdAccountSyncService.OUT_SETTING_OFF);
        assertThat(opened.get()).isZero();
    }

    @Test
    void tooManyAccounts_roundStops() {
        List<SyncCandidate> l = new ArrayList<>();
        for (long i = 1; i <= AdAccountSyncService.MAX_ACCOUNTS + 1; i++) l.add(cand(i, "N" + i));
        when(q.activeLdapUsers(anyInt())).thenReturn(l);

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.outcome()).isEqualTo(AdAccountSyncService.OUT_TOO_MANY);
        assertThat(opened.get()).isZero();
        verifyNobodyDeactivated();
    }

    @Test
    void shutdownStopsTheReadPhase() {
        population(60);
        session.entries.put("N2", disabled());
        svc.onContextClosed();

        AdAccountSyncService.RunResult r = svc.run("SCHEDULED", "system", false);

        assertThat(r.outcome()).isEqualTo(AdAccountSyncService.OUT_STOPPING);
        verifyNobodyDeactivated();
    }

    @Test
    void deactivationMail_onceToGlobalAdmins_mutedMaintenanceLeavesTrace() {
        population(60);
        session.entries.put("N3", disabled());
        UserRow admin = new UserRow(900L, "admin", "Yönetici", "admin@x.com", "ADMIN", "LOCAL", true, null, null, null, null, null);
        when(q.allUsers()).thenReturn(List.of(admin));

        svc.run("SCHEDULED", "system", false);
        verify(email, times(1)).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(runs).finishNotify(anyLong(), eq("SENT"));

        // Bakım susturması: posta yok, SKIPPED izi var.
        SystemMaintenanceService sm = mock(SystemMaintenanceService.class);
        when(sm.notificationsMuted()).thenReturn(true);
        svc.setMaintenance(sm);
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);
        svc.notifyDeactivated(5L, List.of(Map.of("id", 3, "username", "N3", "name", "Kişi 3", "reason", "DISABLED")), null);
        verify(email, times(1)).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(logs, atLeastOnce()).save(log.capture());
        assertThat(log.getAllValues()).anySatisfy(n -> assertThat(n.getEmailStatus()).isEqualTo("SKIPPED: sistem bakımı"));
        verify(runs).finishNotify(5L, "SKIPPED");
    }

    @Test
    void notificationClaimedElsewhere_noMail() {
        when(runs.claimNotify(anyLong())).thenReturn(0);
        when(q.allUsers()).thenReturn(List.of(
                new UserRow(900L, "admin", "Yönetici", "admin@x.com", "ADMIN", "LOCAL", true, null, null, null, null, null)));

        svc.notifyDeactivated(5L, List.of(Map.of("id", 3, "username", "N3", "reason", "DISABLED")), null);

        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(runs, never()).finishNotify(anyLong(), anyString());
    }

    @Test
    void fireMinute_followsTheCron() {
        assertThat(AdAccountSyncService.fireMinute("0 30 2 * * *", Instant.parse("2026-12-02T23:30:20Z"))).isTrue();   // 02:30 İstanbul
        assertThat(AdAccountSyncService.fireMinute("0 30 2 * * *", Instant.parse("2026-12-02T23:31:00Z"))).isFalse();
        assertThat(AdAccountSyncService.fireMinute("bozuk", Instant.parse("2026-12-02T23:30:00Z"))).isFalse();
    }

    @Test
    void outcomesAreUnique() {
        assertThat(new HashSet<>(AdAccountSyncService.OUTCOMES)).hasSize(AdAccountSyncService.OUTCOMES.size());
    }

    // ── Bildirim yarıda kalırsa (pod öldü) — son durum ──

    private static AdAccountSyncRun closedRun(long id, String status, String finishedAt, String deactivatedJson, int count) {
        AdAccountSyncRun r = new AdAccountSyncRun();
        r.setId(id);
        r.setStatus(status);
        r.setStartedAt("2026-12-02T23:30:00");
        r.setFinishedAt(finishedAt);
        r.setDeactivatedCount(count);
        r.setDeactivatedJson(deactivatedJson);
        return r;
    }

    @Test
    void doneRunNeverNotified_nextRoundSettlesAndSendsOnce() {
        // Tur DONE yazıldı, pod bildirimden önce öldü (notify_state NULL); sonraki tur başında bildirim sahiplenilip gönderilir.
        when(q.allUsers()).thenReturn(List.of(
                new UserRow(900L, "admin", "Yönetici", "admin@x.com", "ADMIN", "LOCAL", true, null, null, null, null, null)));
        AdAccountSyncRun dead = closedRun(30L, AdAccountSyncRun.DONE, "2026-12-03T02:00:00",
                "[{\"id\":3,\"username\":\"N3\",\"name\":\"Kişi 3\",\"reason\":\"DISABLED\"}]", 1);
        when(runs.findUnnotified(anyString(), any())).thenReturn(List.of(dead));

        svc.settleStale();

        verify(runs).claimNotify(30L);
        verify(email, times(1)).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(runs).finishNotify(30L, "SENT");
    }

    @Test
    void unnotifiedRunOlderThanTwoDays_skippedWithTrace_noMail() {
        AdAccountSyncRun old = closedRun(31L, AdAccountSyncRun.DONE, "2026-11-28T02:00:00",
                "[{\"id\":3,\"username\":\"N3\",\"reason\":\"DISABLED\"}]", 1);
        when(runs.findUnnotified(anyString(), any())).thenReturn(List.of(old));
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);

        svc.settleStale();

        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(runs).finishNotify(31L, "SKIPPED");
        verify(logs).save(log.capture());
        assertThat(log.getValue().getEmailStatus()).isEqualTo(AdAccountSyncService.STATUS_NOTIFY_TOO_OLD);
    }

    @Test
    void staleSendingNotification_becomesUnknownWithOneTrace_neverResent() {
        AdAccountSyncRun sending = closedRun(32L, AdAccountSyncRun.DONE, "2026-12-03T00:00:00", "[]", 2);
        when(runs.findStaleNotify(anyString(), any())).thenReturn(List.of(sending));
        when(runs.markNotifyUnknown(32L)).thenReturn(1);
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);

        svc.settleStale();

        verify(runs).markNotifyUnknown(32L);
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(runs, never()).claimNotify(32L);
        verify(logs).save(log.capture());
        assertThat(log.getValue().getEmailStatus()).isEqualTo(AdAccountSyncService.STATUS_NOTIFY_UNKNOWN);

        // Başka pod kazandıysa (0 satır) iz yok.
        org.mockito.Mockito.clearInvocations(logs);
        when(runs.markNotifyUnknown(32L)).thenReturn(0);
        svc.settleStale();
        verify(logs, never()).save(any());
    }

    @Test
    void twoManagerAccountsSharingAnAddress_oneMailWithBothTeamsPeople() {
        // Aynı kişinin iki hesabı (MP / N), farklı takımları yönetiyor, aynı e-posta: tek posta, iki takımın kişisi de içinde.
        when(q.allUsers()).thenReturn(List.of(
                new UserRow(801L, "MP801", "Müdür", "mgr@x.com", "TEAM_ADMIN", "LDAP", true, 10L, null, null, null, null),
                new UserRow(802L, "N801", "Müdür", "MGR@x.com", "TEAM_ADMIN", "LDAP", true, 20L, null, null, null, null)));
        when(q.teams()).thenReturn(List.of(
                new UserLifecycleQueries.TeamRow(10L, "Takım On", true, null, null, null),
                new UserLifecycleQueries.TeamRow(20L, "Takım Yirmi", true, null, null, null)));
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);

        svc.notifyDeactivated(5L, List.of(
                Map.of("id", 3, "username", "N3", "name", "Kişi Üç", "reason", "DISABLED", "team_id", 10),
                Map.of("id", 4, "username", "N4", "name", "Kişi Dört", "reason", "DISABLED", "team_id", 20)), null);

        verify(email, times(1)).sendHtml(any(), any(), any(), any(), text.capture(), any(), anyBoolean(), any());
        assertThat(text.getValue()).contains("Kişi Üç").contains("Kişi Dört");
        verify(runs).finishNotify(5L, "SENT");
    }

    @Test
    void sendException_logsClassNameNotRawMessage() {
        when(q.allUsers()).thenReturn(List.of(
                new UserRow(900L, "admin", "Yönetici", "admin@x.com", "ADMIN", "LOCAL", true, null, null, null, null, null)));
        when(email.sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any()))
                .thenThrow(new IllegalStateException("smtp.corp.local:25 iç ayrıntı"));
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);

        svc.notifyDeactivated(5L, List.of(Map.of("id", 3, "username", "N3", "reason", "DISABLED")), null);

        verify(logs).save(log.capture());
        assertThat(log.getValue().getEmailStatus()).isEqualTo("FAILED: IllegalStateException");
    }
}
