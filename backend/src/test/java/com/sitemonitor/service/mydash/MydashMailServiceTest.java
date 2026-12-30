package com.sitemonitor.service.mydash;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.MydashMailSend;
import com.sitemonitor.model.MydashMailSubscription;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.MydashMailSendRepository;
import com.sitemonitor.repository.MydashMailSubscriptionRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.SystemMaintenanceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Kişisel Panom sabah özeti (P-D, 2026-12-25). Gerçek SQL (H2): abonelik, gönderim talebi ve {@code notification_logs};
 * test işlemi KAPALI ({@code NOT_SUPPORTED}) — her adım kendi işleminde kesinleşir. İki servis örneği = iki pod (aynı
 * veritabanı). Talep (kişi × İstanbul günü) gönderimden ÖNCE yazılır; yarım kalan SENDING bir kez UNKNOWN olur.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class MydashMailServiceTest {

    @Autowired MydashMailSubscriptionRepository subs;
    @Autowired MydashMailSendRepository sends;
    @Autowired NotificationLogRepository logs;

    private final AppUserRepository users = mock(AppUserRepository.class);
    private final MydashSessionFactory sessions = mock(MydashSessionFactory.class);
    private final MydashSummaryBuilder builder = mock(MydashSummaryBuilder.class);
    private final EmailNotificationService email = mock(EmailNotificationService.class);
    private final SystemMaintenanceService maintenance = mock(SystemMaintenanceService.class);

    /** Cuma 2026-12-25 08:30 İstanbul = 05:30Z — 08:00 aboneliği bugün gönderilmeli. */
    static final Instant NOW = Instant.parse("2026-12-25T05:30:00Z");

    private final AtomicInteger mails = new AtomicInteger();
    private volatile String mailResult = "SENT";
    private final Map<Long, AppUser> people = new HashMap<>();
    private final Map<Long, MockHttpSession> personSessions = new HashMap<>();
    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        sends.deleteAll();
        subs.deleteAll();
        logs.deleteAll();
        mails.set(0);
        mailResult = "SENT";
        people.clear();
        personSessions.clear();
        pool = Executors.newFixedThreadPool(2);
        person(10L, true, "ayse@example.com", "tr");
        when(users.findOnCallReminderRows(anyCollection())).thenAnswer(i -> {
            Collection<?> ids = i.getArgument(0);
            return people.values().stream().filter(u -> ids.contains(u.getId()))
                    .map(u -> new Object[]{u.getId(), u.getUsername(), u.getDisplayName(), u.getEmail(), u.getActive(),
                            Boolean.FALSE, u.getPushLang()})
                    .toList();
        });
        when(users.findById(anyLong())).thenAnswer(i -> Optional.ofNullable(people.get((Long) i.getArgument(0))));
        when(sessions.forUser(any(AppUser.class))).thenAnswer(i -> {
            AppUser u = i.getArgument(0);
            return personSessions.computeIfAbsent(u.getId(), k -> {
                MockHttpSession s = new MockHttpSession();
                s.setAttribute("username", u.getUsername());
                s.setAttribute("userId", u.getId());
                return s;
            });
        });
        when(builder.build(any(), anyLong(), any(), any(), any())).thenReturn(
                new MydashSummary(null, false, MydashSummary.Block.unreadable(), null, null, 0, List.of(), 0));
        when(email.getEmailFrom()).thenReturn("noreply@example.com");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenAnswer(i -> { mails.incrementAndGet(); return mailResult; });
        subscribe(10L, "08:00", true);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    private AppUser person(long id, boolean active, String mail, String lang) {
        AppUser u = new AppUser();
        u.setId(id);
        u.setUsername("u" + id);
        u.setDisplayName("Ayşegül Nur Karaosmanoğlu-Yıldırımtekin (Teknoloji Servis Yönetimi) " + id);
        u.setEmail(mail);
        u.setActive(active);
        u.setPushLang(lang);
        people.put(id, u);
        return u;
    }

    private void subscribe(long userId, String time, boolean weekdays) {
        MydashMailSubscription s = new MydashMailSubscription();
        s.setUserId(userId);
        s.setEnabled(true);
        s.setSendTime(time);
        s.setWeekdaysOnly(weekdays);
        s.setDashboardId("main");
        s.setSavedViews("[{\"list\":\"http\",\"name\":\"Kritik\"}]");
        s.setUpdatedAt("2026-12-24T10:00:00");
        subs.saveAndFlush(s);
    }

    private MydashMailService pod() {
        MydashMailService s = new MydashMailService(subs, sends, users, sessions, builder, logs);
        s.setEmail(email);
        s.setSystemMaintenance(maintenance);
        s.appUrl = "https://sm.example.com";
        s.clock = Clock.fixed(NOW, ZoneOffset.UTC);
        return s;
    }

    private List<NotificationLog> traces() {
        return logs.findAll().stream().filter(n -> MydashMailService.TRIGGER.equals(n.getTrigger())).toList();
    }

    @Test
    @DisplayName("Saati gelen abone: KENDİ oturumuyla kurulan özet bir kez gider, tek iz yazılır, ikinci tur göndermez")
    void sendsOnceWithOwnSession() {
        MydashMailService pod = pod();
        MydashMailService.Counts c = pod.tick(NOW);
        assertThat(c.sent()).isEqualTo(1);
        assertThat(mails.get()).isEqualTo(1);
        verify(builder).build(same(personSessions.get(10L)), eq(10L), eq("main"),
                eq(List.of(new MydashMailRules.ViewRef("http", "Kritik"))), eq("https://sm.example.com"));
        verify(email).sendHtml(eq(new String[]{"ayse@example.com"}), isNull(), eq("[Site Monitor] Sabah özeti — 25.12.2026"),
                anyString(), anyString(), isNull(), eq(false), isNull());
        List<NotificationLog> t = traces();
        assertThat(t).hasSize(1);
        assertThat(t.get(0).getEmailStatus()).isEqualTo("SENT");
        assertThat(t.get(0).getRecipientRole()).isEqualTo("SELF");
        assertThat(t.get(0).getMessage()).isNull();
        MydashMailSend row = sends.findTopByUserIdOrderByIdDesc(10L).orElseThrow();
        assertThat(row.getStatus()).isEqualTo(MydashMailService.ST_SENT);
        assertThat(row.getSendDay()).isEqualTo("2026-12-25");

        assertThat(pod.tick(NOW.plusSeconds(60)).sent()).isZero();
        assertThat(mails.get()).isEqualTo(1);
        assertThat(traces()).hasSize(1);
    }

    @Test
    @DisplayName("İki pod aynı anda: bir posta, bir iz")
    void twoPodsOneMail() throws Exception {
        person(11L, true, "mehmet@example.com", "en");
        subscribe(11L, "08:00", true);
        MydashMailService a = pod(), b = pod();
        CyclicBarrier barrier = new CyclicBarrier(2);
        Future<MydashMailService.Counts> fa = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return a.tick(NOW); });
        Future<MydashMailService.Counts> fb = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return b.tick(NOW); });
        MydashMailService.Counts ra = fa.get(30, TimeUnit.SECONDS), rb = fb.get(30, TimeUnit.SECONDS);
        assertThat(ra.sent() + rb.sent()).isEqualTo(2);
        assertThat(mails.get()).isEqualTo(2);
        assertThat(traces()).hasSize(2);
        assertThat(sends.findAll()).hasSize(2);
    }

    @Test
    @DisplayName("Saati gelmemiş ya da hafta sonu (yalnız iş günleri) → hiçbir şey olmaz")
    void notDue() {
        MydashMailService pod = pod();
        assertThat(pod.tick(Instant.parse("2026-12-25T04:59:00Z")).sent()).isZero();
        assertThat(pod.tick(Instant.parse("2026-12-26T06:00:00Z")).sent()).isZero();   // Cumartesi
        assertThat(mails.get()).isZero();
        assertThat(traces()).isEmpty();
        assertThat(sends.findAll()).isEmpty();
    }

    @Test
    @DisplayName("Yarım kalan SENDING: 15 dk sonra bir kez UNKNOWN + tek iz, YENİDEN GÖNDERİLMEZ (iki pod)")
    void staleSendingUnknownOnce() throws Exception {
        MydashMailSend s = new MydashMailSend();
        s.setUserId(10L);
        s.setSendDay("2026-12-25");
        s.setStatus(MydashMailService.ST_SENDING);
        s.setClaimedAt("2026-12-25T05:00:00");
        s.setCreatedAt("2026-12-25T05:00:00");
        sends.saveAndFlush(s);
        MydashMailService a = pod(), b = pod();
        CyclicBarrier barrier = new CyclicBarrier(2);
        Future<MydashMailService.Counts> fa = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return a.tick(NOW); });
        Future<MydashMailService.Counts> fb = pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return b.tick(NOW); });
        MydashMailService.Counts ra = fa.get(30, TimeUnit.SECONDS), rb = fb.get(30, TimeUnit.SECONDS);
        assertThat(ra.unknown() + rb.unknown()).isEqualTo(1);
        assertThat(mails.get()).isZero();
        assertThat(traces()).extracting(NotificationLog::getEmailStatus).containsExactly(MydashMailService.FAILED_UNKNOWN);
        assertThat(sends.findTopByUserIdOrderByIdDesc(10L).orElseThrow().getStatus()).isEqualTo(MydashMailService.ST_UNKNOWN);
        assertThat(pod().tick(NOW.plusSeconds(120)).unknown()).isZero();
        assertThat(traces()).hasSize(1);
    }

    @Test
    @DisplayName("Sistem bakımı susturması: talep yazmadan bekler; pencere sonuna 10 dk kala bir kez SKIPPED + iz")
    void maintenanceWaitsThenSkipsOnce() {
        when(maintenance.notificationsMuted()).thenReturn(true);
        MydashMailService pod = pod();
        MydashMailService.Counts w = pod.tick(NOW);
        assertThat(w.waited()).isEqualTo(1);
        assertThat(sends.findAll()).isEmpty();
        assertThat(traces()).isEmpty();
        Instant last = Instant.parse("2026-12-25T07:51:00Z");
        assertThat(pod.tick(last).skipped()).isEqualTo(1);
        assertThat(pod.tick(last.plusSeconds(60)).skipped()).isZero();
        assertThat(mails.get()).isZero();
        assertThat(traces()).extracting(NotificationLog::getEmailStatus).containsExactly(MydashMailService.SKIPPED_MAINTENANCE);
    }

    @Test
    @DisplayName("Susturma bitince bekleyen özet gider")
    void maintenanceEndsThenSends() {
        when(maintenance.notificationsMuted()).thenReturn(true);
        MydashMailService pod = pod();
        assertThat(pod.tick(NOW).waited()).isEqualTo(1);
        when(maintenance.notificationsMuted()).thenReturn(false);
        assertThat(pod.tick(NOW.plusSeconds(600)).sent()).isEqualTo(1);
        assertThat(mails.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("Pasif hesap ve e-postasız kişi: gönderilmez, gün başına bir SKIPPED izi")
    void passiveAndNoEmailSkipped() {
        person(10L, false, "ayse@example.com", "tr");
        person(12L, true, "  ", "tr");
        subscribe(12L, "08:00", true);
        MydashMailService pod = pod();
        assertThat(pod.tick(NOW).skipped()).isEqualTo(2);
        assertThat(pod.tick(NOW.plusSeconds(60)).skipped()).isZero();
        assertThat(mails.get()).isZero();
        verify(builder, never()).build(any(), anyLong(), any(), any(), any());
        assertThat(traces()).extracting(NotificationLog::getEmailStatus)
                .containsExactlyInAnyOrder(MydashMailService.SKIPPED_INACTIVE, MydashMailService.SKIPPED_NO_EMAIL);
    }

    @Test
    @DisplayName("Silinmiş kullanıcı: abonelik kaldırılır, tek iz; sonraki tur bir şey yapmaz")
    void deletedUserUnsubscribed() {
        people.clear();
        MydashMailService pod = pod();
        assertThat(pod.tick(NOW).skipped()).isEqualTo(1);
        assertThat(subs.findById(10L)).isEmpty();
        assertThat(traces()).extracting(NotificationLog::getEmailStatus).containsExactly(MydashMailService.SKIPPED_DELETED);
        assertThat(pod.tick(NOW.plusSeconds(60)).skipped()).isZero();
        assertThat(traces()).hasSize(1);
    }

    @Test
    @DisplayName("Posta servisi FAILED dönerse satır FAILED, iz FAILED; aynı gün yeniden gönderilmez")
    void mailFailure() {
        mailResult = "FAILED: SMTP 550";
        MydashMailService pod = pod();
        assertThat(pod.tick(NOW).failed()).isEqualTo(1);
        assertThat(sends.findTopByUserIdOrderByIdDesc(10L).orElseThrow().getStatus()).isEqualTo(MydashMailService.ST_FAILED);
        assertThat(pod.tick(NOW.plusSeconds(60)).failed()).isZero();
        assertThat(mails.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("Özet kurulurken hata: FAILED + sınıf adı, istisna metni sızmaz")
    void builderThrows() {
        when(builder.build(any(), anyLong(), any(), any(), any())).thenThrow(new IllegalStateException("gizli ayrıntı"));
        MydashMailService pod = pod();
        assertThat(pod.tick(NOW).failed()).isEqualTo(1);
        assertThat(mails.get()).isZero();
        assertThat(traces()).extracting(NotificationLog::getEmailStatus)
                .containsExactly("FAILED: sabah özeti hazırlanamadı (IllegalStateException)");
    }

    @Test
    @DisplayName("İngilizce dilli kişi İngilizce konu alır")
    void englishPerson() {
        person(10L, true, "ayse@example.com", "en");
        pod().tick(NOW);
        verify(email).sendHtml(any(String[].class), isNull(), eq("[Site Monitor] Morning summary — 25.12.2026"),
                anyString(), anyString(), isNull(), eq(false), isNull());
    }

    @Test
    @DisplayName("Kapalı abonelik okunmaz; açık abonelik yoksa tur sessiz")
    void disabledSubscriptionIgnored() {
        MydashMailSubscription s = subs.findById(10L).orElseThrow();
        s.setEnabled(false);
        subs.saveAndFlush(s);
        assertThat(pod().tick(NOW).sent()).isZero();
        assertThat(mails.get()).isZero();
        verifyNoInteractions(builder);
    }

    @Test
    @DisplayName("statusOf: posta hizmetinin yanıtı talep durumuna eşlenir")
    void statusOfTable() {
        assertThat(MydashMailService.statusOf(null)).isEqualTo(MydashMailService.ST_FAILED);
        assertThat(MydashMailService.statusOf("SENT")).isEqualTo(MydashMailService.ST_SENT);
        assertThat(MydashMailService.statusOf("QUEUED_RETRY: 421")).isEqualTo(MydashMailService.ST_SENT);
        assertThat(MydashMailService.statusOf("SKIPPED: x")).isEqualTo(MydashMailService.ST_SKIPPED);
        assertThat(MydashMailService.statusOf("FAILED: x")).isEqualTo(MydashMailService.ST_FAILED);
    }

    @Test
    @DisplayName("421 kuyruğu: günlük satırı sonuçlanınca talep de sonuçlanır; posta yeniden gönderilmez")
    void queuedSettledFromLogRow() {
        mailResult = "QUEUED_RETRY: 421";
        MydashMailService pod = pod();
        assertThat(pod.tick(NOW).sent()).isEqualTo(1);
        MydashMailSend row = sends.findTopByUserIdOrderByIdDesc(10L).orElseThrow();
        assertThat(row.getStatus()).isEqualTo(MydashMailService.ST_SENT);
        assertThat(row.getMailLogId()).isNotNull();
        pod.tick(NOW.plusSeconds(60));
        assertThat(sends.findTopByUserIdOrderByIdDesc(10L).orElseThrow().getMailStatus()).startsWith("QUEUED");
        NotificationLog log = logs.findById(row.getMailLogId()).orElseThrow();
        log.setEmailStatus("FAILED: 550");
        logs.saveAndFlush(log);
        pod.tick(NOW.plusSeconds(120));
        MydashMailSend settled = sends.findTopByUserIdOrderByIdDesc(10L).orElseThrow();
        assertThat(settled.getStatus()).isEqualTo(MydashMailService.ST_FAILED);
        assertThat(settled.getMailStatus()).isEqualTo("FAILED: 550");
        assertThat(mails.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("Yarım kalan SENDING: saklanan konuyla iz zaten varsa ikinci iz yazılmaz")
    void staleWithTraceWritesNoSecondTrace() {
        MydashMailSend s = new MydashMailSend();
        s.setUserId(10L);
        s.setSendDay("2026-12-25");
        s.setStatus(MydashMailService.ST_SENDING);
        s.setClaimedAt("2026-12-25T05:00:00");
        s.setCreatedAt("2026-12-25T05:00:00");
        s.setMailSubject("[Site Monitor] Sabah özeti — 25.12.2026");
        sends.saveAndFlush(s);
        NotificationLog prior = new NotificationLog();
        prior.setAlertEventId(0L);
        prior.setTrigger(MydashMailService.TRIGGER);
        prior.setSubject("[Site Monitor] Sabah özeti — 25.12.2026");
        prior.setSentAt("2026-12-25T05:00:30");
        prior.setEmailStatus("SENT");
        prior.setWebhookStatus("SKIPPED");
        logs.saveAndFlush(prior);
        assertThat(pod().tick(NOW).unknown()).isEqualTo(1);
        assertThat(traces()).hasSize(1);
        assertThat(mails.get()).isZero();
    }

    @Test
    @DisplayName("Bakım bitti ama telafi sürüyor: talep yazmadan bekler")
    void maintenanceHeldWaits() {
        when(maintenance.notificationsHeld()).thenReturn(true);
        MydashMailService.Counts c = pod().tick(NOW);
        assertThat(c.waited()).isEqualTo(1);
        assertThat(sends.findAll()).isEmpty();
        assertThat(traces()).isEmpty();
        assertThat(mails.get()).isZero();
    }

    @Test
    @DisplayName("Pasif kullanıcı: ilk gün tek iz; sonraki iş günlerinde iz tekrarlanmaz")
    void passiveConsecutiveDaysOneTrace() {
        person(10L, false, "ayse@example.com", "tr");
        MydashMailService pod = pod();
        assertThat(pod.tick(NOW).skipped()).isEqualTo(1);
        assertThat(traces()).hasSize(1);
        pod.tick(Instant.parse("2026-12-28T05:30:00Z"));
        assertThat(traces()).hasSize(1);
        assertThat(mails.get()).isZero();
    }
}
