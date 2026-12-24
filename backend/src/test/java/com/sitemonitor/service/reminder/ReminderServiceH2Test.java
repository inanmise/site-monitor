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
import com.sitemonitor.config.GlobalExceptionHandler;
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

    long ver(Long id) {
        return reminders.findById(id).orElseThrow().getVersion();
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
    @DisplayName("geçmiş tarihli yeni hatırlatma: oluşturulunca TEK bildirim (sel yok), sonra günlük gecikme")
    void pastDueCreateDoesNotFlood() {
        setNow(ist("2027-03-10T10:00"));
        create(member(alice), "owner_type", "USER", "title", "Eski", "due_date", "2027-03-01", "due_time", "09:00",
                "lead_days", List.of(30, 7));
        notifier.tick(now);
        // Hedef 9 gün önce geçti: en son an (gecikme gün 9) tabanda BİR kez — 9 günlük birikim ya da ön uyarılar gitmez
        assertThat(mailCount()).isEqualTo(1);
        assertThat(notices.findAll()).extracting(ReminderNotice::getRefKey).containsExactly("over:2027-03-01T09:00:9");
        notifier.tick(now);
        setNow(ist("2027-03-10T23:00"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(1);
        setNow(ist("2027-03-11T09:00"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(2);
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
        // bitişten sonra oluşturuldu: yükseltme bitiş + 3 gün (5 Mart) değil, oluşturma + 3 gün (7 Mart) — takıma önce 3 gün
        setNow(ist("2027-03-05T09:00"));
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> "ESCALATE".equals(n.getKind())).hasSize(1);   // yalnız ilki
        setNow(ist("2027-03-07T09:00"));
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
        ReminderService.Completion c = svc.complete(member(alice), id, new HashMap<>(Map.of("note", "tamam", "version", ver(id))));
        assertThat(c.advanced()).isTrue();
        assertThat(c.nextDueDate()).isEqualTo("2027-05-01");   // tamamlanmadan ileri değil hedef ızgarasından
        Map<String, Object> after = svc.get(member(alice), id);
        assertThat(((Number) after.get("subtasks_done")).intValue()).isZero();
        assertThat((List<?>) after.get("completions")).hasSize(1);
        // tek seferlik tamamlanır → DONE, sonra yeniden açılır
        Long once = create(member(alice), "owner_type", "USER", "title", "Bir kez", "due_date", "2027-04-20");
        svc.complete(member(alice), once, body("version", ver(once)));
        assertThat(svc.get(member(alice), once).get("status")).isEqualTo("DONE");
        assertThatThrownBy(() -> svc.complete(member(alice), once, body("version", ver(once))))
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
        assertThat(d.get("list_name")).as("ayrıntı listenin adını taşır (ek alan)").isEqualTo("Sözleşmeler");
        assertThatThrownBy(() -> svc.createList(member(alice), body("owner_type", "TEAM", "team_id", teamA, "name", "sözleşmeler",
                "color", "red"))).isInstanceOf(com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException.class);
        assertThat(svc.deleteList(member(alice), listId)).isEqualTo(1);
        assertThat(svc.get(member(alice), id).get("list_id")).isNull();
        assertThat(svc.get(member(alice), id)).containsEntry("list_name", null);
    }

    @Test
    @DisplayName("sürüm çakışması 409; tamamlanmış hatırlatma bildirim almaz")
    void versionConflictAndDoneSkipped() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Sürüm", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of());
        assertThatThrownBy(() -> svc.update(member(alice), id, body("title", "x", "version", 99)))
                .isInstanceOf(com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException.class);
        svc.complete(member(alice), id, body("version", ver(id)));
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
    @DisplayName("geçerlilik: 'geçerli' çapayı bugüne taşır ve soruyu susturur; düzenleme çapaya dokunmaz; 'kaldır' siler")
    void validityKeepRemoveAndEditKeepsAnchor() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Lisans sözleşmesi");
        assertThat(svc.get(member(alice), id).get("validity_due")).isEqualTo(false);

        // Oluşturmadan 365 gün sonra soru açılır; bildirim zinciri de aynı çapadan (val:<oluşturma günü>) sorar.
        setNow(ist("2028-03-05T09:00"));
        assertThat(svc.get(member(alice), id).get("validity_due")).isEqualTo(true);
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> ReminderRules.KIND_VALIDITY.equals(n.getKind()))
                .extracting(ReminderNotice::getRefKey).containsExactly("val:2027-03-01");

        // Geçersiz seçim alan hatası; hiçbir şey değişmez.
        assertThatThrownBy(() -> svc.validity(member(alice), id, "belki"))
                .isInstanceOfSatisfying(GlobalExceptionHandler.FieldValidationException.class,
                        e -> assertThat(e.getFields()).containsKey("action"));
        assertThat(reminders.findById(id).orElseThrow().getValidConfirmedAt()).isNull();

        // "Geçerli": çapa bugün, soru kapanır, aynı gün yeni soru bildirimi gitmez.
        Map<String, Object> kept = svc.validity(member(alice), id, " KEEP ");
        assertThat(kept.get("validity_due")).isEqualTo(false);
        assertThat(reminders.findById(id).orElseThrow().getValidConfirmedAt()).isEqualTo("2028-03-05");
        setNow(ist("2028-03-06T09:00"));
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> ReminderRules.KIND_VALIDITY.equals(n.getKind())).hasSize(1);

        // Başlık / not düzenlemesi geçerlilik çapasını ne siler ne ileri alır.
        svc.update(member(alice), id, body("title", "Lisans sözleşmesi (yeni)", "notes", "Tedarikçi değişti", "version", ver(id)));
        assertThat(reminders.findById(id).orElseThrow().getValidConfirmedAt()).isEqualTo("2028-03-05");

        // Teyitten 365 gün sonra soru yeniden açılır (oluşturma günü değil, teyit günü sayılır).
        setNow(ist("2029-03-04T09:00"));
        assertThat(svc.get(member(alice), id).get("validity_due")).isEqualTo(false);
        setNow(ist("2029-03-05T09:00"));
        assertThat(svc.get(member(alice), id).get("validity_due")).isEqualTo(true);

        // Başkası (kişisel kayıt) karar veremez; "kaldır" kaydı siler.
        assertThatThrownBy(() -> svc.validity(member(bob), id, "remove")).isInstanceOf(NoSuchElementException.class);
        assertThat(reminders.findById(id)).isPresent();
        assertThat(svc.validity(member(alice), id, "remove")).isNull();
        assertThat(reminders.findById(id)).isEmpty();
    }

    @Test
    @DisplayName("geçerlilik sorusu aylık / tek seferlik tarihli kayıtta bir yıl sonra da açılmaz")
    void validityNotDueForDatedNonYearly() {
        Long monthly = create(member(alice), "owner_type", "USER", "title", "Aylık rapor", "due_date", "2027-04-01",
                "repeat_unit", "MONTH", "repeat_every", 1, "lead_days", List.of());
        Long yearly = create(member(alice), "owner_type", "USER", "title", "Yıllık lisans", "due_date", "2027-04-01",
                "repeat_unit", "YEAR", "repeat_every", 1, "lead_days", List.of());
        setNow(ist("2028-03-05T09:00"));
        assertThat(svc.get(member(alice), monthly).get("validity_due")).isEqualTo(false);
        assertThat(svc.get(member(alice), yearly).get("validity_due")).isEqualTo(true);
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

    // ── 2026-12-17 düzeltmeleri: bildirim ───────────────────────────────────────────────────────

    @Autowired org.springframework.transaction.PlatformTransactionManager txm;

    static byte[] png() throws Exception {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(40, 30, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("bitişten 3 günden sonra oluşturulan takım hatırlatması: yükseltme kaybolmaz, oluşturma + 3 günde bir kez")
    void escalationAfterLateCreateIsNotLost() {
        setNow(ist("2027-03-10T10:00"));
        create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Geç girilen", "due_at", "2027-03-01T06:00:00",
                "lead_days", List.of(), "notify_push", false);
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> "ESCALATE".equals(n.getKind())).isEmpty();
        setNow(ist("2027-03-13T10:00"));
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> "ESCALATE".equals(n.getKind()))
                .extracting(ReminderNotice::getRefKey).containsExactly("esc:2027-03-01T09:00");
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(email, org.mockito.Mockito.atLeastOnce()).sendHtml(to.capture(), any(), anyString(), anyString(), anyString(),
                any(), anyBoolean(), any());
        assertThat(to.getAllValues()).anyMatch(a -> List.of(a).contains("mgr@x.test"));
        // hedef başına en çok bir kez
        setNow(ist("2027-03-15T10:00"));
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> "ESCALATE".equals(n.getKind())).hasSize(1);
    }

    @Test
    @DisplayName("başarısız talep tamamlamadan sonra yeniden denenince eski dönem bildirimi gitmez (SKIPPED + iz)")
    void staleNoticeAfterCompleteIsSkipped() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Aylık", "due_at", "2027-03-01T06:00:00",
                "repeat_unit", "MONTH", "repeat_every", 1, "lead_days", List.of(), "notify_push", false);
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenReturn("FAILED: smtp kapalı");
        setNow(ist("2027-03-01T09:00"));
        notifier.tick(now);
        ReminderNotice first = notices.findAll().get(0);
        assertThat(first.getStatus()).isEqualTo("FAILED");
        assertThat(first.getCycleTarget()).isEqualTo("2027-03-01");
        setNow(ist("2027-03-01T09:05"));
        assertThat(svc.complete(member(alice), id, body("version", ver(id))).nextDueDate()).isEqualTo("2027-04-01");
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any())).thenReturn("SENT");
        setNow(ist("2027-03-01T09:16"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(1);   // yalnız ilk (başarısız) deneme; yeni tarihten "gecikiyor" postası yok
        ReminderNotice after = notices.findById(first.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo("SKIPPED");
        assertThat(after.getMailStatus()).isEqualTo(ReminderNotifier.SKIPPED_STALE_TARGET);
        assertThat(logs.findAll()).extracting(NotificationLog::getEmailStatus).contains(ReminderNotifier.SKIPPED_STALE_TARGET);
    }

    @Test
    @DisplayName("tarihi değişen hatırlatmanın eski hedefe ait başarısız talebi yeniden denenmez")
    void staleNoticeAfterDateMoveIsSkipped() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Taşınan", "due_at", "2027-03-01T06:00:00",
                "lead_days", List.of(), "notify_push", false);
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenReturn("FAILED: smtp kapalı");
        setNow(ist("2027-03-01T09:00"));
        notifier.tick(now);
        svc.update(member(alice), id, body("due_at", "2027-03-20T06:00:00", "version", ver(id)));
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any())).thenReturn("SENT");
        setNow(ist("2027-03-01T09:11"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(1);
        assertThat(notices.findAll().get(0).getStatus()).isEqualTo("SKIPPED");
    }

    @Test
    @DisplayName("e-posta gittikten sonra push hata verirse talep PARTIAL — FAILED yazılıp ikinci e-posta gitmez")
    void deliveredThenErrorIsPartialNotRetried() {
        create(member(alice), "owner_type", "USER", "title", "Kısmi", "due_at", "2027-03-01T05:00:00", "lead_days", List.of());
        when(push.enqueueDirectLocalized(any(), any(), anyString(), anyString(), anyString(), any(), any(), anyString()))
                .thenThrow(new IllegalStateException("push kuyruğu yok"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(1);
        assertThat(notices.findAll().get(0).getStatus()).isEqualTo("PARTIAL");
        setNow(ist("2027-03-01T08:20"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("hatırlatma okunamazsa talep FAILED (SENDING'de kalmaz), aynı turdaki diğer hatırlatma gönderilir")
    void readFailureFailsNoticeAndTickContinues() {
        Long bad = create(member(alice), "owner_type", "USER", "title", "Okunamaz", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of(), "notify_push", false);
        create(member(alice), "owner_type", "USER", "title", "Sağlam", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of(), "notify_push", false);
        ReminderRepository flaky = mock(ReminderRepository.class, org.mockito.AdditionalAnswers.delegatesTo(reminders));
        org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException("db koptu"))
                .when(flaky).findById(bad);
        ReminderNotifier pod = new ReminderNotifier(flaky, notices, subtasks, lists, teams, users, logs, svc);
        pod.setEmail(email);
        pod.setPush(push);
        pod.setEscalation(escalation);
        pod.setSystemMaintenance(maintenance);
        pod.clock = notifier.clock;
        ReminderNotifier.TickResult r = pod.tick(now);
        assertThat(r.failed()).isEqualTo(1);
        assertThat(r.sent()).isEqualTo(1);
        assertThat(mailCount()).isEqualTo(1);
        assertThat(notices.findAll()).filteredOn(n -> n.getReminderId().equals(bad))
                .extracting(ReminderNotice::getStatus).containsExactly("FAILED");
    }

    @Test
    @DisplayName("sorumlu üye ama ulaşılamıyor (e-posta yok, push reddi) → takıma gider, günlükte söylenir")
    void unreachableResponsibleFallsBackToTeam() {
        AppUser b = users.findById(bob).orElseThrow();
        b.setEmail(null);
        b.setPushOptOut(true);
        users.save(b);
        create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Sorumlusu sessiz", "due_at",
                "2027-03-01T05:00:00", "lead_days", List.of(), "responsible_user_id", bob);
        notifier.tick(now);
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(email).sendHtml(to.capture(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any());
        assertThat(to.getValue()).containsExactly("teama@x.test");
        verify(push).enqueueTeamNoticeLocalized(eq(teamA), eq("REMINDER_DUE"), anyString(), eq("REMINDER"), any(), any(),
                anyString(), any());
        verify(push, never()).enqueueDirectLocalized(any(), any(), anyString(), anyString(), anyString(), any(), any(), anyString());
        assertThat(notices.findAll().get(0).getStatus()).isEqualTo("SENT");
        assertThat(logs.findAll()).extracting(NotificationLog::getRecipientName)
                .anyMatch(n -> n.contains("ulaşılamıyor") && n.contains("BOB"));
    }

    @Test
    @DisplayName("7 günlük uyarı gitti, 7 listeden çıkarıldı, eski talepler silindi: 30 günlük uyarı bir daha gitmez")
    void prunedPreWarningNotResent() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Lisans", "due_at", "2027-04-30T06:00:00",
                "lead_days", List.of(30, 7), "notify_push", false);
        setNow(ist("2027-04-23T09:00"));
        notifier.tick(now);
        assertThat(notices.findAll()).extracting(ReminderNotice::getRefKey).containsExactly("pre:7:2027-04-30T09:00");
        svc.update(member(alice), id, body("lead_days", List.of(30), "version", ver(id)));
        notices.deleteAll();   // saklama süresi talep satırlarını sildi
        setNow(ist("2027-04-24T09:00"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(1);
        assertThat(notices.findAll()).isEmpty();
    }

    // ── 2026-12-17 düzeltmeleri: veri / servis ──────────────────────────────────────────────────

    @Test
    @DisplayName("tamamlama yıllık geçerlilik sorusunun çapasını bugüne taşır")
    void completeRefreshesValidity() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Yıllık", "due_date", "2027-03-01",
                "repeat_unit", "YEAR", "repeat_every", 1);
        setNow(ist("2027-03-02T10:00"));
        svc.complete(member(alice), id, body("version", ver(id)));
        assertThat(reminders.findById(id).orElseThrow().getValidConfirmedAt()).isEqualTo("2027-03-02");
    }

    @Test
    @DisplayName("çapa: yalnız saat değişince kalır (ay sonu ızgarası), tekrar kuralı değişince bugünkü hedefe taşınır")
    void anchorFollowsDateAndRepeatChangesOnly() {
        setNow(ist("2027-01-01T08:00"));
        Long id = create(member(alice), "owner_type", "USER", "title", "Ay sonu", "due_date", "2027-01-31", "due_time", "09:00",
                "repeat_unit", "MONTH", "repeat_every", 1, "lead_days", List.of());
        setNow(ist("2027-01-31T10:00"));
        assertThat(svc.complete(member(alice), id, body("version", ver(id))).nextDueDate()).isEqualTo("2027-02-28");
        svc.update(member(alice), id, body("due_time", "10:00", "version", ver(id)));
        assertThat(reminders.findById(id).orElseThrow().getAnchorDate()).isEqualTo("2027-01-31");
        setNow(ist("2027-02-28T11:00"));
        assertThat(svc.complete(member(alice), id, body("version", ver(id))).nextDueDate()).isEqualTo("2027-03-31");
        // tekrar kuralı değişti (aylık → 3 ayda bir): çapa bugünkü hedef (31 Mart)
        svc.update(member(alice), id, body("repeat_every", 3, "version", ver(id)));
        assertThat(reminders.findById(id).orElseThrow().getAnchorDate()).isEqualTo("2027-03-31");
        // aynı kural yeniden gönderilirse çapa kalır
        svc.update(member(alice), id, body("repeat_unit", "MONTH", "repeat_every", 3, "version", ver(id)));
        assertThat(reminders.findById(id).orElseThrow().getAnchorDate()).isEqualTo("2027-03-31");
        setNow(ist("2027-03-31T12:00"));
        assertThat(svc.complete(member(alice), id, body("version", ver(id))).nextDueDate()).isEqualTo("2027-06-30");
    }

    @Test
    @DisplayName("sözleşme 1: var olan alt görevde \"done\" anahtarı yoksa saklı işaret korunur")
    void subtaskDoneKeptWithoutKey() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Listeli", "subtasks",
                List.of(Map.of("title", "a", "done", true), Map.of("title", "b")));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> st = (List<Map<String, Object>>) svc.get(member(alice), id).get("subtasks");
        Object aId = st.get(0).get("id"), bId = st.get(1).get("id");
        String doneBy = (String) st.get(0).get("done_by_name");
        assertThat(doneBy).isNotNull();
        svc.update(member(alice), id, body("subtasks", List.of(Map.of("id", aId, "title", "a2"), Map.of("id", bId, "title", "b",
                "done", true)), "version", ver(id)));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> after = (List<Map<String, Object>>) svc.get(member(alice), id).get("subtasks");
        assertThat(after.get(0).get("title")).isEqualTo("a2");
        assertThat(after.get(0).get("done")).isEqualTo(true);
        assertThat(after.get(0).get("done_by_name")).isEqualTo(doneBy);
        assertThat(after.get(1).get("done")).isEqualTo(true);
        // açıkça false gelen işaret kaldırılır
        svc.update(member(alice), id, body("subtasks", List.of(Map.of("id", aId, "title", "a2", "done", false)),
                "version", ver(id)));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cleared = (List<Map<String, Object>>) svc.get(member(alice), id).get("subtasks");
        assertThat(cleared.get(0).get("done")).isEqualTo(false);
    }

    @Test
    @DisplayName("sözleşme 3: sürümsüz tamamlama 400 (alan version)")
    void completeRequiresVersion() {
        Long id = create(member(alice), "owner_type", "USER", "title", "Sürümsüz", "due_date", "2027-03-05");
        assertThatThrownBy(() -> svc.complete(member(alice), id, new HashMap<>()))
                .isInstanceOfSatisfying(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class,
                        e -> assertThat(e.getFields()).containsKey("version"));
        assertThat(reminders.findById(id).orElseThrow().getStatus()).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("tamamlama anları karşılaştırır: bugün 17:00'deki dönem 10:00'da eski dönem kapatılınca atlanmaz")
    void completeKeepsTodaysLaterOccurrence() {
        setNow(ist("2027-02-01T08:00"));
        Long id = create(member(alice), "owner_type", "USER", "title", "Akşam", "due_date", "2027-02-15", "due_time", "17:00",
                "repeat_unit", "MONTH", "repeat_every", 1, "lead_days", List.of());
        setNow(ist("2027-03-15T10:00"));
        assertThat(svc.complete(member(alice), id, body("version", ver(id))).nextDueDate()).isEqualTo("2027-03-15");
    }

    @Test
    @DisplayName("aynı anda iki tamamlama: ikincisi 409 (CONCURRENT_MODIFICATION), 500 değil")
    void concurrentCompleteIsConflictNot500() throws Exception {
        Long id = create(member(alice), "owner_type", "USER", "title", "Yarış", "due_date", "2027-03-01",
                "repeat_unit", "MONTH", "repeat_every", 1);
        long v0 = ver(id);
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            List<Future<Throwable>> other = new ArrayList<>();
            new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(tx -> {
                svc.complete(member(alice), id, body("version", v0));   // satır kilidi işlem bitene dek tutulur
                other.add(ex.submit(() -> {
                    try {
                        svc.complete(member(alice), id, body("version", v0));
                        return null;
                    } catch (Throwable t) {
                        return t;
                    }
                }));
                pause(400);
            });
            Throwable t = other.get(0).get(30, TimeUnit.SECONDS);
            assertThat(t).isInstanceOfSatisfying(com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException.class,
                    e -> assertThat(e.getCode()).isEqualTo("CONCURRENT_MODIFICATION"));
        } finally {
            ex.shutdownNow();
        }
        assertThat(reminders.findById(id).orElseThrow().getDueDate()).isEqualTo("2027-04-01");
    }

    @Test
    @DisplayName("liste silinirken aynı listeye atanan hatırlatma silinmiş listeye asılı kalmaz")
    void deleteListVsConcurrentAssign() throws Exception {
        Long id = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Atanacak");
        Long listId = ((Number) svc.createList(member(alice), body("owner_type", "TEAM", "team_id", teamA, "name", "Geçici",
                "color", "red")).get("id")).longValue();
        long v0 = ver(id);
        ExecutorService ex = Executors.newSingleThreadExecutor();
        Throwable t;
        try {
            List<Future<Throwable>> other = new ArrayList<>();
            new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(tx -> {
                svc.deleteList(member(alice), listId);
                other.add(ex.submit(() -> {
                    try {
                        svc.update(member(alice), id, body("list_id", listId, "version", v0));
                        return null;
                    } catch (Throwable e) {
                        return e;
                    }
                }));
                pause(400);
            });
            t = other.get(0).get(30, TimeUnit.SECONDS);
        } finally {
            ex.shutdownNow();
        }
        assertThat(lists.findById(listId)).isEmpty();
        assertThat(reminders.findById(id).orElseThrow().getListId()).isNull();
        assertThat(t).isInstanceOfSatisfying(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class,
                e -> assertThat(e.getFields()).containsKey("list_id"));
    }

    @Test
    @DisplayName("uzun AD görünen adı (255) 200 karakterde kesilir — kayıt 22001/500 ile düşmez")
    void longDisplayNameIsCut() {
        String longName = "Çok Uzun Ad Soyad (Dijital Kanallar Direktörlüğü / Uygulama Geliştirme) ".repeat(4).substring(0, 255);
        ReminderService.Viewer v = new ReminderService.Viewer(alice, longName, Set.of(teamA), Set.of(teamA), true,
                ReminderService::id);
        Long id = create(v, "owner_type", "TEAM", "team_id", teamA, "title", "Uzun ad", "due_date", "2027-03-05",
                "subtasks", List.of(Map.of("title", "a", "done", true)));
        Reminder r = reminders.findById(id).orElseThrow();
        assertThat(r.getCreatedByName()).hasSize(200).isEqualTo(longName.substring(0, 200));
        svc.complete(v, id, body("version", ver(id)));
        assertThat(reminders.findById(id).orElseThrow().getDoneByName()).hasSize(200);
    }

    @Test
    @DisplayName("aynı takımın iki hatırlatmasına eşzamanlı görsel: sahip satırı kilitli, bayt sınırı sırayla denetlenir")
    void imageUploadLocksOwnerRow() throws Exception {
        Long a = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "A");
        Long b = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "B");
        byte[] img = png();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            List<Future<Map<String, Object>>> other = new ArrayList<>();
            List<Boolean> doneWhileLocked = new ArrayList<>();
            new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(tx -> {
                svc.uploadImage(member(alice), a, img, "a.png");
                other.add(ex.submit(() -> svc.uploadImage(member(alice), b, img, "b.png")));
                pause(400);
                doneWhileLocked.add(other.get(0).isDone());
            });
            assertThat(doneWhileLocked).containsExactly(false);   // takım satırı kilidini bekledi
            assertThat(other.get(0).get(30, TimeUnit.SECONDS).get("id")).isNotNull();
        } finally {
            ex.shutdownNow();
        }
    }

    @Test
    @DisplayName("liste sırası: etkinler önce, erken biten önce, tarihsiz sonra, tamamlanmış en sonda")
    void listOrderActiveByDueDate() {
        Long done = create(member(alice), "owner_type", "USER", "title", "Bitti", "due_date", "2027-03-02");
        svc.complete(member(alice), done, body("version", ver(done)));
        Long undated = create(member(alice), "owner_type", "USER", "title", "Tarihsiz");
        Long late = create(member(alice), "owner_type", "USER", "title", "Geç", "due_date", "2027-09-01");
        Long early = create(member(alice), "owner_type", "USER", "title", "Erken", "due_date", "2027-03-10");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) svc.list(member(alice)).get("items");
        assertThat(items).extracting(m -> ((Number) m.get("id")).longValue()).containsExactly(early, late, undated, done);
        assertThat(svc.list(member(alice)).get("truncated")).isEqualTo(false);
    }

    @Test
    @DisplayName("satır sözleşmesi: ayın 31'ine çapalı aylık hatırlatma 28'e sıkışınca anchor_date 31 olarak döner")
    void anchorDateInEveryRow() {
        setNow(ist("2027-01-01T08:00"));
        Long id = create(member(alice), "owner_type", "USER", "title", "Ay sonu", "due_date", "2027-01-31",
                "repeat_unit", "MONTH", "repeat_every", 1, "lead_days", List.of());
        assertThat(svc.get(member(alice), id).get("anchor_date")).isEqualTo("2027-01-31");
        setNow(ist("2027-02-01T10:00"));
        ReminderService.Completion c = svc.complete(member(alice), id, body("version", ver(id)));
        assertThat(c.reminder().get("due_date")).isEqualTo("2027-02-28");
        assertThat(c.reminder().get("anchor_date")).isEqualTo("2027-01-31");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) svc.list(member(alice)).get("items");
        assertThat(items).singleElement().satisfies(m -> {
            assertThat(m.get("due_date")).isEqualTo("2027-02-28");
            assertThat(m.get("anchor_date")).isEqualTo("2027-01-31");
        });
        Map<String, Object> upd = svc.update(member(alice), id, body("title", "Ay sonu 2", "version", ver(id)));
        assertThat(upd.get("anchor_date")).isEqualTo("2027-01-31");
        // tarihsiz hatırlatmada çapa yok
        Long undated = create(member(alice), "owner_type", "USER", "title", "Tarihsiz");
        assertThat(svc.get(member(alice), undated)).containsEntry("anchor_date", null);
    }
    // ── 2026-12-17 inceleme (ikinci tur): bildirim günü, eskime, kilit sırası, kesme ──────────────

    @Autowired com.sitemonitor.repository.ReminderImageRepository images;
    @jakarta.persistence.PersistenceContext jakarta.persistence.EntityManager em;

    @Test
    @DisplayName("geçmiş tarihli hatırlatma 08:00'de oluşturuldu (dün / 5 gün önce): o gün TEK bildirim, gönderim saatinde")
    void pastTargetCatchUpOneNoticePerDay() {
        setNow(ist("2027-03-05T08:00"));
        create(member(alice), "owner_type", "USER", "title", "Dün", "due_date", "2027-03-04", "lead_days", List.of(),
                "notify_push", false);
        create(member(alice), "owner_type", "USER", "title", "Beş gün", "due_date", "2027-02-28", "lead_days", List.of(),
                "notify_push", false);
        notifier.tick(now);
        assertThat(mailCount()).isZero();   // eski kural: 08:00'de geçmiş günün bildirimi, 09:00'da bir daha
        assertThat(notices.findAll()).isEmpty();
        setNow(ist("2027-03-05T09:00"));
        notifier.tick(now);
        setNow(ist("2027-03-05T12:00"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(2);
        assertThat(notices.findAll()).extracting(ReminderNotice::getRefKey)
                .containsExactlyInAnyOrder("over:2027-03-04:1", "over:2027-02-28:5");
        // e-postadaki gün sayısı başvurudakiyle aynı (takvim günü)
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(email, times(2)).sendHtml(any(), any(), subject.capture(), anyString(), anyString(), any(), anyBoolean(), any());
        assertThat(subject.getAllValues()).anyMatch(x -> x.contains("1 gündür")).anyMatch(x -> x.contains("5 gündür"));
    }

    @Test
    @DisplayName("23:30'luk hedefin 1 günlük ön uyarısı gece yarısından sonra (bakım bitti) yine gider ve \"bugün\" der")
    void preWarningAfterMidnightIsStillSent() {
        create(member(alice), "owner_type", "USER", "title", "Gece", "due_at", "2027-03-02T20:30:00",
                "lead_days", List.of(1), "notify_push", false);   // 2027-03-02 23:30 İstanbul
        when(maintenance.notificationsMuted()).thenReturn(true);
        setNow(ist("2027-03-01T23:30"));
        notifier.tick(now);
        assertThat(notices.findAll()).isEmpty();
        when(maintenance.notificationsMuted()).thenReturn(false);
        setNow(ist("2027-03-02T00:10"));
        notifier.tick(now);
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(email).sendHtml(any(), any(), subject.capture(), anyString(), anyString(), any(), anyBoolean(), any());
        assertThat(subject.getValue()).contains("bugün");
        assertThat(notices.findAll()).singleElement().satisfies(n -> {
            assertThat(n.getRefKey()).isEqualTo("pre:1:2027-03-02T23:30");
            assertThat(n.getStatus()).isEqualTo("SENT");
        });
    }

    @Test
    @DisplayName("hedef anından sonra yeniden denenen ön uyarı ve ertesi güne kalan hedef bildirimi gitmez (doğru iz)")
    void delayedPreAndDueAreSuperseded() {
        create(member(alice), "owner_type", "USER", "title", "Gece", "due_at", "2027-03-02T20:30:00",
                "lead_days", List.of(1), "notify_push", false);   // 2027-03-02 23:30 İstanbul
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenReturn("FAILED: smtp kapalı");
        setNow(ist("2027-03-01T23:30"));
        notifier.tick(now);                    // ön uyarı FAILED
        setNow(ist("2027-03-02T23:35"));
        notifier.tick(now);                    // hedef bildirimi talep edilir (FAILED); ön uyarının yeniden denemesi atlanır
        ReminderNotice pre = notices.findAll().stream().filter(n -> "PRE".equals(n.getKind())).findFirst().orElseThrow();
        assertThat(pre.getStatus()).isEqualTo("SKIPPED");
        assertThat(pre.getMailStatus()).isEqualTo(ReminderNotifier.SKIPPED_PRE_SUPERSEDED);
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any())).thenReturn("SENT");
        setNow(ist("2027-03-03T00:05"));
        notifier.tick(now);                    // hedef bildiriminin yeniden denemesi ertesi gün: atlanır
        assertThat(mailCount()).isEqualTo(2);  // ön uyarı + hedef bildirimi denemeleri; geçmiş günün "zamanı geldi"si yok
        ReminderNotice due = notices.findAll().stream().filter(n -> "DUE".equals(n.getKind())).findFirst().orElseThrow();
        assertThat(due.getStatus()).isEqualTo("SKIPPED");
        assertThat(due.getMailStatus()).isEqualTo(ReminderNotifier.SKIPPED_DUE_SUPERSEDED);
        assertThat(logs.findAll()).extracting(NotificationLog::getEmailStatus)
                .contains(ReminderNotifier.SKIPPED_PRE_SUPERSEDED, ReminderNotifier.SKIPPED_DUE_SUPERSEDED);
        setNow(ist("2027-03-03T23:30"));
        notifier.tick(now);                    // o günün tek bildirimi: gecikme 1. gün
        assertThat(mailCount()).isEqualTo(3);
        assertThat(notices.findAll()).extracting(ReminderNotice::getRefKey).contains("over:2027-03-02T23:30:1");
    }

    @Test
    @DisplayName("liste kesme: birleşik (kişisel + takım) liste sınırda doğru kesilir, kesilen taraf tamamlanmış / en geç")
    void listTruncationAcrossSources() {
        Long pEarly = create(member(alice), "owner_type", "USER", "title", "K erken", "due_date", "2027-03-02");
        Long pLate = create(member(alice), "owner_type", "USER", "title", "K geç", "due_date", "2027-09-01");
        Long tMid = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "T orta", "due_date", "2027-03-05");
        Long tUndated = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "T tarihsiz");
        Long tDone = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "T bitti", "due_date", "2027-03-03");
        svc.complete(member(alice), tDone, body("version", ver(tDone)));
        // svc vekil (proxy): alan hedef nesnede
        ReminderService target = org.springframework.test.util.AopTestUtils.getTargetObject(svc);
        int saved = target.maxList;
        try {
            target.maxList = 3;
            Map<String, Object> l3 = svc.list(member(alice));
            assertThat(l3.get("truncated")).isEqualTo(true);
            assertThat(ids(l3)).containsExactly(pEarly, tMid, pLate);   // tarihsiz + tamamlanmış kesildi
            target.maxList = 4;
            Map<String, Object> l4 = svc.list(member(alice));
            assertThat(l4.get("truncated")).isEqualTo(true);
            assertThat(ids(l4)).containsExactly(pEarly, tMid, pLate, tUndated);
            target.maxList = 5;   // tam sınır: kesme yok
            Map<String, Object> l5 = svc.list(member(alice));
            assertThat(l5.get("truncated")).isEqualTo(false);
            assertThat(ids(l5)).containsExactly(pEarly, tMid, pLate, tUndated, tDone);
            // tek kaynak (bob kişisel görmez): sınır + 1 satır → kesildi, sınır kadar → kesilmedi
            target.maxList = 2;
            Map<String, Object> b2 = svc.list(member(bob));
            assertThat(b2.get("truncated")).isEqualTo(true);
            assertThat(ids(b2)).containsExactly(tMid, tUndated);
            target.maxList = 3;
            assertThat(svc.list(member(bob)).get("truncated")).isEqualTo(false);
        } finally {
            target.maxList = saved;
        }
    }

    @SuppressWarnings("unchecked")
    static List<Long> ids(Map<String, Object> list) {
        return ((List<Map<String, Object>>) list.get("items")).stream().map(m -> ((Number) m.get("id")).longValue()).toList();
    }

    @Test
    @DisplayName("görsel yüklenirken hatırlatma başka takıma taşınırsa görsel GÜNCEL sahiple kalır (eski takım kotasında kalmaz)")
    void imageUploadVsTeamChangeKeepsCurrentOwner() throws Exception {
        Long id = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Taşınacak");
        long v0 = ver(id);
        ReminderService.Viewer admin = new ReminderService.Viewer(mgr, "Yönetici", null, null, true, ReminderService::id);
        byte[] img = png();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        Throwable t;
        try {
            List<Future<Throwable>> other = new ArrayList<>();
            new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(tx -> {
                svc.uploadImage(member(alice), id, img, "a.png");
                other.add(ex.submit(() -> {
                    try {
                        svc.update(admin, id, body("team_id", teamB, "version", v0));
                        return null;
                    } catch (Throwable e) {
                        return e;
                    }
                }));
                pause(400);
            });
            t = other.get(0).get(30, TimeUnit.SECONDS);
        } finally {
            ex.shutdownNow();
        }
        assertThat(t).isNull();
        assertThat(reminders.findById(id).orElseThrow().getTeamId()).isEqualTo(teamB);
        assertThat(images.findAll()).filteredOn(im -> id.equals(im.getReminderId())).singleElement()
                .satisfies(im -> assertThat(im.getOwnerKey()).isEqualTo("T:" + teamB));
    }

    @Test
    @DisplayName("yetkisiz yazma isteği satır kilidi beklemez: sahip / hatırlatma satırı başkasında kilitliyken hemen 404")
    void unauthorizedWriteDoesNotWaitForLocks() throws Exception {
        Long id = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Kilitli");
        long v0 = ver(id);
        ReminderService.Viewer other = new ReminderService.Viewer(outsider, "Eve", Set.of(teamB), Set.of(teamB), true,
                ReminderService::id);
        byte[] img = png();
        ExecutorService ex = Executors.newFixedThreadPool(3);
        try {
            List<Future<Throwable>> calls = new ArrayList<>();
            List<Boolean> doneWhileLocked = new ArrayList<>();
            new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(tx -> {
                svc.uploadImage(member(alice), id, img, "a.png");   // takım A satırı + hatırlatma satırı kilitli
                calls.add(ex.submit(() -> catchAny(() -> svc.uploadImage(other, id, img, "x.png"))));
                calls.add(ex.submit(() -> catchAny(() -> svc.complete(other, id, body("version", v0)))));
                calls.add(ex.submit(() -> catchAny(() -> svc.delete(other, id))));
                pause(400);
                for (Future<Throwable> f : calls) doneWhileLocked.add(f.isDone());
            });
            assertThat(doneWhileLocked).containsExactly(true, true, true);
            for (Future<Throwable> f : calls) assertThat(f.get(30, TimeUnit.SECONDS)).isInstanceOf(NoSuchElementException.class);
        } finally {
            ex.shutdownNow();
        }
        assertThat(reminders.findById(id)).isPresent();
    }

    static Throwable catchAny(Runnable r) {
        try {
            r.run();
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    @Test
    @DisplayName("kilit bekleme süresi dolunca 503 karşılığı (PessimisticLockingFailureException), 500 değil")
    void lockTimeoutIsMappedTo503() throws Exception {
        Long id = create(member(alice), "owner_type", "USER", "title", "Bekleyen", "due_date", "2027-03-01");
        long v0 = ver(id);
        ExecutorService ex2 = Executors.newSingleThreadExecutor();
        try {
            List<Future<Throwable>> other = new ArrayList<>();
            new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(tx -> {
                svc.update(member(alice), id, body("title", "Kilit tutan", "version", v0));   // satır bu işlem bitene dek kilitli
                other.add(ex2.submit(() -> new org.springframework.transaction.support.TransactionTemplate(txm).execute(t2 -> {
                    org.hibernate.Session session = em.unwrap(org.hibernate.Session.class);
                    Object prev = session.doReturningWork(c -> {
                        try (var st = c.createStatement(); var rs = st.executeQuery("SELECT LOCK_TIMEOUT()")) {
                            rs.next();
                            Object p = rs.getObject(1);
                            st.execute("SET LOCK_TIMEOUT 200");
                            return p;
                        }
                    });
                    try {
                        return catchAny(() -> svc.complete(member(alice), id, body("version", v0)));
                    } finally {
                        session.doWork(c -> {
                            try (var st = c.createStatement()) {
                                st.execute("SET LOCK_TIMEOUT " + prev);
                            }
                        });
                        t2.setRollbackOnly();
                    }
                })));
                try {
                    other.get(0).get(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            assertThat(other.get(0).get(30, TimeUnit.SECONDS))
                    .isInstanceOf(org.springframework.dao.PessimisticLockingFailureException.class);
        } finally {
            ex2.shutdownNow();
        }
        assertThat(reminders.findById(id).orElseThrow().getStatus()).isEqualTo("ACTIVE");
    }

    // ── 2026-12-24 inceleme: gizlilik, gece yarısı, kanal kapalı, taşıma sınırı, liste adları ────────────────────

    @Test
    @DisplayName("kişisel hatırlatmanın başlığı bildirim günlüğüne, push satırına ve kapalı postanın günlüğüne yazılmaz")
    void personalReminderLogAndPushCarryNoTitle() {
        Long pid = create(member(alice), "owner_type", "USER", "title", "Gizli doktor randevusu", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of());
        create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Takım lisansı", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of(), "notify_push", false);
        notifier.tick(now);
        // sahibine giden e-posta başlığı taşır (yalnız ona gider)
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(email, times(2)).sendHtml(any(), any(), subject.capture(), anyString(), anyString(), any(), anyBoolean(), any());
        assertThat(subject.getAllValues()).anyMatch(x -> x.contains("Gizli doktor randevusu"));
        // günlük: kişiselin konusu başlıksız, takımınki aynen
        List<NotificationLog> all = logs.findAll();
        assertThat(all).extracting(NotificationLog::getSubject)
                .contains("[Site Monitor] Kişisel hatırlatma #" + pid)
                .anyMatch(x -> x.contains("Takım lisansı"))
                .noneMatch(x -> x.contains("Gizli doktor"));
        // push: başlık / metin başlıksız
        ArgumentCaptor<String> monitorName = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<com.sitemonitor.service.UserPushService.LocalizedText> text =
                ArgumentCaptor.forClass(com.sitemonitor.service.UserPushService.LocalizedText.class);
        verify(push).enqueueDirectLocalized(any(), any(), anyString(), anyString(), anyString(), monitorName.capture(),
                text.capture(), anyString());
        assertThat(monitorName.getValue()).doesNotContain("Gizli");
        assertThat(text.getValue().tr()).startsWith("Kişisel hatırlatma").doesNotContain("Gizli");
        assertThat(text.getValue().en()).startsWith("Personal reminder").doesNotContain("Gizli");

        // e-posta kapalı: kişisel hatırlatma posta servisine hiç gitmez (servisin "KONU=" satırı yazılmaz)
        when(email.mailDisabled()).thenReturn(true);
        create(member(alice), "owner_type", "USER", "title", "Gizli ikinci", "due_at", "2027-03-02T05:00:00",
                "lead_days", List.of(), "notify_push", false);
        setNow(ist("2027-03-02T08:00"));
        notifier.tick(now);
        verify(email, never()).sendHtml(any(), any(), org.mockito.ArgumentMatchers.contains("Gizli ikinci"), anyString(),
                anyString(), any(), anyBoolean(), any());
        assertThat(logs.findAll()).anyMatch(l -> "SKIPPED_DISABLED".equals(l.getEmailStatus()))
                .noneMatch(l -> l.getSubject() != null && l.getSubject().contains("Gizli"));

        // 421 kuyruğu: günlük satırı (başlıksız konu) QUEUED_RETRY — posta servisi sonucu bu satıra yazar (konu "#id"e kadar
        // eşlenir), gelmezse yetim süpürücü kapatır; talep SENT
        when(email.mailDisabled()).thenReturn(false);
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenReturn("QUEUED_RETRY: 421 meşgul");
        Long qid = create(member(alice), "owner_type", "USER", "title", "Gizli üçüncü", "due_at", "2027-03-03T05:00:00",
                "lead_days", List.of(), "notify_push", false);
        setNow(ist("2027-03-03T08:00"));
        notifier.tick(now);
        assertThat(logs.findAll()).filteredOn(l -> ("[Site Monitor] Kişisel hatırlatma #" + qid).equals(l.getSubject()))
                .singleElement().satisfies(l -> assertThat(l.getEmailStatus()).startsWith("QUEUED_RETRY: 421"));
        // Gönderilen postanın konusu kişisel önekli (takım konularıyla çakışmaz) ve günlüğe güvenli hâli bu satırın konusu
        ArgumentCaptor<String> qsub = ArgumentCaptor.forClass(String.class);
        verify(email, org.mockito.Mockito.atLeastOnce()).sendHtml(any(), any(), qsub.capture(), anyString(), anyString(), any(),
                anyBoolean(), any());
        assertThat(qsub.getAllValues()).filteredOn(x -> x.contains("Gizli üçüncü")).singleElement()
                .satisfies(x -> assertThat(com.sitemonitor.service.mail.ReminderMail.logSafeSubject(x))
                        .isEqualTo("[Site Monitor] Kişisel hatırlatma #" + qid));
        assertThat(notices.findAll()).filteredOn(n -> n.getReminderId().equals(qid)).singleElement()
                .satisfies(n -> assertThat(n.getStatus()).isEqualTo("SENT"));
    }

    @Test
    @DisplayName("gece yarısını geçen gecikme denemesi gitmez: o günün gecikme bildirimi yerini alır (aynı gün iki posta yok)")
    void overdueRetryAfterMidnightIsSuperseded() {
        create(member(alice), "owner_type", "USER", "title", "Gece yarısı", "due_at", "2027-03-01T06:00:00",
                "lead_days", List.of(), "notify_push", false);   // 09:00 İstanbul
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenReturn("FAILED: smtp kapalı");
        setNow(ist("2027-03-02T09:00"));
        notifier.tick(now);                    // gecikme 1. gün: FAILED
        setNow(ist("2027-03-02T09:11"));
        notifier.tick(now);                    // aynı gün yeniden deneme: hâlâ gönderilir (FAILED)
        assertThat(mailCount()).isEqualTo(2);
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any())).thenReturn("SENT");
        setNow(ist("2027-03-03T00:05"));
        notifier.tick(now);                    // ertesi gün: dünkü denemenin yerini bugünkü aldı
        assertThat(mailCount()).isEqualTo(2);
        ReminderNotice first = notices.findAll().stream().filter(n -> n.getRefKey().endsWith(":1")).findFirst().orElseThrow();
        assertThat(first.getStatus()).isEqualTo("SKIPPED");
        assertThat(first.getMailStatus()).isEqualTo(ReminderNotifier.SKIPPED_OVERDUE_SUPERSEDED);
        assertThat(logs.findAll()).extracting(NotificationLog::getEmailStatus).contains(ReminderNotifier.SKIPPED_OVERDUE_SUPERSEDED);
        setNow(ist("2027-03-03T09:00"));
        notifier.tick(now);                    // o günün tek bildirimi
        assertThat(mailCount()).isEqualTo(3);
        assertThat(notices.findAll()).extracting(ReminderNotice::getRefKey).contains("over:2027-03-01T09:00:2");
    }

    @Test
    @DisplayName("iki kanal da kapalı: kimseye gönderilmez, \"sorumlu ulaşılamıyor — takıma gönderildi\" yazılmaz")
    void bothChannelsOffWritesNoUnreachableLabel() {
        create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Sessiz", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of(), "responsible_user_id", bob, "notify_mail", false, "notify_push", false);
        notifier.tick(now);
        assertThat(mailCount()).isZero();
        verify(push, never()).enqueueTeamNoticeLocalized(any(), anyString(), anyString(), anyString(), any(), any(), anyString(), any());
        verify(push, never()).enqueueDirectLocalized(any(), any(), anyString(), anyString(), anyString(), any(), any(), anyString());
        assertThat(notices.findAll()).singleElement().satisfies(n -> {
            assertThat(n.getStatus()).isEqualTo("SKIPPED");
            assertThat(n.getMailStatus()).isEqualTo(ReminderNotifier.SKIPPED_ALL_OFF);
        });
        assertThat(logs.findAll()).singleElement().satisfies(l -> {
            assertThat(l.getEmailStatus()).isEqualTo(ReminderNotifier.SKIPPED_ALL_OFF);
            assertThat(l.getRecipientName()).doesNotContain("ulaşılamıyor");
        });
    }

    @Test
    @DisplayName("başka takıma taşıma hedef takımın görsel bayt sınırını aşamaz (409), iki takım satırı önce kilitlenir")
    void teamChangeRespectsTargetImageByteCap() throws Exception {
        ReminderService.Viewer admin = new ReminderService.Viewer(mgr, "Yönetici", null, null, true, ReminderService::id);
        Long id = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Görselli taşınan");
        svc.uploadImage(member(alice), id, png(), "a.png");
        // hedef takımın alanı neredeyse dolu (sahte büyük boyut, küçük veri)
        com.sitemonitor.model.ReminderImage filler = new com.sitemonitor.model.ReminderImage();
        Long bId = create(admin, "owner_type", "TEAM", "team_id", teamB, "title", "Hedefteki");
        filler.setReminderId(bId);
        filler.setOwnerKey("T:" + teamB);
        filler.setContentType("image/png");
        filler.setWidth(1);
        filler.setHeight(1);
        filler.setSizeBytes(ReminderRules.MAX_TEAM_IMAGE_BYTES - 10);
        filler.setData(new byte[] { 1 });
        filler.setCreatedAt("2027-03-01T05:00:00Z");
        Long fillerId = images.saveAndFlush(filler).getId();
        assertThatThrownBy(() -> svc.update(admin, id, body("team_id", teamB, "version", ver(id))))
                .isInstanceOfSatisfying(com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException.class,
                        e -> assertThat(e.getCode()).isEqualTo("REMINDER_MOVE_IMAGE_LIMIT"));
        assertThat(reminders.findById(id).orElseThrow().getTeamId()).isEqualTo(teamA);
        assertThat(images.findAll()).filteredOn(im -> id.equals(im.getReminderId())).singleElement()
                .satisfies(im -> assertThat(im.getOwnerKey()).isEqualTo("T:" + teamA));
        // yer açılınca taşınır
        images.deleteById(fillerId);
        // hedef takım satırı başka işlemde kilitliyken (hedefe görsel yükleniyor) taşıma bekler
        byte[] img = png();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            List<Future<Throwable>> other = new ArrayList<>();
            List<Boolean> doneWhileLocked = new ArrayList<>();
            long v0 = ver(id);
            new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(tx -> {
                svc.uploadImage(admin, bId, img, "b.png");   // takım B satırı bu işlem bitene dek kilitli
                other.add(ex.submit(() -> catchAny(() -> svc.update(admin, id, body("team_id", teamB, "version", v0)))));
                pause(400);
                doneWhileLocked.add(other.get(0).isDone());
            });
            assertThat(doneWhileLocked).containsExactly(false);
            assertThat(other.get(0).get(30, TimeUnit.SECONDS)).isNull();
        } finally {
            ex.shutdownNow();
        }
        assertThat(reminders.findById(id).orElseThrow().getTeamId()).isEqualTo(teamB);
    }

    @Test
    @DisplayName("takım taşımada yeniden adlandırılan listeler tekil kalır (80 karakter kesimi, var olan \"Ad (takım)\")")
    void moveTeamRenamedListsStayUnique() {
        ReminderService.Viewer bWriter = new ReminderService.Viewer(outsider, "Eve", Set.of(teamB), Set.of(teamB), true,
                ReminderService::id);
        String long80 = "Uzun liste adı " + "x".repeat(65);
        for (String n : List.of("Lisans", long80)) {
            svc.createList(member(alice), body("owner_type", "TEAM", "team_id", teamA, "name", n, "color", "red"));
        }
        String cut = long80.substring(0, 80 - (" (" + teamA + ")").length()).stripTrailing() + " (" + teamA + ")";
        for (String n : List.of("Lisans", "Lisans (" + teamA + ")", long80, cut)) {
            svc.createList(bWriter, body("owner_type", "TEAM", "team_id", teamB, "name", n, "color", "blue"));
        }
        svc.moveTeam(teamA, teamB);
        List<String> names = lists.findAll().stream().filter(l -> teamB.equals(l.getTeamId()))
                .map(com.sitemonitor.model.ReminderList::getName).toList();
        assertThat(names).hasSize(6);
        assertThat(names.stream().map(n -> n.toLowerCase(java.util.Locale.ROOT)).distinct()).hasSize(6);
        assertThat(names).allMatch(n -> n.length() <= ReminderRules.MAX_LIST_NAME);
        assertThat(names).contains("Lisans (" + teamA + "-2)");
        assertThat(names).anyMatch(n -> n.endsWith(" (" + teamA + "-2)") && n.startsWith("Uzun liste adı"));
    }

    @Test
    @DisplayName("renamedListName: ek korunur, ad kesilir, dolu adlar atlanır, vekil çift bölünmez")
    void renamedListNameRules() {
        assertThat(ReminderService.renamedListName("Ad", 7L, Set.of())).isEqualTo("Ad (7)");
        assertThat(ReminderService.renamedListName("Ad", 7L, Set.of("ad (7)", "ad (7-2)"))).isEqualTo("Ad (7-3)");
        String emoji = "a".repeat(75) + "\uD83D\uDE00xyz";   // kesim tam vekil çiftin ortasına düşer
        String r = ReminderService.renamedListName(emoji, 7L, Set.of());
        assertThat(r).isEqualTo("a".repeat(75) + " (7)");
    }

    @Test
    @DisplayName("başarısız talep en çok 3 deneme, aralar en az 10 dk; iki pod aynı anda → tek yeniden deneme")
    void failedNoticeRetriedAtMostThreeTimesTenMinutesApart() throws Exception {
        create(member(alice), "owner_type", "USER", "title", "Yeniden dene", "due_at", "2027-03-01T05:00:00",
                "lead_days", List.of(), "notify_push", false);   // 08:00 İstanbul
        when(email.sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenReturn("FAILED: smtp kapalı");
        notifier.tick(now);                                    // deneme 1
        assertThat(mailCount()).isEqualTo(1);
        setNow(ist("2027-03-01T08:05"));
        notifier.tick(now);                                    // 10 dk dolmadı
        setNow(ist("2027-03-01T08:10"));
        notifier.tick(now);                                    // tam 10 dk: "önce" koşulu katı — henüz yok
        assertThat(mailCount()).isEqualTo(1);
        setNow(ist("2027-03-01T08:11"));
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
        assertThat(mailCount()).isEqualTo(2);                  // deneme 2 — tek pod
        setNow(ist("2027-03-01T08:15"));
        notifier.tick(now);
        assertThat(mailCount()).isEqualTo(2);
        setNow(ist("2027-03-01T08:22"));
        notifier.tick(now);                                    // deneme 3
        assertThat(mailCount()).isEqualTo(3);
        setNow(ist("2027-03-01T09:30"));
        notifier.tick(now);                                    // sınır doldu
        assertThat(mailCount()).isEqualTo(3);
        assertThat(notices.findAll()).singleElement().satisfies(n -> {
            assertThat(n.getAttempts()).isEqualTo(3);
            assertThat(n.getStatus()).isEqualTo("FAILED");
        });
    }

    @Test
    @DisplayName("yükseltme hedef başına bir kez: tamamlanıp yeniden açılınca aynı hedef için ikinci yükseltme yok, yeni tarihte bir kez")
    void escalationOncePerTargetAfterReopen() {
        Long id = create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Yeniden açılan", "due_at",
                "2027-03-01T06:00:00", "lead_days", List.of(), "notify_push", false);   // 09:00 İstanbul
        setNow(ist("2027-03-04T09:00"));
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> "ESCALATE".equals(n.getKind())).hasSize(1);
        setNow(ist("2027-03-04T10:00"));
        svc.complete(member(alice), id, body("version", ver(id)));
        setNow(ist("2027-03-04T11:00"));
        svc.reopen(member(alice), id, new HashMap<>());
        setNow(ist("2027-03-07T12:00"));                      // yeniden açılış + 3 gün
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> "ESCALATE".equals(n.getKind())).hasSize(1);
        notices.deleteAll();                                   // talep satırları saklama süresiyle silindi: işaret yine keser
        setNow(ist("2027-03-08T12:00"));
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> "ESCALATE".equals(n.getKind())).isEmpty();
        // yeni hedef: bir kez
        svc.update(member(alice), id, body("due_at", "2027-03-10T06:00:00", "version", ver(id)));
        setNow(ist("2027-03-13T12:00"));
        notifier.tick(now);
        setNow(ist("2027-03-14T12:00"));
        notifier.tick(now);
        assertThat(notices.findAll()).filteredOn(n -> "ESCALATE".equals(n.getKind()))
                .extracting(ReminderNotice::getRefKey).containsExactly("esc:2027-03-10T09:00");
    }

    // ── prod kapısı 2026-12-24: kişisel push kuralları doğrudan alıcıya uygulanır ──────────────────

    @SuppressWarnings("unchecked")
    List<UserPushService.DirectRecipient> lastDirect() {
        ArgumentCaptor<List<UserPushService.DirectRecipient>> rec = ArgumentCaptor.forClass(List.class);
        verify(push, org.mockito.Mockito.atLeastOnce()).enqueueDirectLocalized(rec.capture(), any(), anyString(), anyString(),
                anyString(), any(), any(), anyString());
        return rec.getValue();
    }

    @Test
    @DisplayName("prod kapısı: push'u ertelemiş (susturmuş) sahibe hatırlatma push'u SKIPPED_USER_SNOOZE nedeniyle iletilir")
    void snoozedOwnerPushSkipped() {
        AppUser a = users.findById(alice).orElseThrow();
        a.setPushSnoozeUntil("2027-03-09T00:00:00");
        a.setPushSnoozeCritical(false);
        users.save(a);
        create(member(alice), "owner_type", "USER", "title", "Fatura", "due_at", "2027-03-02T11:30:00", "lead_days", List.of());
        setNow(ist("2027-03-02T14:30"));
        notifier.tick(now);
        List<UserPushService.DirectRecipient> rec = lastDirect();
        assertThat(rec).singleElement().satisfies(r -> {
            assertThat(r.username()).isEqualTo("alice");
            assertThat(r.skipReason()).isEqualTo(com.sitemonitor.service.UserPushRecipientResolver.SKIPPED_USER_SNOOZE);
        });
    }

    @Test
    @DisplayName("prod kapısı: en düşük push seviyesi CRITICAL olan sahibe UYARI ön bildirimi SKIPPED_USER_LEVEL ile iletilir")
    void minLevelCriticalSkipsWarningPreWarning() {
        AppUser a = users.findById(alice).orElseThrow();
        a.setPushMinLevel("CRITICAL");
        users.save(a);
        create(member(alice), "owner_type", "USER", "title", "Lisans", "due_at", "2027-03-08T11:30:00", "lead_days", List.of(7));
        setNow(ist("2027-03-01T14:30"));
        notifier.tick(now);
        assertThat(notices.findAll()).extracting(ReminderNotice::getRefKey).singleElement().asString().startsWith("pre:");
        List<UserPushService.DirectRecipient> rec = lastDirect();
        assertThat(rec).singleElement().extracting(UserPushService.DirectRecipient::skipReason)
                .isEqualTo(com.sitemonitor.service.UserPushRecipientResolver.SKIPPED_USER_LEVEL);
    }

    @Test
    @DisplayName("prod kapısı: tercihi olmayan sahibe push kuralsız gider (atlama nedeni yok — bugünkü davranış)")
    void ownerWithoutPreferencesHasNoSkip() {
        create(member(alice), "owner_type", "USER", "title", "Fatura", "due_at", "2027-03-02T11:30:00", "lead_days", List.of());
        setNow(ist("2027-03-02T14:30"));
        notifier.tick(now);
        assertThat(lastDirect()).singleElement().extracting(UserPushService.DirectRecipient::skipReason).isNull();
    }

    // ── 2026-12-24 inceleme: kişisel push kuralı sorumluya ulaşmayı engelliyorsa takıma düşer ──────────────

    @Test
    @DisplayName("inceleme: e-postasız sorumlunun push'u susturulmuş → takıma gider (sessiz SKIPPED değil)")
    void snoozedResponsibleWithoutEmailFallsBackToTeam() {
        AppUser b = users.findById(bob).orElseThrow();
        b.setEmail(null);
        b.setPushSnoozeUntil("2027-03-09T00:00:00");
        b.setPushSnoozeCritical(false);
        users.save(b);
        create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Sorumlusu susturmuş", "due_at",
                "2027-03-01T05:00:00", "lead_days", List.of(), "responsible_user_id", bob);
        notifier.tick(now);
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(email).sendHtml(to.capture(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any());
        assertThat(to.getValue()).containsExactly("teama@x.test");
        verify(push).enqueueTeamNoticeLocalized(eq(teamA), eq("REMINDER_DUE"), anyString(), eq("REMINDER"), any(), any(),
                anyString(), any());
        verify(push, never()).enqueueDirectLocalized(any(), any(), anyString(), anyString(), anyString(), any(), any(), anyString());
        assertThat(logs.findAll()).extracting(NotificationLog::getRecipientName)
                .anyMatch(n -> n.contains("ulaşılamıyor") && n.contains("BOB"));
    }

    @Test
    @DisplayName("inceleme: e-postası kapalı hatırlatmada sorumlunun push'u susturulmuş → takım push'u, e-posta yok")
    void mailOffSnoozedResponsibleFallsBackToTeamPush() {
        AppUser b = users.findById(bob).orElseThrow();
        b.setPushSnoozeUntil("2027-03-09T00:00:00");
        b.setPushSnoozeCritical(false);
        users.save(b);
        create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "Yalnız push", "due_at",
                "2027-03-01T05:00:00", "lead_days", List.of(), "responsible_user_id", bob, "notify_mail", false);
        notifier.tick(now);
        verify(email, never()).sendHtml(any(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any());
        verify(push).enqueueTeamNoticeLocalized(eq(teamA), eq("REMINDER_DUE"), anyString(), eq("REMINDER"), any(), any(),
                anyString(), any());
        verify(push, never()).enqueueDirectLocalized(any(), any(), anyString(), anyString(), anyString(), any(), any(), anyString());
    }

    @Test
    @DisplayName("inceleme: e-postası olan sorumlunun push'u susturulmuş → e-posta sorumluya, push satırı atlama nedeniyle")
    void snoozedResponsibleWithEmailKeepsDirectMail() {
        AppUser b = users.findById(bob).orElseThrow();
        b.setPushSnoozeUntil("2027-03-09T00:00:00");
        b.setPushSnoozeCritical(false);
        users.save(b);
        create(member(alice), "owner_type", "TEAM", "team_id", teamA, "title", "E-postalı sorumlu", "due_at",
                "2027-03-01T05:00:00", "lead_days", List.of(), "responsible_user_id", bob);
        notifier.tick(now);
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(email).sendHtml(to.capture(), any(), anyString(), anyString(), anyString(), any(), anyBoolean(), any());
        assertThat(to.getValue()).doesNotContain("teama@x.test");
        verify(push, never()).enqueueTeamNoticeLocalized(any(), anyString(), anyString(), anyString(), any(), any(), anyString(), any());
        assertThat(lastDirect()).singleElement().extracting(UserPushService.DirectRecipient::skipReason)
                .isEqualTo(com.sitemonitor.service.UserPushRecipientResolver.SKIPPED_USER_SNOOZE);
    }
}
