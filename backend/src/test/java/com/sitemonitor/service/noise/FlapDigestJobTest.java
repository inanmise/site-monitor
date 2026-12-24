package com.sitemonitor.service.noise;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Titreşim freninin saatlik özeti (İ2 §14). Gerçek SQL (H2); iki örnek = iki pod (aynı veritabanı).
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class FlapDigestJobTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired AlertEventRepository alerts;
    @Autowired NotificationLogRepository logs;
    @Autowired TeamRepository teams;
    @Autowired CertificateInventoryRepository inventory;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    /** İstanbul 13:05 → özetlenecek saatler 10, 11, 12 (İstanbul). */
    private static final Instant NOW = Instant.parse("2026-12-03T10:05:00Z");

    private final AppSettingsService settings = mock(AppSettingsService.class);
    private final EmailNotificationService email = mock(EmailNotificationService.class);
    private final EscalationService escalation = mock(EscalationService.class);
    private final UserPushService push = mock(UserPushService.class);
    private final SystemMaintenanceService sysMaint = mock(SystemMaintenanceService.class);
    private final AtomicInteger mails = new AtomicInteger();
    private boolean on = true;
    private Long teamId;

    /** Paylaşılan test bağlamı (aynı @DataJpaTest yapılandırması): sonraki sınıflara satır bırakılmaz. */
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM alert_flap_digests");
        logs.deleteAll();
        alerts.deleteAll();
        teams.deleteAll();
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM alert_flap_digests");
        logs.deleteAll();
        alerts.deleteAll();
        teams.deleteAll();
        mails.set(0);
        on = true;
        when(settings.getBoolean(anyString(), anyBoolean())).thenAnswer(i ->
                AlertNoiseSettings.KEY_FLAP_ENABLED.equals(i.getArgument(0)) ? on : (Object) i.getArgument(1));
        when(settings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
        when(settings.getString(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        when(email.getEmailFrom()).thenReturn("noreply@example.com");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenAnswer(i -> { mails.incrementAndGet(); return "SENT"; });
        when(escalation.teamEmailsForMonitor(anyLong(), any())).thenReturn(List.of("odeme@example.com"));
        when(push.enqueueTeamNoticeLocalized(anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString(), any(), any()))
                .thenReturn(Map.of("queued", 2));
        when(sysMaint.notificationsMuted()).thenReturn(false);
        Team t = new Team();
        t.setName("Ödeme Sistemleri");
        t.setActive(true);
        teamId = teams.save(t).getId();
    }

    private FlapDigestJob job() {
        @SuppressWarnings("unchecked")
        ObjectProvider<SchedulerService> sp = mock(ObjectProvider.class);
        FlapDigestJob j = new FlapDigestJob(jdbc, settings, alerts, inventory, teams, escalation, email, logs, sp);
        j.setPush(push);
        j.setSystemMaintenance(sysMaint);
        return j;
    }

    private AlertEvent suppressed(String createdAtUtc) {
        return suppressedFor(teamId, createdAtUtc);
    }

    private AlertEvent suppressedFor(Long team, String createdAtUtc) {
        AlertEvent e = new AlertEvent();
        e.setDomain("https://odeme.example.com/saglik");
        e.setAlertType("HTTP_DOWN");
        e.setAlertLevel("HIGH");
        e.setMessage("HTTP 503");
        e.setTeamId(team);
        e.setCreatedAt(createdAtUtc);
        e.setResolved(false);
        e = alerts.save(e);
        alerts.setFlapBrake(e.getId(), FlapBrake.SUPPRESSED);
        return e;
    }

    private List<NotificationLog> digestLogs() {
        return logs.findAll().stream().filter(l -> FlapDigestJob.TRIGGER.equals(l.getTrigger())).toList();
    }

    private String state(String hourKey) {
        List<String> s = jdbc.queryForList("SELECT state FROM alert_flap_digests WHERE team_id = ? AND hour_key = ?",
                String.class, teamId, hourKey);
        return s.isEmpty() ? null : s.get(0);
    }

    @Test
    @DisplayName("oturma sınırı: bitmiş + 2 dk oturmuş İstanbul saatleri özetlenir")
    void settledLimit() {
        assertThat(FlapDigestJob.settledLimit(NOW).getHour()).isEqualTo(13);
        // saat sonundan 1 dk sonra 12:00–13:00 henüz oturmadı
        assertThat(FlapDigestJob.settledLimit(Instant.parse("2026-12-03T10:01:00Z")).getHour()).isEqualTo(12);
    }

    @Test
    @DisplayName("ORTA-6: bekleyen saatler son 7 günden okunur, en eskisi önce; işlenen saat bir daha okunmaz")
    void pendingHoursBacklog() {
        suppressed("2026-11-30T05:10:00");   // üç gün önce, İstanbul 08:10 — eski 3 saatlik pencerenin çok dışında
        suppressed("2026-12-03T09:20:00");   // İstanbul 12:20
        suppressed("2026-12-03T10:01:00");   // İstanbul 13:01 — henüz oturmadı
        suppressed("2026-11-20T05:10:00");   // 7 günden eski — kapsam dışı
        assertThat(job().pendingHours(NOW)).extracting(h -> h.toLocalDateTime().toString())
                .containsExactly("2026-11-30T08:00", "2026-12-03T12:00");
        job().runOnce(NOW);
        assertThat(mails.get()).isEqualTo(2);
        assertThat(job().pendingHours(NOW)).isEmpty();
    }

    @Test
    @DisplayName("ORTA-6: fren sonradan kapatıldı — önceden frenlenmiş açılışların özeti yine BİR KEZ gider")
    void pendingSummarizedWhenSwitchedOff() {
        suppressed("2026-12-03T09:20:00");
        on = false;
        FlapDigestJob.Result r = job().runOnce(NOW);
        assertThat(r.skipped()).isFalse();
        assertThat(r.digests()).isEqualTo(1);
        assertThat(mails.get()).isEqualTo(1);
        assertThat(job().runOnce(NOW).skipped()).isTrue();
        assertThat(mails.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("ORTA-6: sahipsiz açılışların saati de işlenmiş sayılır (her tur yeniden okunmaz)")
    void ownerlessHourMarkedDone() {
        suppressedFor(null, "2026-12-03T09:20:00");
        assertThat(job().pendingHours(NOW)).hasSize(1);
        job().runOnce(NOW);
        assertThat(mails.get()).isZero();
        assertThat(job().pendingHours(NOW)).isEmpty();
    }

    @Test
    @DisplayName("ORTA-3: susturma bitti, telafi sürüyor (held) — tur bekler, sahiplenme yok; telafi bitince gider")
    void heldWaitsForCatchUp() {
        suppressed("2026-12-03T09:20:00");
        when(sysMaint.notificationsHeld()).thenReturn(true);
        job().runOnce(NOW);
        assertThat(state("2026-12-03T12")).isNull();
        assertThat(mails.get()).isZero();
        when(sysMaint.notificationsHeld()).thenReturn(false);
        job().runOnce(NOW);
        assertThat(mails.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("ŞÜPHELİ-3: özet push'u kendi türüyle (FLAP_DIGEST) ve özetteki alarmların aileleriyle kuyruğa girer")
    void pushTypeAndFamilies() {
        suppressed("2026-12-03T09:20:00");
        job().runOnce(NOW);
        verify(push).enqueueTeamNoticeLocalized(eq(teamId), eq(FlapDigestJob.TRIGGER), eq("WARNING"), eq(FlapDigestJob.PUSH_TYPE),
                anyString(), any(), eq("flap:" + teamId + ":2026-12-03T12"), any(),
                argThat(f -> f != null && f.contains("http") && f.size() == 1));
    }

    @Test
    @DisplayName("kapalı ve bekleyen özet yok: tek ucuz saat okuması, satır / posta yok; zamanlanmış tur saatte bir bakar")
    void offDoesNothing() {
        on = false;
        AlertEventRepository repo = mock(AlertEventRepository.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<SchedulerService> sp = mock(ObjectProvider.class);
        FlapDigestJob j = new FlapDigestJob(jdbc, settings, repo, inventory, teams, escalation, email, logs, sp);
        assertThat(j.runOnce(NOW).skipped()).isTrue();
        verify(repo).findFlapSuppressedHourBuckets(anyString(), anyString(), anyInt());
        verifyNoMoreInteractions(repo);
        verifyNoInteractions(email);
        j.scheduledRun();
        j.scheduledRun();
        // bekleyen saat yok: ön kapı kilit / yan işe gitmez; saatte bir tek ucuz okuma (runOnce'unki + ilk zamanlanmış tur)
        verify(sp, never()).getIfAvailable();
        verify(repo, times(2)).findFlapSuppressedHourBuckets(anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("takım × saat başına TEK özet: iki pod aynı turu koşar, posta bir kez gider; her alarma iz satırı")
    void oncePerTeamHourAcrossPods() {
        AlertEvent a = suppressed("2026-12-03T09:20:00");   // İstanbul 12:20
        AlertEvent b = suppressed("2026-12-03T09:40:00");
        suppressed("2026-12-03T10:01:00");                  // İstanbul 13:01 — henüz özetlenmez
        FlapDigestJob.Result r1 = job().runOnce(NOW);
        FlapDigestJob.Result r2 = job().runOnce(NOW);
        assertThat(r1.digests()).isEqualTo(1);
        assertThat(r1.teamsNotified()).isEqualTo(1);
        assertThat(r1.alerts()).isEqualTo(2);
        assertThat(r2.digests()).isZero();
        assertThat(mails.get()).isEqualTo(1);
        assertThat(state("2026-12-03T12")).isEqualTo(FlapDigestJob.ST_SENT);
        assertThat(digestLogs()).extracting(NotificationLog::getAlertEventId).containsExactlyInAnyOrder(a.getId(), b.getId());
        assertThat(digestLogs()).allMatch(l -> l.getEmailStatus().startsWith("SENT") && l.getEmailStatus().contains("push 2"));
    }

    @Test
    @DisplayName("sistem bakımı susturması: özet gönderilmez, satır SKIPPED ve iz kalır; sonra yeniden gönderilmez")
    void mutedSkippedWithTrace() {
        suppressed("2026-12-03T09:20:00");
        when(sysMaint.notificationsMuted()).thenReturn(true);
        assertThat(job().runOnce(NOW).teamsNotified()).isZero();
        assertThat(state("2026-12-03T12")).isEqualTo(FlapDigestJob.ST_SKIPPED);
        assertThat(digestLogs()).singleElement().extracting(NotificationLog::getEmailStatus).isEqualTo(FlapDigestJob.SKIP_MUTED);
        when(sysMaint.notificationsMuted()).thenReturn(false);
        job().runOnce(NOW);
        assertThat(mails.get()).isZero();
    }

    @Test
    @DisplayName("alıcı yok: SKIPPED + iz; alıcılar okunamadı: FAILED + iz")
    void noRecipientAndUnreadable() {
        suppressed("2026-12-03T08:20:00");   // İstanbul 11:20
        when(escalation.teamEmailsForMonitor(anyLong(), any())).thenReturn(List.of());
        when(push.enqueueTeamNoticeLocalized(anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString(), any(), any()))
                .thenReturn(Map.of("queued", 0));
        job().runOnce(NOW);
        assertThat(state("2026-12-03T11")).isEqualTo(FlapDigestJob.ST_SKIPPED);
        assertThat(digestLogs()).singleElement().extracting(NotificationLog::getEmailStatus).isEqualTo(FlapDigestJob.SKIP_NO_RECIPIENT);

        suppressed("2026-12-03T09:20:00");
        when(escalation.teamEmailsForMonitor(anyLong(), any())).thenThrow(new IllegalStateException("db"));
        job().runOnce(NOW);
        assertThat(state("2026-12-03T12")).isEqualTo(FlapDigestJob.ST_FAILED);
        assertThat(mails.get()).isZero();
    }

    @Test
    @DisplayName("yarıda kalan talep (SENDING > 1 sa): UNKNOWN + iz, YENİDEN gönderilmez")
    void staleSendingBecomesUnknown() {
        suppressed("2026-12-03T09:20:00");
        jdbc.update("INSERT INTO alert_flap_digests (team_id, hour_key, state, alert_count, claimed_at) VALUES (?, ?, 'SENDING', 1, ?)",
                teamId, "2026-12-03T12", ISO.format(NOW.minusSeconds(2 * 3600)));
        FlapDigestJob.Result r = job().runOnce(NOW);
        assertThat(r.stale()).isEqualTo(1);
        assertThat(state("2026-12-03T12")).isEqualTo(FlapDigestJob.ST_UNKNOWN);
        assertThat(mails.get()).isZero();
        assertThat(digestLogs()).singleElement().extracting(NotificationLog::getEmailStatus)
                .isEqualTo(FlapDigestJob.STATUS_RESULT_UNKNOWN);
        // ikinci tur: zaten kapandı, ikinci iz yok
        job().runOnce(NOW);
        assertThat(digestLogs()).hasSize(1);
    }

    @Test
    @DisplayName("pasif takım: özet gönderilmez, SKIPPED + iz")
    void inactiveTeam() {
        Team t = teams.findById(teamId).orElseThrow();
        t.setActive(false);
        teams.save(t);
        suppressed("2026-12-03T09:20:00");
        job().runOnce(NOW);
        assertThat(state("2026-12-03T12")).isEqualTo(FlapDigestJob.ST_SKIPPED);
        assertThat(digestLogs()).singleElement().extracting(NotificationLog::getEmailStatus).isEqualTo(FlapDigestJob.SKIP_TEAM_INACTIVE);
        assertThat(mails.get()).isZero();
    }

    // ── prod kapısı 2026-12-24: sahipliği okunamayan açılış saati kapatmaz ────────────────────────────────

    private FlapDigestJob jobWithInventory(CertificateInventoryRepository inv) {
        @SuppressWarnings("unchecked")
        ObjectProvider<SchedulerService> sp = mock(ObjectProvider.class);
        FlapDigestJob j = new FlapDigestJob(jdbc, settings, alerts, inv, teams, escalation, email, logs, sp);
        j.setPush(push);
        j.setSystemMaintenance(sysMaint);
        return j;
    }

    private AlertEvent suppressedInventoryRouted(String createdAtUtc) {
        AlertEvent e = new AlertEvent();
        e.setDomain("portal.example.com");
        e.setAlertType("ACCESSIBILITY");
        e.setAlertLevel("HIGH");
        e.setMessage("erişilemiyor");
        e.setTeamId(teamId);
        e.setCreatedAt(createdAtUtc);
        e.setResolved(false);
        e = alerts.save(e);
        alerts.setFlapBrake(e.getId(), FlapBrake.SUPPRESSED);
        return e;
    }

    @Test
    @DisplayName("prod kapısı: sahipliği okunamayan açılış varken saat sahiplenilmez/kapanmaz; sonraki sağlıklı turda özete girer")
    void ownerReadFailureKeepsHourOpen() {
        AlertEvent a = suppressed("2026-12-03T09:20:00");
        AlertEvent b = suppressedInventoryRouted("2026-12-03T09:30:00");
        CertificateInventoryRepository inv = mock(CertificateInventoryRepository.class);
        when(inv.findByDomain(anyString()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db yok"))
                .thenReturn(java.util.Optional.empty());
        FlapDigestJob j = jobWithInventory(inv);
        FlapDigestJob.Result r1 = j.runOnce(NOW);
        assertThat(r1.digests()).isZero();
        assertThat(mails.get()).isZero();
        assertThat(state("2026-12-03T12")).isNull();
        assertThat(j.pendingHours(NOW)).hasSize(1);
        FlapDigestJob.Result r2 = j.runOnce(NOW);
        assertThat(r2.digests()).isEqualTo(1);
        assertThat(mails.get()).isEqualTo(1);
        assertThat(state("2026-12-03T12")).isEqualTo(FlapDigestJob.ST_SENT);
        assertThat(digestLogs()).extracting(NotificationLog::getAlertEventId).containsExactlyInAnyOrder(a.getId(), b.getId());
        assertThat(j.pendingHours(NOW)).isEmpty();
    }

    @Test
    @DisplayName("prod kapısı: sahiplik deneme tavanında okunabilenler gönderilir, düşen açılışa FAILED iz, saat kapanır")
    void ownerReadFailureCapWritesTrace() {
        AlertEvent a = suppressed("2026-12-03T09:20:00");
        AlertEvent b = suppressedInventoryRouted("2026-12-03T09:30:00");
        CertificateInventoryRepository inv = mock(CertificateInventoryRepository.class);
        when(inv.findByDomain(anyString())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db yok"));
        FlapDigestJob j = jobWithInventory(inv);
        for (int i = 1; i < FlapDigestJob.OWNER_READ_MAX_TRIES; i++) {
            j.runOnce(NOW);
            assertThat(mails.get()).as("tur %d", i).isZero();
            assertThat(state("2026-12-03T12")).isNull();
        }
        j.runOnce(NOW);
        assertThat(mails.get()).isEqualTo(1);
        assertThat(state("2026-12-03T12")).isEqualTo(FlapDigestJob.ST_SENT);
        assertThat(digestLogs()).filteredOn(l -> a.getId().equals(l.getAlertEventId()))
                .singleElement().extracting(NotificationLog::getEmailStatus).asString().startsWith("SENT");
        assertThat(digestLogs()).filteredOn(l -> b.getId().equals(l.getAlertEventId()))
                .singleElement().extracting(NotificationLog::getEmailStatus).isEqualTo(FlapDigestJob.STATUS_OWNER_UNREAD);
        assertThat(j.pendingHours(NOW)).isEmpty();
    }
}
