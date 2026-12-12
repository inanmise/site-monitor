package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.DeleteResult;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.NoticeRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.TeamRow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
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
import java.util.function.Supplier;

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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Nöbet rutini yumuşak silme / geri getirme / sıfırdan başlama (2026-12-02) — GERÇEK SQL (H2, PostgreSQL kipi). Kritik
 * kurallar: silinmiş dönemdeki günler geri getirmeden sonra da MISSED / INCOMPLETE olmaz ve istatistikte beklenen sayılmaz;
 * silinmişken hiçbir tamamlama / devir / hatırlatma gitmez, her karar iz bırakır; iki pod aynı anda silerse tek değişiklik.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineSoftDeleteTest {

    static final LocalDate MON = LocalDate.parse("2026-11-23");
    static final LocalDate TUE = LocalDate.parse("2026-11-24");
    static final LocalDate WED = LocalDate.parse("2026-11-25");
    static final LocalDate THU = LocalDate.parse("2026-11-26");
    /** Salı 2026-11-24 10:00 İstanbul. */
    static final Instant TUE_1000 = Instant.parse("2026-11-24T07:00:00Z");
    /** Çarşamba 2026-11-25 15:00 İstanbul. */
    static final Instant WED_1500 = Instant.parse("2026-11-25T12:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;
    @Autowired NotificationLogRepository logs;

    OnCallRoutineTestRig rig;
    final EscalationService escalation = mock(EscalationService.class);
    final EmailNotificationService email = mock(EmailNotificationService.class);
    final UserPushService push = mock(UserPushService.class);
    final SystemMaintenanceService maintenance = mock(SystemMaintenanceService.class);
    final AtomicInteger mails = new AtomicInteger();

    @BeforeEach
    void setUp() {
        rig = new OnCallRoutineTestRig(jdbc, txm);
        clean();
        when(escalation.teamEmailsForMonitor(eq(TEAM), any())).thenReturn(List.of("odeme@example.com"));
        when(email.getEmailFrom()).thenReturn("noreply@example.com");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), eq(false), any())).thenAnswer(i -> {
            mails.incrementAndGet();
            return "SENT";
        });
        when(push.messageCharLimit()).thenReturn(200);
        when(push.enqueueTeamNoticeLocalized(anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(Map.of("queued", 3));
        when(push.enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(Map.of("queued", 1));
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

    OnCallRoutineNotifier notifier(Instant now) {
        OnCallRoutineNotifier n = new OnCallRoutineNotifier(rig.store, rig.svc, rig.teams, rig.users, logs);
        n.escalation = escalation;
        n.email = email;
        n.push = push;
        n.systemMaintenance = maintenance;
        n.clock = Clock.fixed(now, ZoneOffset.UTC);
        return n;
    }

    OnCallRoutineJob job(Instant now) {
        return new OnCallRoutineJob(rig.store, rig.svc, notifier(now));
    }

    List<NotificationLog> ourLogs(String trigger) {
        return logs.findAll().stream().filter(l -> trigger.equals(l.getTrigger())).toList();
    }

    static String codeOf(Throwable e) {
        return e instanceof CodedConflictException c ? c.getCode() : null;
    }

    /** Pazartesi 09:00 kaydedilmiş şablon. */
    void configureMonday() {
        rig.at(MON_0900);
        rig.saveTemplate(OnCallRoutineTestRig.template());
    }

    DeleteResult deleteAt(Instant at) {
        rig.at(at);
        return rig.svc.deleteRoutine(TEAM, A);
    }

    DeleteResult restoreAt(Instant at) {
        rig.at(at);
        return rig.svc.restoreRoutine(TEAM, B);
    }

    // ── Silme / geri getirme temel davranışı ─────────────────────────────────────────────────

    @Test
    @DisplayName("silme: deleted_at + kişi yazılır, enabled = FALSE (eski pod 'kapalı' görür), olay; ikinci silme değişiklik yok")
    void deleteMarksRowAndIsIdempotent() {
        configureMonday();
        assertThat(rig.store.team(TEAM).enabled()).isTrue();
        DeleteResult r = deleteAt(TUE_1000);
        assertThat(r.changed()).isTrue();
        assertThat(r.data()).containsEntry("deleted", true).containsEntry("deleted_by_name", "Kişi A");
        TeamRow row = rig.store.team(TEAM);
        assertThat(row.deleted()).isTrue();
        assertThat(row.enabled()).isFalse();
        assertThat(row.deletedDay()).isEqualTo(TUE);
        assertThat(row.templateVersion()).isEqualTo(1);           // şablon dokunulmaz
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ROUTINE_DELETE)).isEqualTo(1);
        TeamCtx c = rig.ctx();
        assertThat(c.deleted()).isTrue();
        assertThat(c.enabled()).isFalse();
        assertThat(c.configured()).isTrue();                      // şablon hâlâ var — geri getirilebilir

        DeleteResult again = deleteAt(TUE_1000.plusSeconds(60));
        assertThat(again.changed()).isFalse();
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ROUTINE_DELETE)).isEqualTo(1);
    }

    @Test
    @DisplayName("şablonu hiç kaydedilmemiş takım silinemez (409 ROUTINE_NOT_CONFIGURED); silinmemiş rutini geri getirmek değişiklik yok")
    void deleteRequiresTemplateAndRestoreOfLiveIsNoop() {
        assertThatThrownBy(() -> rig.svc.deleteRoutine(TEAM, A)).satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_NOT_CONFIGURED"));
        configureMonday();
        DeleteResult r = restoreAt(THU_0930);
        assertThat(r.changed()).isFalse();
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ROUTINE_RESTORE)).isZero();
    }

    @Test
    @DisplayName("silinmişken: işaret / gün tamamlama / şablon / ayar kaydı 409 ROUTINE_DELETED; gün sayfası salt okunur (DELETED)")
    void writesRefusedWhileDeleted() {
        configureMonday();
        deleteAt(TUE_1000);
        rig.at(THU_0930);
        TeamCtx c = rig.ctx();
        assertThatThrownBy(() -> rig.svc.applyState(c, THU, "d1", "DAY", "2026-11-26", "DONE", null, null, A, true))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        assertThatThrownBy(() -> rig.svc.completeDay(c, THU, 0, null, null, A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        assertThatThrownBy(() -> rig.saveTemplate(OnCallRoutineTestRig.templateWithD3()))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        assertThatThrownBy(() -> rig.svc.saveSettings(TEAM, 0, Map.of("enabled", false), A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        Map<String, Object> day = rig.svc.day(c, new OnCallRoutineService.Perms(true, true, true, true, 10L, (x, y) -> false), THU);
        assertThat(day).containsEntry("locked_reason", "DELETED").containsEntry("editable", false).containsEntry("enabled", false);
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) day.get("day");
        assertThat(d).containsEntry("status", "DELETED");
        assertThat(rig.store.team(TEAM).templateVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("hata avı 2026-12-10: bağlam silmeden ÖNCE okunduysa da yazım 409 ROUTINE_DELETED (işlem takım satırını kilitleyip "
            + "yeniden denetler) ve satır yazılmaz")
    void staleContextWritesRefusedAfterDeletion() {
        configureMonday();
        rig.at(THU_0930);
        TeamCtx live = rig.ctx();
        OnCallRoutineStore.ProblemRow pr = rig.svc.createProblem(live, THU, null, null, null, "HIGH", "Kuyruk", false, A).problem();
        TeamCtx stale = rig.ctx();                     // silmeden önceki bağlam (istek işlenirken silme geldi)
        assertThat(stale.deleted()).isFalse();
        rig.svc.deleteRoutine(TEAM, B);
        assertThatThrownBy(() -> rig.svc.applyState(stale, THU, "d1", "DAY", "2026-11-26", "DONE", null, null, A, true))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        assertThat(rig.store.item(TEAM, "DAY", "2026-11-26", "d1")).isNull();
        assertThatThrownBy(() -> rig.svc.completeDay(stale, THU, 0, null, null, A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        assertThatThrownBy(() -> rig.svc.saveDayNote(stale, THU, "not", 0, A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        assertThatThrownBy(() -> rig.svc.createProblem(stale, THU, null, null, null, "LOW", "yeni", false, A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        assertThatThrownBy(() -> rig.svc.updateProblem(pr, pr.version(), Map.of("severity", "LOW"), A, stale,
                new OnCallRoutineService.Perms(true, true, true, true, A.id(), (x, y) -> false)))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        assertThatThrownBy(() -> rig.svc.assign(stale, "DAY", "2026-11-26", THU, B.id(), B.name(), null, A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        assertThat(rig.store.assignment(TEAM, "DAY", "2026-11-26")).isNull();
        assertThat(rig.store.problem(pr.id()).severity()).isEqualTo("HIGH");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_problems WHERE team_id = ?", Integer.class, TEAM))
                .isEqualTo(1);
    }

    // ── KRİTİK: geri getirmeden sonra silinen günler ────────────────────────────────────────

    @Test
    @DisplayName("geri getirme: silinmiş dönemdeki günler (Salı, Çarşamba) kapanışta MISSED olmaz; silmeden önceki Pazartesi kapanır")
    void deletedDaysNeverMissedAfterRestore() {
        configureMonday();
        deleteAt(TUE_1000);
        restoreAt(THU_0930);
        TeamRow row = rig.store.team(TEAM);
        assertThat(row.deleted()).isFalse();
        assertThat(row.enabled()).isTrue();
        assertThat(row.enabledSince()).isEqualTo("2026-11-23");   // korunur — istatistik geçmişi kaybolmaz
        assertThat(row.deletedRanges()).containsExactly(new OnCallRoutineDeletion.Range(TUE, WED));
        assertThat(row.restoredByName()).isEqualTo("Kişi B");

        TeamCtx c = rig.ctx();
        assertThat(job(THU_0930).closeDays(c, THU_0930, new int[] {50})).isEqualTo(1);
        assertThat(rig.store.day(TEAM, "2026-11-23").status()).isEqualTo("MISSED");
        assertThat(rig.store.day(TEAM, "2026-11-24")).isNull();
        assertThat(rig.store.day(TEAM, "2026-11-25")).isNull();
        assertThat(rig.svc.wireStatus(c, TUE, null, THU)).isEqualTo("DELETED");
        assertThat(rig.svc.wireStatus(c, WED, null, THU)).isEqualTo("DELETED");
        assertThat(rig.svc.wireStatus(c, THU, null, THU)).isEqualTo("NONE");   // bugün çalışılır
        // Bugün işaretlenebilir; silinmiş gün işaretlenemez
        rig.svc.applyState(c, THU, "d1", "DAY", "2026-11-26", "DONE", null, null, A, true);
        assertThatThrownBy(() -> rig.svc.applyState(c, WED, "d1", "DAY", "2026-11-25", "DONE", null, null, A, true))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
    }

    @Test
    @DisplayName("istatistik: silinmiş günler beklenen sayılmaz (iş günü / satırsız / zamanında oranı paydası)")
    void deletedDaysNotExpectedInStats() {
        configureMonday();
        deleteAt(TUE_1000);
        restoreAt(THU_0930);
        TeamCtx c = rig.ctx();
        job(THU_0930).closeDays(c, THU_0930, new int[] {50});
        OnCallRoutineStatsService stats = new OnCallRoutineStatsService(rig.svc, rig.store);
        Map<String, Object> s = stats.stats(c, MON, THU);
        @SuppressWarnings("unchecked")
        Map<String, Object> days = (Map<String, Object>) s.get("days");
        // Pazartesi (MISSED) + Perşembe (bugün, açık) — Salı / Çarşamba sayılmaz
        assertThat(s).containsEntry("workdays", 2);
        assertThat(days).containsEntry("missed", 1).containsEntry("none", 1);
    }

    @Test
    @DisplayName("aynı gün sil + geri getir: aralık bırakmaz, o gün çalışılır")
    void sameDayDeleteRestoreLeavesNoRange() {
        configureMonday();
        deleteAt(THU_0930);
        restoreAt(THU_0930.plusSeconds(1800));
        TeamRow row = rig.store.team(TEAM);
        assertThat(row.deletedRanges()).isEmpty();
        assertThat(row.inDeletedSpan(THU)).isFalse();
        TeamCtx c = rig.ctx();
        rig.svc.applyState(c, THU, "d1", "DAY", "2026-11-26", "DONE", null, null, A, true);
        assertThat(rig.store.day(TEAM, "2026-11-26")).isNotNull();
    }

    @Test
    @DisplayName("dün silinip bugün geri getirilen: dün silinmiş gün (DELETED, yazılamaz, kapanmaz), bugün açık")
    void deletedYesterdayRestoredToday() {
        configureMonday();
        deleteAt(WED_1500);
        restoreAt(THU_0930);
        TeamRow row = rig.store.team(TEAM);
        assertThat(row.deletedRanges()).containsExactly(new OnCallRoutineDeletion.Range(WED, WED));
        TeamCtx c = rig.ctx();
        assertThat(rig.svc.wireStatus(c, WED, null, THU)).isEqualTo("DELETED");
        assertThat(rig.svc.wireStatus(c, THU, null, THU)).isEqualTo("NONE");
        // Ertesi gün (Cuma 00:31) çarşamba kapanmaz; Pazartesi + Salı (silinmeden önce, işaretsiz) MISSED
        Instant fri0031 = Instant.parse("2026-11-26T21:31:00Z");
        rig.at(fri0031);
        TeamCtx later = rig.ctx();
        job(fri0031).closeDays(later, fri0031, new int[] {50});
        assertThat(rig.store.day(TEAM, "2026-11-23").status()).isEqualTo("MISSED");
        assertThat(rig.store.day(TEAM, "2026-11-24").status()).isEqualTo("MISSED");
        assertThat(rig.store.day(TEAM, "2026-11-25")).isNull();
        assertThat(rig.store.day(TEAM, "2026-11-26").status()).isEqualTo("MISSED");   // perşembe çalışılan gündü
    }

    @Test
    @DisplayName("silinmiş günün yeniden açılması reddedilir (açılırsa kapanış onu hiç işlemezdi)")
    void reopenOfDeletedDayRefused() {
        configureMonday();
        // Salı tamamlanır, sonra aynı gün silinir; Perşembe geri getirilir — Salı silinmiş günler aralığında
        rig.at(TUE_1000);
        TeamCtx c = rig.ctx();
        rig.svc.applyState(c, TUE, "d1", "DAY", "2026-11-24", "DONE", null, null, A, true);
        rig.svc.applyState(c, TUE, "d2", "DAY", "2026-11-24", "DONE", null, null, A, true);
        rig.svc.completeDay(c, TUE, rig.store.day(TEAM, "2026-11-24").version(), null, null, A);
        deleteAt(TUE_1000.plusSeconds(600));
        restoreAt(THU_0930);
        TeamCtx after = rig.ctx();
        assertThat(rig.svc.wireStatus(after, TUE, rig.store.day(TEAM, "2026-11-24"), THU)).isEqualTo("COMPLETED");
        assertThatThrownBy(() -> rig.svc.reopenDay(after, TUE, rig.store.day(TEAM, "2026-11-24").version(), A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_DELETED"));
        // Silinmeden önce tamamlanan gün istatistikte sayılır
        Map<String, Object> s = new OnCallRoutineStatsService(rig.svc, rig.store).stats(after, TUE, TUE);
        @SuppressWarnings("unchecked")
        Map<String, Object> days = (Map<String, Object>) s.get("days");
        assertThat(s).containsEntry("workdays", 1);
        assertThat(days).containsEntry("completed", 1);
    }

    @Test
    @DisplayName("hafta kapanışı: hedef günü silinmiş güne düşen haftalık görev MISSED yapılmaz (ne yeni satır ne bekleyen satır)")
    void weeklyTaskDueOnDeletedDayNotMissed() {
        configureMonday();
        rig.at(THU_0930);
        TeamCtx c = rig.ctx();
        // w1 (Cuma 27 hedefli) önce işaretlenip geri alınır → PENDING satır var
        rig.svc.applyState(c, THU, "w1", "WEEK", "2026-11-23", "DONE", null, null, A, true);
        rig.svc.applyState(c, THU, "w1", "WEEK", "2026-11-23", "PENDING", null, null, A, true);
        deleteAt(Instant.parse("2026-11-27T05:00:00Z"));     // Cuma 08:00
        restoreAt(Instant.parse("2026-11-30T06:00:00Z"));    // Pazartesi 09:00
        Instant tue1201 = Instant.parse("2026-12-01T07:00:00Z");
        rig.at(tue1201);
        TeamCtx later = rig.ctx();
        job(tue1201).closePeriods(later, tue1201);
        Integer missed = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_items WHERE team_id = ? AND task_id = 'w1' "
                + "AND state = 'MISSED'", Integer.class, TEAM);
        Integer pending = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_items WHERE team_id = ? AND task_id = 'w1' "
                + "AND state = 'PENDING'", Integer.class, TEAM);
        assertThat(missed).isZero();
        assertThat(pending).isEqualTo(1);
        assertThat(rig.store.periodClosedThrough(TEAM, OnCallRoutineCodes.KIND_WEEK)).isEqualTo("2026-11-23");
    }

    // ── İş + bildirimler ─────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("iş turu silinmiş takımı etkin saymaz (eski pod enabled = TRUE yazsa bile); yalnız gün sonu ETKİN bulunmuş gün kapanır")
    void jobSkipsDeletedTeam() {
        configureMonday();
        deleteAt(TUE_1000);
        jdbc.update("UPDATE oncall_routine_teams SET enabled = TRUE WHERE team_id = ?", TEAM);   // eski sürüm pod
        assertThat(rig.store.enabledTeams(10)).isEmpty();
        assertThat(rig.store.anyEnabled()).isFalse();
        rig.at(THU_0930);
        job(THU_0930).tick(THU_0930);
        // Pazartesi gün sonunda rutin etkindi → normal kuralla kapanır (2026-12-11); Salı silinme günü → kapanmaz
        assertThat(rig.store.day(TEAM, "2026-11-23").status()).isEqualTo("MISSED");
        assertThat(rig.store.day(TEAM, "2026-11-24")).isNull();
        assertThat(rig.store.day(TEAM, "2026-11-25")).isNull();
        assertThat(rig.ctx().enabled()).isFalse();
    }

    /** Pazartesi şablon; Perşembe 09:30 zorunlular işaretli, gün tamamlanmış (bildirim bekliyor). */
    void completeThursday() {
        configureMonday();
        rig.at(THU_0930);
        TeamCtx c = rig.ctx();
        rig.svc.applyState(c, THU, "d1", "DAY", "2026-11-26", "DONE", null, null, A, true);
        rig.svc.applyState(c, THU, "d2", "DAY", "2026-11-26", "DONE", null, null, A, true);
        rig.svc.completeDay(c, THU, rig.store.day(TEAM, "2026-11-26").version(), null, null, A);
    }

    @Test
    @DisplayName("silinmişken tamamlama bildirimi gitmez: SKIPPED / ROUTINE_DELETED + 'SKIPPED: rutin silindi' iz satırı")
    void completionSkippedWhileDeleted() {
        completeThursday();
        deleteAt(THU_0930.plusSeconds(30));
        Instant t = THU_0930.plusSeconds(60);
        notifier(t).sendPendingCompletions(t, () -> false);
        assertThat(mails.get()).isZero();
        verify(push, never()).enqueueTeamNoticeLocalized(anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString(), any());
        NoticeRow n = rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_COMPLETE, "2026-11-26#1");
        assertThat(n.status()).isEqualTo("SKIPPED");
        assertThat(n.reason()).isEqualTo("ROUTINE_DELETED");
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_DONE)).hasSize(1)
                .allSatisfy(l -> assertThat(l.getEmailStatus()).isEqualTo(OnCallRoutineNotifier.SKIP_ROUTINE_DELETED));
    }

    @Test
    @DisplayName("geri getirmeden ÖNCEKİ tamamlama sonradan gönderilmez; geri getirmeden sonraki yeni tamamlama gider")
    void completionBeforeRestoreNotSentAfter() {
        completeThursday();
        deleteAt(THU_0930.plusSeconds(30));
        restoreAt(THU_0930.plusSeconds(60));
        Instant t = THU_0930.plusSeconds(90);
        notifier(t).sendPendingCompletions(t, () -> false);
        assertThat(mails.get()).isZero();
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_COMPLETE, "2026-11-26#1").reason()).isEqualTo("ROUTINE_DELETED");

        // Yeniden açılıp tamamlanır (geri getirmeden sonra) → bildirim gider
        rig.at(THU_0930.plusSeconds(120));
        TeamCtx c = rig.ctx();
        rig.svc.reopenDay(c, THU, rig.store.day(TEAM, "2026-11-26").version(), A);
        rig.at(THU_0930.plusSeconds(150));
        TeamCtx c2 = rig.ctx();
        rig.svc.completeDay(c2, THU, rig.store.day(TEAM, "2026-11-26").version(), null, null, A);
        Instant t2 = THU_0930.plusSeconds(180);
        notifier(t2).sendPendingCompletions(t2, () -> false);
        assertThat(mails.get()).isEqualTo(1);
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_COMPLETE, "2026-11-26#2").status()).isEqualTo("SENT");
    }

    @Test
    @DisplayName("devir: dönem silinmişken bittiyse geri getirmeden sonra bildirim gitmez (SKIPPED + iz); silinen gün kapanmaz")
    void handoverSkippedWhenPeriodEndedWhileDeleted() {
        Instant mon16 = Instant.parse("2026-11-16T06:00:00Z");
        rig.at(mon16);
        rig.saveTemplate(OnCallRoutineTestRig.template());
        deleteAt(Instant.parse("2026-11-20T09:00:00Z"));          // Cuma 12:00
        restoreAt(Instant.parse("2026-11-23T06:30:00Z"));         // Pazartesi 09:30 — devir (09:00) sonrası
        Instant mon23 = Instant.parse("2026-11-23T07:00:00Z");
        rig.at(mon23);
        TeamCtx c = rig.ctx();
        assertThat(job(mon23).handover(c, mon23, new int[] {50})).isTrue();
        assertThat(mails.get()).isZero();
        NoticeRow n = rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_HANDOVER, "2026-11-16");
        assertThat(n.status()).isEqualTo("SKIPPED");
        assertThat(n.reason()).isEqualTo("ROUTINE_DELETED");
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_HANDOVER)).hasSize(1)
                .allSatisfy(l -> assertThat(l.getEmailStatus()).isEqualTo(OnCallRoutineNotifier.SKIP_ROUTINE_DELETED));
        for (String d : List.of("2026-11-16", "2026-11-17", "2026-11-18", "2026-11-19")) {
            assertThat(rig.store.day(TEAM, d).status()).as(d).isEqualTo("MISSED");
        }
        assertThat(rig.store.day(TEAM, "2026-11-20")).isNull();   // silinme günü
    }

    @Test
    @DisplayName("hatırlatma: geri getirmeden önce gelmiş yuva gönderilmez (SKIPPED / ROUTINE_DELETED); sonraki yuva gider")
    void reminderSlotBeforeRestoreNotSent() {
        configureMonday();
        rig.at(THU_0930);
        rig.person(21L, "N21", "Zeynep Kaya", true, true);
        rig.svc.assign(rig.ctx(), "DAY", "2026-11-26", THU, 21L, "Zeynep Kaya", null, A);
        deleteAt(Instant.parse("2026-11-26T12:00:00Z"));          // 15:00
        Instant t1640 = Instant.parse("2026-11-26T13:40:00Z");    // 16:40 — 16:30 yuvası hâlâ penceresinde
        restoreAt(Instant.parse("2026-11-26T13:35:00Z"));         // 16:35 geri getirildi
        TeamCtx c = rig.ctx();
        assertThat(notifier(t1640).reminders(c, t1640)).isZero();
        verify(push, never()).enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString());
        NoticeRow r = rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_REMINDER, "2026-11-26|16:30");
        assertThat(r.status()).isEqualTo("SKIPPED");
        assertThat(r.reason()).isEqualTo("ROUTINE_DELETED");
        Instant t1731 = Instant.parse("2026-11-26T14:31:00Z");
        assertThat(notifier(t1731).reminders(c, t1731)).isEqualTo(1);
    }

    @Test
    @DisplayName("silinmişken hatırlatma yok (iş zaten işlemez; doğrudan çağrı da 0)")
    void noReminderWhileDeleted() {
        configureMonday();
        rig.at(THU_0930);
        rig.person(21L, "N21", "Zeynep Kaya", true, true);
        rig.svc.assign(rig.ctx(), "DAY", "2026-11-26", THU, 21L, "Zeynep Kaya", null, A);
        deleteAt(Instant.parse("2026-11-26T12:00:00Z"));
        Instant t1631 = Instant.parse("2026-11-26T13:31:00Z");
        assertThat(notifier(t1631).reminders(rig.ctx(), t1631)).isZero();
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_REMINDER, "2026-11-26|16:30")).isNull();
    }

    // ── Sıfırdan başla ───────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("sıfırdan başla: yalnız silinmiş rutin; boş şablon yeni sürüm (FRESH), eski sürüm geçmişte, gün kayıtları korunur")
    void startFresh() {
        configureMonday();
        rig.at(TUE_1000);
        TeamCtx c = rig.ctx();
        rig.svc.applyState(c, TUE, "d1", "DAY", "2026-11-24", "DONE", null, null, A, true);
        assertThatThrownBy(() -> rig.svc.startFresh(TEAM, A)).satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_NOT_DELETED"));
        deleteAt(TUE_1000.plusSeconds(60));
        rig.at(THU_0930);
        DeleteResult r = rig.svc.startFresh(TEAM, B);
        assertThat(r.changed()).isTrue();
        TeamRow row = rig.store.team(TEAM);
        assertThat(row.deleted()).isFalse();
        assertThat(row.templateVersion()).isEqualTo(2);
        assertThat(row.tasksActive()).isZero();
        assertThat(row.enabled()).isFalse();
        assertThat(row.configured()).isFalse();
        assertThat(row.deletedRanges()).containsExactly(new OnCallRoutineDeletion.Range(TUE, WED));
        List<Map<String, Object>> versions = rig.svc.versions(TEAM);
        assertThat(versions).extracting(v -> v.get("version")).containsExactly(2, 1);
        assertThat(versions.get(0)).containsEntry("source", "FRESH").containsEntry("saved_by_name", "Kişi B");
        assertThat(rig.store.version(TEAM, 1).templateJson()).contains("Kuyruklar");   // eski şablon geçmişte
        assertThat(rig.store.day(TEAM, "2026-11-24")).isNotNull();                     // gün kaydı korunur
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ROUTINE_START_FRESH)).isEqualTo(1);
        // Yeni şablon kaydı serbest
        rig.saveTemplate(OnCallRoutineTestRig.template());
        assertThat(rig.store.team(TEAM).enabled()).isTrue();
    }

    // ── Kalıcı silme (2026-12-12) ────────────────────────────────────────────────────────────

    /** Bir tablonun belirli takıma ait satır sayısı. */
    int countFor(String table, Long team) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE team_id = ?", Integer.class, team);
        return n == null ? 0 : n;
    }

    @Test
    @DisplayName("kalıcı silme: yalnız silinmiş rutin; o takımın TÜM rutin satırları (rapor ayarı / kayıtları dahil) gider, "
            + "başka takımın rutini ve denetim izi kayıt defteri kalır; sonra rutin sıfırdan kurulur")
    void purgeRemovesEverythingOfThatTeamOnly() {
        Long other = 8L;
        rig.team(other, "Ağ Yönetimi", true);
        try {
            configureMonday();
            rig.at(TUE_1000);
            TeamCtx c = rig.ctx();
            rig.svc.applyState(c, TUE, "d1", "DAY", "2026-11-24", "DONE", null, null, A, true);
            rig.svc.createProblem(c, TUE, "d1", "DAY", "2026-11-24", "LOW", "Not var", false, A);
            Long problemId = jdbc.queryForObject("SELECT MAX(id) FROM oncall_routine_problems WHERE team_id = ?", Long.class, TEAM);
            Long shareId = rig.shares.insertShare(TEAM, "SHARE", "PROBLEM", problemId, null, "d1", "2026-11-24", "Not var", "LOW",
                    null, null, null, null, A.id(), A.name(), "2026-11-24T07:01:00");
            rig.shares.insertRecipient(shareId, TEAM, "SHARE", problemId, 11L, "Kişi B", false, "PENDING", null, null, "PENDING",
                    null, "2026-11-24T07:01:00");
            rig.shares.insertComment(problemId, TEAM, "Bakıyorum", A.id(), A.name(), "2026-11-24T07:02:00");
            jdbc.update("INSERT INTO oncall_routine_report_settings (team_id, monthly_report, updated_by_name, updated_at) "
                    + "VALUES (?, TRUE, 'Kişi A', '2026-11-24T07:00:00')", TEAM);
            // Başka takımın rutini
            rig.svc.saveTemplate(other, 0, OnCallRoutineTestRig.template(), "EDITOR", A);
            rig.svc.applyState(rig.svc.ctx(other), TUE, "d1", "DAY", "2026-11-24", "DONE", null, null, A, true);
            jdbc.update("INSERT INTO oncall_routine_report_settings (team_id, monthly_report, updated_by_name, updated_at) "
                    + "VALUES (?, TRUE, 'Kişi A', '2026-11-24T07:00:00')", other);
            int otherDays = countFor("oncall_routine_days", other);
            int otherItems = countFor("oncall_routine_items", other);
            assertThat(otherDays).isPositive();

            // Silinmemiş rutin kalıcı silinmez
            assertThatThrownBy(() -> rig.svc.purgeRoutine(TEAM, OnCallRoutineTestRig.TEAM_NAME, OnCallRoutineTestRig.TEAM_NAME, A))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_NOT_DELETED"));
            deleteAt(TUE_1000.plusSeconds(60));
            // Yanlış ad: hiçbir şey silinmez
            assertThatThrownBy(() -> rig.svc.purgeRoutine(TEAM, OnCallRoutineTestRig.TEAM_NAME, "Ödeme", A))
                    .isInstanceOf(com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class);
            assertThat(rig.store.team(TEAM)).isNotNull();
            assertThat(countFor("oncall_routine_problems", TEAM)).isEqualTo(1);

            rig.at(THU_0930);
            OnCallRoutineService.PurgeResult r = rig.svc.purgeRoutine(TEAM, OnCallRoutineTestRig.TEAM_NAME, "ödeme sistemleri", B);
            assertThat(r.data()).containsEntry("purged", true);
            assertThat(r.audit()).containsEntry("rows_problems", 1).containsEntry("rows_teams", 1)
                    .containsEntry("rows_report_settings", 1).containsKey("rows_total");
            for (String t : OnCallRoutineStore.ROUTINE_TABLES) assertThat(countFor(t, TEAM)).as(t).isZero();
            for (String t : OnCallRoutineStore.PURGE_EXTRA_TABLES) assertThat(countFor(t, TEAM)).as(t).isZero();
            assertThat(rig.store.team(TEAM)).isNull();
            // Başka takım dokunulmaz
            assertThat(rig.store.team(other)).isNotNull();
            assertThat(countFor("oncall_routine_days", other)).isEqualTo(otherDays);
            assertThat(countFor("oncall_routine_items", other)).isEqualTo(otherItems);
            assertThat(countFor("oncall_routine_report_settings", other)).isEqualTo(1);
            // Rutin yok: ikinci kalıcı silme 409 ROUTINE_NOT_CONFIGURED; sıfırdan kurulur
            assertThatThrownBy(() -> rig.svc.purgeRoutine(TEAM, OnCallRoutineTestRig.TEAM_NAME, OnCallRoutineTestRig.TEAM_NAME, A))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_NOT_CONFIGURED"));
            rig.saveTemplate(OnCallRoutineTestRig.template());
            TeamRow fresh = rig.store.team(TEAM);
            assertThat(fresh.deleted()).isFalse();
            assertThat(fresh.templateVersion()).isEqualTo(1);
            assertThat(fresh.deletedRanges()).isEmpty();
        } finally {
            for (String t : OnCallRoutineStore.PURGE_EXTRA_TABLES) jdbc.update("DELETE FROM " + t);
        }
    }

    @Test
    @DisplayName("kalıcı silme onayı: baş / son boşluk ve Türkçe büyük / küçük harf (İ / ı) önemsiz; boş, eksik ya da başka ad reddedilir")
    void purgeNameRule() {
        assertThat(OnCallRoutineService.purgeNameMatches("  ÖDEME SİSTEMLERİ ", "Ödeme Sistemleri")).isTrue();
        assertThat(OnCallRoutineService.purgeNameMatches("istanbul", "İSTANBUL")).isTrue();
        assertThat(OnCallRoutineService.purgeNameMatches("Ödeme", "Ödeme Sistemleri")).isFalse();
        assertThat(OnCallRoutineService.purgeNameMatches("", "")).isFalse();
        assertThat(OnCallRoutineService.purgeNameMatches(null, "Ödeme")).isFalse();
        assertThat(OnCallRoutineService.purgeNameMatches(42, "42")).isFalse();
        assertThat(OnCallRoutineService.purgeNameMatches("Odeme Sistemleri", "Ödeme Sistemleri")).isFalse();
    }

    // ── Çok pod ──────────────────────────────────────────────────────────────────────────────

    <T> List<T> race(Supplier<T> body) throws Exception {
        CyclicBarrier gate = new CyclicBarrier(2);
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            List<Future<T>> f = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                f.add(ex.submit(() -> {
                    gate.await(10, TimeUnit.SECONDS);
                    return body.get();
                }));
            }
            List<T> out = new ArrayList<>();
            for (Future<T> x : f) out.add(x.get(30, TimeUnit.SECONDS));
            return out;
        } finally {
            ex.shutdownNow();
        }
    }

    @Test
    @DisplayName("iki pod aynı anda siler → tek değişiklik, tek olay; aynı anda geri getirir → tek değişiklik, tek aralık")
    void concurrentDeleteAndRestore() throws Exception {
        configureMonday();
        rig.at(TUE_1000);
        List<DeleteResult> del = race(() -> rig.svc.deleteRoutine(TEAM, A));
        assertThat(del).filteredOn(DeleteResult::changed).hasSize(1);
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ROUTINE_DELETE)).isEqualTo(1);
        rig.at(THU_0930);
        List<DeleteResult> res = race(() -> rig.svc.restoreRoutine(TEAM, B));
        assertThat(res).filteredOn(DeleteResult::changed).hasSize(1);
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_ROUTINE_RESTORE)).isEqualTo(1);
        assertThat(rig.store.team(TEAM).deletedRanges()).hasSize(1);
    }

    @Test
    @DisplayName("eski satır (silinme sütunları NULL) silinmemiş sayılır")
    void legacyRowIsNotDeleted() {
        configureMonday();
        jdbc.update("UPDATE oncall_routine_teams SET deleted_at = NULL, deleted_ranges = NULL, restored_at = NULL WHERE team_id = ?",
                TEAM);
        TeamRow row = rig.store.team(TEAM);
        assertThat(row.deleted()).isFalse();
        assertThat(row.deletedRanges()).isEmpty();
        assertThat(row.inDeletedSpan(THU)).isFalse();
        assertThat(rig.store.enabledTeams(10)).hasSize(1);
    }
}
