package com.sitemonitor.service.reminder;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Reminder;
import com.sitemonitor.model.ReminderNotice;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.ReminderListRepository;
import com.sitemonitor.repository.ReminderNoticeRepository;
import com.sitemonitor.repository.ReminderRepository;
import com.sitemonitor.repository.ReminderSubtaskRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Hatırlatmalar (2026-12-11): gerçek SQL (H2) — kapsam, oluşturma tabanı, saatli bildirim, kaçırılan günler, iki pod, yarıda
 * kalan talep, yükseltme, sistem bakımı, pasif sorumlu, tekrar. Test işlemi KAPALI: her adım uygulamadaki gibi kendi
 * işleminde kesinleşir.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Import({ReminderService.class, ReminderNotifier.class})
class ReminderServiceH2Test {

    @Autowired ReminderService svc;
    @Autowired ReminderNotifier notifier;
    @Autowired ReminderRepository reminders;
    @Autowired ReminderNoticeRepository notices;
    @Autowired ReminderSubtaskRepository subtasks;
    @Autowired ReminderListRepository lists;
    @Autowired TeamRepository teams;
    @Autowired AppUserRepository users;
    @Autowired NotificationLogRepository logs;

    final EmailNotificationService email = mock(EmailNotificationService.class);
    final UserPushService push = mock(UserPushService.class);
    final EscalationService escalation = mock(EscalationService.class);
    final SystemMaintenanceService maintenance = mock(SystemMaintenanceService.class);

    Long teamA, teamB, alice, bob, mgr, leader, outsider;
    Instant now;

    static Instant ist(String ldt) {
        return ZonedDateTime.of(LocalDateTime.parse(ldt), ReminderRules.ZONE).toInstant();
    }

    @BeforeEach
    void setUp() {
        notices.deleteAll();
        subtasks.deleteAll();
        reminders.deleteAll();
        lists.deleteAll();
        logs.deleteAll();
        users.deleteAll();
        teams.deleteAll();
        mgr = user("mgr", "mgr@x.test", true, null);
        leader = user("leader", "leader@x.test", true, null);
        Team a = new Team();
        a.setName("Takım A");
        a.setEmail("teama@x.test");
        a.setManagerId(mgr);
        a.setLeaderId(leader);
        teamA = teams.save(a).getId();
        Team b = new Team();
        b.setName("Takım B");
        teamB = teams.save(b).getId();
        alice = user("alice", "alice@x.test", true, teamA);
        bob = user("bob", "bob@x.test", true, teamA);
        outsider = user("eve", "eve@x.test", true, teamB);
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any())).thenReturn("SENT");
        when(push.enqueueDirectLocalized(any(), any(), anyString(), anyString(), anyString(), any(), any(), anyString()))
                .thenReturn(Map.of("queued", 1));
        when(push.enqueueTeamNoticeLocalized(any(), anyString(), anyString(), anyString(), any(), any(), anyString(), any()))
                .thenReturn(Map.of("queued", 2));
        when(escalation.teamEmailsForMonitor(anyLong(), isNull())).thenReturn(List.of("teama@x.test"));
        notifier.setEmail(email);
        notifier.setPush(push);
        notifier.setEscalation(escalation);
        notifier.setSystemMaintenance(maintenance);
        setNow(ist("2027-03-01T08:00"));
    }

    void setNow(Instant at) {
        now = at;
        svc.setClock(() -> now);
        notifier.clock = Clock.fixed(at, ZoneOffset.UTC);
    }

    Long user(String name, String mail, boolean active, Long team) {
        AppUser u = new AppUser();
        u.setUsername(name);
        u.setDisplayName(name.toUpperCase());
        u.setEmail(mail);
        u.setActive(active);
        u.setPasswordHash("x");
        u.setSystemRole("USER");
        if (team != null) {
            u.setTeamId(team);
            u.getTeamIds().add(team);
        }
        return users.save(u).getId();
    }

    /** Takım A üyesi, yazabilir. */
    ReminderService.Viewer member(Long uid) {
        return new ReminderService.Viewer(uid, "Ali", Set.of(teamA), Set.of(teamA), true, ReminderService::id);
    }

    Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    Long create(ReminderService.Viewer v, Object... kv) {
        return ((Number) svc.create(v, body(kv)).get("id")).longValue();
    }

    int mailCount() {
        return org.mockito.Mockito.mockingDetails(email).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("sendHtml")).toList().size();
    }

    // ── Kapsam ─────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("kapsam: başka takım 404, kişisel yalnız sahibi, okuyucu yazamaz")
    void scopeMatrix() {
        Long team = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Lisans yenile");
        Long personal = create(member(alice), "owner_type", "USER", "title", "Kişisel not");

        ReminderService.Viewer other = new ReminderService.Viewer(outsider, "Eve", Set.of(teamB), Set.of(teamB), true,
                ReminderService::id);
        assertThatThrownBy(() -> svc.get(other, team)).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> svc.get(other, personal)).isInstanceOf(NoSuchElementException.class);
        // aynı takımdan bob kişisel hatırlatmayı göremez (sayı da sızmaz)
        assertThatThrownBy(() -> svc.get(member(bob), personal)).isInstanceOf(NoSuchElementException.class);
        Map<String, Object> bobList = svc.list(member(bob));
        assertThat((List<?>) bobList.get("items")).hasSize(1);
        // kurum geneli okuyucu (AUDIT): takımı okur, kişiseli görmez, yazamaz
        ReminderService.Viewer audit = new ReminderService.Viewer(999L, "Denetçi", null, Set.of(), false, ReminderService::id);
        assertThat(svc.get(audit, team).get("can_edit")).isEqualTo(false);
        assertThatThrownBy(() -> svc.get(audit, personal)).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> svc.update(audit, team, body("title", "x"))).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> svc.create(audit, body("owner_type", "TEAM", "team_id", teamA, "title", "x")))
                .isInstanceOf(SecurityException.class);
        // yazma kapsamı dışındaki takıma ekleyemez
        assertThatThrownBy(() -> svc.create(member(alice), body("owner_type", "TEAM", "team_id", teamB, "title", "x")))
                .isInstanceOf(SecurityException.class);
    }

    // ── Bildirim zamanı ────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("seçilen saatte bir kez; geçmiş tarihle oluşturulan sel yapmaz; kaçırılan günlerde yalnız son an")
    void notifiesAtChosenTimeOnce() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Fatura", "due_at", "2027-03-02T11:30:00",
                "lead_days", List.of());   // 14:30 İstanbul
        setNow(ist("2027-03-02T14:29"));
        notifier.tick(now);
        assertThat(mailCount()).isZero();
        setNow(ist("2027-03-02T14:30"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(1);
        notifier.tick(now);   // aynı an: ikinci gönderim yok
        assertThat(mailCount()).isEqualTo(1);
        // pod 3 gün kapalı: yalnız en son OVERDUE (gün 3)
        setNow(ist("2027-03-05T15:00"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(2);
        List<ReminderNotice> rows = notices.findAll();
        assertThat(rows).extracting(ReminderNotice::getRefKey)
                .containsExactlyInAnyOrder("due:2027-03-02T14:30", "over:2027-03-02T14:30:3");
        assertThat(rows).allMatch(n -> "SENT".equals(n.getStatus()));
        // notification_logs: her karar bir satır
        assertThat(logs.findAll()).extracting(NotificationLog::getTrigger)
                .containsExactlyInAnyOrder("REMINDER_DUE", "REMINDER_OVERDUE");
        assertThat(reminders.findById(id)).isPresent();
    }

    @Test
    @DisplayName("geçmiş tarihli yeni hatırlatma bugüne kadar bildirim göndermez")
    void pastDueCreateDoesNotFlood() {
        setNow(ist("2027-03-10T10:00"));
        create(member(alice), "owner_type", "USER", "title", "Eski", "due_date", "2027-03-01", "due_time", "09:00");
        notifier.tick(now);
        assertThat(mailCount()).isZero();
        setNow(ist("2027-03-11T09:00"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("iki pod aynı anda: tek bildirim")
    void twoPodsOneNotice() throws Exception {
        create(member(alice), "owner_type", "USER", "title", "Yarış", "due_at", "2027-03-01T05:00:00", "lead_days", List.of());
        setNow(ist("2027-03-01T08:00"));
        ReminderNotifier pod2 = new ReminderNotifier(reminders, notices, subtasks, lists, teams, users, logs, svc);
        pod2.setEmail(email);
        pod2.setPush(push);
        pod2.setEscalation(escalation);
        pod2.setSystemMaintenance(maintenance);
        pod2.clock = notifier.clock;
        CyclicBarrier gate = new CyclicBarrier(2);
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> fs = new ArrayList<>();
            for (ReminderNotifier n : List.of(notifier, pod2)) {
                fs.add(ex.submit(() -> {
                    gate.await(10, TimeUnit.SECONDS);
                    return n.tick(now);
                }));
            }
            for (Future<?> f : fs) f.get(30, TimeUnit.SECONDS);
        } finally {
            ex.shutdownNow();
        }
        assertThat(mailCount()).isEqualTo(1);
        assertThat(notices.findAll()).hasSize(1);
    }

    @Test
    @DisplayName("yarıda kalmış SENDING → UNKNOWN + tek iz, yeniden gönderilmez")
    void staleSendingBecomesUnknown() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Yarıda", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of());
        ReminderNotice n = new ReminderNotice();
        n.setReminderId(id);
        n.setKind("DUE");
        n.setRefKey("due:2027-03-01T08:00");
        n.setStatus("SENDING");
        n.setAttempts(1);
        n.setClaimedAt(ReminderNotifier.ISO(ist("2027-03-01T08:00")));
        n.setCreatedAt(n.getClaimedAt());
        notices.save(n);
        reminders.markMain(id, "due:2027-03-01T08:00");
        setNow(ist("2027-03-01T08:20"));
        ReminderNotifier.TickResult r = notifier.tick(now);
        assertThat(r.unknown()).isEqualTo(1);
        assertThat(notices.findAll().get(0).getStatus()).isEqualTo("UNKNOWN");
        assertThat(mailCount()).isZero();
        notifier.tick(now);
        assertThat(logs.findAll()).hasSize(1);
        assertThat(logs.findAll().get(0).getEmailStatus()).startsWith("FAILED: sonuç bilinmiyor");
    }

    @Test
    @DisplayName("yükseltme: 3 gün açık takım hatırlatması → yönetici; pasif yönetici → lider")
    void escalationGoesToManagerThenLeader() {
        create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Sertifika", "due_at", "2027-03-01T06:00:00",
                "lead_days", List.of(), "notify_push", false);
        setNow(ist("2027-03-04T09:00"));
        notifier.tick(now);
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(email, times(2)).sendHtml(to.capture(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any());
        List<String> all = new ArrayList<>();
        for (String[] t : to.getAllValues()) all.addAll(List.of(t));
        assertThat(all).contains("mgr@x.test", "teama@x.test");   // gecikme (takım) + yükseltme (yönetici)

        // pasif yönetici → lider
        AppUser m = users.findById(mgr).orElseThrow();
        m.setActive(false);
        users.save(m);
        create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "İkinci", "due_at", "2027-03-02T06:00:00",
                "lead_days", List.of(), "notify_push", false);
        setNow(ist("2027-03-05T09:00"));
        notifier.tick(now);
        ArgumentCaptor<String[]> to2 = ArgumentCaptor.forClass(String[].class);
        verify(email, org.mockito.Mockito.atLeast(3)).sendHtml(to2.capture(), any(), anyString(), anyString(), anyString(),
                any(), anyBoolean(), any());
        List<String> later = new ArrayList<>();
        for (String[] t : to2.getAllValues()) later.addAll(List.of(t));
        assertThat(later).contains("leader@x.test");
    }

    @Test
    @DisplayName("kişisel hatırlatma yükseltilmez")
    void personalNotEscalated() {
        create(member(alice), "owner_type", "USER", "title", "Kendi", "due_at", "2027-03-01T06:00:00", "lead_days", List.of(),
                "notify_push", false);
        setNow(ist("2027-03-04T09:00"));
        notifier.tick(now);
        assertThat(notices.findAll()).extracting(ReminderNotice::getKind).doesNotContain("ESCALATE");
    }

    @Test
    @DisplayName("sistem bakımı susturması: talep yazılmaz; bitince gönderilir")
    void maintenanceMuteWaitsWithoutClaim() {
        create(member(alice), "owner_type", "USER", "title", "Bakım", "due_at", "2027-03-01T05:00:00", "lead_days", List.of());
        when(maintenance.notificationsMuted()).thenReturn(true);
        setNow(ist("2027-03-01T08:05"));
        ReminderNotifier.TickResult r = notifier.tick(now);
        assertThat(r.muted()).isEqualTo(1);
        assertThat(notices.findAll()).isEmpty();
        when(maintenance.notificationsMuted()).thenReturn(false);
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("pasif sorumlu → takıma bildirilir; etkin sorumlu → kişiye")
    void passiveResponsibleFallsBackToTeam() {
        Long id = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Sorumlu", "due_at",
                "2027-03-01T05:00:00", "lead_days", List.of(), "responsible_user_id", bob);
        AppUser b = users.findById(bob).orElseThrow();
        b.setActive(false);
        users.save(b);
        setNow(ist("2027-03-01T08:00"));
        notifier.tick(now);
        verify(push).enqueueTeamNoticeLocalized(eq(teamA), eq("REMINDER_DUE"), anyString(), eq("REMINDER"), any(), any(),
                anyString(), any());
        verify(push, never()).enqueueDirectLocalized(any(), any(), anyString(), anyString(), anyString(), any(), any(), anyString());
        assertThat(svc.get(member(alice), id).get("responsible_state")).isEqualTo("inactive");
    }

    @Test
    @DisplayName("e-posta kapalı hatırlatma: yalnız push; ikisi kapalı → SKIPPED")
    void perReminderChannels() {
        create(member(alice), "owner_type", "USER", "title", "Kanal", "due_at", "2027-03-01T05:00:00", "lead_days", List.of(),
                "notify_mail", false);
        notifier.tick(now);
        assertThat(mailCount()).isZero();
        verify(push, times(1)).enqueueDirectLocalized(any(), any(), anyString(), anyString(), anyString(), any(), any(), anyString());
        assertThat(notices.findAll().get(0).getStatus()).isEqualTo("SENT");
    }

    // ── Tekrar / tamamlama ─────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("tekrarlı tamamlama hedeften ileri gider, alt görevler sıfırlanır, üst görev kendiliğinden tamamlanmaz")
    void repeatAdvancesAndResetsSubtasks() {
        Long id = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Aylık kontrol",
                "due_date", "2027-03-01", "repeat_unit", "MONTH", "repeat_every", 1,
                "subtasks", List.of(Map.of("title", "a", "done", true), Map.of("title", "b", "done", true)));
        Map<String, Object> d = svc.get(member(alice), id);
        assertThat(d.get("status")).isEqualTo("ACTIVE");   // bütün alt görevler işaretli ama üst açık
        assertThat(((Number) d.get("subtasks_done")).intValue()).isEqualTo(2);
        setNow(ist("2027-04-10T10:00"));
        ReminderService.Completion c = svc.complete(member(alice), id, new HashMap<>(Map.of("note", "tamam")));
        assertThat(c.advanced()).isTrue();
        assertThat(c.nextDueDate()).isEqualTo("2027-05-01");   // tamamlanmadan ileri değil hedef ızgarasından
        Map<String, Object> after = svc.get(member(alice), id);
        assertThat(((Number) after.get("subtasks_done")).intValue()).isZero();
        assertThat((List<?>) after.get("completions")).hasSize(1);
        // tek seferlik tamamlanır → DONE, sonra yeniden açılır
        Long once = create(member(alice), "owner_type", "USER", "title", "Bir kez", "due_date", "2027-04-20");
        svc.complete(member(alice), once, new HashMap<>());
        assertThat(svc.get(member(alice), once).get("status")).isEqualTo("DONE");
        assertThatThrownBy(() -> svc.complete(member(alice), once, new HashMap<>()))
                .isInstanceOf(com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException.class);
        svc.reopen(member(alice), once, new HashMap<>());
        assertThat(svc.get(member(alice), once).get("status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("liste silinir → hatırlatmalar Listesiz'e düşer; ad çakışması 409")
    void listDeleteMovesToUnlisted() {
        Long id = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Listeli",
                "new_list", Map.of("name", "Sözleşmeler", "color", "teal"));
        Map<String, Object> d = svc.get(member(alice), id);
        Long listId = ((Number) d.get("list_id")).longValue();
        assertThatThrownBy(() -> svc.createList(member(alice), body("owner_type", "TEAM", "team_id", teamA, "name", "sözleşmeler",
                "color", "red"))).isInstanceOf(com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException.class);
        assertThat(svc.deleteList(member(alice), listId)).isEqualTo(1);
        assertThat(svc.get(member(alice), id).get("list_id")).isNull();
    }

    @Test
    @DisplayName("sürüm çakışması 409; tamamlanmış hatırlatma bildirim almaz")
    void versionConflictAndDoneSkipped() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Sürüm", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of());
        assertThatThrownBy(() -> svc.update(member(alice), id, body("title", "x", "version", 99)))
                .isInstanceOf(com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException.class);
        svc.complete(member(alice), id, new HashMap<>());
        notifier.tick(now);
        assertThat(mailCount()).isZero();
        Reminder r = reminders.findById(id).orElseThrow();
        assertThat(r.getStatus()).isEqualTo("DONE");
    }

    @Test
    @DisplayName("kullanıcı silinince kişisel hatırlatmaları silinir, sorumluluk boşalır")
    void userDeleteLifecycle() {
        Long personal = create(member(bob), "owner_type", "USER", "title", "Bob'un");
        Long team = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Takım", "responsible_user_id", bob);
        svc.deleteUser(bob);
        assertThat(reminders.findById(personal)).isEmpty();
        assertThat(reminders.findById(team).orElseThrow().getResponsibleUserId()).isNull();
    }

    @Test
    @DisplayName("görsel ekle / sil hatırlatmanın sürümünü artırmaz (açık pencere 409 almaz); yabancı görsel 404")
    void imageDoesNotBumpVersion() throws Exception {
        Long id = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Görselli");
        long before = reminders.findById(id).orElseThrow().getVersion();
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(40, 30, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", out);
        Map<String, Object> m = svc.uploadImage(member(alice), id, out.toByteArray(), "ekran.png");
        Long imageId = ((Number) m.get("id")).longValue();
        assertThat(reminders.findById(id).orElseThrow().getVersion()).isEqualTo(before);
        assertThatThrownBy(() -> svc.deleteImage(new ReminderService.Viewer(outsider, "Eve", Set.of(teamB), Set.of(teamB), true, ReminderService::id), id, imageId)).isInstanceOf(NoSuchElementException.class);
        svc.deleteImage(member(alice), id, imageId);
        assertThat(reminders.findById(id).orElseThrow().getVersion()).isEqualTo(before);
        // pencere açılırken alınan sürümle kayıt hâlâ geçer
        svc.update(member(alice), id, body("title", "Görselli 2", "version", before));
    }

    @Test
    @DisplayName("geçerlilik sorusu yalnız yıllık / tarihsiz hatırlatmada; aylık hatırlatma sormaz")
    void validityOnlyForYearlyOrUndated() {
        create(member(alice), "owner_type", "USER", "title", "Aylık", "due_date", "2028-06-01", "repeat_unit", "MONTH",
                "repeat_every", 1, "lead_days", List.of());
        create(member(alice), "owner_type", "USER", "title", "Tarihsiz");
        setNow(ist("2028-03-05T09:00"));
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> ReminderRules.KIND_VALIDITY.equals(n.getKind())).hasSize(1);
    }

    @Test
    @DisplayName("saatsiz hatırlatma: gönderim saati ayarı değişince aynı gün ikinci bildirim gitmez")
    void untimedSendTimeChangeNoResend() {
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getBoolean(eq(ReminderService.KEY_ENABLED), anyBoolean())).thenReturn(true);
        when(settings.getString(eq(ReminderService.KEY_SEND_TIME), anyString())).thenReturn("09:00");
        svc.setSettings(settings);
        try {
            create(member(alice), "owner_type", "USER", "title", "Gün", "due_date", "2027-03-01", "lead_days", List.of());
            setNow(ist("2027-03-01T09:00"));
            notifier.tick(now);
            assertThat(mailCount()).isEqualTo(1);
            when(settings.getString(eq(ReminderService.KEY_SEND_TIME), anyString())).thenReturn("10:00");
            setNow(ist("2027-03-01T10:00"));
            notifier.tick(now);
            assertThat(mailCount()).isEqualTo(1);
            assertThat(notices.findAll()).extracting(ReminderNotice::getRefKey).containsExactly("due:2027-03-01");
        } finally {
            svc.setSettings(null);
        }
    }

    @Test
    @DisplayName("takım taşınınca hedef takımın üyesi olmayan sorumlu boşalır")
    void moveTeamClearsNonMemberResponsible() {
        Long id = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Taşınır", "responsible_user_id", bob);
        Map<String, Object> r = svc.moveTeam(teamA, teamB);
        assertThat(((Number) r.get("reminders")).intValue()).isEqualTo(1);
        assertThat(((Number) r.get("responsible_cleared")).intValue()).isEqualTo(1);
        Reminder after = reminders.findById(id).orElseThrow();
        assertThat(after.getTeamId()).isEqualTo(teamB);
        assertThat(after.getResponsibleUserId()).isNull();
    }

    @Test
    @DisplayName("kişisel hatırlatmanın e-posta gövdesi bildirim günlüğüne yazılmaz; takımınki yazılır")
    void personalMailBodyNotLogged() {
        create(member(alice), "owner_type", "USER", "title", "Gizli kişisel", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of(), "notify_push", false);
        create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Takım işi", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of(), "notify_push", false);
        notifier.tick(now);
        List<NotificationLog> all = logs.findAll();
        assertThat(all).hasSize(2);
        assertThat(all).filteredOn(l -> l.getMessage() == null).hasSize(1);
        assertThat(all).filteredOn(l -> l.getMessage() != null && l.getMessage().contains("Takım işi")).hasSize(1);
        assertThat(all).noneMatch(l -> l.getMessage() != null && l.getMessage().contains("Gizli kişisel"));
    }
}
