package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.EscalationService;
import com.sitemonitor.service.NotificationGroupService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.WebhookService;
import com.sitemonitor.service.oncall.OnCallRotation;
import com.sitemonitor.service.oncall.OnCallService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Perms;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Responsible;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.NoticeRow;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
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
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Nöbet rutini paket N-C (2026-12-24) — GERÇEK SQL (H2, PostgreSQL kipi): vardiya sorumlusu önceliği (GÜN &gt; VARDİYA &gt;
 * HAFTA &gt; vardiya başındaki nöbetçi), vardiya devir notu, görev ataması, vardiya hatırlatması (iki pod → tek push), Teams /
 * Slack gün özeti (kanal durumları, tek iz) ve "gün tamamlanmadı" yönetici e-postası (claim, bayat SENDING, bakım).
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineShiftsH2Test {

    static final LocalDate THU = LocalDate.parse("2026-11-26");
    static final LocalDate WED = LocalDate.parse("2026-11-25");
    static final String GROUP_URL = "https://contoso.webhook.office.com/webhookb2/abc123secret";

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;
    @Autowired NotificationLogRepository logs;

    OnCallRoutineTestRig rig;
    final OnCallService onCall = mock(OnCallService.class);
    final EscalationService escalation = mock(EscalationService.class);
    final EmailNotificationService email = mock(EmailNotificationService.class);
    final UserPushService push = mock(UserPushService.class);
    final SystemMaintenanceService maintenance = mock(SystemMaintenanceService.class);
    final NotificationGroupService groups = mock(NotificationGroupService.class);
    final WebhookService webhooks = mock(WebhookService.class);
    final AtomicInteger mails = new AtomicInteger();
    final List<String> mailTo = new ArrayList<>();
    final List<String> mailHtml = new ArrayList<>();

    @BeforeEach
    void setUp() {
        rig = new OnCallRoutineTestRig(jdbc, txm);
        clean();
        OnCallRotation.Config cfg = new OnCallRotation.Config(true, 7, LocalDateTime.parse("2026-11-23T08:00"), List.of(10L, 11L));
        when(onCall.rotationConfig(TEAM)).thenReturn(java.util.Optional.of(cfg));
        when(onCall.rotationConfigs(any())).thenReturn(Map.of(TEAM, cfg));
        when(onCall.slotsAt(any())).thenAnswer(i -> {
            Map<Long, OnCallService.OnCallPerson> out = new LinkedHashMap<>();
            Map<Long, Instant> in = i.getArgument(0);
            for (Map.Entry<Long, Instant> e : in.entrySet()) out.put(e.getKey(), personAt(e.getValue()));
            return out;
        });
        when(onCall.slotsOfTeamAt(eq(TEAM), any())).thenAnswer(i -> {
            Map<Instant, OnCallService.OnCallPerson> out = new LinkedHashMap<>();
            Collection<Instant> in = i.getArgument(1);
            for (Instant at : in) out.put(at, personAt(at));
            return out;
        });
        rig.svc.onCall = onCall;
        rig.person(21L, "N21", "Zeynep Kaya", true, true);
        rig.person(22L, "N22", "Ali Veli", true, true);
        rig.person(23L, "N23", "Ayşe Yıldız", true, true);
        rig.person(30L, "N30", "Müdür Kişi", true, false);
        rig.person(31L, "N31", "Lider Kişi", true, false);
        rig.person(40L, "N40", "Başka Takım", true, false);
        when(email.getEmailFrom()).thenReturn("noreply@example.com");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), eq(false), any())).thenAnswer(i -> {
            mails.incrementAndGet();
            synchronized (mailTo) {
                mailTo.add(((String[]) i.getArgument(0))[0]);
                mailHtml.add(i.getArgument(3));
            }
            return "SENT";
        });
        when(push.messageCharLimit()).thenReturn(200);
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

    /** İstanbul 16:00 öncesi Kişi A (10), sonrası Kişi B (11). */
    static OnCallService.OnCallPerson personAt(Instant at) {
        int hour = LocalTime.ofInstant(at, OnCallRoutineCodes.TZ).getHour();
        return hour < 16
                ? new OnCallService.OnCallPerson(TEAM, 10L, "N10", "Kişi A", "n10@example.com", true, false, null)
                : new OnCallService.OnCallPerson(TEAM, 11L, "N11", "Kişi B", "n11@example.com", true, false, null);
    }

    static Map<String, Object> shiftTemplate(Long defaultAssignee) {
        Map<String, Object> d3 = new LinkedHashMap<>();
        d3.put("id", "d3");
        d3.put("title", "Sertifika uyarıları");
        if (defaultAssignee != null) d3.put("assignee_user_id", defaultAssignee);
        return Map.of(
                "shifts", List.of(
                        Map.of("id", "sabah", "name", "Sabah", "start", "08:00", "end", "16:00"),
                        Map.of("id", "aksam", "name", "Akşam", "start", "16:00", "end", "23:30")),
                "sections", List.of(Map.of("id", "s1", "title", "Kontroller", "tasks", List.of(
                        Map.of("id", "d1", "title", "Kuyruklar", "shift_id", "sabah"),
                        Map.of("id", "d2", "title", "Yedek işleri", "shift_id", "aksam"),
                        d3))));
    }

    TeamCtx shiftedThursday() {
        rig.at(MON_0900);
        rig.saveTemplate(shiftTemplate(null));
        rig.at(THU_0930);
        return rig.ctx();
    }

    OnCallRoutineNotifier notifier(Instant now) {
        OnCallRoutineNotifier n = new OnCallRoutineNotifier(rig.store, rig.svc, rig.teams, rig.users, logs);
        n.escalation = escalation;
        n.email = email;
        n.push = push;
        n.systemMaintenance = maintenance;
        n.notificationGroups = groups;
        n.webhookService = webhooks;
        n.clock = Clock.fixed(now, ZoneOffset.UTC);
        return n;
    }

    List<NotificationLog> ourLogs(String trigger) {
        return logs.findAll().stream().filter(l -> trigger.equals(l.getTrigger())).toList();
    }

    static String codeOf(Throwable e) {
        try {
            return String.valueOf(e.getClass().getMethod("getCode").invoke(e));
        } catch (ReflectiveOperationException x) {
            return e.getClass().getSimpleName();
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> itemOf(Map<String, Object> day, String taskId) {
        for (Map<String, Object> g : (List<Map<String, Object>>) day.get("groups")) {
            for (Map<String, Object> s : (List<Map<String, Object>>) g.get("sections")) {
                for (Map<String, Object> i : (List<Map<String, Object>>) s.get("items")) {
                    if (taskId.equals(i.get("task_id"))) return i;
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> shiftOf(Map<String, Object> day, String id) {
        for (Map<String, Object> s : (List<Map<String, Object>>) day.get("shifts")) {
            if (id.equals(s.get("id"))) return s;
        }
        return null;
    }

    void enable(String key) {
        rig.svc.saveSettings(TEAM, rig.store.team(TEAM).settingsVersion(), Map.of(key, true), A);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Sorumlu önceliği
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("vardiya sorumlusu: çizelge → VARDİYA devralması → HAFTA devralması → takımdan ayrılan yok sayılır → GÜN hepsini ezer")
    void responsiblePrecedence() {
        TeamCtx c = shiftedThursday();
        Map<String, Responsible> r = rig.svc.shiftResponsibles(c, THU);
        assertThat(r.keySet()).containsExactly("sabah", "aksam");
        assertThat(r.get("sabah").userId()).isEqualTo(10L);
        assertThat(r.get("sabah").source()).isEqualTo(OnCallRoutineCodes.RESP_SCHEDULE);
        assertThat(r.get("aksam").userId()).isEqualTo(11L);

        rig.svc.assign(c, OnCallRoutineCodes.SCOPE_SHIFT, OnCallRoutineCodes.shiftKey(THU, "aksam"), THU, 21L, "Zeynep Kaya", null, A);
        r = rig.svc.shiftResponsibles(c, THU);
        assertThat(r.get("aksam").userId()).isEqualTo(21L);
        assertThat(r.get("aksam").source()).isEqualTo(OnCallRoutineCodes.RESP_TAKEOVER_SHIFT);
        assertThat(r.get("sabah").userId()).isEqualTo(10L);
        assertThat(rig.svc.responsible(c, THU).userId()).as("gün sorumlusu vardiya devralmasından etkilenmez").isEqualTo(10L);

        rig.svc.assign(c, OnCallRoutineCodes.SCOPE_WEEK, c.period(THU).key().toString(), THU, 22L, "Ali Veli", null, A);
        r = rig.svc.shiftResponsibles(c, THU);
        assertThat(r.get("sabah").userId()).isEqualTo(22L);
        assertThat(r.get("sabah").source()).isEqualTo(OnCallRoutineCodes.RESP_TAKEOVER_WEEK);
        assertThat(r.get("aksam").userId()).as("vardiya devralması haftayı ezer").isEqualTo(21L);

        rig.members.put(21L, false);   // Zeynep takımdan ayrıldı → hafta devralmasına düşülür
        r = rig.svc.shiftResponsibles(c, THU);
        assertThat(r.get("aksam").userId()).isEqualTo(22L);
        assertThat(r.get("aksam").ignored()).isNotNull();
        assertThat(r.get("aksam").ignored().userId()).isEqualTo(21L);

        rig.members.put(21L, true);
        rig.svc.assign(c, OnCallRoutineCodes.SCOPE_DAY, THU.toString(), THU, 23L, "Ayşe Yıldız", null, A);
        r = rig.svc.shiftResponsibles(c, THU);
        assertThat(r.get("sabah").userId()).isEqualTo(23L);
        assertThat(r.get("aksam").userId()).isEqualTo(23L);
        assertThat(r.get("aksam").source()).isEqualTo(OnCallRoutineCodes.RESP_TAKEOVER_DAY);
    }

    @Test
    @DisplayName("vardiyasız şablon: vardiya sorumlusu yok, gün sayfasında shifts alanı yazılmaz")
    void noShiftsNoBlock() {
        rig.at(MON_0900);
        rig.saveTemplate(OnCallRoutineTestRig.template());
        rig.at(THU_0930);
        TeamCtx c = rig.ctx();
        assertThat(rig.svc.shiftResponsibles(c, THU)).isEmpty();
        Map<String, Object> day = rig.svc.day(c, new Perms(true, true, false, true, 10L, (a, b) -> false), THU);
        assertThat(day).doesNotContainKey("shifts");
        // 2026-12-25 inceleme: vardiyasız / atamasız şablonda öğeye shift_id ve assignee anahtarı hiç yazılmaz
        assertThat(itemOf(day, "d1")).isNotNull().doesNotContainKeys("shift_id", "assignee");
        assertThat(itemOf(day, "opt")).isNotNull().doesNotContainKeys("shift_id", "assignee");
    }

    @Test
    @DisplayName("vardiyalı ama atamasız şablon: shift_id yazılır, assignee anahtarı yazılmaz; günlük atama gelince yazılır")
    void shiftedWithoutAssignmentKeys() {
        TeamCtx c = shiftedThursday();
        Perms pa = new Perms(true, true, false, true, 10L, (a, b) -> false);
        Map<String, Object> day = rig.svc.day(c, pa, THU);
        assertThat(itemOf(day, "d1")).containsEntry("shift_id", "sabah").doesNotContainKey("assignee");
        assertThat(itemOf(day, "d3")).containsKey("shift_id").doesNotContainKey("assignee");
        assertThat(itemOf(day, "d3").get("shift_id")).isNull();
        assertThat(rig.svc.assignTask(c, THU, "d1", "DAY", "2026-11-26", 21L, "Zeynep Kaya", A)).isTrue();
        day = rig.svc.day(rig.ctx(), pa, THU);
        assertThat(itemOf(day, "d3")).containsKey("assignee");
        assertThat(itemOf(day, "d3").get("assignee")).isNull();
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Vardiya devir notu
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("devir notu: yalnız vardiya sorumlusu ya da yönetici yazar; aynı metin değişiklik değil; eski sürüm 409; sonraki vardiya görür")
    void shiftNote() {
        TeamCtx c = shiftedThursday();
        Perms pa = new Perms(true, true, false, true, 10L, (a, b) -> false);
        Perms pb = new Perms(true, true, false, true, 11L, (a, b) -> false);
        Perms mgr = new Perms(true, true, true, false, 99L, (a, b) -> false);

        OnCallRoutineService.NoteResult r = rig.svc.saveShiftNote(c, pa, THU, "sabah", "Kuyruk 3 yavaş, izleniyor.", 0, A);
        assertThat(r.changed()).isTrue();
        int v = ((Number) r.current().get("note_version")).intValue();
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_SHIFT_NOTE)).isEqualTo(1);

        assertThat(rig.svc.saveShiftNote(c, pa, THU, "sabah", "Kuyruk 3 yavaş, izleniyor.", 0, A).changed())
                .as("aynı metin eski sürümle de değişiklik sayılmaz").isFalse();
        assertThatThrownBy(() -> rig.svc.saveShiftNote(c, pa, THU, "sabah", "başka metin", v - 1, A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("NOTE_CHANGED"));
        assertThatThrownBy(() -> rig.svc.saveShiftNote(c, pb, THU, "sabah", "B yazamaz", v, B))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("SHIFT_NOTE_NOT_ALLOWED"));
        assertThat(rig.svc.saveShiftNote(c, pb, THU, "aksam", "Akşam devri", 0, B).changed()).isTrue();
        assertThat(rig.svc.saveShiftNote(c, mgr, THU, "sabah", "Yönetici ekledi", v, A).changed()).isTrue();
        assertThatThrownBy(() -> rig.svc.saveShiftNote(c, pa, THU, "gece", "yok", 0, A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("SHIFT_NOT_FOUND"));

        Map<String, Object> day = rig.svc.day(c, pb, THU);
        Map<String, Object> sabah = shiftOf(day, "sabah");
        Map<String, Object> aksam = shiftOf(day, "aksam");
        assertThat(sabah.get("can_write_note")).isEqualTo(false);
        assertThat(aksam.get("can_write_note")).isEqualTo(true);
        assertThat(sabah.get("previous_note")).as("dünün akşam notu yok").isNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> prev = (Map<String, Object>) aksam.get("previous_note");
        assertThat(prev.get("note")).isEqualTo("Yönetici ekledi");
        assertThat(prev.get("shift_id")).isEqualTo("sabah");
        assertThat(sabah.get("total")).isEqualTo(1);
        assertThat(sabah.get("pending")).isEqualTo(1);
    }

    @Test
    @DisplayName("takım silinince vardiya notları da silinir (geri alınan işlemde kalır)")
    void shiftNoteDeletedWithTeam() {
        TeamCtx c = shiftedThursday();
        Perms mgr = new Perms(true, true, true, false, 99L, (a, b) -> false);
        assertThat(rig.svc.saveShiftNote(c, mgr, THU, "sabah", "Devir", 0, A).changed()).isTrue();
        org.springframework.transaction.support.TransactionTemplate tt = new org.springframework.transaction.support.TransactionTemplate(txm);
        tt.executeWithoutResult(st -> {
            rig.svc.deleteForTeam(TEAM);
            st.setRollbackOnly();
        });
        assertThat(rig.count("oncall_routine_shift_notes")).isPositive();
        tt.executeWithoutResult(st -> rig.svc.deleteForTeam(TEAM));
        assertThat(rig.count("oncall_routine_shift_notes")).isZero();
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Görev ataması
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("atama: şablon varsayılanı yalnız takım üyesi; günlük atama / kimse / şablona dön; işaret engellenmez; kişinin listesi")
    void taskAssignment() {
        rig.at(MON_0900);
        assertThatThrownBy(() -> rig.saveTemplate(shiftTemplate(40L)))
                .satisfies(e -> assertThat(((com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException) e)
                        .getFields().keySet()).containsExactly("template.s1.d3.assignee_user_id"));
        rig.saveTemplate(shiftTemplate(11L));
        rig.at(THU_0930);
        TeamCtx c = rig.ctx();
        Perms pb = new Perms(true, true, false, true, 11L, (a, b) -> false);

        @SuppressWarnings("unchecked")
        Map<String, Object> d3 = (Map<String, Object>) itemOf(rig.svc.day(c, pb, THU), "d3").get("assignee");
        assertThat(d3.get("source")).isEqualTo(OnCallRoutineCodes.ASSIGNEE_TEMPLATE);
        assertThat(d3.get("is_me")).isEqualTo(true);
        assertThat(d3.get("member")).isEqualTo(true);
        assertThat(itemOf(rig.svc.day(c, pb, THU), "d1").get("shift_id")).isEqualTo("sabah");
        assertThat(itemOf(rig.svc.day(c, pb, THU), "d1").get("assignee")).isNull();

        assertThat(rig.svc.assignTask(c, THU, "d1", "DAY", "2026-11-26", 21L, "Zeynep Kaya", A)).isTrue();
        assertThat(rig.svc.assignTask(c, THU, "d1", "DAY", "2026-11-26", 21L, "Zeynep Kaya", A)).as("aynı atama").isFalse();
        assertThat(rig.countEvents(OnCallRoutineCodes.EV_TASK_ASSIGN)).isEqualTo(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> d1 = (Map<String, Object>) itemOf(rig.svc.day(c, pb, THU), "d1").get("assignee");
        assertThat(d1.get("source")).isEqualTo(OnCallRoutineCodes.ASSIGNEE_DAY);
        assertThat(d1.get("name")).isEqualTo("Zeynep Kaya");
        assertThat(d1.get("is_me")).isEqualTo(false);

        assertThat(rig.svc.assignTask(c, THU, "d3", "DAY", "2026-11-26", OnCallRoutineCodes.ASSIGNEE_NOBODY, null, A)).isTrue();
        assertThat(itemOf(rig.svc.day(c, pb, THU), "d3").get("assignee")).as("kimseye atanmadı").isNull();
        assertThat(rig.svc.assignedTasksFor(11L, List.of(TEAM), 10)).as("varsayılan kaldırıldı").isEmpty();
        assertThat(rig.svc.assignTask(c, THU, "d3", "DAY", "2026-11-26", null, null, A)).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, Object> back = (Map<String, Object>) itemOf(rig.svc.day(c, pb, THU), "d3").get("assignee");
        assertThat(back.get("source")).isEqualTo(OnCallRoutineCodes.ASSIGNEE_TEMPLATE);

        List<OnCallRoutineService.AssignedRow> mine = rig.svc.assignedTasksFor(11L, List.of(TEAM), 10);
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).count()).isEqualTo(1);
        assertThat(rig.svc.assignedTasksFor(21L, List.of(TEAM), 10).get(0).count()).isEqualTo(1);

        // atama işareti engellemez: d1 Zeynep'te, Kişi A işaretler
        rig.svc.applyState(c, THU, "d1", "DAY", "2026-11-26", "DONE", null, null, A, true);
        assertThat(rig.svc.assignedTasksFor(21L, List.of(TEAM), 10)).as("işaretlenen görev listeden düşer").isEmpty();

        rig.svc.applyState(c, THU, "d2", "DAY", "2026-11-26", "DONE", null, null, A, true);
        rig.svc.applyState(c, THU, "d3", "DAY", "2026-11-26", "DONE", null, null, A, true);
        rig.svc.completeDay(c, THU, rig.store.day(TEAM, "2026-11-26").version(), null, null, A);
        assertThatThrownBy(() -> rig.svc.assignTask(c, THU, "d1", "DAY", "2026-11-26", 22L, "Ali Veli", A))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("DAY_COMPLETED"));
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Vardiya hatırlatması
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("vardiya hatırlatması: bitişten 30 dk önce vardiya sorumlusuna; iki pod → tek push; gün hatırlatması yalnız bağsız görevleri sayar")
    @SuppressWarnings("unchecked")
    void shiftReminderTwoPods() throws Exception {
        TeamCtx c = shiftedThursday();
        Instant now = Instant.parse("2026-11-26T12:31:00Z");   // 15:31 İstanbul (sabah vardiyası bitişi 16:00)
        rig.at(now);
        CyclicBarrier gate = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> fs = new ArrayList<>();
            for (int k = 0; k < 2; k++) {
                OnCallRoutineNotifier n = notifier(now);
                fs.add(pool.submit(() -> {
                    gate.await(10, TimeUnit.SECONDS);
                    return n.reminders(c, now);
                }));
            }
            int total = 0;
            for (Future<Integer> f : fs) total += f.get(30, TimeUnit.SECONDS);
            assertThat(total).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        ArgumentCaptor<List<UserPushService.DirectRecipient>> who = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<UserPushService.LocalizedText> text = ArgumentCaptor.forClass(UserPushService.LocalizedText.class);
        verify(push, times(1)).enqueueDirectLocalized(who.capture(), eq(TEAM), eq(OnCallRoutineCodes.TRIGGER_REMINDER),
                anyString(), anyString(), anyString(), text.capture(), eq("or-shift:7:2026-11-26~sabah"));
        assertThat(who.getValue()).extracting(UserPushService.DirectRecipient::username).containsExactly("N10");
        assertThat(text.getValue().tr()).isEqualTo("Ödeme Sistemleri - 08:00-16:00 vardiyasında 1 görev bekliyor");
        NoticeRow nr = rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_SHIFT_REMINDER, "2026-11-26~sabah");
        assertThat(nr.status()).isEqualTo(OnCallRoutineCodes.N_SENT);
        assertThat(notifier(now).reminders(c, now)).as("aynı yuva tekrar gönderilmez").isZero();

        // 16:31 İstanbul — gün hatırlatması (16:30) yalnız vardiyaya bağlı OLMAYAN d3'ü sayar
        Instant later = Instant.parse("2026-11-26T13:31:00Z");
        rig.at(later);
        assertThat(notifier(later).reminders(rig.ctx(), later)).isEqualTo(1);
        verify(push).enqueueDirectLocalized(anyList(), eq(TEAM), eq(OnCallRoutineCodes.TRIGGER_REMINDER), anyString(),
                anyString(), anyString(), text.capture(), eq("or-rem:7:2026-11-26:1630"));
        assertThat(text.getValue().tr()).contains("nöbet rutininde 1 görev bekliyor");
    }

    @Test
    @DisplayName("vardiya hatırlatması: görevler bitmişse gönderilmez; bakımda claim yazılmaz")
    void shiftReminderNothingPendingOrMuted() {
        TeamCtx c = shiftedThursday();
        Instant now = Instant.parse("2026-11-26T12:31:00Z");
        rig.at(now);
        when(maintenance.notificationsMuted()).thenReturn(true);
        assertThat(notifier(now).reminders(c, now)).isZero();
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_SHIFT_REMINDER, "2026-11-26~sabah")).isNull();
        when(maintenance.notificationsMuted()).thenReturn(false);
        rig.svc.applyState(c, THU, "d1", "DAY", "2026-11-26", "DONE", null, null, A, true);
        assertThat(notifier(now).reminders(rig.ctx(), now)).isZero();
        verify(push, never()).enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString());
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Teams / Slack gün özeti
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    TeamCtx completedShiftedThursday() {
        TeamCtx c = shiftedThursday();
        for (String t : List.of("d1", "d2", "d3")) rig.svc.applyState(c, THU, t, "DAY", "2026-11-26", "DONE", null, null, A, true);
        rig.svc.completeDay(c, THU, rig.store.day(TEAM, "2026-11-26").version(), null, null, A);
        return c;
    }

    @Test
    @DisplayName("gün özeti varsayılan KAPALI: kanal okunmaz, gönderi yok")
    void daySummaryOffByDefault() {
        completedShiftedThursday();
        Instant now = THU_0930.plus(Duration.ofMinutes(1));
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isZero();
        verify(groups, never()).webhookFor(anyLong(), any());
        verify(webhooks, never()).send(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("gün özeti: kanala bir kez; iki pod → tek gönderi; durum günlüğe dürüstçe (202 ACCEPTED)")
    void daySummaryOnceAndAccepted() throws Exception {
        completedShiftedThursday();
        enable("channel_summary");
        when(groups.webhookFor(eq(TEAM), isNull()))
                .thenReturn(new NotificationGroupService.GroupWebhook(5L, "Ödeme Kanal", TEAM, GROUP_URL, "TEAMS", List.of()));
        when(webhooks.send(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(WebhookService.STATUS_ACCEPTED);
        Instant now = THU_0930.plus(Duration.ofMinutes(1));
        TeamCtx c = rig.ctx();
        CyclicBarrier gate = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> fs = new ArrayList<>();
            for (int k = 0; k < 2; k++) {
                OnCallRoutineNotifier n = notifier(now);
                fs.add(pool.submit(() -> {
                    gate.await(10, TimeUnit.SECONDS);
                    return n.dayNotices(c, now);
                }));
            }
            int total = 0;
            for (Future<Integer> f : fs) total += f.get(30, TimeUnit.SECONDS);
            assertThat(total).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(webhooks, times(1)).send(eq("TEAMS"), eq(GROUP_URL), anyString(), body.capture(), eq("INFO"));
        assertThat(body.getValue()).contains("3/3 görev tamamlandı").contains("0 açık sorun");
        List<NotificationLog> l = ourLogs(OnCallRoutineCodes.TRIGGER_SUMMARY);
        assertThat(l).hasSize(1);
        assertThat(l.get(0).getRecipientName()).isEqualTo(EscalationService.GROUP_WEBHOOK_NAME_PREFIX + "Ödeme Kanal");
        assertThat(l.get(0).getWebhookStatus()).startsWith("ACCEPTED");
        assertThat(l.get(0).getEmailStatus()).isEqualTo("SKIPPED");
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_DAY_SUMMARY, "2026-11-26").status())
                .isEqualTo(OnCallRoutineCodes.N_SENT);
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).as("ikinci tur yeniden göndermez").isZero();
        verify(webhooks, times(1)).send(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("gün özeti: kanal yok → SKIPPED + tek iz; gönderim hatası → FAILED, adres maskeli")
    void daySummaryNoChannelAndFailure() {
        completedShiftedThursday();
        enable("channel_summary");
        Instant now = THU_0930.plus(Duration.ofMinutes(1));
        when(groups.webhookFor(eq(TEAM), isNull())).thenReturn(null);
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isEqualTo(1);
        NoticeRow nr = rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_DAY_SUMMARY, "2026-11-26");
        assertThat(nr.status()).isEqualTo(OnCallRoutineCodes.N_SKIPPED);
        assertThat(nr.reason()).isEqualTo("NO_CHANNEL");
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_SUMMARY)).hasSize(1);
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isZero();
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_SUMMARY)).hasSize(1);

        clean();
        completedShiftedThursday();
        enable("channel_summary");
        when(groups.webhookFor(eq(TEAM), isNull()))
                .thenReturn(new NotificationGroupService.GroupWebhook(5L, "Ödeme Kanal", TEAM, GROUP_URL, "TEAMS", List.of()));
        when(webhooks.send(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("POST " + GROUP_URL + " 500"));
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isEqualTo(1);
        NoticeRow failed = rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_DAY_SUMMARY, "2026-11-26");
        assertThat(failed.status()).isEqualTo(OnCallRoutineCodes.N_FAILED);
        List<NotificationLog> l = ourLogs(OnCallRoutineCodes.TRIGGER_SUMMARY);
        assertThat(l).hasSize(1);
        assertThat(l.get(0).getWebhookStatus()).startsWith("FAILED: ").doesNotContain("abc123secret");
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yönetici bildirimi
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Salı kaydedilmiş vardiyalı şablon; Çarşamba hiç işaretlenmeden Perşembe 09:30'da MISSED kapanır. */
    TeamCtx missedWednesday() {
        rig.at(Instant.parse("2026-11-24T06:00:00Z"));
        rig.saveTemplate(shiftTemplate(null));
        rig.at(THU_0930);
        TeamCtx c = rig.ctx();
        assertThat(rig.svc.closeDay(c, WED)).isTrue();
        assertThat(rig.store.day(TEAM, WED.toString()).status()).isEqualTo(OnCallRoutineCodes.DAY_MISSED);
        return c;
    }

    @Test
    @DisplayName("yönetici bildirimi: kaçırılan görevler vardiya vardiya, yöneticiye bir kez; pasif yönetici → lider")
    void managerNoticeOnce() {
        missedWednesday();
        enable("manager_notice");
        Team t = rig.teamRows.get(TEAM);
        t.setManagerId(30L);
        t.setLeaderId(31L);
        Instant now = THU_0930.plus(Duration.ofMinutes(1));
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isEqualTo(1);
        assertThat(mails.get()).isEqualTo(1);
        assertThat(mailTo).containsExactly("n30@example.com");
        assertThat(mailHtml.get(0)).contains("Kuyruklar").contains("Sabah (08:00–16:00)").contains("Akşam (16:00–23:30)")
                .contains("Bütün gün").contains("Kişi A").contains("Kişi B");
        List<NotificationLog> l = ourLogs(OnCallRoutineCodes.TRIGGER_MANAGER);
        assertThat(l).hasSize(1);
        assertThat(l.get(0).getEmailStatus()).isEqualTo("SENT");
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_MANAGER, WED.toString()).status())
                .isEqualTo(OnCallRoutineCodes.N_SENT);
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isZero();
        assertThat(mails.get()).isEqualTo(1);

        // ikinci senaryo: yönetici pasif → lider
        clean();
        missedWednesday();
        enable("manager_notice");
        rig.people.put(30L, new Object[] {30L, "N30", "Müdür Kişi", "n30@example.com", false});
        mailTo.clear();
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isEqualTo(1);
        assertThat(mailTo).containsExactly("n31@example.com");
    }

    @Test
    @DisplayName("yönetici bildirimi: yönetici ve lider yok → SKIPPED + tek iz; varsayılan KAPALI; tamamlanan güne gitmez")
    void managerNoticeNoRecipientAndOff() {
        missedWednesday();
        Instant now = THU_0930.plus(Duration.ofMinutes(1));
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).as("kapalı").isZero();
        enable("manager_notice");
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isEqualTo(1);
        NoticeRow nr = rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_MANAGER, WED.toString());
        assertThat(nr.status()).isEqualTo(OnCallRoutineCodes.N_SKIPPED);
        assertThat(nr.reason()).isEqualTo("NO_MANAGER");
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_MANAGER)).hasSize(1);
        assertThat(mails.get()).isZero();
    }

    @Test
    @DisplayName("yönetici bildirimi: bakımda claim yok, bakım bitince gönderilir; bayat SENDING → UNKNOWN + tek iz")
    void managerNoticeMaintenanceAndStale() {
        missedWednesday();
        enable("manager_notice");
        rig.teamRows.get(TEAM).setManagerId(30L);
        Instant now = THU_0930.plus(Duration.ofMinutes(1));
        when(maintenance.notificationsMuted()).thenReturn(true);
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isZero();
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_MANAGER, WED.toString())).isNull();
        when(maintenance.notificationsMuted()).thenReturn(false);
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isEqualTo(1);
        assertThat(mails.get()).isEqualTo(1);

        // bayat SENDING: başka bir gün için yarıda kalmış claim
        String claimed = OnCallRoutineStore.ts(now);
        Long id = rig.store.claim(TEAM, OnCallRoutineCodes.NOTICE_MANAGER, "2026-11-24", OnCallRoutineCodes.N_SENDING, null, 30L,
                claimed, "pod-x");
        assertThat(id).isNotNull();
        Instant later = now.plus(Duration.ofMinutes(25));
        assertThat(notifier(later).sweepStale(later)).isEqualTo(1);
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_MANAGER, "2026-11-24").status()).isEqualTo("UNKNOWN");
        long traces = ourLogs(OnCallRoutineCodes.TRIGGER_MANAGER).stream()
                .filter(l -> l.getEmailStatus() != null && l.getEmailStatus().startsWith("FAILED: sonuç bilinmiyor")).count();
        assertThat(traces).isEqualTo(1);
        assertThat(notifier(later).sweepStale(later)).isZero();
        assertThat(ourLogs(OnCallRoutineCodes.TRIGGER_MANAGER).stream()
                .filter(l -> l.getEmailStatus() != null && l.getEmailStatus().startsWith("FAILED: sonuç bilinmiyor")).count())
                .isEqualTo(1);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Gece yarısını geçen vardiya: gün kapanışı vardiya bitişini bekler (2026-12-25 inceleme)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Perşembe 23:00 İstanbul. */
    static final Instant THU_2300 = Instant.parse("2026-11-26T20:00:00Z");
    /** Cuma 00:29 / 00:31 / 02:00 / 03:00 / 05:00 / 05:31 / 06:29 / 06:31 / 06:45 İstanbul. */
    static final Instant FRI_0029 = Instant.parse("2026-11-26T21:29:00Z");
    static final Instant FRI_0031 = Instant.parse("2026-11-26T21:31:00Z");
    static final Instant FRI_0200 = Instant.parse("2026-11-26T23:00:00Z");
    static final Instant FRI_0300 = Instant.parse("2026-11-27T00:00:00Z");
    static final Instant FRI_0500 = Instant.parse("2026-11-27T02:00:00Z");
    static final Instant FRI_0531 = Instant.parse("2026-11-27T02:31:00Z");
    static final Instant FRI_0629 = Instant.parse("2026-11-27T03:29:00Z");
    static final Instant FRI_0631 = Instant.parse("2026-11-27T03:31:00Z");
    static final Instant FRI_0645 = Instant.parse("2026-11-27T03:45:00Z");

    /** Gündüz 08:00–22:00 + gece 22:00–06:00 (gece yarısını geçer); üç zorunlu görev gece vardiyasında. */
    static Map<String, Object> nightTemplate() {
        return Map.of(
                "shifts", List.of(
                        Map.of("id", "gun", "name", "Gündüz", "start", "08:00", "end", "22:00"),
                        Map.of("id", "gece", "name", "Gece", "start", "22:00", "end", "06:00")),
                "sections", List.of(Map.of("id", "s1", "title", "Gece kontrolleri", "tasks", List.of(
                        Map.of("id", "n1", "title", "Kuyruklar", "shift_id", "gece"),
                        Map.of("id", "n2", "title", "Yedek işleri", "shift_id", "gece"),
                        Map.of("id", "n3", "title", "Toplu işler", "shift_id", "gece")))));
    }

    /** Yalnız sabah vardiyası (akşam vardiyası kaldırılmış hâli; d2 bütün güne geçer). */
    static Map<String, Object> sabahOnlyTemplate() {
        return Map.of(
                "shifts", List.of(Map.of("id", "sabah", "name", "Sabah", "start", "08:00", "end", "16:00")),
                "sections", List.of(Map.of("id", "s1", "title", "Kontroller", "tasks", List.of(
                        Map.of("id", "d1", "title", "Kuyruklar", "shift_id", "sabah"),
                        Map.of("id", "d2", "title", "Yedek işleri"),
                        Map.of("id", "d3", "title", "Sertifika uyarıları")))));
    }

    /** Rutin Perşembe başlar (önceki günler kapanış adayı değildir). */
    TeamCtx nightThursday() {
        rig.at(THU_0930);
        rig.saveTemplate(nightTemplate());
        return rig.ctx();
    }

    OnCallRoutineJob job(Instant now) {
        rig.at(now);
        OnCallRoutineJob j = new OnCallRoutineJob(rig.store, rig.svc, notifier(now));
        j.clock = Clock.fixed(now, ZoneOffset.UTC);
        return j;
    }

    OnCallRoutineJob.TickResult tick(Instant now) {
        return job(now).tick(now);
    }

    String thuStatus() {
        OnCallRoutineStore.DayRow r = rig.store.day(TEAM, THU.toString());
        return r == null ? null : r.status();
    }

    @Test
    @DisplayName("kapanış anı: vardiyasız / gece yarısından önce biten şablon D+1 00:30; gece yarısını geçen son vardiya bitiş + 30 dk")
    void dayCloseAtRule() {
        Instant fri0030 = Instant.parse("2026-11-26T21:30:00Z");
        assertThat(OnCallRoutineService.dayCloseAt(null, THU)).isEqualTo(fri0030);
        rig.at(MON_0900);
        rig.saveTemplate(OnCallRoutineTestRig.template());
        assertThat(OnCallRoutineService.dayCloseAt(rig.ctx().template(), THU)).as("vardiyasız").isEqualTo(fri0030);
        rig.saveTemplate(shiftTemplate(null));
        assertThat(OnCallRoutineService.dayCloseAt(rig.ctx().template(), THU))
                .as("akşam 23:30'da biter: +30 dk = 00:00 < 00:30").isEqualTo(fri0030);
        rig.saveTemplate(Map.of(
                "shifts", List.of(
                        Map.of("id", "sabah", "name", "Sabah", "start", "08:00", "end", "16:00"),
                        Map.of("id", "aksam", "name", "Akşam", "start", "16:00", "end", "00:10")),
                "sections", List.of(Map.of("id", "s1", "title", "Kontroller", "tasks", List.of(
                        Map.of("id", "d1", "title", "Kuyruklar", "shift_id", "aksam"))))));
        assertThat(OnCallRoutineService.dayCloseAt(rig.ctx().template(), THU))
                .as("00:10'da biten akşam: 00:40").isEqualTo(Instant.parse("2026-11-26T21:40:00Z"));
        rig.saveTemplate(nightTemplate());
        TeamCtx c = rig.ctx();
        assertThat(OnCallRoutineService.dayCloseAt(c.template(), THU)).as("06:00'da biten gece: 06:30")
                .isEqualTo(Instant.parse("2026-11-27T03:30:00Z"));
        assertThat(OnCallRoutineJob.closeAt(c, THU)).as("iş aynı yardımcıyı kullanır").isEqualTo(Instant.parse("2026-11-27T03:30:00Z"));
    }

    @Test
    @DisplayName("vardiyasız şablon: gün hâlâ D+1 00:30'da kapanır (değişmez)")
    void shiftlessStillClosesAt0030() {
        rig.at(THU_0930);
        rig.saveTemplate(OnCallRoutineTestRig.template());
        assertThat(tick(FRI_0029).closedDays()).isZero();
        assertThat(rig.store.day(TEAM, THU.toString())).isNull();
        assertThat(tick(FRI_0031).closedDays()).isEqualTo(1);
        assertThat(thuStatus()).isEqualTo(OnCallRoutineCodes.DAY_MISSED);
    }

    @Test
    @DisplayName("gece vardiyası (22:00–06:00) eksik: 00:31 ve 03:00'te kapanmaz, yönetici e-postası yok; gece işaretlenebilir; "
            + "05:30 vardiya hatırlatması gider; 06:31'de bir kez INCOMPLETE kapanır ve bir e-posta")
    void nightShiftIncompleteClosesAfterShiftEnd() {
        nightThursday();
        enable("manager_notice");
        rig.teamRows.get(TEAM).setManagerId(30L);

        assertThat(tick(FRI_0031).closedDays()).as("gece vardiyası sürüyor").isZero();
        assertThat(thuStatus()).isNotIn(OnCallRoutineCodes.DAY_MISSED, OnCallRoutineCodes.DAY_INCOMPLETE);
        assertThat(mails.get()).isZero();
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_MANAGER, THU.toString())).isNull();

        // gece vardiyası gün kapanmadan işaretleyebilir
        rig.at(FRI_0200);
        rig.svc.applyState(rig.ctx(), THU, "n1", "DAY", THU.toString(), "DONE", null, null, A, true);
        assertThat(tick(FRI_0300).closedDays()).isZero();
        assertThat(thuStatus()).isEqualTo(OnCallRoutineCodes.DAY_OPEN);
        assertThat(mails.get()).isZero();

        // 05:30 — vardiya bitişinden 30 dk önce sorumluya (Kişi B) 2 bekleyen görev
        tick(FRI_0531);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<UserPushService.DirectRecipient>> who = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<UserPushService.LocalizedText> text = ArgumentCaptor.forClass(UserPushService.LocalizedText.class);
        verify(push, times(1)).enqueueDirectLocalized(who.capture(), eq(TEAM), eq(OnCallRoutineCodes.TRIGGER_REMINDER), anyString(),
                anyString(), anyString(), text.capture(), eq("or-shift:7:2026-11-26~gece"));
        assertThat(who.getValue()).extracting(UserPushService.DirectRecipient::username).containsExactly("N11");
        assertThat(text.getValue().tr()).isEqualTo("Ödeme Sistemleri - 22:00-06:00 vardiyasında 2 görev bekliyor");
        assertThat(thuStatus()).isEqualTo(OnCallRoutineCodes.DAY_OPEN);

        assertThat(tick(FRI_0629).closedDays()).as("06:30'dan önce").isZero();
        assertThat(mails.get()).isZero();

        assertThat(tick(FRI_0631).closedDays()).isEqualTo(1);
        assertThat(thuStatus()).isEqualTo(OnCallRoutineCodes.DAY_INCOMPLETE);
        assertThat(mails.get()).isEqualTo(1);
        assertThat(mailTo).containsExactly("n30@example.com");
        assertThat(mailHtml.get(0)).contains("2 görev yapılmadı").contains("Yedek işleri").contains("Toplu işler")
                .contains("Gece (22:00–06:00)").doesNotContain(">Kuyruklar<");
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_MANAGER, THU.toString()).status())
                .isEqualTo(OnCallRoutineCodes.N_SENT);

        assertThat(tick(FRI_0645).closedDays()).as("ikinci tur yeniden kapatmaz").isZero();
        assertThat(mails.get()).isEqualTo(1);
        verify(push, times(1)).enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString());
    }

    @Test
    @DisplayName("gece vardiyası tamamlanmış: 00:31'de kanal özeti yok; 05:30'da hatırlatma yok; 06:31'de bir kez COMPLETED ve tek kanal gönderisi")
    void nightShiftAllDoneAutoCompletesAfterShiftEnd() {
        TeamCtx c = nightThursday();
        enable("channel_summary");
        when(groups.webhookFor(eq(TEAM), isNull()))
                .thenReturn(new NotificationGroupService.GroupWebhook(5L, "Ödeme Kanal", TEAM, GROUP_URL, "TEAMS", List.of()));
        when(webhooks.send(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn("SENT");
        rig.at(THU_2300);
        for (String t : List.of("n1", "n2", "n3")) rig.svc.applyState(rig.ctx(), THU, t, "DAY", THU.toString(), "DONE", null, null, A, true);

        assertThat(tick(FRI_0031).closedDays()).isZero();
        assertThat(thuStatus()).isEqualTo(OnCallRoutineCodes.DAY_OPEN);
        verify(webhooks, never()).send(anyString(), anyString(), anyString(), anyString(), anyString());

        tick(FRI_0531);
        verify(push, never()).enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString());

        assertThat(tick(FRI_0631).closedDays()).isEqualTo(1);
        assertThat(thuStatus()).isEqualTo(OnCallRoutineCodes.DAY_COMPLETED);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(webhooks, times(1)).send(eq("TEAMS"), eq(GROUP_URL), anyString(), body.capture(), eq("INFO"));
        assertThat(body.getValue()).contains("3/3 görev tamamlandı");
        assertThat(tick(FRI_0645).closedDays()).isZero();
        verify(webhooks, times(1)).send(anyString(), anyString(), anyString(), anyString(), anyString());
        assertThat(c.teamId()).isEqualTo(TEAM);
    }

    @Test
    @DisplayName("önceden kapanmış (INCOMPLETE) ya da tamamlanmış güne 05:30 vardiya hatırlatması gitmez; MISSED bekliyor sayılmaz")
    void noShiftReminderForClosedDay() {
        TeamCtx c = nightThursday();
        rig.at(FRI_0500);
        assertThat(rig.svc.closeDay(c, THU)).isTrue();   // ör. eski sürüm pod'u 00:30'da kapatmış
        assertThat(thuStatus()).isIn(OnCallRoutineCodes.DAY_MISSED, OnCallRoutineCodes.DAY_INCOMPLETE);
        rig.at(FRI_0531);
        assertThat(notifier(FRI_0531).reminders(rig.ctx(), FRI_0531)).isZero();
        verify(push, never()).enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString());
        assertThat(rig.store.notice(TEAM, OnCallRoutineCodes.NOTICE_SHIFT_REMINDER, "2026-11-26~gece")).isNull();

        // tamamlanmış gün
        clean();
        c = nightThursday();
        rig.at(THU_2300);
        for (String t : List.of("n1", "n2", "n3")) rig.svc.applyState(rig.ctx(), THU, t, "DAY", THU.toString(), "DONE", null, null, A, true);
        rig.svc.completeDay(rig.ctx(), THU, rig.store.day(TEAM, THU.toString()).version(), null, null, A);
        rig.at(FRI_0531);
        assertThat(notifier(FRI_0531).reminders(rig.ctx(), FRI_0531)).isZero();
        verify(push, never()).enqueueDirectLocalized(anyList(), anyLong(), anyString(), anyString(), anyString(), anyString(), any(),
                anyString());
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yönetici e-postası: yalnız zorunlu kaçırılanlar; günün şablon sürümü (2026-12-25 inceleme)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("yönetici e-postası: 1 zorunlu + 2 isteğe bağlı kaçırılan → toplam 1, listede 1 satır")
    void managerMailCountsRequiredOnly() {
        rig.at(Instant.parse("2026-11-24T06:00:00Z"));
        rig.saveTemplate(Map.of("sections", List.of(Map.of("id", "s1", "title", "Kontroller", "tasks", List.of(
                Map.of("id", "r1", "title", "Zorunlu kuyruk kontrolü"),
                Map.of("id", "o1", "title", "İsteğe bağlı birinci bakış", "required", false),
                Map.of("id", "o2", "title", "İsteğe bağlı ikinci bakış", "required", false))))));
        rig.at(THU_0930);
        TeamCtx c = rig.ctx();
        assertThat(rig.svc.closeDay(c, WED)).isTrue();
        assertThat(rig.store.itemsOfPeriod(TEAM, OnCallRoutineCodes.KIND_DAY, WED.toString()))
                .as("kapanış isteğe bağlıları da MISSED yazar").hasSize(3)
                .allSatisfy(r -> assertThat(r.state()).isEqualTo(OnCallRoutineCodes.MISSED));
        enable("manager_notice");
        rig.teamRows.get(TEAM).setManagerId(30L);
        Instant now = THU_0930.plus(Duration.ofMinutes(1));
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isEqualTo(1);
        assertThat(mails.get()).isEqualTo(1);
        assertThat(mailHtml.get(0)).contains("1 görev yapılmadı").contains("Gün kapandığında 1 görev")
                .contains("Zorunlu kuyruk kontrolü").doesNotContain("İsteğe bağlı birinci bakış")
                .doesNotContain("İsteğe bağlı ikinci bakış").doesNotContain("daha — Site Monitor");
    }

    @Test
    @DisplayName("yönetici e-postası günün KAPANDIĞI andaki şablonu okur: kapanıştan sonra kaldırılan vardiya adıyla görünür")
    void managerMailUsesDaysTemplateVersion() {
        missedWednesday();
        rig.saveTemplate(sabahOnlyTemplate());   // akşam vardiyası kaldırıldı, d2 bütün güne geçti
        enable("manager_notice");
        rig.teamRows.get(TEAM).setManagerId(30L);
        Instant now = THU_0930.plus(Duration.ofMinutes(1));
        assertThat(notifier(now).dayNotices(rig.ctx(), now)).isEqualTo(1);
        assertThat(mailHtml.get(0)).contains("Akşam (16:00–23:30)").contains("Sabah (08:00–16:00)").contains("Kişi B")
                .contains("Yedek işleri");
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // "Görevlerim" belleği (2026-12-25 inceleme)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("Görevlerim belleği: 30 sn içinde aynı kişi × takım kümesi yeniden hesaplanmaz; süre dolunca güncel sonuç")
    void assignedTasksMemo() {
        rig.at(MON_0900);
        rig.saveTemplate(shiftTemplate(11L));
        rig.at(THU_0930);
        TeamCtx c = rig.ctx();
        rig.svc.assignedMemoMs = OnCallRoutineService.ASSIGNED_MEMO_MS;
        assertThat(rig.svc.assignedTasksFor(11L, List.of(TEAM), 10)).hasSize(1);
        assertThat(rig.svc.assignTask(c, THU, "d3", "DAY", THU.toString(), OnCallRoutineCodes.ASSIGNEE_NOBODY, null, A)).isTrue();
        rig.at(THU_0930.plusSeconds(20));
        assertThat(rig.svc.assignedTasksFor(11L, List.of(TEAM), 10)).as("bellekten").hasSize(1);
        assertThat(rig.svc.assignedTasksFor(11L, List.of(TEAM, 999L), 10)).as("başka takım kümesi = başka anahtar").isEmpty();
        rig.at(THU_0930.plusSeconds(31));
        assertThat(rig.svc.assignedTasksFor(11L, List.of(TEAM), 10)).as("süre doldu").isEmpty();
    }
}
