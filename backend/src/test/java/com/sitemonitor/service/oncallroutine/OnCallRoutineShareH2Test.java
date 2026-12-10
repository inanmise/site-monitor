package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Perms;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareService.RateLimitedException;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareService.ShareRequest;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareStore.RecipientRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.A;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.B;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.MON_0900;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.TEAM;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.THU_0930;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Nöbet rutini "Kişiye bildir" (2026-12-02) — GERÇEK SQL (H2, PostgreSQL kipi): alıcı kuralları (gönderen çıkar, pasif /
 * bilinmeyen düşer, takım dışı işaretlenir, 10 dk tekrar, saatte 30), kaynak kuralları, silinmiş rutin, gönderici (iki pod tek
 * gönderim, e-posta günlük satırı, adres yoksa iz, tek hatırlatma, bakımda tek iz, yarıda kalan → UNKNOWN), atama, yanıt
 * özeti, çözüldü bildirimi bir kez, sorun kartı alanları.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineShareH2Test {

    static final LocalDate THU = LocalDate.parse("2026-11-26");
    static final Long C_PASSIVE = 12L;
    static final Long D_EXTERNAL = 13L;
    static final Long E_NO_MAIL = 14L;

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;
    @Autowired NotificationLogRepository logs;
    @Autowired DataSource dataSource;

    static final Perms PA = new Perms(true, true, true, true, A.id(), (x, y) -> false);
    static final Perms PB = new Perms(true, false, false, true, B.id(), (x, y) -> false);

    OnCallRoutineTestRig rig;
    OnCallRoutineShareService shares;
    final EmailNotificationService email = mock(EmailNotificationService.class);
    final UserPushService push = mock(UserPushService.class);
    final SystemMaintenanceService maintenance = mock(SystemMaintenanceService.class);
    final AtomicInteger mails = new AtomicInteger();

    @BeforeEach
    void setUp() {
        rig = new OnCallRoutineTestRig(jdbc, txm);
        clean();
        rig.person(C_PASSIVE, "N12", "Pasif Kişi", false, true);
        rig.person(D_EXTERNAL, "N13", "Dış Kişi (Ağ Operasyon)", true, false);
        rig.people.put(E_NO_MAIL, new Object[] {E_NO_MAIL, "N14", "Adressiz Kişi", null, true});
        rig.members.put(E_NO_MAIL, true);
        shares = new OnCallRoutineShareService(rig.shares, rig.store, rig.svc, rig.users, rig.teams, txm);
        shares.push = push;
        shares.email = email;
        shares.systemMaintenance = maintenance;
        when(push.enabled()).thenReturn(true);
        when(push.messageCharLimit()).thenReturn(80);
        when(push.enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(Map.of("queued", 1));
        when(email.getEmailFrom()).thenReturn("noreply@example.com");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), eq(false), any())).thenAnswer(i -> {
            mails.incrementAndGet();
            return "SENT";
        });
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    void clean() {
        rig.clean();
        List<NotificationLog> ours = new ArrayList<>();
        for (NotificationLog l : logs.findAll()) {
            if (l.getTrigger() != null && l.getTrigger().startsWith("ONCALL_ROUTINE")) ours.add(l);
        }
        logs.deleteAll(ours);
    }

    OnCallRoutineShareSender sender(Instant now) {
        OnCallRoutineShareSender s = new OnCallRoutineShareSender(rig.shares, rig.store, rig.users, rig.teams, logs);
        s.email = email;
        s.push = push;
        s.systemMaintenance = maintenance;
        s.clock = Clock.fixed(now, ZoneOffset.UTC);
        return s;
    }

    TeamCtx configured() {
        rig.at(MON_0900);
        rig.saveTemplate(OnCallRoutineTestRig.template());
        rig.at(THU_0930);
        return rig.ctx();
    }

    ProblemRow problem(TeamCtx c) {
        return rig.svc.createProblem(c, THU, "d1", "DAY", "2026-11-26", "HIGH", "Kuyruk 500'ü geçti", false, A).problem();
    }

    ShareRequest toPeople(ProblemRow pr, Long... ids) {
        return new ShareRequest(OnCallRoutineCodes.SRC_PROBLEM, pr.id(), null, null, List.of(ids), 0, "Bakabilir misin?");
    }

    List<NotificationLog> ourLogs(String trigger) {
        return logs.findAll().stream().filter(l -> trigger.equals(l.getTrigger())).toList();
    }

    List<RecipientRow> rows() {
        return jdbc.query("SELECT id FROM oncall_routine_share_recipients ORDER BY id", (rs, n) -> rs.getLong("id")).stream()
                .map(rig.shares::recipient).toList();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> recipients(Map<String, Object> res) {
        return (List<Map<String, Object>>) res.get("recipients");
    }

    static Map<String, Object> of(List<Map<String, Object>> list, Long id) {
        return list.stream().filter(m -> id.equals(m.get("user_id"))).findFirst().orElseThrow();
    }

    // ── Z1 — alıcı kuralları ──────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("gönderen çıkar, pasif ve bilinmeyen düşer (nedeniyle), takım dışı işaretlenir; yalnız 2 satır yazılır")
    void recipientRules() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        Map<String, Object> res = shares.share(c, new ShareRequest(OnCallRoutineCodes.SRC_PROBLEM, pr.id(), null, null,
                List.of(A.id(), B.id(), C_PASSIVE, D_EXTERNAL, 999L), 1, null), A);
        List<Map<String, Object>> list = recipients(res);
        assertThat(of(list, A.id())).containsEntry("skipped", "SELF");
        assertThat(of(list, C_PASSIVE)).containsEntry("skipped", "INACTIVE");
        assertThat(of(list, 999L)).containsEntry("skipped", "NOT_FOUND");
        assertThat(of(list, B.id())).containsEntry("skipped", null).containsEntry("external", false)
                .containsEntry("mail", "queued").containsEntry("push", "queued");
        assertThat(of(list, D_EXTERNAL)).containsEntry("skipped", null).containsEntry("external", true);
        assertThat(list.stream().filter(m -> m.get("user_id") == null).count()).isEqualTo(1);   // çözülemeyen opak kimlik
        assertThat(res).containsEntry("sent", 2);
        assertThat(rows()).extracting(RecipientRow::userId).containsExactly(B.id(), D_EXTERNAL);
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_SHARE)).isEqualTo(1);
    }

    @Test
    @DisplayName("aynı kaynak aynı kişiye 10 dk içinde ikinci kez gitmez (RECENTLY_NOTIFIED); 11 dk sonra gider")
    void repeatLimit() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        shares.share(c, toPeople(pr, B.id()), A);
        Map<String, Object> again = shares.share(c, toPeople(pr, B.id()), A);
        assertThat(of(recipients(again), B.id())).containsEntry("skipped", "RECENTLY_NOTIFIED");
        assertThat(again).containsEntry("share_id", null);
        rig.at(THU_0930.plus(Duration.ofMinutes(11)));
        Map<String, Object> later = shares.share(c, toPeople(pr, B.id()), A);
        assertThat(of(recipients(later), B.id())).containsEntry("skipped", null);
        assertThat(rows()).hasSize(2);
    }

    @Test
    @DisplayName("saatte 30 bildirim (küme geneli, satırlardan sayılır) → 31.'si RateLimited, hiçbir şey yazılmaz")
    void hourlyLimit() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        String at = OnCallRoutineStore.ts(THU_0930.minus(Duration.ofMinutes(5)));
        for (int i = 0; i < OnCallRoutineCodes.SHARES_PER_HOUR; i++) {
            rig.shares.insertShare(TEAM, OnCallRoutineCodes.SHARE, OnCallRoutineCodes.SRC_PROBLEM, pr.id(), null, null, "2026-11-26",
                    null, null, null, null, null, null, A.id(), A.name(), at);
        }
        assertThatThrownBy(() -> shares.share(c, toPeople(pr, B.id()), A))
                .isInstanceOf(RateLimitedException.class)
                .satisfies(e -> assertThat(((RateLimitedException) e).retryAfterSeconds()).isBetween(3000L, 3301L));
        assertThat(rows()).isEmpty();
        // başkası etkilenmez
        assertThat(recipients(shares.share(c, toPeople(pr, A.id()), B)).get(0)).containsEntry("skipped", null);
    }

    @Test
    @DisplayName("20'den çok alıcı alan hatası; boş liste SHARE_NO_RECIPIENT; mesaj 500 sınırı")
    void sizeRules() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        List<Long> many = new ArrayList<>();
        for (long i = 100; i < 121; i++) many.add(i);
        assertThatThrownBy(() -> shares.share(c, new ShareRequest("PROBLEM", pr.id(), null, null, many, 0, null), A))
                .isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> shares.share(c, new ShareRequest("PROBLEM", pr.id(), null, null, List.of(), 0, null), A))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getCode()).isEqualTo("SHARE_NO_RECIPIENT"));
        assertThatThrownBy(() -> shares.share(c, new ShareRequest("PROBLEM", pr.id(), null, null, List.of(B.id()), 0,
                "x".repeat(501)), A)).isInstanceOf(FieldValidationException.class);
        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("kaynak: başka takımın sorunu / boş gün notu bulunamaz; görev notu ve gün notu paylaşılır")
    void sourceRules() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        jdbc.update("UPDATE oncall_routine_problems SET team_id = 99 WHERE id = ?", pr.id());
        assertThatThrownBy(() -> shares.share(c, toPeople(pr, B.id()), A)).isInstanceOf(CodedNotFoundException.class);
        assertThatThrownBy(() -> shares.share(c, new ShareRequest("DAY_NOTE", null, null, "2026-11-26", List.of(B.id()), 0, null), A))
                .isInstanceOf(CodedNotFoundException.class);
        rig.svc.saveDayNote(c, THU, "Sakin gün", 0, A);
        assertThat(shares.share(c, new ShareRequest("DAY_NOTE", null, null, "2026-11-26", List.of(B.id()), 0, null), A))
                .containsEntry("source", "DAY_NOTE").containsEntry("sent", 1);
        rig.svc.saveItemNote(c, THU, "d2", "DAY", "2026-11-26", "Yedek yarım kaldı", 0, A);
        Long itemId = jdbc.queryForObject("SELECT id FROM oncall_routine_items WHERE team_id = ? AND task_id = 'd2'", Long.class, TEAM);
        Map<String, Object> res = shares.share(c, new ShareRequest("ITEM_NOTE", null, itemId, "2026-11-26", List.of(B.id()), 0, null), A);
        assertThat(res).containsEntry("sent", 1);
        Long sid = (Long) res.get("share_id");
        assertThat(rig.shares.share(sid).excerpt()).isEqualTo("Yedek yarım kaldı");
        assertThat(rig.shares.share(sid).title()).isEqualTo("Yedek işleri");
    }

    @Test
    @DisplayName("silinmiş rutine bildirim, yanıt, atama 409 ROUTINE_DELETED")
    void deletedRoutine() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        jdbc.update("UPDATE oncall_routine_teams SET deleted_at = ? WHERE team_id = ?", "2026-11-26T06:00:00", TEAM);
        TeamCtx dc = rig.ctx();
        assertThat(dc.deleted()).isTrue();
        assertThatThrownBy(() -> shares.share(dc, toPeople(pr, B.id()), A)).isInstanceOf(CodedConflictException.class);
        assertThatThrownBy(() -> shares.addComment(pr, "yanıt", A, dc, A.id())).isInstanceOf(CodedConflictException.class);
        assertThatThrownBy(() -> shares.assign(pr, pr.version(), B.id(), A, dc, PA)).isInstanceOf(CodedConflictException.class);
    }

    // ── Gönderici ─────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("iki pod aynı anda: tek e-posta + tek push (anahtar satıra bağlı), tek günlük satırı; satır DONE")
    void twoPodsSendOnce() throws Exception {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        shares.share(c, toPeople(pr, B.id()), A);
        Instant now = THU_0930.plusSeconds(5);
        OnCallRoutineShareSender p1 = sender(now), p2 = sender(now);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier go = new CyclicBarrier(2);
            List<Future<?>> fs = new ArrayList<>();
            for (OnCallRoutineShareSender s : List.of(p1, p2)) {
                fs.add(pool.submit(() -> {
                    go.await(10, TimeUnit.SECONDS);
                    return s.process(now, () -> false);
                }));
            }
            for (Future<?> f : fs) f.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(mails.get()).isEqualTo(1);
        RecipientRow r = rows().get(0);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(push, times(1)).enqueueDirectLocalized(anyList(), eq(TEAM), eq(OnCallRoutineCodes.TRIGGER_SHARE), eq("WARNING"),
                eq(OnCallRoutineCodes.PUSH_TYPE), anyString(), any(), key.capture());
        assertThat(key.getValue()).isEqualTo("or-share:" + r.id());
        assertThat(r.state()).isEqualTo(OnCallRoutineShareStore.R_DONE);
        assertThat(r.mailState()).isEqualTo(OnCallRoutineShareStore.C_SENT);
        assertThat(r.pushState()).isEqualTo(OnCallRoutineShareStore.C_SENT);
        List<NotificationLog> l = ourLogs(OnCallRoutineCodes.TRIGGER_SHARE);
        assertThat(l).hasSize(1);
        assertThat(l.get(0).getRecipientRole()).isEqualTo("PERSON");
        assertThat(l.get(0).getRecipientEmail()).isEqualTo("n11@example.com");
        assertThat(l.get(0).getSubject()).startsWith("[Site Monitor] Nöbet rutini: ").contains("Sorun: Kuyruklar");
        assertThat(l.get(0).getEmailStatus()).startsWith("SENT").contains("push kuyruğa alındı");
        // ikinci tur hiçbir şey göndermez
        sender(now.plusSeconds(10)).process(now.plusSeconds(10), () -> false);
        assertThat(mails.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("e-posta adresi yok → e-posta SKIPPED + tek iz satırı, push yine gider")
    void noEmailTrace() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        Map<String, Object> res = shares.share(c, toPeople(pr, E_NO_MAIL), A);
        assertThat(of(recipients(res), E_NO_MAIL)).containsEntry("mail", "skipped").containsEntry("mail_reason", "NO_EMAIL")
                .containsEntry("push", "queued");
        sender(THU_0930).process(THU_0930, () -> false);
        assertThat(mails.get()).isZero();
        List<NotificationLog> l = ourLogs(OnCallRoutineCodes.TRIGGER_SHARE);
        assertThat(l).hasSize(1);
        assertThat(l.get(0).getEmailStatus()).startsWith("SKIPPED: kişinin e-posta adresi yok");
        assertThat(rows().get(0).pushState()).isEqualTo(OnCallRoutineShareStore.C_SENT);
    }

    @Test
    @DisplayName("takım dışı kişinin e-postasında rutin bağlantısı yok (not var); takım içindekinde bağlantı + or_share")
    void externalMailHasNoLink() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        shares.share(c, toPeople(pr, B.id(), D_EXTERNAL), A);
        List<RecipientRow> rs = rows();
        OnCallRoutineShareSender s = sender(THU_0930);
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getString(eq("site.monitor.app.base-url"), anyString())).thenReturn("https://sm.example.com/");
        s.appSettings = settings;
        s.process(THU_0930, () -> false);
        verify(email, times(2)).sendHtml(any(String[].class), any(), anyString(), html.capture(), any(), any(), eq(false), any());
        String member = html.getAllValues().get(0), external = html.getAllValues().get(1);
        assertThat(member).contains("https://sm.example.com/?tab=oncallroutines").contains("or_team=" + TEAM)
                .contains("or_problem=" + pr.id()).contains("or_share=" + rs.get(0).id())
                .doesNotContain("bağlantı eklenmedi");
        assertThat(external).doesNotContain("or_problem=").contains("bağlantı eklenmedi");
    }

    @Test
    @DisplayName("görülmemiş bildirim 30 dk sonra TEK hatırlatma push'u alır; görülen almaz")
    void reminderOnce() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        shares.share(c, toPeople(pr, B.id(), D_EXTERNAL), A);
        sender(THU_0930).process(THU_0930, () -> false);
        List<RecipientRow> rs = rows();
        RecipientRow seen = rs.stream().filter(r -> r.userId().equals(D_EXTERNAL)).findFirst().orElseThrow();
        shares.markSeen(D_EXTERNAL, List.of(seen.id()), null);
        Instant later = THU_0930.plus(Duration.ofMinutes(31));
        sender(later).process(later, () -> false);
        sender(later.plusSeconds(60)).process(later.plusSeconds(60), () -> false);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(push, times(1)).enqueueDirectLocalized(anyList(), anyLong(), eq(OnCallRoutineCodes.TRIGGER_SHARE_REMINDER),
                anyString(), anyString(), anyString(), any(), key.capture());
        RecipientRow b = rs.stream().filter(r -> r.userId().equals(B.id())).findFirst().orElseThrow();
        assertThat(key.getValue()).isEqualTo("or-share-rem:" + b.id());
        assertThat(rig.shares.recipient(b.id()).remindState()).isEqualTo(OnCallRoutineShareStore.C_SENT);
        assertThat(rig.shares.recipient(seen.id()).remindedAt()).isNull();
    }

    @Test
    @DisplayName("bakımda hatırlatma: tek iz satırı (SKIPPED: sistem bakımı), bakım bitince bir kez gönderilir")
    void reminderMuted() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        shares.share(c, toPeople(pr, B.id()), A);
        sender(THU_0930).process(THU_0930, () -> false);
        when(maintenance.notificationsMuted()).thenReturn(true);
        Instant later = THU_0930.plus(Duration.ofMinutes(31));
        sender(later).process(later, () -> false);
        sender(later.plusSeconds(60)).process(later.plusSeconds(60), () -> false);
        List<NotificationLog> traces = ourLogs(OnCallRoutineCodes.TRIGGER_SHARE_REMINDER);
        assertThat(traces).hasSize(1);
        assertThat(traces.get(0).getEmailStatus()).isEqualTo("SKIPPED: sistem bakımı");
        verify(push, never()).enqueueDirectLocalized(anyList(), anyLong(), eq(OnCallRoutineCodes.TRIGGER_SHARE_REMINDER),
                anyString(), anyString(), anyString(), any(), anyString());
        when(maintenance.notificationsMuted()).thenReturn(false);
        sender(later.plusSeconds(120)).process(later.plusSeconds(120), () -> false);
        verify(push, times(1)).enqueueDirectLocalized(anyList(), anyLong(), eq(OnCallRoutineCodes.TRIGGER_SHARE_REMINDER),
                anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    @DisplayName("15 dk'dan eski SENDING → UNKNOWN + tek iz, yeniden gönderilmez")
    void staleSendingUnknown() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        shares.share(c, toPeople(pr, B.id()), A);
        RecipientRow r = rows().get(0);
        String claimedAt = OnCallRoutineStore.ts(THU_0930);
        assertThat(rig.shares.claim(r.id(), claimedAt, "olu-pod")).isEqualTo(1);
        Instant later = THU_0930.plus(Duration.ofMinutes(16));
        sender(later).process(later, () -> false);
        sender(later.plusSeconds(60)).process(later.plusSeconds(60), () -> false);
        assertThat(rig.shares.recipient(r.id()).state()).isEqualTo(OnCallRoutineShareStore.R_UNKNOWN);
        assertThat(mails.get()).isZero();
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_SHARE)).hasSize(1)
                .allSatisfy(l -> assertThat(l.getEmailStatus()).isEqualTo(OnCallRoutineShareSender.UNKNOWN_TRACE));
    }

    // ── Z4 — sorumlu ──────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("sorumlu: üye olmayan reddedilir; atanan bildirim alır, kendini atayan almaz; aynı kişi değişiklik yok")
    void assign() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        assertThatThrownBy(() -> shares.assign(pr, pr.version(), D_EXTERNAL, A, c, PA)).isInstanceOf(FieldValidationException.class);
        ProblemRow a1 = shares.assign(pr, pr.version(), B.id(), A, c, PA);
        assertThat(a1.assigneeId()).isEqualTo(B.id());
        assertThat(a1.assigneeName()).isEqualTo("Kişi B");
        assertThat(rows()).hasSize(1).allSatisfy(r -> assertThat(r.kind()).isEqualTo(OnCallRoutineCodes.SHARE_ASSIGN));
        ProblemRow same = shares.assign(a1, a1.version(), B.id(), A, c, PA);
        assertThat(same.version()).isEqualTo(a1.version());
        ProblemRow self = shares.assign(a1, a1.version(), A.id(), A, c, PA);
        assertThat(self.assigneeId()).isEqualTo(A.id());
        assertThat(rows()).hasSize(1);   // kendini atama bildirimi yok
        assertThatThrownBy(() -> shares.assign(a1, a1.version(), B.id(), A, c, PA)).isInstanceOf(CodedConflictException.class);
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_PROBLEM_ASSIGN)).isEqualTo(2);
    }

    @Test
    @DisplayName("sorumlu 409: sorun güncellemesi gibi TAM güncel sorun (sürüm, sorumlu, durum — kart biçimi; kaldırılmışsa null)")
    @SuppressWarnings("unchecked")
    void assignConflictCarriesCurrentProblem() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        ProblemRow a1 = shares.assign(pr, pr.version(), B.id(), A, c, PA);
        CodedConflictException ex = catchThrowableOfType(CodedConflictException.class,
                () -> shares.assign(pr, pr.version(), A.id(), A, c, PA));
        assertThat(ex.getCode()).isEqualTo("CONCURRENT_MODIFICATION");
        assertThat(ex.getExtra()).doesNotContainKey("current_assignee");   // yalnız tam sorun (eski kısmi alan yok)
        Map<String, Object> cur = (Map<String, Object>) ex.getExtra().get("current");
        assertThat(cur).containsEntry("id", pr.id()).containsEntry("version", a1.version()).containsEntry("status", "OPEN")
                .containsEntry("severity", "HIGH").containsKey("notified").containsKey("comment_count");
        assertThat((Map<String, Object>) cur.get("assignee")).containsEntry("user_id", B.id()).containsEntry("name", "Kişi B")
                .containsEntry("deleted", false).containsEntry("is_me", false);
        // B oturumundan bakınca "ben"
        CodedConflictException asB = catchThrowableOfType(CodedConflictException.class,
                () -> shares.assign(pr, pr.version(), null, B, c, PB));
        assertThat(((Map<String, Object>) ((Map<String, Object>) asB.getExtra().get("current")).get("assignee")).get("is_me"))
                .isEqualTo(true);
        // kaldırılınca sorunun sorumlusu null, sürüm güncel
        ProblemRow cleared = shares.assign(a1, a1.version(), null, A, c, PA);
        CodedConflictException none = catchThrowableOfType(CodedConflictException.class,
                () -> shares.assign(a1, a1.version(), B.id(), A, c, PA));
        Map<String, Object> noneCur = (Map<String, Object>) none.getExtra().get("current");
        assertThat(noneCur).containsEntry("version", cleared.version()).containsEntry("assignee", null);
    }

    // ── Z5 — yanıtlar ─────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("yanıt: yazan hariç açan + bildirilenler; e-postalar kişi başına birleşir, 10 dk'da bir")
    void commentsDigest() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);   // açan A
        shares.share(c, toPeople(pr, B.id()), A);
        sender(THU_0930).process(THU_0930, () -> false);
        mails.set(0);
        // B iki yanıt yazar → yalnız A'ya (B yazan); ikinci yanıt ilk özetle birleşir
        shares.addComment(pr, "Baktım, kuyruk düşüyor.", B, c, B.id());
        shares.addComment(pr, "Şimdi 120'de.", B, c, B.id());
        List<RecipientRow> replies = rows().stream().filter(r -> OnCallRoutineCodes.SHARE_REPLY.equals(r.kind())).toList();
        assertThat(replies).hasSize(2).allSatisfy(r -> {
            assertThat(r.userId()).isEqualTo(A.id());
            assertThat(r.mailState()).isEqualTo(OnCallRoutineShareStore.C_WAIT);
        });
        sender(THU_0930.plusSeconds(1)).process(THU_0930.plusSeconds(1), () -> false);
        assertThat(mails.get()).isEqualTo(1);
        verify(push, times(2)).enqueueDirectLocalized(anyList(), anyLong(), eq(OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY),
                anyString(), anyString(), anyString(), any(), anyString());
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY)).hasSize(1)
                .allSatisfy(l -> assertThat(l.getSubject()).contains("2 yeni yanıt"));
        // 2 dk sonra üçüncü yanıt: e-posta son e-postadan 10 dk sonra
        Instant t2 = THU_0930.plus(Duration.ofMinutes(2));
        rig.at(t2);
        shares.addComment(pr, "Normale döndü.", B, c, B.id());
        sender(t2).process(t2, () -> false);
        assertThat(mails.get()).isEqualTo(1);
        Instant t11 = THU_0930.plus(Duration.ofMinutes(11));
        sender(t11).process(t11, () -> false);
        assertThat(mails.get()).isEqualTo(2);
        assertThat(shares.comments(pr, A.id())).containsEntry("total", 3);
    }

    @Test
    @DisplayName("yanıtı yalnız yazanı siler; boş / 2000 üstü yanıt alan hatası")
    void commentRules() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        Map<String, Object> cm = shares.addComment(pr, "  ilk  ", A, c, A.id());
        assertThat(cm).containsEntry("body", "ilk").containsEntry("can_delete", true);
        Long id = (Long) cm.get("id");
        assertThatThrownBy(() -> shares.deleteComment(pr, id, B, c)).isInstanceOf(SecurityException.class);
        shares.deleteComment(pr, id, A, c);
        assertThat(shares.comments(pr, A.id())).containsEntry("total", 0);
        assertThatThrownBy(() -> shares.addComment(pr, "   ", A, c, A.id())).isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> shares.addComment(pr, "x".repeat(2001), A, c, A.id())).isInstanceOf(FieldValidationException.class);
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_PROBLEM_COMMENT_DELETE)).isEqualTo(1);
    }

    // ── Z6 — çözüldü ──────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("çözüldü: bildirilenler + sorumlu (çözen hariç) bir kez; ikinci çağrı satır yazmaz")
    void resolvedOnce() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);   // açan A
        shares.share(c, toPeople(pr, B.id(), D_EXTERNAL), A);
        Perms p = new Perms(true, true, true, true, A.id(), (x, y) -> false);
        ProblemRow resolved = rig.svc.updateProblem(rig.store.problem(pr.id()), rig.store.problem(pr.id()).version(),
                Map.of("status", "RESOLVED", "resolution_note", "Kuyruk temizlendi"), A, c, p);
        assertThat(shares.onResolved(resolved, A)).isEqualTo(2);   // B + dış kişi; çözen = açan A hariç
        assertThat(shares.onResolved(resolved, A)).isZero();
        List<RecipientRow> rs = rows().stream().filter(r -> OnCallRoutineCodes.SHARE_RESOLVED.equals(r.kind())).toList();
        assertThat(rs).extracting(RecipientRow::userId).containsExactlyInAnyOrder(B.id(), D_EXTERNAL);
        Long sid = rs.get(0).shareId();
        assertThat(rig.shares.share(sid).message()).isEqualTo("Kuyruk temizlendi");
    }

    @Test
    @DisplayName("bakımda çözüldü bildirimi: satırlar iki kanal SKIPPED MAINTENANCE, gönderici 'sistem bakımı' izi yazar")
    void resolvedMuted() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        shares.share(c, toPeople(pr, B.id()), A);
        sender(THU_0930).process(THU_0930, () -> false);
        mails.set(0);
        when(maintenance.notificationsMuted()).thenReturn(true);
        Perms p = new Perms(true, true, true, true, A.id(), (x, y) -> false);
        ProblemRow resolved = rig.svc.updateProblem(rig.store.problem(pr.id()), rig.store.problem(pr.id()).version(),
                Map.of("status", "RESOLVED"), A, c, p);
        shares.onResolved(resolved, A);
        sender(THU_0930.plusSeconds(5)).process(THU_0930.plusSeconds(5), () -> false);
        assertThat(mails.get()).isZero();
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_PROBLEM_RESOLVED)).hasSize(1)
                .allSatisfy(l -> assertThat(l.getEmailStatus()).startsWith("SKIPPED: sistem bakımı"));
    }

    // ── Kart alanları ─────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("sorun kartı: sorumlu, yanıt sayısı, bildirilenler (gördü / görmedi), benim görülmemiş sayım")
    void cardFields() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        shares.share(c, toPeople(pr, B.id(), D_EXTERNAL), A);
        shares.assign(pr, pr.version(), B.id(), A, c, PA);
        shares.addComment(pr, "not", A, c, A.id());
        RecipientRow ext = rows().stream().filter(r -> r.userId().equals(D_EXTERNAL)).findFirst().orElseThrow();
        shares.markSeen(D_EXTERNAL, List.of(ext.id()), null);
        Perms pb = new Perms(true, false, false, true, B.id(), (x, y) -> false);
        Map<String, Object> m = rig.svc.problemWire(c, pb, rig.store.problem(pr.id()));
        @SuppressWarnings("unchecked")
        Map<String, Object> assignee = (Map<String, Object>) m.get("assignee");
        assertThat(assignee).containsEntry("user_id", B.id()).containsEntry("is_me", true).containsEntry("deleted", false);
        assertThat(m).containsEntry("comment_count", 1).containsEntry("my_unseen", 2);
        // kişi başına EN YENİ satır, eskiden yeniye: D'nin bildirimi (2) B'nin atamasından (3) eski
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> notified = (List<Map<String, Object>>) m.get("notified");
        assertThat(notified).extracting(x -> x.get("user_id")).containsExactly(D_EXTERNAL, B.id());
        assertThat(notified.get(0)).containsEntry("external", true).containsEntry("kind", "SHARE");
        assertThat(notified.get(0).get("seen_at")).isNotNull();
        assertThat(notified.get(1)).containsEntry("kind", "ASSIGN").containsEntry("is_me", true).containsEntry("seen_at", null);
        // B'nin gelen kutusu: elle bildirim + atama, ikisi görülmemiş
        assertThat(shares.inbox(B.id(), true)).containsEntry("unseen", 2);
        assertThat(shares.markSeen(B.id(), List.of(), pr.id())).isEqualTo(2);
        assertThat(shares.countUnseen(B.id())).isZero();
    }

    @Test
    @DisplayName("kişi silinince sorumluluk kimliği düşer, ad kalır (kart 'silinmiş hesap')")
    void deletedAssignee() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        shares.assign(pr, pr.version(), B.id(), A, c, PA);
        rig.svc.deleteUser(B.id());
        Perms pa = new Perms(true, false, false, true, A.id(), (x, y) -> false);
        @SuppressWarnings("unchecked")
        Map<String, Object> assignee = (Map<String, Object>) rig.svc.problemWire(c, pa, rig.store.problem(pr.id())).get("assignee");
        assertThat(assignee).containsEntry("user_id", null).containsEntry("name", "Kişi B").containsEntry("deleted", true);
    }

    @Test
    @DisplayName("kart bildirilenleri: çok bildirilen sorun ya da aynı kişiye defalarca bildirim başka sorunu / kişiyi dışarıda bırakmaz")
    void cardRecipientsNotCrowdedOut() {
        String at = "2026-11-26T06:31:00";
        long pa = 7_000_001L;
        long pb = 7_000_002L;
        // B sorunu: tek alıcı, EN ESKİ satır
        Long sb = rig.shares.insertShare(TEAM, "SHARE", "PROBLEM", pb, null, "d1", "2026-11-26", "İkinci", "LOW",
                null, null, null, null, A.id(), A.name(), at);
        rig.shares.insertRecipient(sb, TEAM, "SHARE", pb, D_EXTERNAL, "Dış Kişi", true, "PENDING", null, null, "PENDING", null, at);
        // A sorunu: önce C (eski), sonra B'ye 100 kez, sonra 25 farklı kişiye (en yeniler)
        Long sa = rig.shares.insertShare(TEAM, "SHARE", "PROBLEM", pa, null, "d1", "2026-11-26", "Birinci", "HIGH",
                null, null, null, null, A.id(), A.name(), at);
        rig.shares.insertRecipient(sa, TEAM, "SHARE", pa, C_PASSIVE, "Pasif Kişi", false, "PENDING", null, null, "PENDING", null, at);
        for (int i = 0; i < 100; i++) {
            rig.shares.insertRecipient(sa, TEAM, "SHARE", pa, B.id(), "Kişi B", false, "PENDING", null, null, "PENDING", null, at);
        }
        List<OnCallRoutineShareStore.CardRecipient> two = rig.shares.cardRecipients(List.of(pa, pb), 20);
        // eski "en yeni 80 satır" sınırı B sorununu da C'yi de düşürüyordu
        assertThat(two).filteredOn(r -> r.problemId().equals(pb)).extracting(OnCallRoutineShareStore.CardRecipient::userId)
                .containsExactly(D_EXTERNAL);
        assertThat(two).filteredOn(r -> r.problemId().equals(pa)).extracting(OnCallRoutineShareStore.CardRecipient::userId)
                .containsExactly(B.id(), C_PASSIVE);
        // kişi başına EN YENİ satır: B'nin 100 satırından en büyük kimlikli olan
        Long newestB = jdbc.queryForObject("SELECT MAX(id) FROM oncall_routine_share_recipients WHERE problem_id = ? AND user_id = ?",
                Long.class, pa, B.id());
        assertThat(two).filteredOn(r -> r.problemId().equals(pa) && r.userId().equals(B.id()))
                .extracting(OnCallRoutineShareStore.CardRecipient::id).containsExactly(newestB);
        for (long u = 9_100L; u < 9_125L; u++) {
            rig.shares.insertRecipient(sa, TEAM, "SHARE", pa, u, "Kişi " + u, false, "PENDING", null, null, "PENDING", null, at);
        }
        List<OnCallRoutineShareStore.CardRecipient> capped = rig.shares.cardRecipients(List.of(pa, pb), 20);
        // sorun başına en çok 20 kişi (en yeniler), en yeniden eskiye; B sorunu yine görünür
        assertThat(capped).filteredOn(r -> r.problemId().equals(pa)).hasSize(20)
                .extracting(OnCallRoutineShareStore.CardRecipient::userId).first().isEqualTo(9_124L);
        assertThat(capped).filteredOn(r -> r.problemId().equals(pb)).hasSize(1);
        assertThat(rig.shares.cardRecipients(List.of(pa), 0)).isEmpty();
    }

    @Test
    @DisplayName("seçenekler: üyeler, nöbetçi yok, yöneticiler, görev ilgili kişileri (silinmiş dahil), kalıplar, sınırlar")
    void options() {
        TeamCtx c = configured();
        rig.teamRows.get(TEAM).setLeaderId(B.id());
        Map<String, Object> o = shares.options(c, A.id(), "d1");
        assertThat(o).containsKeys("people", "oncall", "managers", "contacts", "message_templates", "limits", "sent_last_hour");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> managers = (List<Map<String, Object>>) o.get("managers");
        assertThat(managers).singleElement().satisfies(m -> assertThat(m).containsEntry("user_id", B.id()).containsEntry("role", "LEADER"));
        assertThat(o).containsEntry("sent_last_hour", 0);
    }

    /** JDBC deyim sayacı: bağlantı üzerinden açılan her deyimi sayar (prepareStatement / createStatement / prepareCall). */
    static DataSource counting(DataSource ds, AtomicInteger n) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, m, args) -> {
                    Object r = invoke(ds, m, args);
                    if (r instanceof Connection con && m.getName().equals("getConnection")) {
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                                (p2, m2, a2) -> {
                                    String name = m2.getName();
                                    if (name.equals("prepareStatement") || name.equals("createStatement") || name.equals("prepareCall")) {
                                        n.incrementAndGet();
                                    }
                                    return invoke(con, m2, a2);
                                });
                    }
                    return r;
                });
    }

    static Object invoke(Object target, java.lang.reflect.Method m, Object[] args) throws Throwable {
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    @DisplayName("sorgu sayısı sabit: kart alanları, gelen kutusu ve yanıtlar sorun / satır sayısından bağımsız")
    void queryCountsAreConstant() {
        TeamCtx c = configured();
        AtomicInteger n = new AtomicInteger();
        OnCallRoutineShareStore counted = new OnCallRoutineShareStore(new JdbcTemplate(counting(dataSource, n)));
        OnCallRoutineShareService viaCounted = new OnCallRoutineShareService(counted, rig.store, rig.svc, rig.users, rig.teams, txm);
        Perms pb = new Perms(true, false, false, true, B.id(), (x, y) -> false);
        OnCallRoutineShareStore original = rig.svc.shareStore;
        int[] cards = new int[2];
        int[] inbox = new int[2];
        int[] comments = new int[2];
        try {
            rig.svc.shareStore = counted;
            for (int round = 0; round < 2; round++) {
                int problems = round == 0 ? 1 : 12;
                for (int i = 0; i < problems; i++) {
                    ProblemRow pr = rig.svc.createProblem(c, THU, "d1", "DAY", "2026-11-26", "HIGH", "Sorun " + round + "-" + i,
                            false, A).problem();
                    String at = "2026-11-26T06:3" + i % 10 + ":00";
                    Long sid = rig.shares.insertShare(TEAM, "SHARE", "PROBLEM", pr.id(), null, "d1", "2026-11-26", "Sorun", "HIGH",
                            null, null, null, null, A.id(), A.name(), at);
                    for (long u : new long[] {B.id(), D_EXTERNAL, C_PASSIVE}) {
                        rig.shares.insertRecipient(sid, TEAM, "SHARE", pr.id(), u, "Kişi " + u, u == D_EXTERNAL, "PENDING", null, null,
                                "PENDING", null, at);
                    }
                    rig.shares.insertComment(pr.id(), TEAM, "Bakıyorum " + i, A.id(), A.name(), at);
                }
                List<ProblemRow> list = rig.store.openProblems(TEAM, 200);
                n.set(0);
                rig.svc.problemsWire(c, pb, list, THU);
                cards[round] = n.get();
                n.set(0);
                viaCounted.inbox(B.id(), false);
                inbox[round] = n.get();
                n.set(0);
                viaCounted.comments(list.get(0), B.id());
                comments[round] = n.get();
            }
        } finally {
            rig.svc.shareStore = original;
        }
        // 1 sorun ile 13 sorun (39 alıcı satırı) aynı sayıda deyim: kart 3 (yanıt sayıları, bildirilenler, görülmemiş),
        // gelen kutusu 2 (satırlar + görülmemiş sayısı; takım adları depo dışında), yanıtlar 1
        assertThat(cards).containsExactly(3, 3);
        assertThat(inbox).containsExactly(2, 2);
        assertThat(comments).containsExactly(1, 1);
    }

    // ── Hata avı 2026-12-10 ─────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("hata avı: alıcının adresi paylaşımdan sonra silinirse e-posta SKIPPED NO_EMAIL (FAILED: NullPointerException değil)")
    void emailRemovedBeforeSend_skippedNoEmail() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        shares.share(c, toPeople(pr, B.id()), A);
        // AD eşitleme / yönetici adresi gönderimden önce sildi
        rig.people.put(B.id(), new Object[] {B.id(), "N11", "Kişi B", null, true});
        sender(THU_0930.plusSeconds(5)).process(THU_0930.plusSeconds(5), () -> false);
        assertThat(mails.get()).isZero();
        RecipientRow r = rows().get(0);
        assertThat(r.mailState()).isEqualTo(OnCallRoutineShareStore.C_SKIPPED);
        assertThat(r.mailReason()).isEqualTo("NO_EMAIL");
        assertThat(r.pushState()).isEqualTo(OnCallRoutineShareStore.C_SENT);
        List<NotificationLog> l = ourLogs(OnCallRoutineCodes.TRIGGER_SHARE);
        assertThat(l).hasSize(1);
        assertThat(l.get(0).getEmailStatus()).startsWith("SKIPPED: kişinin e-posta adresi yok").doesNotContain("NullPointer");
    }

    @Test
    @DisplayName("hata avı: aynı saniyede çöz → yeniden aç → çöz ikinci 'çözüldü' bildirimini de kurar (ref sürüm taşır)")
    void resolveReopenResolveSameSecond_twoNotices() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c);
        shares.share(c, toPeople(pr, B.id()), A);
        Perms p = new Perms(true, true, true, true, A.id(), (x, y) -> false);
        ProblemRow r1 = rig.svc.updateProblem(rig.store.problem(pr.id()), rig.store.problem(pr.id()).version(),
                Map.of("status", "RESOLVED"), A, c, p);
        assertThat(shares.onResolved(r1, A)).isEqualTo(1);
        ProblemRow open = rig.svc.updateProblem(r1, r1.version(), Map.of("status", "OPEN"), A, c, p);
        ProblemRow r2 = rig.svc.updateProblem(open, open.version(), Map.of("status", "RESOLVED"), A, c, p);
        assertThat(r2.resolvedAt()).isEqualTo(r1.resolvedAt());   // sabit saat: aynı saniye
        assertThat(shares.onResolved(r2, A)).isEqualTo(1);
        assertThat(shares.onResolved(r2, A)).isZero();             // aynı çözülme ikinci kez kurulmaz
        assertThat(rows().stream().filter(r -> OnCallRoutineCodes.SHARE_RESOLVED.equals(r.kind())).count()).isEqualTo(2);
    }
}
