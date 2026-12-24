package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.controller.OnCallRoutineAdminController;
import com.sitemonitor.controller.OnCallRoutineController;
import com.sitemonitor.controller.OnCallRoutineShareController;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Perms;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareService.RateLimitedException;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareService.ShareRequest;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareStore.RecipientRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.TeamRow;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.A;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.B;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.MON_0900;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.TEAM;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.THU_0930;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * "Kişiye bildir" bağımsız inceleme düzeltmeleri (2026-12-03) — GERÇEK SQL (H2, PostgreSQL kipi):
 * <ol>
 *   <li>yeniden atama / çözümde eski hatırlatmalar SKIPPED; gönderimde de denetlenir (çözülmüş sorun, başkasına geçmiş atama);</li>
 *   <li>alıcı öğeyi açamıyorsa (takım dışı, modül gizli, okuma izni yok) hatırlatma yok — satırda NO_ACCESS;</li>
 *   <li>yarıda kalan WAIT yanıt satırı UNKNOWN olur, "posta gönderilmedi" izi yazılır, 10 dk aralığını bozmaz;</li>
 *   <li>UNKNOWN izi alıcı adresine göre tekil;</li>
 *   <li>saatlik sınır + 10 dk tekrar takım kilidi altında yeniden denetlenir (yarış);</li>
 *   <li>yanıt özeti grubu tek koşullu UPDATE ile topluca sahiplenilir (iki pod → tek posta);</li>
 *   <li>kişi araması e-posta parçasıyla eşleşmez; 9) silinmiş rutinler kapsamı SQL'de; 10) gelen kutusu modül görünürlüğü;
 *   11) bildirim kurulmamış rutine 409, dar kişi projeksiyonu.</li>
 * </ol>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineShareReviewFixH2Test {

    static final LocalDate THU = LocalDate.parse("2026-11-26");
    static final Long D_EXTERNAL = 13L;
    static final Long E_NO_MAIL = 14L;
    static final Long C_PERSON = 15L;
    static final Perms PA = new Perms(true, true, true, true, A.id(), (x, y) -> false);

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;
    @Autowired NotificationLogRepository logs;
    @Autowired AppUserRepository realUsers;

    OnCallRoutineTestRig rig;
    OnCallRoutineShareService shares;
    final EmailNotificationService email = mock(EmailNotificationService.class);
    final UserPushService push = mock(UserPushService.class);
    final SystemMaintenanceService maintenance = mock(SystemMaintenanceService.class);
    final AtomicInteger mails = new AtomicInteger();

    @BeforeEach
    void setUp() {
        OnCallRoutineVisibility.setCurrent(null);
        rig = new OnCallRoutineTestRig(jdbc, txm);
        clean();
        rig.person(D_EXTERNAL, "N13", "Dış Kişi (Ağ Operasyon)", true, false);
        rig.people.put(E_NO_MAIL, new Object[] {E_NO_MAIL, "N14", "Adressiz Kişi", null, true});
        rig.members.put(E_NO_MAIL, true);
        rig.person(C_PERSON, "N15", "Kişi C", true, true);
        shares = service(rig.shares);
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
        OnCallRoutineVisibility.setCurrent(null);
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

    OnCallRoutineShareService service(OnCallRoutineShareStore store) {
        OnCallRoutineShareService s = new OnCallRoutineShareService(store, rig.store, rig.svc, rig.users, rig.teams, txm);
        s.push = push;
        s.email = email;
        s.systemMaintenance = maintenance;
        return s;
    }

    OnCallRoutineShareSender sender(Instant now) {
        OnCallRoutineShareSender s = new OnCallRoutineShareSender(rig.shares, rig.store, rig.users, rig.teams, logs);
        s.email = email;
        s.push = push;
        s.systemMaintenance = maintenance;
        s.clock = Clock.fixed(now, ZoneOffset.UTC);
        return s;
    }

    void run(Instant now) {
        sender(now).process(now, () -> false);
    }

    TeamCtx configured() {
        rig.at(MON_0900);
        rig.saveTemplate(OnCallRoutineTestRig.template());
        rig.at(THU_0930);
        return rig.ctx();
    }

    ProblemRow problem(TeamCtx c, String note) {
        return rig.svc.createProblem(c, THU, "d1", "DAY", "2026-11-26", "HIGH", note, false, A).problem();
    }

    static ShareRequest toPeople(ProblemRow pr, Long... ids) {
        return new ShareRequest(OnCallRoutineCodes.SRC_PROBLEM, pr.id(), null, null, List.of(ids), 0, "Bakabilir misin?");
    }

    List<RecipientRow> rows() {
        return jdbc.query("SELECT id FROM oncall_routine_share_recipients ORDER BY id", (rs, n) -> rs.getLong("id")).stream()
                .map(rig.shares::recipient).toList();
    }

    RecipientRow row(String kind, Long userId) {
        return rows().stream().filter(r -> kind.equals(r.kind()) && userId.equals(r.userId())).reduce((a, b) -> b).orElseThrow();
    }

    List<RecipientRow> rows(String kind, Long userId) {
        return rows().stream().filter(r -> kind.equals(r.kind()) && userId.equals(r.userId())).toList();
    }

    List<NotificationLog> ourLogs(String trigger) {
        return logs.findAll().stream().filter(l -> trigger.equals(l.getTrigger())).toList();
    }

    /** Hatırlatma push'larının anahtarları (yalnız TRIGGER_SHARE_REMINDER). */
    List<String> reminderKeys() {
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(push, org.mockito.Mockito.atLeast(0)).enqueueDirectLocalized(anyList(), anyLong(),
                eq(OnCallRoutineCodes.TRIGGER_SHARE_REMINDER), anyString(), anyString(), anyString(), any(), key.capture());
        return key.getAllValues();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> recipients(Map<String, Object> res) {
        return (List<Map<String, Object>>) res.get("recipients");
    }

    static Instant plus(Duration d) {
        return THU_0930.plus(d);
    }

    static Duration min(long m) {
        return Duration.ofMinutes(m);
    }

    // ── 1 — yeniden atama / çözüm: eski hatırlatma gitmez ─────────────────────────────────────

    @Test
    @DisplayName("1: T'de B'ye ata, T+10 C'ye ata → B'ye T+30 hatırlatma GİTMEZ (SKIPPED); C'ye T+40, elle bildirim yine gider")
    void reassignSkipsOldAssignReminder() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk 500'ü geçti");
        shares.share(c, toPeople(pr, E_NO_MAIL), A);                       // elle bildirim (SHARE): yeniden atamadan etkilenmez
        ProblemRow a1 = shares.assign(pr, pr.version(), B.id(), A, c, PA);
        run(THU_0930);
        RecipientRow bAssign = row(OnCallRoutineCodes.SHARE_ASSIGN, B.id());
        assertThat(bAssign.pushState()).isEqualTo(OnCallRoutineShareStore.C_SENT);
        assertThat(bAssign.remindState()).isNull();

        rig.at(plus(min(10)));
        shares.assign(a1, a1.version(), C_PERSON, A, c, PA);
        assertThat(rig.shares.recipient(bAssign.id()).remindState()).isEqualTo(OnCallRoutineShareStore.REMIND_SKIPPED);
        run(plus(min(10)));

        run(plus(min(31)));
        run(plus(min(41)));
        RecipientRow cAssign = row(OnCallRoutineCodes.SHARE_ASSIGN, C_PERSON);
        RecipientRow eShare = row(OnCallRoutineCodes.SHARE, E_NO_MAIL);
        assertThat(reminderKeys()).containsExactlyInAnyOrder("or-share-rem:" + eShare.id(), "or-share-rem:" + cAssign.id());
        assertThat(rig.shares.recipient(bAssign.id()).remindedAt()).isNull();
        assertThat(rig.shares.recipient(cAssign.id()).remindState()).isEqualTo(OnCallRoutineShareStore.C_SENT);
    }

    @Test
    @DisplayName("1: T'de B'ye bildir + ata, T+10 çözüldü → B'ye hiç hatırlatma yok (SHARE + ASSIGN SKIPPED)")
    void resolveSkipsReminders() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Disk dolu");
        shares.share(c, toPeople(pr, B.id()), A);
        shares.assign(pr, pr.version(), B.id(), A, c, PA);
        run(THU_0930);
        rig.at(plus(min(10)));
        ProblemRow cur = rig.store.problem(pr.id());
        ProblemRow resolved = rig.svc.updateProblem(cur, cur.version(), Map.of("status", "RESOLVED"), A, c, PA);
        shares.onResolved(resolved, A);
        assertThat(rows(OnCallRoutineCodes.SHARE, B.id())).singleElement()
                .satisfies(r -> assertThat(r.remindState()).isEqualTo(OnCallRoutineShareStore.REMIND_SKIPPED));
        assertThat(row(OnCallRoutineCodes.SHARE_ASSIGN, B.id()).remindState()).isEqualTo(OnCallRoutineShareStore.REMIND_SKIPPED);
        run(plus(min(10)).plusSeconds(5));
        run(plus(min(31)));
        run(plus(min(45)));
        assertThat(reminderKeys()).isEmpty();
    }

    @Test
    @DisplayName("1: gönderimde de denetlenir — sorun başka yoldan (eski pod) çözülmüş / başkasına atanmışsa SKIPPED, push yok")
    void sendTimeCheckCoversOtherWriters() {
        TeamCtx c = configured();
        ProblemRow p1 = problem(c, "Birinci");
        ProblemRow p2 = problem(c, "İkinci");
        shares.share(c, toPeople(p1, B.id()), A);
        shares.assign(p2, p2.version(), B.id(), A, c, PA);
        run(THU_0930);
        // eski sürüm pod: bekleyen hatırlatmaları kapatmadan yazdı
        jdbc.update("UPDATE oncall_routine_problems SET status = 'RESOLVED' WHERE id = ?", p1.id());
        jdbc.update("UPDATE oncall_routine_problems SET assignee_id = ? WHERE id = ?", C_PERSON, p2.id());
        RecipientRow share = row(OnCallRoutineCodes.SHARE, B.id());
        RecipientRow assign = row(OnCallRoutineCodes.SHARE_ASSIGN, B.id());
        assertThat(share.remindState()).isNull();
        run(plus(min(31)));
        assertThat(reminderKeys()).isEmpty();
        assertThat(rig.shares.recipient(share.id()).remindState()).isEqualTo(OnCallRoutineShareStore.REMIND_SKIPPED);
        assertThat(rig.shares.recipient(assign.id()).remindState()).isEqualTo(OnCallRoutineShareStore.REMIND_SKIPPED);
        assertThat(rig.shares.recipient(assign.id()).remindedAt()).isNull();
        // açık sorunun kendi sorumlusuna giden atama hatırlatması gider (kontrol)
        ProblemRow p3 = problem(c, "Üçüncü");
        rig.at(plus(min(32)));
        shares.assign(p3, p3.version(), B.id(), A, c, PA);
        run(plus(min(32)));
        run(plus(min(63)));
        assertThat(reminderKeys()).containsExactly("or-share-rem:" + rows(OnCallRoutineCodes.SHARE_ASSIGN, B.id()).get(1).id());
    }

    // ── 2 — öğeyi açamayan alıcıya hatırlatma yok ─────────────────────────────────────────────

    @Test
    @DisplayName("2: takım dışı alıcı (hâlâ takım dışıysa) hatırlatma almaz — karar gönderimde değil, hatırlatma anında NO_ACCESS")
    void externalRecipientGetsNoReminder() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        shares.share(c, toPeople(pr, B.id(), D_EXTERNAL), A);
        run(THU_0930);
        RecipientRow ext = row(OnCallRoutineCodes.SHARE, D_EXTERNAL);
        assertThat(ext.external()).isTrue();
        assertThat(ext.remindState()).isNull();   // 2026-12-11: gönderimde karar verilmez (üyelik hatırlatmada okunur)
        assertThat(ext.pushState()).isEqualTo(OnCallRoutineShareStore.C_SENT);   // ilk bildirim yine gider
        assertThat(row(OnCallRoutineCodes.SHARE, B.id()).remindState()).isNull();
        run(plus(min(31)));
        assertThat(reminderKeys()).containsExactly("or-share-rem:" + row(OnCallRoutineCodes.SHARE, B.id()).id());
        assertThat(rig.shares.recipient(ext.id()).remindState()).isEqualTo(OnCallRoutineShareStore.REMIND_NO_ACCESS);
        assertThat(rig.shares.recipient(ext.id()).remindedAt()).isNull();
    }

    @Test
    @DisplayName("2 (2026-12-11): paylaşımda takım dışı olan kişi hatırlatmadan önce takıma girdiyse normal üye gibi hatırlatılır")
    void externalWhoJoinedTheTeamIsReminded() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        shares.share(c, toPeople(pr, D_EXTERNAL), A);
        run(THU_0930);
        RecipientRow ext = row(OnCallRoutineCodes.SHARE, D_EXTERNAL);
        assertThat(ext.external()).isTrue();
        rig.members.put(D_EXTERNAL, true);   // takıma girdi
        run(plus(min(31)));
        assertThat(reminderKeys()).containsExactly("or-share-rem:" + ext.id());
        assertThat(rig.shares.recipient(ext.id()).remindState()).isEqualTo(OnCallRoutineShareStore.C_SENT);
    }

    @Test
    @DisplayName("2 (2026-12-11): paylaşımda üye olan kişi hatırlatmadan önce takımdan çıktıysa erişim kuralı: hatırlatma yok, NO_ACCESS")
    void memberWhoLeftTheTeamGetsNoReminder() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        shares.share(c, toPeople(pr, B.id(), C_PERSON), A);
        run(THU_0930);
        RecipientRow cRow = row(OnCallRoutineCodes.SHARE, C_PERSON);
        assertThat(cRow.external()).isFalse();
        rig.members.put(C_PERSON, false);   // takımdan çıktı
        run(plus(min(31)));
        assertThat(reminderKeys()).containsExactly("or-share-rem:" + row(OnCallRoutineCodes.SHARE, B.id()).id());
        assertThat(rig.shares.recipient(cRow.id()).remindState()).isEqualTo(OnCallRoutineShareStore.REMIND_NO_ACCESS);
        assertThat(rig.shares.recipient(cRow.id()).remindedAt()).isNull();
    }

    @Test
    @DisplayName("2 (2026-12-11): üyelik okunamazsa paylaşım anındaki işaret kullanılır (üye hatırlatılır, takım dışı değil)")
    void membershipUnreadableFallsBackToShareTimeFlag() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        shares.share(c, toPeople(pr, B.id(), D_EXTERNAL), A);
        run(THU_0930);
        RecipientRow ext = row(OnCallRoutineCodes.SHARE, D_EXTERNAL);
        when(rig.users.findActiveMemberRowsOfTeams(any())).thenThrow(new RuntimeException("okunamadı"));
        run(plus(min(31)));
        assertThat(reminderKeys()).containsExactly("or-share-rem:" + row(OnCallRoutineCodes.SHARE, B.id()).id());
        assertThat(rig.shares.recipient(ext.id()).remindState()).isEqualTo(OnCallRoutineShareStore.REMIND_NO_ACCESS);
    }

    @Test
    @DisplayName("2: rolü rutini okuyamayan üye gönderimde NO_ACCESS; modül hatırlatma anında gizlendiyse hatırlatma NO_ACCESS")
    void noPermissionOrHiddenModuleGetsNoReminder() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        rig.roles.put(C_PERSON, "NOREAD");
        shares.share(c, toPeople(pr, B.id(), C_PERSON), A);
        PermissionService perms = mock(PermissionService.class);
        when(perms.allows(anyString(), anyString(), anyString())).thenAnswer(i -> !"NOREAD".equals(i.getArgument(0))
                || !OnCallRoutineCodes.PERM_READ.equals(i.getArgument(1)));
        OnCallRoutineShareSender s0 = sender(THU_0930);
        s0.permissions = perms;
        s0.process(THU_0930, () -> false);
        RecipientRow cRow = row(OnCallRoutineCodes.SHARE, C_PERSON);
        RecipientRow bRow = row(OnCallRoutineCodes.SHARE, B.id());
        assertThat(cRow.remindState()).isEqualTo(OnCallRoutineShareStore.REMIND_NO_ACCESS);
        assertThat(bRow.remindState()).isNull();
        // hatırlatma anında modül takıma gizli: B de öğeyi açamaz
        OnCallRoutineVisibility hidden = mock(OnCallRoutineVisibility.class);
        when(hidden.teamVisible(TEAM)).thenReturn(false);
        OnCallRoutineShareSender s1 = sender(plus(min(31)));
        s1.permissions = perms;
        s1.visibility = hidden;
        s1.process(plus(min(31)), () -> false);
        assertThat(reminderKeys()).isEmpty();
        assertThat(rig.shares.recipient(bRow.id()).remindState()).isEqualTo(OnCallRoutineShareStore.REMIND_NO_ACCESS);
        assertThat(rig.shares.recipient(cRow.id()).remindedAt()).isNull();
    }

    // ── 3 — yarıda kalan WAIT yanıt satırı ────────────────────────────────────────────────────

    @Test
    @DisplayName("3: özet bekleyen (WAIT) yanıt satırı yarıda kalırsa e-postası da UNKNOWN; iz 'posta gönderilmedi', FAILED değil")
    void staleWaitReplyTracedAsNotSent() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        shares.addComment(pr, "Baktım.", B, c, B.id());               // açan A'ya yanıt satırı (WAIT)
        RecipientRow r = row(OnCallRoutineCodes.SHARE_REPLY, A.id());
        assertThat(r.mailState()).isEqualTo(OnCallRoutineShareStore.C_WAIT);
        assertThat(rig.shares.claim(r.id(), OnCallRoutineStore.ts(THU_0930), "olu-pod")).isEqualTo(1);
        run(plus(min(16)));
        run(plus(min(17)));
        RecipientRow after = rig.shares.recipient(r.id());
        assertThat(after.state()).isEqualTo(OnCallRoutineShareStore.R_UNKNOWN);
        assertThat(after.mailState()).isEqualTo(OnCallRoutineShareStore.C_UNKNOWN);
        assertThat(mails.get()).isZero();
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY)).singleElement()
                .satisfies(l -> assertThat(l.getEmailStatus()).isEqualTo(OnCallRoutineShareSender.UNKNOWN_NO_MAIL_TRACE));
        assertThat(rig.shares.dueDigests(OnCallRoutineStore.ts(plus(min(60))), 10)).isEmpty();
    }

    @Test
    @DisplayName("3: yarıda kalmış / gönderilmekte olan bayat WAIT satırı yeni yanıtın 10 dk aralığını bozmaz (son posta + 10 dk)")
    void staleWaitReplyDoesNotBreakGap() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        shares.addComment(pr, "r1", B, c, B.id());
        run(plus(Duration.ofSeconds(1)));                              // r1 gönderilir + özet (tek yanıt) postası T+1sn
        assertThat(mails.get()).isEqualTo(1);
        rig.at(plus(min(2)));
        shares.addComment(pr, "r2", B, c, B.id());
        RecipientRow r2 = row(OnCallRoutineCodes.SHARE_REPLY, A.id());
        assertThat(r2.mailDueAt()).isEqualTo(OnCallRoutineStore.ts(plus(min(10)).plusSeconds(1)));
        assertThat(rig.shares.claim(r2.id(), OnCallRoutineStore.ts(plus(min(2))), "olu-pod")).isEqualTo(1);
        rig.at(plus(min(3)));
        shares.addComment(pr, "r3", B, c, B.id());
        shares.addComment(pr, "r3b", B, c, B.id());
        run(plus(min(3)).plusSeconds(1));
        run(plus(min(15)));                                            // r3 + r3b tek özet ("2 yeni yanıt") T+15
        assertThat(mails.get()).isEqualTo(2);
        rig.at(plus(min(16)));
        shares.addComment(pr, "r4", B, c, B.id());                     // r2 hâlâ SENDING (bayat due T+10) — sayılmaz
        RecipientRow r4 = row(OnCallRoutineCodes.SHARE_REPLY, A.id());
        assertThat(r4.mailDueAt()).isEqualTo(OnCallRoutineStore.ts(plus(min(25))));
        run(plus(min(18)));                                            // r2 yarıda → UNKNOWN; r4 henüz zamanı gelmedi
        assertThat(rig.shares.recipient(r2.id()).mailState()).isEqualTo(OnCallRoutineShareStore.C_UNKNOWN);
        assertThat(mails.get()).isEqualTo(2);
        rig.at(plus(min(19)));
        shares.addComment(pr, "r5", B, c, B.id());
        assertThat(row(OnCallRoutineCodes.SHARE_REPLY, A.id()).mailDueAt()).isEqualTo(OnCallRoutineStore.ts(plus(min(25))));
        run(plus(min(25)));
        assertThat(mails.get()).isEqualTo(3);
        assertThat(rig.shares.recipient(r2.id()).mailLogId()).isNull();
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY))
                .filteredOn(l -> OnCallRoutineShareSender.UNKNOWN_NO_MAIL_TRACE.equals(l.getEmailStatus())).hasSize(1);
    }

    // ── 4 — UNKNOWN izi alıcıya göre tekil ────────────────────────────────────────────────────

    @Test
    @DisplayName("4: aynı konulu başka alıcının satırı yarıda kalan alıcıyı 'izlenmiş' saymaz — D'ye UNKNOWN izi yazılır")
    void unknownTraceIsPerRecipient() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        shares.share(c, toPeople(pr, B.id(), D_EXTERNAL), A);
        RecipientRow d = row(OnCallRoutineCodes.SHARE, D_EXTERNAL);
        assertThat(rig.shares.claim(d.id(), OnCallRoutineStore.ts(THU_0930), "olu-pod")).isEqualTo(1);
        run(THU_0930);                                                 // B'ye gerçekten gönderilir (aynı konu)
        run(plus(min(16)));
        run(plus(min(17)));
        List<NotificationLog> l = ourLogs(OnCallRoutineCodes.TRIGGER_SHARE);
        assertThat(l).hasSize(2);
        assertThat(l).filteredOn(x -> "n11@example.com".equals(x.getRecipientEmail())).singleElement()
                .satisfies(x -> assertThat(x.getEmailStatus()).startsWith("SENT"));
        assertThat(l).filteredOn(x -> "n13@example.com".equals(x.getRecipientEmail())).singleElement()
                .satisfies(x -> assertThat(x.getEmailStatus()).isEqualTo(OnCallRoutineShareSender.UNKNOWN_TRACE));
        assertThat(l.get(0).getSubject()).isEqualTo(l.get(1).getSubject());
    }

    // ── 5 — saatlik sınır + tekrar sınırı kilit altında ───────────────────────────────────────

    /** Kilitsiz ilk okumadan SONRA (kilitten önce) başka bir sekme / pod'un yazdığını taklit eder. */
    static final class InterleavedStore extends OnCallRoutineShareStore {
        final Runnable between;
        final AtomicInteger recentCalls = new AtomicInteger();
        final AtomicInteger stampCalls = new AtomicInteger();
        boolean onStamps;

        InterleavedStore(JdbcTemplate jdbc, Runnable between, boolean onStamps) {
            super(jdbc);
            this.between = between;
            this.onStamps = onStamps;
        }

        @Override
        public Set<Long> recentlyNotified(String sourceKind, Long problemId, Long itemId, Long teamId, String day,
                                          Collection<Long> userIds, String since) {
            Set<Long> r = super.recentlyNotified(sourceKind, problemId, itemId, teamId, day, userIds, since);
            if (!onStamps && recentCalls.getAndIncrement() == 0) between.run();
            return r;
        }

        @Override
        public List<String> shareStampsSince(Long senderId, String since, int limit) {
            List<String> r = super.shareStampsSince(senderId, since, limit);
            if (onStamps && stampCalls.getAndIncrement() == 0) between.run();
            return r;
        }
    }

    @Test
    @DisplayName("5: ilk okuma ile kilit arasında aynı kişiye bildirilmişse kilit altında görülür — ikinci satır YOK (RECENTLY_NOTIFIED)")
    void repeatCheckedUnderLock() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        String at = OnCallRoutineStore.ts(THU_0930);
        InterleavedStore st = new InterleavedStore(jdbc, () -> {
            Long sid = rig.shares.insertShare(TEAM, OnCallRoutineCodes.SHARE, OnCallRoutineCodes.SRC_PROBLEM, pr.id(), null, "d1",
                    "2026-11-26", "Kuyruklar", "HIGH", null, null, null, null, A.id(), A.name(), at);
            rig.shares.insertRecipient(sid, TEAM, OnCallRoutineCodes.SHARE, pr.id(), B.id(), "Kişi B", false, "PENDING", null, null,
                    "PENDING", null, at);
        }, false);
        Map<String, Object> res = service(st).share(c, toPeople(pr, B.id()), A);
        assertThat(recipients(res)).singleElement().satisfies(m -> assertThat(m).containsEntry("skipped", "RECENTLY_NOTIFIED"));
        assertThat(res).containsEntry("sent", 0).containsEntry("share_id", null);
        assertThat(rows(OnCallRoutineCodes.SHARE, B.id())).hasSize(1);
        assertThat(st.recentCalls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("5: ilk okuma ile kilit arasında 30. bildirim yazılmışsa kilit altında RateLimited — hiçbir şey yazılmaz")
    void hourlyLimitCheckedUnderLock() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        String at = OnCallRoutineStore.ts(THU_0930.minus(min(5)));
        for (int i = 0; i < OnCallRoutineCodes.SHARES_PER_HOUR - 1; i++) {
            rig.shares.insertShare(TEAM, OnCallRoutineCodes.SHARE, OnCallRoutineCodes.SRC_PROBLEM, pr.id(), null, null, "2026-11-26",
                    null, null, null, null, null, null, A.id(), A.name(), at);
        }
        InterleavedStore st = new InterleavedStore(jdbc, () -> rig.shares.insertShare(TEAM, OnCallRoutineCodes.SHARE,
                OnCallRoutineCodes.SRC_PROBLEM, pr.id(), null, null, "2026-11-26", null, null, null, null, null, null, A.id(), A.name(),
                at), true);
        assertThatThrownBy(() -> service(st).share(c, toPeople(pr, B.id()), A)).isInstanceOf(RateLimitedException.class);
        assertThat(st.stampCalls.get()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_shares WHERE sender_id = ?", Integer.class, A.id()))
                .isEqualTo(OnCallRoutineCodes.SHARES_PER_HOUR);
        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("5: iki sekme aynı anda aynı kişiye (10 tur) → tek satır; 29 bildirimden sonra iki eşzamanlı → biri RateLimited, toplam 30")
    void concurrentSharesRace() throws Exception {
        TeamCtx c = configured();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 10; round++) {
                ProblemRow pr = problem(c, "Yarış " + round);
                CyclicBarrier go = new CyclicBarrier(2);
                List<Future<Map<String, Object>>> fs = new ArrayList<>();
                for (int t = 0; t < 2; t++) {
                    fs.add(pool.submit(() -> {
                        go.await(10, TimeUnit.SECONDS);
                        return shares.share(c, toPeople(pr, B.id()), A);
                    }));
                }
                List<Object> skips = new ArrayList<>();
                for (Future<Map<String, Object>> f : fs) skips.add(recipients(f.get(30, TimeUnit.SECONDS)).get(0).get("skipped"));
                assertThat(skips).as("tur " + round).containsExactlyInAnyOrder(null, "RECENTLY_NOTIFIED");
                Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_share_recipients WHERE problem_id = ?",
                        Integer.class, pr.id());
                assertThat(n).as("tur " + round).isEqualTo(1);
            }
            // saatlik sınır yarışı: A'nın 10 bildirimi var; 19 daha → 29; iki eşzamanlı → biri geçer, biri RateLimited
            ProblemRow pr = problem(c, "Sınır");
            String at = OnCallRoutineStore.ts(THU_0930.minus(min(5)));
            for (int i = 0; i < OnCallRoutineCodes.SHARES_PER_HOUR - 1 - 10; i++) {
                rig.shares.insertShare(TEAM, OnCallRoutineCodes.SHARE, OnCallRoutineCodes.SRC_PROBLEM, pr.id(), null, null,
                        "2026-11-26", null, null, null, null, null, null, A.id(), A.name(), at);
            }
            ProblemRow other = problem(c, "Sınır 2");
            CyclicBarrier go = new CyclicBarrier(2);
            List<Future<Map<String, Object>>> fs = new ArrayList<>();
            for (ProblemRow p : List.of(pr, other)) {
                fs.add(pool.submit(() -> {
                    go.await(10, TimeUnit.SECONDS);
                    return shares.share(c, toPeople(p, B.id()), A);
                }));
            }
            int ok = 0, limited = 0;
            for (Future<Map<String, Object>> f : fs) {
                try {
                    f.get(30, TimeUnit.SECONDS);
                    ok++;
                } catch (ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOf(RateLimitedException.class);
                    limited++;
                }
            }
            assertThat(ok).isEqualTo(1);
            assertThat(limited).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_shares WHERE sender_id = ? AND kind = 'SHARE'",
                    Integer.class, A.id())).isEqualTo(OnCallRoutineCodes.SHARES_PER_HOUR);
        } finally {
            pool.shutdownNow();
        }
    }

    // ── 6 — özet grubu topluca sahiplenilir ───────────────────────────────────────────────────

    /** Sorun açılır, B 3 yanıt yazar → açan A'nın 3 WAIT satırı (ana gönderim bitmiş gibi DONE). */
    ProblemRow threeWaitingReplies(TeamCtx c, String title) {
        ProblemRow pr = problem(c, title);
        for (int i = 0; i < 3; i++) shares.addComment(pr, "yanıt " + i, B, c, B.id());
        jdbc.update("UPDATE oncall_routine_share_recipients SET state = 'DONE', push_state = 'SENT' WHERE problem_id = ? "
                + "AND kind = 'REPLY'", pr.id());
        return pr;
    }

    @Test
    @DisplayName("6: tek sahiplenme grubun TÜM bekleyen satırlarını alır (aynı iddia damgası); ikinci sahiplenme boş döner")
    void digestGroupClaimedAtOnce() {
        TeamCtx c = configured();
        ProblemRow pr = threeWaitingReplies(c, "Özet");
        OnCallRoutineShareSender s = sender(plus(min(1)));
        s.txm = txm;
        String now = OnCallRoutineStore.ts(plus(min(1)));
        List<RecipientRow> mine = s.claimDigestGroup(pr.id(), A.id(), now, now);
        assertThat(mine).hasSize(3).allSatisfy(r -> {
            assertThat(r.mailState()).isEqualTo(OnCallRoutineShareStore.C_SENDING);
            assertThat(r.mailAt()).isEqualTo(now);
        });
        assertThat(s.claimDigestGroup(pr.id(), A.id(), now, OnCallRoutineStore.ts(plus(min(2))))).isEmpty();
    }

    @Test
    @DisplayName("6: iki pod aynı anda özet gönderir (20 tur) → grup başına TEK posta, satırların hepsi aynı günlük satırında")
    void twoPodsOneDigestPerGroup() throws Exception {
        TeamCtx c = configured();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 20; round++) {
                ProblemRow pr = threeWaitingReplies(c, "Özet " + round);
                mails.set(0);
                Instant now = plus(min(1));
                List<OnCallRoutineShareSender> pods = new ArrayList<>();
                for (int p = 0; p < 2; p++) {
                    OnCallRoutineShareSender s = sender(now);
                    s.txm = txm;
                    pods.add(s);
                }
                CyclicBarrier go = new CyclicBarrier(2);
                List<Future<Integer>> fs = new ArrayList<>();
                for (OnCallRoutineShareSender s : pods) {
                    fs.add(pool.submit(() -> {
                        go.await(10, TimeUnit.SECONDS);
                        return s.sendDigests(now, () -> false);
                    }));
                }
                int sent = 0;
                for (Future<Integer> f : fs) sent += f.get(30, TimeUnit.SECONDS);
                assertThat(mails.get()).as("tur " + round).isEqualTo(1);
                assertThat(sent).as("tur " + round).isEqualTo(1);
                List<Long> logIds = jdbc.queryForList("SELECT DISTINCT mail_log_id FROM oncall_routine_share_recipients "
                        + "WHERE problem_id = ? AND kind = 'REPLY'", Long.class, pr.id());
                assertThat(logIds).as("tur " + round).singleElement().isNotNull();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ── 7 — atama 409 tam sorunu taşır: OnCallRoutineShareH2Test.assignConflictCarriesCurrentProblem ──

    @Test
    @DisplayName("7: atama 409'u sorun güncellemesiyle aynı alanları taşır (eski kısmi alanlar yok)")
    @SuppressWarnings("unchecked")
    void assignConflictSameShapeAsUpdate() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        shares.assign(pr, pr.version(), B.id(), A, c, PA);
        CodedConflictException ex = org.assertj.core.api.Assertions.catchThrowableOfType(CodedConflictException.class,
                () -> shares.assign(pr, pr.version(), C_PERSON, A, c, PA));
        Map<String, Object> cur = (Map<String, Object>) ex.getExtra().get("current");
        Map<String, Object> wire = rig.svc.problemsWire(c, PA, List.of(rig.store.problem(pr.id())), rig.svc.today()).get(0);
        assertThat(cur).isEqualTo(wire);
        assertThat(ex.getExtra()).doesNotContainKeys("current_version", "current_assignee");
    }

    // ── 8 — kişi araması ──────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("8: arama ad / kullanıcı adında parça eşler; e-posta PARÇASI eşleşmez, TAM adres (harf duyarsız) eşleşir")
    void searchDoesNotMatchEmailParts() {
        List<Long> ids = new ArrayList<>();
        try {
            ids.add(saveUser("zq-arama-1", "Zqeynep Kılıç", "zqeynep.kilic@zq-kurum.example").getId());
            ids.add(saveUser("zq-arama-2", "Oqrhan Tan", "oq.tan@zq-kurum.example").getId());
            assertThat(names(rig.shares.searchActiveUsers("zq-kurum.example", 20))).isEmpty();
            assertThat(names(rig.shares.searchActiveUsers("zqeynep.kilic", 20))).isEmpty();
            assertThat(names(rig.shares.searchActiveUsers("@zq-kurum", 20))).isEmpty();
            assertThat(names(rig.shares.searchActiveUsers("ZQEYNEP.KILIC@ZQ-KURUM.EXAMPLE", 20))).containsExactly("Zqeynep Kılıç");
            assertThat(names(rig.shares.searchActiveUsers("oq.tan@zq-kurum.example", 20))).containsExactly("Oqrhan Tan");
            assertThat(names(rig.shares.searchActiveUsers("zqeynep", 20))).containsExactly("Zqeynep Kılıç");
            assertThat(names(rig.shares.searchActiveUsers("zq-arama", 20))).containsExactly("Oqrhan Tan", "Zqeynep Kılıç");
        } finally {
            realUsers.deleteAllById(ids);
        }
    }

    AppUser saveUser(String username, String name, String mail) {
        AppUser u = new AppUser();
        u.setUsername(username);
        u.setDisplayName(name);
        u.setEmail(mail);
        u.setActive(true);
        return realUsers.save(u);
    }

    static List<String> names(List<OnCallRoutineShareStore.PersonHit> hits) {
        return hits.stream().map(OnCallRoutineShareStore.PersonHit::displayName).toList();
    }

    // ── 11 — dar kişi projeksiyonu ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("11: dar kişi satırı (fotoğrafsız) gönderici ve seçenek yollarının okuduğu tüm alanları taşır")
    void shareUserProjectionCarriesFields() {
        AppUser u = new AppUser();
        u.setUsername("zq-proj-1");
        u.setDisplayName("Proje Kişisi");
        u.setFirstName("Proje");
        u.setLastName("Kişisi");
        u.setEmail("proj@kurum.example");
        u.setActive(true);
        u.setPushOptOut(true);
        u.setPushLang("en");
        u.setPushMinLevel("HIGH");
        u.setPushFamilies("cert,http");
        u.setPushSnoozeUntil("2026-11-27T00:00:00");
        u.setPushSnoozeCritical(false);
        u.setSystemRole("TEAM_ADMIN");
        u.setPhotoBase64("x".repeat(5000));
        AppUser saved = realUsers.save(u);
        try {
            List<Object[]> raw = realUsers.findShareUserRows(List.of(saved.getId()));
            assertThat(raw).singleElement().satisfies(r -> assertThat(r).hasSize(14));
            AppUser got = OnCallRoutineShareUsers.load(realUsers, List.of(saved.getId(), 987_654L)).get(saved.getId());
            assertThat(got).isNotNull();
            assertThat(got.getUsername()).isEqualTo("zq-proj-1");
            assertThat(got.getDisplayName()).isEqualTo("Proje Kişisi");
            assertThat(got.getFirstName()).isEqualTo("Proje");
            assertThat(got.getLastName()).isEqualTo("Kişisi");
            assertThat(got.getEmail()).isEqualTo("proj@kurum.example");
            assertThat(got.getActive()).isTrue();
            assertThat(got.getPushOptOut()).isTrue();
            assertThat(got.getPushLang()).isEqualTo("en");
            assertThat(got.getPushMinLevel()).isEqualTo("HIGH");
            assertThat(got.getPushFamilies()).isEqualTo("cert,http");
            assertThat(got.getPushSnoozeUntil()).isEqualTo("2026-11-27T00:00:00");
            assertThat(got.getPushSnoozeCritical()).isFalse();
            assertThat(got.getSystemRole()).isEqualTo("TEAM_ADMIN");
            assertThat(got.getPhotoBase64()).isNull();
            assertThat(OnCallRoutineShareUsers.load(realUsers, List.of(987_654L))).isEmpty();
        } finally {
            realUsers.deleteById(saved.getId());
        }
    }

    @Test
    @DisplayName("11: gönderici ve bildirim servisi tam AppUser okumaz (findById / findAllById yok — fotoğraf yüklenmez)")
    void noFullUserReadsInShareCode() throws Exception {
        for (String f : List.of("OnCallRoutineShareService.java", "OnCallRoutineShareSender.java")) {
            String src = Files.readString(Path.of("src/main/java/com/sitemonitor/service/oncallroutine", f), StandardCharsets.UTF_8);
            assertThat(src).as(f).doesNotContain("users.findById(").doesNotContain("users.findAllById(");
        }
    }

    @Test
    @DisplayName("11: kart alıcıları sorun × kişi sınırını aşmaz (LIMIT = sorun sayısı × sorun başına)")
    void cardRecipientsBounded() {
        String at = "2026-11-26T06:31:00";
        List<Long> problems = List.of(8_000_001L, 8_000_002L, 8_000_003L);
        for (Long p : problems) {
            Long sid = rig.shares.insertShare(TEAM, "SHARE", "PROBLEM", p, null, "d1", "2026-11-26", "T", "LOW", null, null, null,
                    null, A.id(), A.name(), at);
            for (long u = 9_200L; u < 9_210L; u++) {
                rig.shares.insertRecipient(sid, TEAM, "SHARE", p, u, "Kişi " + u, false, "PENDING", null, null, "PENDING", null, at);
            }
        }
        assertThat(rig.shares.cardRecipients(problems, 4)).hasSize(12);
        assertThat(rig.shares.cardRecipients(problems, 1)).hasSize(3);
    }

    // ── 9 / 10 / 11 — uçlar ───────────────────────────────────────────────────────────────────

    static final Map<String, Set<String>> ROLE_GRANTS = Map.of(
            "ADMIN", Set.of("*"),
            "TEAM_ADMIN", Set.of("oncall_routines.read/view", "oncall_routines.work/edit", "oncall_routines.manage/edit"),
            "USER", Set.of("oncall_routines.read/view", "oncall_routines.work/edit"));

    static boolean allows(HttpSession s, String r, String a) {
        Set<String> g = ROLE_GRANTS.get(String.valueOf(s.getAttribute("systemRole")));
        return g != null && (g.contains("*") || g.contains(r + "/" + a));
    }

    PermissionService ps() {
        PermissionService ps = mock(PermissionService.class);
        when(ps.allows(any(HttpSession.class), anyString(), anyString()))
                .thenAnswer(i -> allows(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        doAnswer(i -> {
            if (!allows(i.getArgument(0), i.getArgument(1), i.getArgument(2))) throw new SecurityException("yetki yok");
            return null;
        }).when(ps).require(any(HttpSession.class), anyString(), anyString());
        return ps;
    }

    OnCallRoutineShareController shareController(PermissionService ps) {
        OnCallRoutineController routines = new OnCallRoutineController(rig.svc, mock(OnCallRoutineStatsService.class), ps,
                mock(AuditService.class));
        return new OnCallRoutineShareController(routines, shares, rig.svc, ps);
    }

    static MockHttpSession member(long userId, long team, String role) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", userId);
        s.setAttribute("username", "N" + userId);
        s.setAttribute("displayName", "Kişi " + userId);
        s.setAttribute("systemRole", role);
        s.setAttribute("teamId", team);
        s.setAttribute("memberTeamIds", List.of(team));
        s.setAttribute("viewTeamIds", List.of(team));
        s.setAttribute("manageTeamIds", "TEAM_ADMIN".equals(role) ? List.of(team) : List.of());
        return s;
    }

    static MockHttpSession global(long userId) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", userId);
        s.setAttribute("username", "admin");
        s.setAttribute("displayName", "Yönetici");
        s.setAttribute("systemRole", "ADMIN");
        return s;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> data(ResponseEntity<Map<String, Object>> r) {
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return (Map<String, Object>) r.getBody().get("data");
    }

    @Test
    @DisplayName("10: gelen kutusu can_open modül görünürlüğünü denetler — gizli takımda üyeye false, kurum geneli yöneticiye true")
    @SuppressWarnings("unchecked")
    void inboxCanOpenFollowsModuleVisibility() {
        configured();
        String at = OnCallRoutineStore.ts(THU_0930);
        for (long user : new long[] {B.id(), 1L}) {
            Long sid = rig.shares.insertShare(TEAM, "SHARE", "PROBLEM", null, null, null, "2026-11-26", "T", null, null, "m", null,
                    null, A.id(), A.name(), at);
            rig.shares.insertRecipient(sid, TEAM, "SHARE", null, user, "Kişi", false, "PENDING", null, null, "PENDING", null, at);
        }
        OnCallRoutineShareController ctrl = shareController(ps());
        assertThat((List<Map<String, Object>>) data(ctrl.inbox(null, member(B.id(), TEAM, "USER"))).get("items"))
                .singleElement().satisfies(i -> assertThat(i).containsEntry("can_open", true));
        OnCallRoutineVisibility hidden = mock(OnCallRoutineVisibility.class);
        when(hidden.teamVisible(TEAM)).thenReturn(false);
        OnCallRoutineVisibility.setCurrent(hidden);
        assertThat((List<Map<String, Object>>) data(ctrl.inbox(null, member(B.id(), TEAM, "USER"))).get("items"))
                .singleElement().satisfies(i -> assertThat(i).containsEntry("can_open", false));
        assertThat((List<Map<String, Object>>) data(ctrl.inbox(null, global(1L))).get("items"))
                .singleElement().satisfies(i -> assertThat(i).containsEntry("can_open", true));
        // başka takımın üyesi (kendi satırı olsa da) açamaz
        OnCallRoutineVisibility.setCurrent(null);
        Long sid = rig.shares.insertShare(TEAM, "SHARE", "PROBLEM", null, null, null, "2026-11-26", "T", null, null, "m", null, null,
                A.id(), A.name(), at);
        rig.shares.insertRecipient(sid, TEAM, "SHARE", null, 40L, "Dış", true, "PENDING", null, null, "PENDING", null, at);
        assertThat((List<Map<String, Object>>) data(ctrl.inbox(null, member(40L, 8L, "USER"))).get("items"))
                .singleElement().satisfies(i -> assertThat(i).containsEntry("can_open", false));
    }

    @Test
    @DisplayName("11: kurulmamış (şablonsuz) rutine bildirim 409 ROUTINE_NOT_CONFIGURED — yorum ve atama ile aynı kural; satır yazılmaz")
    void shareRequiresConfigured() {
        rig.team(8L, "Kurulmamış Takım", true);
        OnCallRoutineShareController ctrl = shareController(ps());
        Map<String, Object> body = new HashMap<>();
        body.put("source", "DAY_NOTE");
        body.put("day", "2026-11-26");
        body.put("user_ids", List.of(11));
        assertThatThrownBy(() -> ctrl.share(8L, body, member(10, 8L, "USER")))
                .isInstanceOf(CodedConflictException.class)
                .satisfies(e -> assertThat(((CodedConflictException) e).getCode()).isEqualTo("ROUTINE_NOT_CONFIGURED"));
        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("9: silinmiş rutinler kapsamı SQL'de — kapsamlı yöneticinin satırı kurum genelindeki ilk 500'ün dışında olsa da listelenir")
    @SuppressWarnings("unchecked")
    void deletedRoutinesScopedInSql() {
        configured();
        jdbc.update("UPDATE oncall_routine_teams SET deleted_at = ?, deleted_by_name = ? WHERE team_id = ?",
                "2026-11-20T08:00:00", "Kişi A", TEAM);
        List<Object[]> batch = new ArrayList<>();
        for (long t = 10_000L; t < 10_501L; t++) {
            batch.add(new Object[] {t, "2026-11-26T08:00:00"});
            rig.team(t, "Takım " + t, true);
        }
        jdbc.batchUpdate("INSERT INTO oncall_routine_teams (team_id, template_version, tasks_active, settings_version, enabled, "
                + "created_at, deleted_at) VALUES (?, 0, 0, 0, FALSE, '2026-11-01T00:00:00', ?)", batch);
        assertThat(rig.store.deletedTeams(500)).extracting(TeamRow::teamId).doesNotContain(TEAM).hasSize(500);
        assertThat(rig.store.deletedTeams(List.of(TEAM), 500)).extracting(TeamRow::teamId).containsExactly(TEAM);
        assertThat(rig.store.deletedTeams(List.of(), 500)).isEmpty();
        assertThat(rig.store.deletedTeams(List.of(TEAM, 10_000L, 10_001L), 2)).extracting(TeamRow::teamId)
                .containsExactly(10_000L, 10_001L);

        OnCallRoutineAdminController admin = new OnCallRoutineAdminController(mock(AppSettingsService.class), rig.teams, rig.svc,
                mock(AuditService.class));
        MockHttpSession scoped = new MockHttpSession();
        scoped.setAttribute("userId", 50L);
        scoped.setAttribute("username", "mudur");
        scoped.setAttribute("systemRole", "ADMIN");
        scoped.setAttribute("viewTeamIds", List.of(TEAM));
        scoped.setAttribute("manageTeamIds", List.of(TEAM));
        List<Map<String, Object>> list = (List<Map<String, Object>>) admin.deleted(scoped).getBody().get("data");
        assertThat(list).singleElement().satisfies(m -> assertThat(m).containsEntry("team_id", TEAM));
        List<Map<String, Object>> all = (List<Map<String, Object>>) admin.deleted(global(1L)).getBody().get("data");
        assertThat(all).hasSize(500);
    }

    // ── 9 (inceleme 2026-12-24) — iki hızlı yanıt tek postaya girer; 10 dk aralığı gönderimde de korunur ──

    @Test
    @DisplayName("9: ikinci yanıt birincinin ana gönderimi bitmeden yazılır → aynı zaman; özet onu bekler, ikisi TEK posta")
    void twoQuickRepliesOneMail() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        shares.addComment(pr, "r1", B, c, B.id());
        rig.at(plus(Duration.ofSeconds(5)));
        shares.addComment(pr, "r2", B, c, B.id());
        List<RecipientRow> rs = rows(OnCallRoutineCodes.SHARE_REPLY, A.id());
        assertThat(rs).hasSize(2);
        assertThat(rs.get(1).mailDueAt()).isEqualTo(rs.get(0).mailDueAt());
        // r1'in ana gönderimi bitti; r2'ninki sürüyor (başka bir pod sahiplendi)
        jdbc.update("UPDATE oncall_routine_share_recipients SET state = 'DONE' WHERE id = ?", rs.get(0).id());
        assertThat(rig.shares.claim(rs.get(1).id(), OnCallRoutineStore.ts(plus(Duration.ofSeconds(6))), "pod-b")).isEqualTo(1);
        Instant t10 = plus(Duration.ofSeconds(10));
        OnCallRoutineShareSender s = sender(t10);
        s.txm = txm;
        assertThat(s.sendDigests(t10, () -> false)).isZero();
        assertThat(mails.get()).isZero();
        assertThat(rig.shares.recipient(rs.get(0).id()).mailState()).isEqualTo(OnCallRoutineShareStore.C_WAIT);
        jdbc.update("UPDATE oncall_routine_share_recipients SET state = 'DONE' WHERE id = ?", rs.get(1).id());
        assertThat(s.sendDigests(plus(Duration.ofSeconds(11)), () -> false)).isEqualTo(1);
        assertThat(mails.get()).isEqualTo(1);
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY)).singleElement()
                .satisfies(l -> assertThat(l.getSubject()).contains("2 yeni yanıt"));
        assertThat(jdbc.queryForList("SELECT DISTINCT mail_log_id FROM oncall_routine_share_recipients WHERE problem_id = ? "
                + "AND kind = 'REPLY'", Long.class, pr.id())).singleElement().isNotNull();
    }

    @Test
    @DisplayName("9: zamanı erken yazılmış özet satırı (eski pod / yarış) son postadan 10 dk dolmadan gönderilmez — ileri alınır")
    void digestGapEnforcedAtSendTime() {
        TeamCtx c = configured();
        ProblemRow pr = problem(c, "Kuyruk");
        shares.addComment(pr, "r1", B, c, B.id());
        run(plus(Duration.ofSeconds(1)));                              // r1 + özet postası T+1sn
        assertThat(mails.get()).isEqualTo(1);
        rig.at(plus(min(2)));
        shares.addComment(pr, "r2", B, c, B.id());
        RecipientRow r2 = row(OnCallRoutineCodes.SHARE_REPLY, A.id());
        jdbc.update("UPDATE oncall_routine_share_recipients SET mail_due_at = ? WHERE id = ?",
                OnCallRoutineStore.ts(plus(min(2))), r2.id());
        run(plus(min(3)));
        assertThat(mails.get()).isEqualTo(1);
        assertThat(rig.shares.recipient(r2.id()).mailDueAt()).isEqualTo(OnCallRoutineStore.ts(plus(min(10)).plusSeconds(1)));
        assertThat(rig.shares.recipient(r2.id()).mailState()).isEqualTo(OnCallRoutineShareStore.C_WAIT);
        run(plus(min(10)).plusSeconds(1));
        assertThat(mails.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("14 / F9: paylaşım ve rutin deposu kendi şablonunda 15 sn sorgu süresiyle çalışır")
    void storesHaveQueryTimeout() {
        assertThat(new OnCallRoutineShareStore(jdbc).jdbcForTest().getQueryTimeout())
                .isEqualTo(OnCallRoutineStore.QUERY_TIMEOUT_SECONDS);
        assertThat(new OnCallRoutineStore(jdbc).jdbcForTest().getQueryTimeout()).isEqualTo(OnCallRoutineStore.QUERY_TIMEOUT_SECONDS);
        assertThat(jdbc.getQueryTimeout()).isNotEqualTo(OnCallRoutineStore.QUERY_TIMEOUT_SECONDS);
    }
}
