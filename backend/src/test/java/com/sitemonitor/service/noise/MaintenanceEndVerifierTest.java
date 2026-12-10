package com.sitemonitor.service.noise;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AlertKeyOwnershipService;
import com.sitemonitor.service.AlertLiveContextService;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.MaintenanceService;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Bakım sonu doğrulaması ve özeti (İ2 §10). Talep tablosu ve günlük gerçek (H2); pencere / izleme bağlamı sahte.
 * İki örnek = iki pod.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class MaintenanceEndVerifierTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired NotificationLogRepository logs;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Instant END = Instant.parse("2026-12-03T09:00:00Z");

    private final AppSettingsService settings = mock(AppSettingsService.class);
    private final MaintenanceWindowRepository windows = mock(MaintenanceWindowRepository.class);
    private final MaintenanceService maintenance = mock(MaintenanceService.class);
    private final AlertKeyOwnershipService keyOwnership = mock(AlertKeyOwnershipService.class);
    private final AlertLiveContextService liveContext = mock(AlertLiveContextService.class);
    private final AlertEventRepository alertRepo = mock(AlertEventRepository.class);
    private final TeamRepository teamRepo = mock(TeamRepository.class);
    private final AppUserRepository userRepo = mock(AppUserRepository.class);
    private final EscalationService escalation = mock(EscalationService.class);
    private final EmailNotificationService email = mock(EmailNotificationService.class);
    private final UserPushService push = mock(UserPushService.class);
    private final SystemMaintenanceService sysMaint = mock(SystemMaintenanceService.class);
    private final SchedulerService scheduler = mock(SchedulerService.class);
    private final List<String[]> mailTo = new ArrayList<>();
    private final List<String> mailSubjects = new ArrayList<>();
    private MaintenanceWindow window;

    /** Paylaşılan test bağlamı (aynı @DataJpaTest yapılandırması): sonraki sınıflara satır bırakılmaz. */
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM maintenance_end_checks");
        logs.deleteAll();
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM maintenance_end_checks");
        logs.deleteAll();
        mailTo.clear();
        mailSubjects.clear();
        when(settings.getString(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        when(settings.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
        when(settings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
        when(email.getEmailFrom()).thenReturn("noreply@example.com");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenAnswer(i -> { mailTo.add(i.getArgument(0)); mailSubjects.add(i.getArgument(2)); return "SENT"; });
        window = new MaintenanceWindow();
        window.setId(31L);
        window.setName("Ödeme altyapısı yaması");
        window.setVerifyAtEnd(true);
        window.setActive(true);
        window.setAllMonitors(false);
        window.setTeamId(14L);
        window.setCreatedBy("ayse");
        when(windows.findByVerifyAtEndTrueAndActiveTrue()).thenReturn(List.of(window));
        when(windows.findById(31L)).thenReturn(Optional.of(window));
        when(maintenance.occurrencesBetween(eq(window), any(), any(), anyInt()))
                .thenReturn(List.<Instant[]>of(new Instant[]{END.minusSeconds(3600), END}));
        when(maintenance.targetsOf(window)).thenReturn(List.of("odeme.example.com", "db.example.com:5432"));
        when(keyOwnership.monitorsOn(any(), anyInt())).thenReturn(List.of(
                new AlertKeyOwnershipService.KeyMonitor("odeme.example.com", "http", 1L, "Ödeme sağlık", 14L),
                new AlertKeyOwnershipService.KeyMonitor("db.example.com:5432", "port", 2L, "Ödeme DB", 14L),
                new AlertKeyOwnershipService.KeyMonitor("db.example.com:5432", "dns", 3L, "Ödeme DNS", 14L),
                new AlertKeyOwnershipService.KeyMonitor("odeme.example.com", "cert", 4L, "Sertifika", 14L)));
        when(scheduler.forceMonitorDue(anyString(), anyLong())).thenReturn(true);
        AppUser ayse = new AppUser();
        ayse.setUsername("ayse");
        ayse.setEmail("ayse@example.com");
        when(userRepo.findByUsernameAndActiveTrue("ayse")).thenReturn(Optional.of(ayse));
        Team t = new Team();
        t.setId(14L);
        t.setName("Ödeme Sistemleri");
        t.setActive(true);
        when(teamRepo.findById(14L)).thenReturn(Optional.of(t));
        when(escalation.teamEmailsForMonitor(eq(14L), any())).thenReturn(List.of("odeme@example.com", "AYSE@example.com"));
        when(push.enqueueTeamNoticeLocalized(anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(Map.of("queued", 3));
        // açık alarmlar: biri pencerenin takımının (sayılır), biri başka takımın (sayılmaz — ORTA-8)
        when(alertRepo.findTop500ByResolvedFalseAndDomainIn(any())).thenReturn(List.of(
                openAlert("odeme.example.com", 14L), openAlert("db.example.com:5432", 99L)));
        when(sysMaint.notificationsMuted()).thenReturn(false);
    }

    private static com.sitemonitor.model.AlertEvent openAlert(String domain, Long team) {
        com.sitemonitor.model.AlertEvent e = new com.sitemonitor.model.AlertEvent();
        e.setDomain(domain);
        e.setAlertType("HTTP_DOWN");
        e.setTeamId(team);
        e.setResolved(false);
        return e;
    }

    private MaintenanceEndVerifier verifier() {
        @SuppressWarnings("unchecked")
        ObjectProvider<SchedulerService> sp = mock(ObjectProvider.class);
        MaintenanceEndVerifier v = new MaintenanceEndVerifier(jdbc, settings, windows, maintenance, keyOwnership, liveContext,
                alertRepo, teamRepo, userRepo, escalation, email, logs, sp);
        v.setPush(push);
        v.setSystemMaintenance(sysMaint);
        return v;
    }

    private String state() {
        List<String> s = jdbc.queryForList("SELECT state FROM maintenance_end_checks WHERE window_id = 31", String.class);
        return s.isEmpty() ? null : s.get(0);
    }

    private List<NotificationLog> verifyLogs() {
        return logs.findAll().stream().filter(l -> MaintenanceEndVerifier.TRIGGER.equals(l.getTrigger())).toList();
    }

    private void lastCheck(String type, Long id, Instant at, String status) {
        when(liveContext.lastCheck(type, id)).thenReturn(Map.of("last_check_at", ISO.format(at), "status", status));
    }

    @Test
    @DisplayName("bitiş: oluşum bir kez sahiplenilir (iki pod), yalnız doğrulanan ailelerin vadesi sıfırlanır")
    void claimOnceAndForce() {
        Instant now = END.plusSeconds(30);
        MaintenanceEndVerifier.Result r1 = verifier().runOnce(now, scheduler);
        MaintenanceEndVerifier.Result r2 = verifier().runOnce(now.plusSeconds(60), scheduler);
        assertThat(r1.claimed()).isEqualTo(1);
        assertThat(r1.forced()).isEqualTo(3);           // http, port, dns — sertifika değil
        assertThat(r2.claimed()).isZero();
        assertThat(state()).isEqualTo(MaintenanceEndVerifier.ST_WAITING);
        verify(scheduler).forceMonitorDue("http", 1L);
        verify(scheduler, never()).forceMonitorDue(eq("cert"), anyLong());
        assertThat(mailTo).isEmpty();                   // özet 5 dk sonra
    }

    @Test
    @DisplayName("5 dk sonra özet: sağlıklı / sorunlu / henüz kontrol edilmedi; açan kişi + takım (tekrarsız), push, iz")
    void summaryAfterDelay() {
        verifier().runOnce(END.plusSeconds(30), scheduler);
        lastCheck("http", 1L, END.plusSeconds(90), "up");
        lastCheck("port", 2L, END.plusSeconds(95), "down");
        lastCheck("dns", 3L, END.minusSeconds(600), "up");          // bitişten ÖNCE → "henüz kontrol edilmedi"
        MaintenanceEndVerifier.Result r = verifier().runOnce(END.plusSeconds(6 * 60), scheduler);
        assertThat(r.summaries()).isEqualTo(1);
        assertThat(state()).isEqualTo(MaintenanceEndVerifier.ST_SENT);
        assertThat(mailTo).hasSize(1);
        assertThat(mailTo.get(0)).containsExactly("ayse@example.com", "odeme@example.com");
        assertThat(mailSubjects.get(0)).contains("Ödeme altyapısı yaması");
        String counts = jdbc.queryForObject("SELECT counts FROM maintenance_end_checks WHERE window_id = 31", String.class);
        assertThat(counts).isEqualTo("t=3;h=1;f=1;u=1;a=1;x=0;p=0");
        assertThat(MaintenanceEndVerifier.parseCounts(counts))
                .containsEntry("total", 3L).containsEntry("healthy", 1L).containsEntry("failing", 1L)
                .containsEntry("unchecked", 1L).containsEntry("open_alarms", 1L);
        assertThat(verifyLogs()).singleElement().satisfies(l -> {
            assertThat(l.getEmailStatus()).isEqualTo("SENT · push 3");
            assertThat(l.getAlertEventId()).isZero();
        });
        verify(push).enqueueTeamNoticeLocalized(eq(14L), eq(MaintenanceEndVerifier.TRIGGER), eq("HIGH"), anyString(), anyString(),
                any(), eq("mverify:31:" + ISO.format(END)), any());
        // tekrar tur: ikinci özet yok
        verifier().runOnce(END.plusSeconds(7 * 60), scheduler);
        assertThat(mailTo).hasSize(1);
    }

    @Test
    @DisplayName("seçenek arada kapatılırsa özet gitmez, SKIPPED + iz; pencere silinirse de")
    void optionTurnedOffOrWindowGone() {
        verifier().runOnce(END.plusSeconds(30), scheduler);
        window.setVerifyAtEnd(false);
        verifier().runOnce(END.plusSeconds(6 * 60), scheduler);
        assertThat(state()).isEqualTo(MaintenanceEndVerifier.ST_SKIPPED);
        assertThat(verifyLogs()).singleElement().extracting(NotificationLog::getEmailStatus)
                .isEqualTo(MaintenanceEndVerifier.SKIP_OPTION_OFF);
        assertThat(mailTo).isEmpty();
    }

    @Test
    @DisplayName("sistem bakımı susturması: özet gönderilmez, SKIPPED + iz")
    void mutedSkipped() {
        verifier().runOnce(END.plusSeconds(30), scheduler);
        when(sysMaint.notificationsMuted()).thenReturn(true);
        verifier().runOnce(END.plusSeconds(6 * 60), scheduler);
        assertThat(state()).isEqualTo(MaintenanceEndVerifier.ST_SKIPPED);
        assertThat(verifyLogs()).singleElement().extracting(NotificationLog::getEmailStatus).isEqualTo(MaintenanceEndVerifier.SKIP_MUTED);
        assertThat(mailTo).isEmpty();
        verify(push, never()).enqueueTeamNoticeLocalized(anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString(), any());
    }

    @Test
    @DisplayName("seçenek kapalı pencereler: talep yok, zorlanan izleme yok (bugünkü davranış)")
    void offWindowsDoNothing() {
        when(windows.findByVerifyAtEndTrueAndActiveTrue()).thenReturn(List.of());
        MaintenanceEndVerifier.Result r = verifier().runOnce(END.plusSeconds(30), scheduler);
        assertThat(r.claimed()).isZero();
        assertThat(state()).isNull();
        verify(scheduler, never()).forceMonitorDue(anyString(), anyLong());
        assertThat(verifyLogs()).isEmpty();
    }

    @Test
    @DisplayName("tüm izlemeler pencereleri ve 2 saatten eski bitişler işlenmez")
    void allMonitorsAndOldEndsIgnored() {
        window.setAllMonitors(true);
        assertThat(verifier().runOnce(END.plusSeconds(30), scheduler).claimed()).isZero();
        window.setAllMonitors(false);
        assertThat(verifier().runOnce(END.plusSeconds(3 * 3600), scheduler).claimed()).isZero();
    }

    @Test
    @DisplayName("yarıda kalan gönderim (SENDING > 30 dk): UNKNOWN + iz, YENİDEN gönderilmez")
    void staleSendingUnknown() {
        jdbc.update("INSERT INTO maintenance_end_checks (window_id, occurrence_end, state, summary_due_at, claimed_at, claimed_by) "
                + "VALUES (31, ?, 'SENDING', ?, ?, 'pod-x')", ISO.format(END), ISO.format(END.plusSeconds(300)),
                ISO.format(END.plusSeconds(300)));
        MaintenanceEndVerifier.Result r = verifier().runOnce(END.plusSeconds(3600), scheduler);
        assertThat(r.stale()).isEqualTo(1);
        assertThat(state()).isEqualTo(MaintenanceEndVerifier.ST_UNKNOWN);
        assertThat(verifyLogs()).singleElement().extracting(NotificationLog::getEmailStatus)
                .isEqualTo(MaintenanceEndVerifier.STATUS_RESULT_UNKNOWN);
        assertThat(mailTo).isEmpty();
    }

    @Test
    @DisplayName("alıcı yok (açan pasif, takım adresi boş): SKIPPED + iz; push kuyruğa girerse SENT sayılır")
    void noRecipient() {
        when(userRepo.findByUsernameAndActiveTrue("ayse")).thenReturn(Optional.empty());
        when(escalation.teamEmailsForMonitor(eq(14L), any())).thenReturn(List.of());
        when(push.enqueueTeamNoticeLocalized(anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(Map.of("queued", 0));
        verifier().runOnce(END.plusSeconds(30), scheduler);
        verifier().runOnce(END.plusSeconds(6 * 60), scheduler);
        assertThat(state()).isEqualTo(MaintenanceEndVerifier.ST_SKIPPED);
        assertThat(verifyLogs()).singleElement().extracting(NotificationLog::getEmailStatus)
                .isEqualTo(MaintenanceEndVerifier.SKIP_NO_RECIPIENT);
        verify(email, times(0)).sendHtml(any(String[].class), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any());
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("sayılar dil bağımsız saklanır; eski / bozuk biçim null, okunamayan açık alarm yok sayılır")
    void countsFormatAndParse() {
        assertThat(MaintenanceEndVerifier.formatCounts(4, 2, 1, 1, -1)).isEqualTo("t=4;h=2;f=1;u=1;a=-1;x=0;p=0");
        assertThat(MaintenanceEndVerifier.parseCounts("t=4;h=1;f=0;u=1;a=0;x=2;p=3"))
                .containsEntry("unreadable", 2L).containsEntry("paused", 3L);
        assertThat(MaintenanceEndVerifier.parseCounts("t=4;h=2;f=1;u=1;a=-1"))
                .containsEntry("total", 4L).containsEntry("open_alarms", null);
        assertThat(MaintenanceEndVerifier.parseCounts("toplam 3 · sağlıklı 3")).isNull();
        assertThat(MaintenanceEndVerifier.parseCounts("t=x;h=1")).isNull();
        assertThat(MaintenanceEndVerifier.parseCounts("h=1")).isNull();
        assertThat(MaintenanceEndVerifier.parseCounts(null)).isNull();
        assertThat(MaintenanceEndVerifier.parseCounts("t=2;zz=9")).containsOnlyKeys("total");
    }


    // ── inceleme 2026-12-03 düzeltmeleri ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("ORTA-8: kapsam = pencerenin sahip takımı + ETKİN izlemeler; başka takımınki zorlanmaz / listelenmez, "
            + "duraklatılmış izleme 'bekliyor' sayılmaz, ayrı sayılır")
    void scopeAndActiveOnly() {
        when(keyOwnership.monitorsOn(any(), anyInt())).thenReturn(List.of(
                new AlertKeyOwnershipService.KeyMonitor("odeme.example.com", "http", 1L, "Ödeme sağlık", 14L, true),
                new AlertKeyOwnershipService.KeyMonitor("db.example.com:5432", "port", 2L, "Başka takımın DB'si", 99L, true),
                new AlertKeyOwnershipService.KeyMonitor("db.example.com:5432", "dns", 3L, "Duraklatılmış DNS", 14L, false)));
        MaintenanceEndVerifier.Result r = verifier().runOnce(END.plusSeconds(30), scheduler);
        assertThat(r.forced()).isEqualTo(1);
        verify(scheduler).forceMonitorDue("http", 1L);
        verify(scheduler, never()).forceMonitorDue("port", 2L);
        verify(scheduler, never()).forceMonitorDue("dns", 3L);
        lastCheck("http", 1L, END.plusSeconds(90), "up");
        verifier().runOnce(END.plusSeconds(6 * 60), scheduler);
        String counts = jdbc.queryForObject("SELECT counts FROM maintenance_end_checks WHERE window_id = 31", String.class);
        assertThat(counts).isEqualTo("t=1;h=1;f=0;u=0;a=1;x=0;p=1");
        verify(liveContext, never()).lastCheck("port", 2L);
    }

    @Test
    @DisplayName("ORTA-8: sahipsiz pencerede yalnız takımsız izlemeler kapsamdadır")
    void ownerlessWindowScope() {
        assertThat(MaintenanceEndVerifier.inScope(null, null)).isTrue();
        assertThat(MaintenanceEndVerifier.inScope(null, 14L)).isFalse();
        assertThat(MaintenanceEndVerifier.inScope(14L, 14L)).isTrue();
        assertThat(MaintenanceEndVerifier.inScope(14L, null)).isFalse();
        assertThat(MaintenanceEndVerifier.inScope(14L, 99L)).isFalse();
    }

    @Test
    @DisplayName("ORTA-8: son kontrolü okunamayan izleme 'henüz kontrol edilmedi' değil, ayrı 'okunamadı' sayılır")
    void unreadableIsSeparate() {
        verifier().runOnce(END.plusSeconds(30), scheduler);
        lastCheck("http", 1L, END.plusSeconds(90), "up");
        when(liveContext.lastCheck("port", 2L)).thenThrow(new IllegalStateException("db"));
        lastCheck("dns", 3L, END.plusSeconds(95), "up");
        verifier().runOnce(END.plusSeconds(6 * 60), scheduler);
        String counts = jdbc.queryForObject("SELECT counts FROM maintenance_end_checks WHERE window_id = 31", String.class);
        assertThat(counts).isEqualTo("t=3;h=2;f=0;u=0;a=1;x=1;p=0");
        assertThat(mailSubjects.get(0)).contains("okunamadı");
    }

    @Test
    @DisplayName("ORTA-3: susturma bitti, telafi sürüyor (held) → özet bekler (WAITING kalır); telafi bitince gider")
    void heldWaitsForCatchUp() {
        verifier().runOnce(END.plusSeconds(30), scheduler);
        when(sysMaint.notificationsHeld()).thenReturn(true);
        verifier().runOnce(END.plusSeconds(6 * 60), scheduler);
        assertThat(state()).isEqualTo(MaintenanceEndVerifier.ST_WAITING);
        assertThat(mailTo).isEmpty();
        when(sysMaint.notificationsHeld()).thenReturn(false);
        verifier().runOnce(END.plusSeconds(7 * 60), scheduler);
        assertThat(state()).isEqualTo(MaintenanceEndVerifier.ST_SENT);
    }

    @Test
    @DisplayName("DÜŞÜK-4: doğrulamalı pencere ve bekleyen satır yoksa tur gerekmiyor (kilit alınmaz)")
    void cheapGate() {
        when(windows.existsByVerifyAtEndTrueAndActiveTrue()).thenReturn(false);
        assertThat(verifier().hasWork()).isFalse();
        jdbc.update("INSERT INTO maintenance_end_checks (window_id, occurrence_end, state, summary_due_at, claimed_at, claimed_by) "
                + "VALUES (31, ?, 'WAITING', ?, ?, 'pod-x')", ISO.format(END), ISO.format(END.plusSeconds(300)), ISO.format(END));
        assertThat(verifier().hasWork()).isTrue();
        jdbc.update("DELETE FROM maintenance_end_checks");
        when(windows.existsByVerifyAtEndTrueAndActiveTrue()).thenReturn(true);
        assertThat(verifier().hasWork()).isTrue();
    }
}
