package com.sitemonitor.service.oncall;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.OnCallReminderPref;
import com.sitemonitor.model.OnCallSchedule;
import com.sitemonitor.model.OnCallStartReminder;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.OnCallOverrideRepository;
import com.sitemonitor.repository.OnCallReminderPrefRepository;
import com.sitemonitor.repository.OnCallScheduleRepository;
import com.sitemonitor.repository.OnCallStartReminderRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Kişisel nöbet başlangıç hatırlatması (İ3 §12, 2026-12-03). Gerçek SQL (H2): tercih, çizelge, talep satırı ve
 * {@code notification_logs}; test işlemi KAPALI ({@code NOT_SUPPORTED}) — her adım kendi işleminde kesinleşir. İki servis
 * örneği = iki pod (aynı veritabanı). Varsayılan kapalı: tercih yoksa tek {@code exists} sorgusu, kilit / hesap yok.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class OnCallStartReminderServiceTest {

    @Autowired OnCallScheduleRepository schedules;
    @Autowired OnCallOverrideRepository overrides;
    @Autowired OnCallReminderPrefRepository prefs;
    @Autowired OnCallStartReminderRepository reminders;
    @Autowired NotificationLogRepository logs;

    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TeamRepository teams = mock(TeamRepository.class);
    private final EmailNotificationService email = mock(EmailNotificationService.class);
    private final UserPushService push = mock(UserPushService.class);
    private final SystemMaintenanceService maintenance = mock(SystemMaintenanceService.class);
    private final AlertEventRepository alerts = mock(AlertEventRepository.class);

    /** Pazartesi 2026-12-07 09:00 İstanbul = 06:00Z — kişi 10'un nöbeti başlar. */
    static final Instant START = Instant.parse("2026-12-07T06:00:00Z");

    private final AtomicInteger mails = new AtomicInteger();
    private final List<String> pushTexts = new CopyOnWriteArrayList<>();
    private final List<String> pushKeys = new CopyOnWriteArrayList<>();
    private volatile String mailResult = "SENT";
    private ExecutorService pool;
    private AppUser person;
    private Team team;

    @BeforeEach
    void setUp() {
        reminders.deleteAll();
        prefs.deleteAll();
        logs.deleteAll();
        overrides.deleteAll();
        schedules.deleteAll();
        mails.set(0);
        pushTexts.clear();
        pushKeys.clear();
        mailResult = "SENT";
        pool = Executors.newFixedThreadPool(2);
        Team t = new Team();
        t.setId(5L);
        t.setName("Ödeme Sistemleri ve Kart Operasyonları Takımı (Genel Müdürlük / İstanbul)");
        t.setActive(true);
        team = t;
        when(teams.findAllById(any())).thenAnswer(i -> team == null ? List.of() : List.of(team));
        person = user(10L, true, "ayse@example.com");
        when(users.findOnCallReminderRows(anyCollection())).thenAnswer(i -> ((java.util.Collection<?>) i.getArgument(0)).contains(10L)
                ? List.<Object[]>of(row(person)) : List.<Object[]>of());
        when(email.getEmailFrom()).thenReturn("noreply@example.com");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenAnswer(i -> { mails.incrementAndGet(); return mailResult; });
        when(push.enqueueDirectLocalized(anyList(), any(), anyString(), anyString(), anyString(), any(), any(), anyString()))
                .thenAnswer(i -> {
                    UserPushService.LocalizedText txt = i.getArgument(6);
                    pushTexts.add(txt.tr());
                    pushKeys.add(i.getArgument(7));
                    return Map.of("queued", 1);
                });
        when(alerts.findOpenOwnershipRowsForTeam(5L)).thenReturn(List.<Object[]>of(
                new Object[]{1L, 5L, "PING_DOWN", null}, new Object[]{2L, 5L, "HTTP_DOWN", null}, new Object[]{3L, 5L, "PORT_DOWN", null}));
        OnCallSchedule s = new OnCallSchedule();
        s.setTeamId(5L);
        s.setEnabled(true);
        s.setRotation(OnCallSchedule.WEEKLY);
        s.setAnchor("2026-12-07T09:00");
        s.setMemberIds("10,11");
        schedules.save(s);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    private static Object[] row(AppUser u) {
        return new Object[]{u.getId(), u.getUsername(), u.getDisplayName(), u.getEmail(), u.getActive(), u.getPushOptOut(), u.getPushLang()};
    }

    private static AppUser user(long id, boolean active, String mail) {
        AppUser u = new AppUser();
        u.setId(id);
        u.setUsername("N" + id);
        u.setDisplayName("Ayşe Yılmaz (Dijital Kanallar / Ödeme Sistemleri Uzmanı)");
        u.setEmail(mail);
        u.setActive(active);
        return u;
    }

    private void pref(boolean enabled, int minutes, boolean push, boolean mail) {
        OnCallReminderPref p = new OnCallReminderPref();
        p.setUserId(10L);
        p.setEnabled(enabled);
        p.setMinutesBefore(minutes);
        p.setPush(push);
        p.setMail(mail);
        prefs.save(p);
    }

    private OnCallStartReminderService pod(Instant now) {
        OnCallStartReminderService s = new OnCallStartReminderService(prefs, reminders,
                new OnCallService(schedules, overrides, users), users, teams, logs);
        s.setEmail(email);
        s.setPush(push);
        s.setSystemMaintenance(maintenance);
        s.setAlertEvents(alerts);
        s.appUrl = "https://sm.example.com";
        s.clock = Clock.fixed(now, ZoneOffset.UTC);
        return s;
    }

    private List<NotificationLog> traces() {
        return logs.findAll().stream().filter(l -> OnCallStartReminderService.TRIGGER.equals(l.getTrigger())).toList();
    }

    @Test
    @DisplayName("pencere dışı: başlangıca 61 dk varken 60 dk tercihi gönderilmez; sürmekte olan nöbet hatırlatılmaz")
    void outsideWindowAndInProgress() {
        pref(true, 60, true, true);
        assertThat(pod(START).tick(START.minusSeconds(61 * 60)).sent()).isZero();
        assertThat(pod(START).tick(START.plusSeconds(5 * 60)).sent()).isZero();
        assertThat(reminders.count()).isZero();
        assertThat(mails.get()).isZero();
        assertThat(pushTexts).isEmpty();
    }

    @Test
    @DisplayName("iki pod aynı anda: TEK e-posta + TEK push + TEK iz satırı; ikinci tur yeniden göndermez")
    void onceAcrossTwoPods() throws Exception {
        pref(true, 60, true, true);
        Instant now = START.minusSeconds(60 * 60);
        OnCallStartReminderService a = pod(now), b = pod(now);
        CyclicBarrier go = new CyclicBarrier(2);
        Future<OnCallStartReminderService.TickResult> fa = pool.submit(() -> { go.await(5, TimeUnit.SECONDS); return a.tick(now); });
        Future<OnCallStartReminderService.TickResult> fb = pool.submit(() -> { go.await(5, TimeUnit.SECONDS); return b.tick(now); });
        int sent = fa.get(30, TimeUnit.SECONDS).sent() + fb.get(30, TimeUnit.SECONDS).sent();
        assertThat(sent).isEqualTo(1);
        assertThat(mails.get()).isEqualTo(1);
        assertThat(pushTexts).hasSize(1);
        assertThat(pushKeys.get(0)).isEqualTo("oncall-start:5:10:2026-12-07T06:00:00");
        assertThat(traces()).hasSize(1);
        assertThat(traces().get(0).getEmailStatus()).startsWith("SENT").contains("push: queued");
        assertThat(traces().get(0).getRecipientRole()).isEqualTo("ONCALL");
        assertThat(reminders.findAll()).singleElement().extracting(OnCallStartReminder::getStatus).isEqualTo("SENT");
        // Sonraki tur (bir dakika sonra) aynı dilimi yeniden göndermez.
        assertThat(pod(now.plusSeconds(60)).tick(now.plusSeconds(60)).sent()).isZero();
        assertThat(mails.get()).isEqualTo(1);
        assertThat(traces()).hasSize(1);
    }

    @Test
    @DisplayName("metin GERÇEK kalan süreyi söyler (tercih 60, kalan 20 dk); açık alarm sayısı ve İstanbul saati")
    void textUsesRealRemaining() {
        pref(true, 60, true, false);
        Instant now = START.minusSeconds(20 * 60);
        assertThat(pod(now).tick(now).sent()).isEqualTo(1);
        assertThat(pushTexts.get(0)).contains("20 dk sonra").contains("Pzt 09:00").contains("Açık alarm: 3.");
        assertThat(mails.get()).isZero();   // e-posta tercihi kapalı
        assertThat(traces().get(0).getEmailStatus()).startsWith("SKIPPED: e-posta kapalı");
    }

    @Test
    @DisplayName("açık alarm sayısı okunamazsa '0' denmez — push metninde sayı hiç yazılmaz")
    void unreadableOpenAlertsNotZero() {
        when(alerts.findOpenOwnershipRowsForTeam(anyLong())).thenThrow(new RuntimeException("db"));
        pref(true, 30, true, false);
        Instant now = START.minusSeconds(30 * 60);
        assertThat(pod(now).tick(now).sent()).isEqualTo(1);
        assertThat(pushTexts.get(0)).doesNotContain("Açık alarm");
    }

    @Test
    @DisplayName("yarıda kalmış talep (SENDING > 15 dk): iki pod → tek UNKNOWN + tek iz; yeniden gönderilmez")
    void staleSendingUnknownOnce() {
        pref(true, 60, true, true);
        OnCallStartReminder r = new OnCallStartReminder();
        r.setUserId(10L);
        r.setTeamId(5L);
        r.setSlotStart("2026-12-07T06:00:00");
        r.setStatus("SENDING");
        r.setClaimedAt("2026-12-07T04:40:00");
        r.setCreatedAt("2026-12-07T04:40:00");
        reminders.save(r);
        Instant now = START.minusSeconds(40 * 60);   // talep 20 dk önce
        OnCallStartReminderService.TickResult ra = pod(now).tick(now), rb = pod(now).tick(now);
        assertThat(ra.unknown() + rb.unknown()).isEqualTo(1);
        assertThat(reminders.findAll()).singleElement().extracting(OnCallStartReminder::getStatus).isEqualTo("UNKNOWN");
        assertThat(traces()).singleElement().extracting(NotificationLog::getEmailStatus)
                .isEqualTo(OnCallStartReminderService.FAILED_UNKNOWN);
        assertThat(mails.get()).isZero();
        assertThat(pushTexts).isEmpty();
    }

    @Test
    @DisplayName("sistem bakımı susturması: gönderim yok, SKIPPED satırı + tek iz; o dilim bir daha denenmez")
    void maintenanceSkipped() {
        when(maintenance.notificationsMuted()).thenReturn(true);
        pref(true, 60, true, true);
        Instant now = START.minusSeconds(50 * 60);
        assertThat(pod(now).tick(now).skipped()).isEqualTo(1);
        when(maintenance.notificationsMuted()).thenReturn(false);
        assertThat(pod(now.plusSeconds(60)).tick(now.plusSeconds(60)).sent()).isZero();
        assertThat(mails.get()).isZero();
        assertThat(pushTexts).isEmpty();
        assertThat(traces()).singleElement().extracting(NotificationLog::getEmailStatus)
                .isEqualTo(OnCallStartReminderService.SKIPPED_MAINTENANCE);
    }

    @Test
    @DisplayName("pasif hesap ve kapalı tercih: hiçbir şey yazılmaz / gönderilmez")
    void passiveAndDisabled() {
        pref(false, 60, true, true);
        Instant now = START.minusSeconds(60 * 60);
        assertThat(pod(now).tick(now).sent()).isZero();
        pref(true, 60, true, true);
        person = user(10L, false, "ayse@example.com");
        assertThat(pod(now).tick(now).sent()).isZero();
        assertThat(reminders.count()).isZero();
        assertThat(traces()).isEmpty();
    }

    @Test
    @DisplayName("e-posta adresi yok + push açık: push gider (SENT), iz satırı e-postanın neden gitmediğini söyler")
    void noEmailPushStillSent() {
        person = user(10L, true, null);
        pref(true, 60, true, true);
        Instant now = START.minusSeconds(60 * 60);
        assertThat(pod(now).tick(now).sent()).isEqualTo(1);
        assertThat(mails.get()).isZero();
        assertThat(traces().get(0).getEmailStatus()).startsWith(OnCallStartReminderService.SKIPPED_NO_EMAIL);
    }

    @Test
    @DisplayName("yalnız e-posta, sunucu reddetti: FAILED satırı (SKIPPED değil)")
    void mailFailedIsFailed() {
        mailResult = "FAILED: 550 mailbox";
        pref(true, 60, false, true);
        Instant now = START.minusSeconds(60 * 60);
        assertThat(pod(now).tick(now).failed()).isEqualTo(1);
        assertThat(reminders.findAll()).singleElement().extracting(OnCallStartReminder::getStatus).isEqualTo("FAILED");
        assertThat(pushTexts).isEmpty();
    }

    @Test
    @DisplayName("varsayılan kapalı: açık tercih yoksa tek exists sorgusu — kilit, çizelge, talep yok")
    void offByDefaultIsOneQuery() {
        OnCallReminderPrefRepository p = mock(OnCallReminderPrefRepository.class);
        OnCallStartReminderRepository r = mock(OnCallStartReminderRepository.class);
        OnCallService oc = mock(OnCallService.class);
        SchedulerService sch = mock(SchedulerService.class);
        when(p.existsByEnabledTrue()).thenReturn(false);
        OnCallStartReminderService s = new OnCallStartReminderService(p, r, oc, users, teams, logs);
        s.setScheduler(sch);
        s.scheduledTick();
        verify(p).existsByEnabledTrue();
        verify(p, never()).findByEnabledTrueAndUserIdGreaterThanOrderByUserIdAsc(any(), any());
        verifyNoInteractions(r, oc, sch);
    }

    @Test
    @DisplayName("inceleme #4: sabit sorgu — 30 tercih için TEK dar kişi okuması, çizelge bağlamı turda BİR kez, findById yok")
    void constantQueriesPerTick() {
        for (long id = 10; id < 40; id++) {
            OnCallReminderPref p = new OnCallReminderPref();
            p.setUserId(id);
            p.setEnabled(true);
            p.setMinutesBefore(60);
            p.setPush(true);
            p.setMail(false);
            prefs.save(p);
        }
        OnCallService oc = org.mockito.Mockito.spy(new OnCallService(schedules, overrides, users));
        OnCallStartReminderService s = new OnCallStartReminderService(prefs, reminders, oc, users, teams, logs);
        s.setPush(push);
        s.setAlertEvents(alerts);
        s.clock = Clock.fixed(START, ZoneOffset.UTC);
        Instant now = START.minusSeconds(60 * 60);
        assertThat(s.tick(now).sent()).isEqualTo(1);   // yalnız 10'un dilimi başlıyor
        verify(users, org.mockito.Mockito.times(1)).findOnCallReminderRows(anyCollection());
        verify(users, never()).findById(anyLong());
        verify(oc, org.mockito.Mockito.times(1)).personalContext(any());
        verify(oc, never()).personalSlots(anyLong(), any(), any());
        verify(teams, org.mockito.Mockito.times(1)).findAllById(any());
    }

    @Test
    @DisplayName("tavanı aşan tercihler: 1001. tercih (kişi 10) imleçle sonraki turda okunur ve hatırlatılır")
    void prefsBeyondTickCapReadOnLaterTick() {
        // 1000 dolgu tercihi (kimlikleri kişi 10'dan KÜÇÜK) + kişi 10 → kişi 10 sıradaki 1001. tercih
        List<OnCallReminderPref> filler = new ArrayList<>();
        for (long id = -OnCallStartReminderService.MAX_PREFS_PER_TICK; id < 0; id++) {
            OnCallReminderPref p = new OnCallReminderPref();
            p.setUserId(id);
            p.setEnabled(true);
            p.setMinutesBefore(60);
            p.setPush(true);
            p.setMail(false);
            filler.add(p);
        }
        prefs.saveAll(filler);
        pref(true, 60, true, false);
        Instant now = START.minusSeconds(30 * 60);
        OnCallStartReminderService s = pod(now);
        assertThat(s.tick(now).sent()).isZero();                       // ilk tur: ilk 1000 tercih (dolgular)
        assertThat(pushTexts).isEmpty();
        assertThat(s.tick(now.plusSeconds(60)).sent()).isEqualTo(1);   // sonraki tur: imleçten sonraki kişi 10
        assertThat(pushKeys).containsExactly("oncall-start:5:10:2026-12-07T06:00:00");
        // Sayfa dolmadığı için imleç başa döner; üçüncü tur yine baştan okur (aynı dilim tekrar gönderilmez)
        assertThat(s.tick(now.plusSeconds(120)).sent()).isZero();
        assertThat(s.tick(now.plusSeconds(180)).sent()).isZero();
        assertThat(pushKeys).hasSize(1);
    }

    @Test
    @DisplayName("2026-12-24 inceleme: takımlar okunamayan turda imleç ilerlemez — aynı dolu sayfa sonraki turda işlenir")
    void cursorStaysWhenTeamsUnreadable() {
        // 999 dolgu + kişi 10 = tam bir sayfa (1000); kişi 10 sayfanın son kaydı
        List<OnCallReminderPref> filler = new ArrayList<>();
        for (long id = -(OnCallStartReminderService.MAX_PREFS_PER_TICK - 1); id < 0; id++) {
            OnCallReminderPref p = new OnCallReminderPref();
            p.setUserId(id);
            p.setEnabled(true);
            p.setMinutesBefore(60);
            p.setPush(true);
            p.setMail(false);
            filler.add(p);
        }
        prefs.saveAll(filler);
        pref(true, 60, true, false);
        when(teams.findAllById(any()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db kapalı"))
                .thenAnswer(i -> List.of(team));
        Instant now = START.minusSeconds(30 * 60);
        OnCallStartReminderService s = pod(now);
        assertThat(s.tick(now).sent()).isZero();                       // takımlar okunamadı: tur atlandı
        assertThat(pushKeys).isEmpty();
        assertThat(s.tick(now.plusSeconds(60)).sent()).isEqualTo(1);   // aynı sayfa yeniden: kişi 10 hatırlatılır
        assertThat(pushKeys).containsExactly("oncall-start:5:10:2026-12-07T06:00:00");
    }

    @Test
    @DisplayName("inceleme #4: zamanlanmış tık gövdeyi yan iş koşucusuna verir (paylaşılan havuzu tutmaz)")
    void scheduledTickOffloadsSideJob() {
        pref(true, 60, true, false);
        SchedulerService sch = mock(SchedulerService.class);
        when(sch.offloadSideJob(any())).thenReturn(true);
        OnCallStartReminderService s = pod(START.minusSeconds(3600));
        s.setScheduler(sch);
        s.scheduledTick();
        org.mockito.ArgumentCaptor<com.sitemonitor.service.schedule.SideJob> job =
                org.mockito.ArgumentCaptor.forClass(com.sitemonitor.service.schedule.SideJob.class);
        verify(sch).offloadSideJob(job.capture());
        assertThat(job.getValue().name()).isEqualTo(OnCallStartReminderService.LOCK_NAME);
        assertThat(job.getValue().fixedDelayMs()).isEqualTo(60_000L);
        verify(sch, never()).runWithSchedulerLock(anyString(), any(Runnable.class));
    }

    @Test
    @DisplayName("inceleme #6: kişinin kendi rotasyonunun ARDINDAN gelen kendi yer değiştirmesi 'nöbet başlıyor' sayılmaz")
    void ownOverrideAfterOwnRotationIsNotAStart() {
        pref(true, 60, true, false);
        com.sitemonitor.model.OnCallOverride o = new com.sitemonitor.model.OnCallOverride();
        o.setTeamId(5L);
        o.setUserId(10L);
        o.setStartsAt("2026-12-14T06:00:00");   // 10'un haftası tam bu anda bitiyor (11 başlayacaktı)
        o.setEndsAt("2026-12-15T06:00:00");
        o.setCreatedAt("2026-12-01T00:00:00");
        overrides.save(o);
        Instant overrideStart = Instant.parse("2026-12-14T06:00:00Z");
        Instant now = overrideStart.minusSeconds(60 * 60);
        assertThat(pod(now).tick(now).sent()).isZero();
        assertThat(reminders.count()).isZero();
        assertThat(pushTexts).isEmpty();
        // Kontrol: aynı yer değiştirme BAŞKA kişinin haftasının ardından gelseydi (11) başlangıç olurdu
        assertThat(pod(START.minusSeconds(3600)).tick(START.minusSeconds(3600)).sent()).isEqualTo(1);
    }

    @Test
    @DisplayName("inceleme #7: pasif ya da silinmiş takımın dilimine hatırlatma yok")
    void passiveOrDeletedTeamNoReminder() {
        pref(true, 60, true, true);
        Instant now = START.minusSeconds(60 * 60);
        team.setActive(false);
        assertThat(pod(now).tick(now).sent()).isZero();
        team = null;   // takım silinmiş (findAllById boş)
        assertThat(pod(now).tick(now).sent()).isZero();
        assertThat(reminders.count()).isZero();
        assertThat(mails.get()).isZero();
        assertThat(pushTexts).isEmpty();
    }

    @Test
    @DisplayName("inceleme #8: açık alarm sayısı sahiplik kuralıyla — damgasız envanter alarmı sayılır, başka takımın bağımsız izlemesi sayılmaz")
    void openAlertsFollowOwnership() {
        when(alerts.findOpenOwnershipRowsForTeam(5L)).thenReturn(List.<Object[]>of(
                new Object[]{1L, 5L, "PING_DOWN", null},                                   // damga bu takım
                new Object[]{2L, null, "ACCESSIBILITY", null},                             // damgasız, envanter gibi yönlenir
                new Object[]{4L, null, "EXPIRY", null},                                    // damgasız sertifika alarmı
                new Object[]{3L, 8L, "PING_DOWN", "{\"team_id\":8,\"standalone\":true}"},  // başka takımın Ping'i — sayılmaz
                new Object[]{1L, 5L, "PING_DOWN", null}));                                 // tekrar satır bir kez
        pref(true, 30, true, false);
        Instant now = START.minusSeconds(30 * 60);
        assertThat(pod(now).tick(now).sent()).isEqualTo(1);
        assertThat(pushTexts.get(0)).contains("Açık alarm: 3.");
    }

    @Test
    @DisplayName("leadMinutes: en yakın dakika, en az 1")
    void leadMinutesRule() {
        assertThat(OnCallStartReminderService.leadMinutes(START.minusSeconds(3600), START)).isEqualTo(60);
        assertThat(OnCallStartReminderService.leadMinutes(START.minusSeconds(59 * 60 + 40), START)).isEqualTo(60);
        assertThat(OnCallStartReminderService.leadMinutes(START.minusSeconds(10), START)).isEqualTo(1);
        assertThat(OnCallStartReminderService.leadMinutes(START.plusSeconds(10), START)).isEqualTo(1);
        List<Integer> m = new ArrayList<>(OnCallStartReminderService.MINUTES);
        assertThat(m).containsExactly(15, 30, 60, 120, 240, 480);
    }
}
