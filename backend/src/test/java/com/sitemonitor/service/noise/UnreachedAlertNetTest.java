package com.sitemonitor.service.noise;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.UserPushDeliveryRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.oncall.OnCallService;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Kimseye ulaşmayan alarm ağı (İ2 §11). Gerçek SQL (H2); test işlemi KAPALI — her adım uygulamadaki gibi kendi işleminde.
 * İki örnek = iki pod (aynı veritabanı).
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class UnreachedAlertNetTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired AlertEventRepository alerts;
    @Autowired NotificationLogRepository logs;
    @Autowired UserPushDeliveryRepository pushRepo;
    @Autowired AppUserRepository users;
    @Autowired TeamRepository teams;
    @Autowired CertificateInventoryRepository inventory;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Instant NOW = Instant.parse("2026-12-03T10:00:00Z");

    private final AppSettingsService settings = mock(AppSettingsService.class);
    private final EmailNotificationService email = mock(EmailNotificationService.class);
    private final UserPushService push = mock(UserPushService.class);
    private final OnCallService onCall = mock(OnCallService.class);
    private final SystemMaintenanceService sysMaint = mock(SystemMaintenanceService.class);
    private final AtomicInteger mails = new AtomicInteger();
    private final List<String[]> mailTo = new ArrayList<>();
    private boolean netOn = true;
    private Long teamId;
    private Long leaderId;

    /** Paylaşılan test bağlamı (aynı @DataJpaTest yapılandırması): sonraki sınıflara satır bırakılmaz. */
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM alert_unreached_notices");
        logs.deleteAll();
        alerts.deleteAll();
        users.deleteAll();
        teams.deleteAll();
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM alert_unreached_notices");
        logs.deleteAll();
        alerts.deleteAll();
        users.deleteAll();
        teams.deleteAll();
        mails.set(0);
        mailTo.clear();
        netOn = true;
        when(settings.getBoolean(anyString(), anyBoolean())).thenAnswer(i ->
                AlertNoiseSettings.KEY_NET_ENABLED.equals(i.getArgument(0)) ? netOn : (Object) i.getArgument(1));
        when(settings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
        when(settings.getString(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        when(email.getEmailFrom()).thenReturn("noreply@example.com");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenAnswer(i -> {
                    mails.incrementAndGet();
                    mailTo.add(i.getArgument(0));
                    return "SENT";
                });
        when(push.enqueueDirectLocalized(any(), any(), anyString(), any(), any(), any(), any(), anyString()))
                .thenReturn(Map.of("queued", 1));
        when(onCall.currentFor(any())).thenReturn(Map.of());
        AppUser leader = user("lider", "Takım Lideri", "lider@example.com", "USER");
        leaderId = leader.getId();
        user("admin", "Global Yönetici", "admin@example.com", "ADMIN");
        Team t = new Team();
        t.setName("Ödeme Sistemleri");
        t.setActive(true);
        t.setLeaderId(leaderId);
        teamId = teams.save(t).getId();
    }

    private AppUser user(String username, String name, String mail, String role) {
        AppUser u = new AppUser();
        u.setUsername(username);
        u.setDisplayName(name);
        u.setEmail(mail);
        u.setSystemRole(role);
        u.setActive(true);
        return users.save(u);
    }

    private UnreachedAlertNet net() {
        @SuppressWarnings("unchecked")
        ObjectProvider<SchedulerService> sp = mock(ObjectProvider.class);
        UnreachedAlertNet n = new UnreachedAlertNet(jdbc, settings, alerts, logs, pushRepo, users, teams, inventory, email, sp);
        n.setPush(push);
        n.setOnCall(onCall);
        n.setSystemMaintenance(sysMaint);
        return n;
    }

    private AlertEvent alarm(String level, Long team, Instant opened) {
        AlertEvent e = new AlertEvent();
        e.setDomain("https://odeme.example.com/saglik");
        e.setAlertType("HTTP_DOWN");
        e.setAlertLevel(level);
        e.setMessage("HTTP 503");
        e.setTeamId(team);
        e.setCreatedAt(ISO.format(opened));
        e.setLastReAlertAt(ISO.format(opened));
        return alerts.save(e);
    }

    private void logRow(Long alertId, String status, String trigger) {
        NotificationLog n = new NotificationLog();
        n.setAlertEventId(alertId);
        n.setSentAt(ISO.format(NOW.minusSeconds(1200)));
        n.setRecipientEmail("odeme@example.com");
        n.setRecipientName("Ödeme Sistemleri");
        n.setRecipientRole("TEAM");
        n.setSubject("x");
        n.setEmailStatus(status);
        n.setWebhookStatus("SKIPPED");
        n.setTrigger(trigger);
        logs.save(n);
    }

    private String state(Long alertId) {
        List<String> s = jdbc.queryForList("SELECT state FROM alert_unreached_notices WHERE alert_event_id = ?", String.class, alertId);
        return s.isEmpty() ? null : s.get(0);
    }

    private long netLogRows(Long alertId) {
        return logs.findAll().stream().filter(l -> alertId.equals(l.getAlertEventId())
                && UnreachedAlertNet.TRIGGER.equals(l.getTrigger())).count();
    }

    @Test
    @DisplayName("kapalı: tek bellek okuması — sorgu, satır, posta yok")
    void offDoesNothing() {
        netOn = false;
        alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        UnreachedAlertNet.Result r = net().runOnce(NOW);
        assertThat(r.off()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM alert_unreached_notices", Integer.class)).isZero();
        verifyNoInteractions(email, push);
    }

    @Test
    @DisplayName("hiç teslim yok: lider + nöbetçiye BİR kez posta + push; ikinci tur ve ikinci pod göndermez")
    void unreachedNotifiedOnceAcrossPods() {
        AlertEvent e = alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        logRow(e.getId(), "SKIPPED: e-posta kanalı kapalı", "INITIAL");
        UnreachedAlertNet.Result r = net().runOnce(NOW);
        assertThat(r.notified()).isEqualTo(1);
        assertThat(mails.get()).isEqualTo(1);
        assertThat(mailTo.get(0)).containsExactly("lider@example.com");
        assertThat(state(e.getId())).isEqualTo(UnreachedAlertNet.ST_SENT);
        assertThat(netLogRows(e.getId())).isEqualTo(1);
        verify(push).enqueueDirectLocalized(any(), eq(teamId), eq(UnreachedAlertNet.TRIGGER), any(), any(), any(), any(),
                eq("unreached:" + e.getId()));

        net().runOnce(NOW.plusSeconds(60));          // ikinci pod / ikinci tur
        assertThat(mails.get()).isEqualTo(1);
        assertThat(netLogRows(e.getId())).isEqualTo(1);
    }

    @Test
    @DisplayName("lider ve nöbetçi yok → global yöneticiler")
    void noLeaderGoesToGlobalAdmins() {
        Team t = teams.findById(teamId).orElseThrow();
        t.setLeaderId(null);
        teams.save(t);
        AlertEvent e = alarm("HIGH", teamId, NOW.minusSeconds(3600));
        net().runOnce(NOW);
        assertThat(mailTo).hasSize(1);
        assertThat(mailTo.get(0)).containsExactly("admin@example.com");
        assertThat(jdbc.queryForObject("SELECT audience FROM alert_unreached_notices WHERE alert_event_id = ?", String.class,
                e.getId())).isEqualTo(UnreachedAlertNet.AUD_GLOBAL_ADMINS);
    }

    @Test
    @DisplayName("nöbetçi de alıcıdır (lider + nöbetçi, aynı kişi bir kez)")
    void onCallIncluded() {
        AppUser oc = user("nobetci", "Nöbetçi Kişi", "nobet@example.com", "USER");
        when(onCall.currentFor(any())).thenReturn(Map.of(teamId, new OnCallService.OnCallPerson(teamId, oc.getId(),
                "nobetci", "Nöbetçi Kişi", "nobet@example.com", true, false, null)));
        alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        net().runOnce(NOW);
        assertThat(mailTo.get(0)).containsExactlyInAnyOrder("lider@example.com", "nobet@example.com");
    }

    @Test
    @DisplayName("sahipsiz alarm ağa girmez: posta yok, karar satırı SKIPPED")
    void ownerlessSkipped() {
        AlertEvent e = alarm("CRITICAL", null, NOW.minusSeconds(3600));
        net().runOnce(NOW);
        assertThat(mails.get()).isZero();
        assertThat(state(e.getId())).isEqualTo(UnreachedAlertNet.ST_SKIPPED);
        assertThat(logs.findAll()).anyMatch(l -> UnreachedAlertNet.SKIP_OWNERLESS.equals(l.getEmailStatus()));
    }

    @Test
    @DisplayName("teslim edilmiş alarm (SENT e-posta) → DELIVERED işareti, bildirim yok; WARNING seviye aday değil")
    void deliveredAndLowLevel() {
        AlertEvent ok = alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        logRow(ok.getId(), "SENT", "INITIAL");
        AlertEvent warn = alarm("WARNING", teamId, NOW.minusSeconds(3600));
        net().runOnce(NOW);
        assertThat(mails.get()).isZero();
        assertThat(state(ok.getId())).isEqualTo(UnreachedAlertNet.ST_DELIVERED);
        assertThat(state(warn.getId())).isNull();
    }

    @Test
    @DisplayName("bekleme süresi dolmamış / ilk bildirimi yarım (damga NULL) / kuyrukta e-posta → bekler, satır yok")
    void waits() {
        AlertEvent young = alarm("CRITICAL", teamId, NOW.minusSeconds(120));
        AlertEvent pending = alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        pending.setLastReAlertAt(null);
        alerts.save(pending);
        AlertEvent queued = alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        logRow(queued.getId(), "QUEUED_RETRY: 421", "INITIAL");
        UnreachedAlertNet.Result r = net().runOnce(NOW);
        assertThat(mails.get()).isZero();
        assertThat(state(young.getId())).isNull();
        assertThat(state(pending.getId())).isNull();
        assertThat(state(queued.getId())).isNull();
        assertThat(r.waiting()).isEqualTo(2);
    }

    @Test
    @DisplayName("sistem bakımı susturması: sahiplenme yok, susturma bitince gönderilir")
    void mutedThenSent() {
        AlertEvent e = alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        // gerçek hizmette susturma "telafi bekleniyor"u da kapsar (notificationsHeld = muted ∨ telafi) — sahte ikisini birlikte söyler
        when(sysMaint.notificationsMuted()).thenReturn(true);
        when(sysMaint.notificationsHeld()).thenReturn(true);
        net().runOnce(NOW);
        assertThat(state(e.getId())).isNull();
        assertThat(mails.get()).isZero();
        when(sysMaint.notificationsMuted()).thenReturn(false);
        when(sysMaint.notificationsHeld()).thenReturn(false);
        net().runOnce(NOW.plusSeconds(60));
        assertThat(mails.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("yarıda kalan SENDING (10 dk) → UNKNOWN + iz, YENİDEN gönderilmez")
    void staleSendingIsUnknownNotResent() {
        AlertEvent e = alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        jdbc.update("INSERT INTO alert_unreached_notices (alert_event_id, state, claimed_at, claimed_by, created_at) "
                + "VALUES (?, 'SENDING', ?, 'eski-pod', ?)", e.getId(), ISO.format(NOW.minusSeconds(900)), ISO.format(NOW.minusSeconds(900)));
        UnreachedAlertNet.Result r = net().runOnce(NOW);
        assertThat(r.stale()).isEqualTo(1);
        assertThat(state(e.getId())).isEqualTo(UnreachedAlertNet.ST_UNKNOWN);
        assertThat(mails.get()).isZero();
        assertThat(logs.findAll()).anyMatch(l -> UnreachedAlertNet.STATUS_RESULT_UNKNOWN.equals(l.getEmailStatus()));
        net().runOnce(NOW.plusSeconds(60));
        assertThat(mails.get()).isZero();
    }

    @Test
    @DisplayName("ağın kendi satırı alarmın teslimi sayılmaz — liste sayımı UNREACHED_NET satırını dışlar")
    void ownRowIsNotTeamDelivery() {
        AlertEvent e = alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        net().runOnce(NOW);
        assertThat(netLogRows(e.getId())).isEqualTo(1);
        List<Object[]> counts = logs.countByAlertIds(List.of(e.getId()));
        long sent = counts.isEmpty() ? 0 : ((Number) counts.get(0)[1]).longValue();
        assertThat(sent).as("ağın SENT satırı alarm listesinde 'gönderildi' sayılmaz").isZero();
    }

    @Test
    @DisplayName("teslim kanıtı (saf): SENT push teslim, taze PENDING bekler, eski PENDING ulaşmadı, sessiz saat özetsiz bekler")
    void evaluateTruthTable() {
        Instant now = NOW;
        List<Object[]> noLogs = List.of();
        assertThat(UnreachedAlertNet.evaluate(noLogs, List.<Object[]>of(new Object[]{1L, "SENT", ISO.format(now)}), now).verdict())
                .isEqualTo(UnreachedAlertNet.Verdict.DELIVERED);
        assertThat(UnreachedAlertNet.evaluate(noLogs, List.<Object[]>of(new Object[]{1L, "PENDING", ISO.format(now.minusSeconds(60))}), now)
                .verdict()).isEqualTo(UnreachedAlertNet.Verdict.WAIT);
        assertThat(UnreachedAlertNet.evaluate(noLogs, List.<Object[]>of(new Object[]{1L, "PENDING", ISO.format(now.minusSeconds(7200))}), now)
                .verdict()).isEqualTo(UnreachedAlertNet.Verdict.UNREACHED);
        assertThat(UnreachedAlertNet.evaluate(List.<Object[]>of(new Object[]{1L, "SKIPPED: sessiz saat", "SKIPPED", "QUIET_HOURS"}),
                List.of(), now).verdict()).isEqualTo(UnreachedAlertNet.Verdict.WAIT);
        assertThat(UnreachedAlertNet.evaluate(List.<Object[]>of(
                new Object[]{1L, "SKIPPED: sessiz saat", "SKIPPED", "QUIET_HOURS"},
                new Object[]{1L, "FAILED: smtp", "SKIPPED", "QUIET_DIGEST"}), List.of(), now).verdict())
                .isEqualTo(UnreachedAlertNet.Verdict.UNREACHED);
        assertThat(UnreachedAlertNet.evaluate(List.<Object[]>of(new Object[]{1L, "SENT", "SKIPPED", "ACK_NOTICE"}), List.of(), now)
                .verdict()).isEqualTo(UnreachedAlertNet.Verdict.UNREACHED);
        assertThat(UnreachedAlertNet.evaluate(List.<Object[]>of(new Object[]{1L, "SKIPPED", "SENT", "INITIAL"}), List.of(), now)
                .verdict()).isEqualTo(UnreachedAlertNet.Verdict.DELIVERED);
        UnreachedAlertNet.Evidence none = UnreachedAlertNet.evaluate(List.of(), List.of(), now);
        assertThat(none.verdict()).isEqualTo(UnreachedAlertNet.Verdict.UNREACHED);
        assertThat(none.reasons()).containsExactly("Bildirim kaydı yok");
        verify(email, never()).sendHtml(any(String[].class), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any());
    }


    @Test
    @DisplayName("teslim kanıtı: Teams Workflows 202 ACCEPTED webhook satırı teslim sayılır (prod kapısı 2026-12-24)")
    void acceptedWebhookIsDelivered() {
        UnreachedAlertNet.Evidence ev = UnreachedAlertNet.evaluate(List.<Object[]>of(
                new Object[]{1L, "SKIPPED: alıcı yok", com.sitemonitor.service.WebhookService.STATUS_ACCEPTED, "INITIAL"}),
                List.of(), NOW);
        assertThat(ev.verdict()).isEqualTo(UnreachedAlertNet.Verdict.DELIVERED);
        assertThat(ev.reasons()).isEmpty();
    }

    // ── inceleme 2026-12-03 düzeltmeleri ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("ORTA-3: susturma bitti, telafi sürüyor (held) → sahiplenme yok; telafi bitince bildirilir")
    void heldWaitsForCatchUp() {
        AlertEvent e = alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        when(sysMaint.notificationsMuted()).thenReturn(false);
        when(sysMaint.notificationsHeld()).thenReturn(true);
        net().runOnce(NOW);
        assertThat(state(e.getId())).isNull();
        assertThat(mails.get()).isZero();
        when(sysMaint.notificationsHeld()).thenReturn(false);
        net().runOnce(NOW.plusSeconds(60));
        assertThat(mails.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("ORTA-4: önde bekleyen (kuyruktaki) alarmlar sonrakileri aç bırakmaz — imleç sayfa sayfa ilerler")
    void cursorPreventsStarvation() {
        for (int i = 0; i < 3; i++) {
            AlertEvent q = alarm("CRITICAL", teamId, NOW.minusSeconds(4000 - i));
            logRow(q.getId(), "QUEUED_RETRY: 421", "INITIAL");   // bekler — DELIVERED da sayılmaz, listede kalır
        }
        AlertEvent unreached = alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        UnreachedAlertNet n = net();
        n.batch = 2;
        n.runOnce(NOW);                       // 1. sayfa: iki kuyruktaki alarm
        assertThat(mails.get()).isZero();
        n.runOnce(NOW.plusSeconds(60));       // 2. sayfa: üçüncü kuyruktaki + ulaşmayan
        assertThat(mails.get()).isEqualTo(1);
        assertThat(state(unreached.getId())).isEqualTo(UnreachedAlertNet.ST_SENT);
    }

    @Test
    @DisplayName("ŞÜPHELİ-2: izlemenin e-postası VE push'u bilerek kapalı → ağ tetiklenmez; karar bir kez yazılır")
    void channelsDeliberatelyOffNotNotified() {
        AlertEvent off = alarm("CRITICAL", teamId, NOW.minusSeconds(3600));
        off.setContextJson("{\"team_id\":" + teamId + ",\"mail_disabled\":true,\"push_disabled\":true}");
        alerts.save(off);
        net().runOnce(NOW);
        net().runOnce(NOW.plusSeconds(60));
        assertThat(mails.get()).isZero();
        verifyNoInteractions(push);
        assertThat(state(off.getId())).isEqualTo(UnreachedAlertNet.ST_SKIPPED);
        assertThat(logs.findAll().stream().filter(l -> UnreachedAlertNet.SKIP_CHANNELS_OFF.equals(l.getEmailStatus())).count())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("ŞÜPHELİ-2: yalnız biri kapalıysa (e-posta kapalı, push açık) ağ bugünkü gibi çalışır")
    void oneChannelOffStillNotifies() {
        assertThat(UnreachedAlertNet.channelsDeliberatelyOff(withCtx("{\"mail_disabled\":true}"))).isFalse();
        assertThat(UnreachedAlertNet.channelsDeliberatelyOff(withCtx("{\"push_disabled\":true}"))).isFalse();
        assertThat(UnreachedAlertNet.channelsDeliberatelyOff(withCtx("{\"mail_disabled\":true,\"push_disabled\":true}"))).isTrue();
        assertThat(UnreachedAlertNet.channelsDeliberatelyOff(withCtx("bozuk{"))).isFalse();
        assertThat(UnreachedAlertNet.channelsDeliberatelyOff(withCtx(null))).isFalse();
    }

    private static AlertEvent withCtx(String json) {
        AlertEvent e = new AlertEvent();
        e.setContextJson(json);
        return e;
    }
}
