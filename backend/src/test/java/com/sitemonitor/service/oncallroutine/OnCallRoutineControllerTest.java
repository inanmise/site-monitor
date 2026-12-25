package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.CodedForbiddenException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.controller.OnCallRoutineController;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/**
 * Nöbet rutini denetleyicisi (2026-11-26) — rol / kapsam matrisi gerçek servis + H2 ile: üye okur ve işaretler, USER şablon
 * düzenleyemez, TEAM_ADMIN / kapsamlı yönetici düzenler, AUDIT yalnız okur, başka takım / erişim paylaşımı / 7/24 operatörü
 * takımı GÖRMEZ (404), modül kapalı takımda üye 403 (kurum geneli görüntüleyici okur ama yazamaz), şablon boyu, devralma
 * üyelik kuralı, görsel IDOR + ETag, denetim kayıtları (değişmeyen şablon denetim yazmaz).
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineControllerTest {

    static final Long TEAM = OnCallRoutineTestRig.TEAM;
    static final LocalDate THU = LocalDate.parse("2026-11-26");

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;

    OnCallRoutineTestRig rig;
    final PermissionService ps = mock(PermissionService.class);
    final AuditService audit = mock(AuditService.class);
    OnCallRoutineController ctrl;

    static final Map<String, Set<String>> ROLE_GRANTS = Map.of(
            "ADMIN", Set.of("*"),
            "TEAM_ADMIN", Set.of("oncall_routines.read/view", "oncall_routines.work/edit", "oncall_routines.manage/edit"),
            "USER", Set.of("oncall_routines.read/view", "oncall_routines.work/edit"),
            "AUDIT", Set.of("oncall_routines.read/view"));

    static boolean allows(HttpSession s, String r, String a) {
        Set<String> g = ROLE_GRANTS.get(String.valueOf(s.getAttribute("systemRole")));
        return g != null && (g.contains("*") || g.contains(r + "/" + a));
    }

    @BeforeEach
    void setUp() {
        OnCallRoutineVisibility.setCurrent(null);
        rig = new OnCallRoutineTestRig(jdbc, txm);
        rig.clean();
        when(ps.allows(any(HttpSession.class), anyString(), anyString()))
                .thenAnswer(i -> allows(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        doAnswer(i -> {
            if (!allows(i.getArgument(0), i.getArgument(1), i.getArgument(2))) throw new SecurityException("yetki yok");
            return null;
        }).when(ps).require(any(HttpSession.class), anyString(), anyString());
        ctrl = new OnCallRoutineController(rig.svc, mock(OnCallRoutineStatsService.class), ps, audit);
    }

    @AfterEach
    void tearDown() {
        OnCallRoutineVisibility.setCurrent(null);
        rig.clean();
    }

    // ── Oturumlar ────────────────────────────────────────────────────────────────────────────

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

    static MockHttpSession global(String role) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", 1L);
        s.setAttribute("username", "admin");
        s.setAttribute("displayName", "Yönetici");
        s.setAttribute("systemRole", role);
        return s;
    }

    /** AD müdürü: takım 7'yi yönetir, kendisi takım 5'in üyesi. */
    static MockHttpSession scopedManager() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", 30L);
        s.setAttribute("username", "N30");
        s.setAttribute("displayName", "Müdür");
        s.setAttribute("systemRole", "ADMIN");
        s.setAttribute("teamId", 5L);
        s.setAttribute("memberTeamIds", List.of(5L));
        s.setAttribute("viewTeamIds", List.of(5L, TEAM));
        s.setAttribute("manageTeamIds", List.of(TEAM));
        return s;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> data(ResponseEntity<Map<String, Object>> r) {
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getBody()).containsEntry("success", true);
        return (Map<String, Object>) r.getBody().get("data");
    }

    long auditCount(String code) {
        return mockingDetails(audit).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("recordAction") && code.equals(i.getArgument(0)))
                .count();
    }

    void configure() {
        rig.saveTemplate(OnCallRoutineTestRig.template());
    }

    static Map<String, Object> templateBody(int version) {
        Map<String, Object> b = new HashMap<>();
        b.put("version", version);
        b.put("template", OnCallRoutineTestRig.template());
        return b;
    }

    static Map<String, Object> tick(String task, String state) {
        Map<String, Object> b = new HashMap<>();
        b.put("date", "2026-11-26");
        b.put("task_id", task);
        b.put("period_kind", "DAY");
        b.put("period_key", "2026-11-26");
        b.put("state", state);
        return b;
    }

    static String codeOf(Throwable e) {
        if (e instanceof CodedNotFoundException n) return n.getCode();
        if (e instanceof CodedForbiddenException f) return f.getCode();
        if (e instanceof FieldValidationException v) return v.getCode();
        return null;
    }

    // ── Okuma ────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("bugün resmî tatilse /me ve takım listesi tatil adını ve gerekçeyi (HOLIDAY) taşır; iş gününde ikisi de null")
    @SuppressWarnings("unchecked")
    void todayHolidayOnMeAndOverview() {
        configure();
        rig.at(java.time.Instant.parse("2026-11-26T07:00:00Z"));   // Perşembe 10:00
        com.sitemonitor.service.dbquery.HolidayCalendarService hol = mock(com.sitemonitor.service.dbquery.HolidayCalendarService.class);
        java.time.LocalDate thu = java.time.LocalDate.parse("2026-11-26");
        when(hol.days()).thenReturn(Set.of(thu));
        when(hol.names()).thenReturn(Map.of(thu, "Deneme Bayramı"));
        rig.svc.holidays = hol;
        try {
            MockHttpSession s = member(10L, TEAM, "USER");
            List<Map<String, Object>> me = (List<Map<String, Object>>) data(ctrl.me(s)).get("teams");
            assertThat(me).hasSize(1);
            assertThat(me.get(0)).containsEntry("workday", false).containsEntry("non_workday_reason", "HOLIDAY")
                    .containsEntry("holiday_name", "Deneme Bayramı");
            List<Map<String, Object>> teams = (List<Map<String, Object>>) data(ctrl.overview(s)).get("teams");
            Map<String, Object> today = (Map<String, Object>) teams.get(0).get("today");
            assertThat(today).containsEntry("workday", false).containsEntry("non_workday_reason", "HOLIDAY")
                    .containsEntry("holiday_name", "Deneme Bayramı");
        } finally {
            rig.svc.holidays = null;
        }
        List<Map<String, Object>> me = (List<Map<String, Object>>) data(ctrl.me(member(10L, TEAM, "USER"))).get("teams");
        assertThat(me.get(0)).containsEntry("workday", true).containsEntry("non_workday_reason", null).containsEntry("holiday_name", null);
    }

    @Test
    @DisplayName("okuma: üye, AUDIT, global ve kapsamlı yönetici okur; başka takım, paylaşım ve 7/24 operatörü 404; izinsiz rol 403")
    void readMatrix() {
        configure();
        assertThat(data(ctrl.day(TEAM, "2026-11-26", member(10, TEAM, "USER")))).containsKey("groups");
        assertThat(data(ctrl.day(TEAM, "2026-11-26", global("AUDIT")))).containsEntry("can_work", false);
        assertThat(data(ctrl.day(TEAM, "2026-11-26", global("ADMIN")))).containsEntry("can_edit_template", true);
        assertThat(data(ctrl.day(TEAM, "2026-11-26", scopedManager()))).containsEntry("can_edit_template", true);
        assertThat(data(ctrl.day(TEAM, "2026-11-26", member(10, TEAM, "USER"))))
                .containsEntry("can_work", true).containsEntry("can_edit_template", false);

        assertThatThrownBy(() -> ctrl.day(TEAM, "2026-11-26", member(40, 8L, "USER")))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TEAM_NOT_FOUND"));
        MockHttpSession grant = member(41, 8L, "USER");
        grant.setAttribute("grantViewTeamIds", List.of(TEAM));
        grant.setAttribute("grantEditTeamIds", List.of(TEAM));
        assertThatThrownBy(() -> ctrl.day(TEAM, "2026-11-26", grant))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TEAM_NOT_FOUND"));
        MockHttpSession noc = member(42, 8L, "USER");
        noc.setAttribute("nocOperator", true);
        noc.setAttribute("nocTeamIds", List.of(8L));
        assertThatThrownBy(() -> ctrl.day(TEAM, "2026-11-26", noc))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TEAM_NOT_FOUND"));
        assertThatThrownBy(() -> ctrl.day(TEAM, "2026-11-26", member(43, TEAM, "NONE"))).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> ctrl.day(TEAM, "26.11.2026", member(10, TEAM, "USER")))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("date"));
    }

    // ── Yazma ────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("işaret: üye, kapsamlı yönetici ve global yönetici yazar; AUDIT yazamaz; yanıt 'changed' taşır")
    void workMatrix() {
        configure();
        assertThat(data(ctrl.setItemState(TEAM, tick("d1", "DONE"), member(10, TEAM, "USER")))).containsEntry("changed", true);
        assertThat(data(ctrl.setItemState(TEAM, tick("d1", "DONE"), member(11, TEAM, "USER")))).containsEntry("changed", false);
        assertThat(data(ctrl.setItemState(TEAM, tick("d2", "DONE"), scopedManager()))).containsEntry("changed", true);
        assertThat(data(ctrl.setItemState(TEAM, tick("opt", "DONE"), global("ADMIN")))).containsEntry("changed", true);
        assertThatThrownBy(() -> ctrl.setItemState(TEAM, tick("d1", "PENDING"), global("AUDIT")))
                .isInstanceOf(SecurityException.class);
        assertThat(rig.store.item(TEAM, "DAY", "2026-11-26", "d1").state()).isEqualTo("DONE");
        Map<String, Object> skip = tick("d1", "SKIPPED");
        skip.put("skip_reason", "x");
        assertThatThrownBy(() -> ctrl.setItemState(TEAM, skip, member(10, TEAM, "USER")))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("skip_reason"));
    }

    @Test
    @DisplayName("şablon: USER düzenleyemez; TEAM_ADMIN ve kapsamlı yönetici düzenler; değişmeyen kayıt denetim yazmaz")
    void templateMatrixAndAudit() {
        assertThatThrownBy(() -> ctrl.saveTemplate(TEAM, templateBody(0), member(10, TEAM, "USER"), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
        assertThat(rig.store.team(TEAM)).isNull();
        Map<String, Object> d = data(ctrl.saveTemplate(TEAM, templateBody(0), member(12, TEAM, "TEAM_ADMIN"),
                new MockHttpServletRequest()));
        assertThat(d).containsEntry("template_version", 1).containsEntry("changed", true);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_TEMPLATE_SAVE)).isEqualTo(1);
        Map<String, Object> same = data(ctrl.saveTemplate(TEAM, templateBody(1), scopedManager(), new MockHttpServletRequest()));
        assertThat(same).containsEntry("changed", false);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_TEMPLATE_SAVE)).isEqualTo(1);
        Map<String, Object> bad = templateBody(1);
        bad.put("version", "1");
        assertThatThrownBy(() -> ctrl.saveTemplate(TEAM, bad, scopedManager(), new MockHttpServletRequest()))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("version"));
        assertThatThrownBy(() -> ctrl.saveTemplate(TEAM, templateBody(1), global("AUDIT"), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    @DisplayName("şablon gövdesi 512 KB'tan büyükse ayrıştırılmadan reddedilir (alan 'template'), hiçbir şey yazılmaz")
    void templateSizeCap() {
        MockHttpServletRequest big = new MockHttpServletRequest();
        big.setContent(new byte[600 * 1024]);
        assertThatThrownBy(() -> ctrl.saveTemplate(TEAM, templateBody(0), member(12, TEAM, "TEAM_ADMIN"), big))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("template"));
        assertThat(rig.store.team(TEAM)).isNull();
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_TEMPLATE_SAVE)).isZero();
    }

    @Test
    @DisplayName("modül takım için kapalıysa: üye 403 ROUTINE_MODULE_HIDDEN; global yönetici okur ama yazamaz")
    void moduleHidden() {
        configure();
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getString(eq(OnCallRoutineVisibility.KEY_TEAM_IDS), anyString())).thenReturn("8");
        OnCallRoutineVisibility.setCurrent(new OnCallRoutineVisibility(settings));
        assertThatThrownBy(() -> ctrl.day(TEAM, "2026-11-26", member(10, TEAM, "USER")))
                .isInstanceOf(CodedForbiddenException.class)
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_MODULE_HIDDEN"));
        assertThat(data(ctrl.day(TEAM, "2026-11-26", global("ADMIN")))).containsEntry("can_work", false);
        assertThatThrownBy(() -> ctrl.setItemState(TEAM, tick("d1", "DONE"), global("ADMIN")))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_MODULE_HIDDEN"));
        assertThat(rig.store.item(TEAM, "DAY", "2026-11-26", "d1")).isNull();
    }

    @Test
    @DisplayName("devralma: üye başka üyeyi sorumlu yapar (çizelge yok); üye olmayan kişi ASSIGNEE_NOT_MEMBER; denetim kaydı")
    void assignmentRules() {
        configure();
        rig.person(99L, "N99", "Dışarıdan", true, false);
        Map<String, Object> body = new HashMap<>();
        body.put("scope", "DAY");
        body.put("key", "2026-11-26");
        body.put("user_id", 11);
        @SuppressWarnings("unchecked")
        Map<String, Object> resp = (Map<String, Object>) data(ctrl.assign(TEAM, body, member(10, TEAM, "USER"),
                new MockHttpServletRequest())).get("responsible");
        assertThat(resp).containsEntry("user_id", 11L).containsEntry("source", "TAKEOVER_DAY").containsEntry("is_me", false);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_TAKEOVER)).isEqualTo(1);

        body.put("user_id", 99);
        assertThatThrownBy(() -> ctrl.assign(TEAM, body, member(10, TEAM, "USER"), new MockHttpServletRequest()))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ASSIGNEE_NOT_MEMBER"));
        body.put("user_id", 11);
        assertThatThrownBy(() -> ctrl.assign(TEAM, body, global("AUDIT"), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_TAKEOVER)).isEqualTo(1);

        Map<String, Object> cleared = data(ctrl.clearAssignment(TEAM, "DAY", "2026-11-26", member(10, TEAM, "USER"),
                new MockHttpServletRequest()));
        assertThat(cleared).containsEntry("deleted", true);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_TAKEOVER_CLEAR)).isEqualTo(1);
        Map<String, Object> again = data(ctrl.clearAssignment(TEAM, "DAY", "2026-11-26", member(10, TEAM, "USER"),
                new MockHttpServletRequest()));
        assertThat(again).containsEntry("deleted", false);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_TAKEOVER_CLEAR)).isEqualTo(1);
    }

    @Test
    @DisplayName("vardiya + görev ataması (N-C): vardiya devralması, görevi üyeye / kimseye / şablona dön, üye olmayan 400, /me sayısı, devir notu kuralları")
    @SuppressWarnings("unchecked")
    void shiftsAndTaskAssignment() {
        rig.at(OnCallRoutineTestRig.MON_0900);
        rig.saveTemplate(OnCallRoutineShiftsH2Test.shiftTemplate(11L));
        rig.at(OnCallRoutineTestRig.THU_0930);
        rig.person(99L, "N99", "Dışarıdan", true, false);
        MockHttpSession a = member(10L, TEAM, "USER");

        // vardiya devralması
        Map<String, Object> take = new HashMap<>();
        take.put("scope", "SHIFT");
        take.put("key", "2026-11-26~sabah");
        take.put("user_id", 10);
        Map<String, Object> taken = data(ctrl.assign(TEAM, take, a, new MockHttpServletRequest()));
        // `responsible` = günün sorumlusu (vardiya devralması onu değiştirmez); vardiyanınki `shift_responsible`
        assertThat(taken).containsEntry("shift_id", "sabah");
        assertThat((Map<String, Object>) taken.get("responsible")).containsEntry("source", "NONE");
        Map<String, Object> resp = (Map<String, Object>) taken.get("shift_responsible");
        assertThat(resp).containsEntry("source", "TAKEOVER_SHIFT").containsEntry("is_me", true);
        List<Map<String, Object>> shifts = (List<Map<String, Object>>) data(ctrl.day(TEAM, "2026-11-26", a)).get("shifts");
        assertThat(shifts).extracting(x -> x.get("id")).containsExactly("sabah", "aksam");
        assertThat((Map<String, Object>) shifts.get(0).get("responsible")).containsEntry("source", "TAKEOVER_SHIFT");
        assertThat(shifts.get(0)).containsEntry("can_write_note", true);
        assertThat(shifts.get(1)).containsEntry("can_write_note", false);

        // görevi üyeye ata
        Map<String, Object> asg = tick("d1", "DONE");
        asg.remove("state");
        asg.put("user_id", 11);
        Map<String, Object> out = data(ctrl.assignTask(TEAM, asg, a));
        assertThat(out).containsEntry("changed", true);
        assertThat((Map<String, Object>) ((Map<String, Object>) out.get("item")).get("assignee"))
                .containsEntry("source", "day").containsEntry("name", "Kişi B");
        Map<String, Object> me11 = data(ctrl.me(member(11L, TEAM, "USER")));
        assertThat(me11).containsEntry("assigned_total", 2);   // d1 (gün) + d3 (şablon varsayılanı)

        // üye olmayan → 400 ASSIGNEE_NOT_MEMBER, hiçbir şey yazılmaz
        asg.put("user_id", 99);
        assertThatThrownBy(() -> ctrl.assignTask(TEAM, asg, a))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ASSIGNEE_NOT_MEMBER"));

        // kimseye: atama kalkar, öğe "assignee_cleared" taşır
        Map<String, Object> nobody = tick("d3", "DONE");
        nobody.remove("state");
        nobody.put("user_id", null);
        Map<String, Object> cleared = (Map<String, Object>) data(ctrl.assignTask(TEAM, nobody, a)).get("item");
        assertThat(cleared.get("assignee")).isNull();
        assertThat(cleared).containsEntry("assignee_cleared", true);
        // şablona dön
        Map<String, Object> reset = tick("d3", "DONE");
        reset.remove("state");
        reset.put("reset", true);
        Map<String, Object> back = (Map<String, Object>) data(ctrl.assignTask(TEAM, reset, a)).get("item");
        assertThat((Map<String, Object>) back.get("assignee")).containsEntry("source", "template");
        assertThat(back).doesNotContainKey("assignee_cleared");
        // AUDIT atayamaz
        assertThatThrownBy(() -> ctrl.assignTask(TEAM, reset, global("AUDIT"))).isInstanceOf(SecurityException.class);

        // devir notu: vardiya sorumlusu yazar; bilinmeyen vardiya 404; sorumlu olmayan üye yazamaz
        Map<String, Object> note = new HashMap<>();
        note.put("note", "Kuyruk 2'de birikme var, takipte.");
        note.put("note_version", 0);
        Map<String, Object> saved = data(ctrl.saveShiftNote(TEAM, "2026-11-26", "sabah", note, a));
        assertThat(saved).containsEntry("changed", true);
        assertThatThrownBy(() -> ctrl.saveShiftNote(TEAM, "2026-11-26", "gece", note, a))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("SHIFT_NOT_FOUND"));
        assertThatThrownBy(() -> ctrl.saveShiftNote(TEAM, "2026-11-26", "aksam", note, a))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("SHIFT_NOTE_NOT_ALLOWED"));
    }

    @Test
    @DisplayName("vardiyası şablondan kaldırılan SHIFT devralması silinebilir (2026-12-25 inceleme); yeni devralma ise 404")
    void removedShiftTakeoverCanBeCleared() {
        rig.at(OnCallRoutineTestRig.MON_0900);
        rig.saveTemplate(OnCallRoutineShiftsH2Test.shiftTemplate(null));
        rig.at(OnCallRoutineTestRig.THU_0930);
        MockHttpSession a = member(10L, TEAM, "USER");
        Map<String, Object> take = new HashMap<>();
        take.put("scope", "SHIFT");
        take.put("key", "2026-11-26~aksam");
        take.put("user_id", 10);
        data(ctrl.assign(TEAM, take, a, new MockHttpServletRequest()));

        // "aksam" vardiyası şablondan kalkar
        rig.saveTemplate(OnCallRoutineShiftsH2Test.sabahOnlyTemplate());
        assertThatThrownBy(() -> ctrl.assign(TEAM, take, a, new MockHttpServletRequest()))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("SHIFT_NOT_FOUND"));

        Map<String, Object> cleared = data(ctrl.clearAssignment(TEAM, "SHIFT", "2026-11-26~aksam", a,
                new MockHttpServletRequest()));
        assertThat(cleared).containsEntry("deleted", true);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_TAKEOVER_CLEAR)).isEqualTo(1);
    }

    @Test
    @DisplayName("devralma notu: tek sınır 200 (kolon) — 201–300 karakter 400 alan 'note', hiçbir şey yazılmaz; 200 kabul, kesilmeden saklanır")
    void assignmentNoteLimit() {
        configure();
        Map<String, Object> body = new HashMap<>();
        body.put("scope", "DAY");
        body.put("key", "2026-11-26");
        body.put("user_id", 11);
        for (int len : new int[] {201, 250, 300}) {
            body.put("note", "n".repeat(len));
            assertThatThrownBy(() -> ctrl.assign(TEAM, body, member(10, TEAM, "USER"), new MockHttpServletRequest()))
                    .as("uzunluk " + len)
                    .isInstanceOf(FieldValidationException.class)
                    .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("note"));
        }
        assertThat(rig.count("oncall_routine_assignments")).isZero();
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_TAKEOVER)).isZero();
        String ok = "Ö".repeat(200);
        body.put("note", ok);
        @SuppressWarnings("unchecked")
        Map<String, Object> resp = (Map<String, Object>) data(ctrl.assign(TEAM, body, member(10, TEAM, "USER"),
                new MockHttpServletRequest())).get("responsible");
        @SuppressWarnings("unchecked")
        Map<String, Object> a = (Map<String, Object>) resp.get("assignment");
        assertThat(a).containsEntry("note", ok);
        assertThat(rig.jdbc.queryForObject("SELECT note FROM oncall_routine_assignments WHERE team_id = ?", String.class, TEAM))
                .isEqualTo(ok);
    }

    @Test
    @DisplayName("kanıt görseli (paket A): görsel kabul etmeyen göreve reddedilen HER yükleme dakika hakkını geri verir")
    void itemImageRefusedDoesNotSpendQuota() throws Exception {
        configure();
        org.springframework.mock.web.MockMultipartFile png = new org.springframework.mock.web.MockMultipartFile(
                "file", "ekran.png", "image/png", OnCallRoutineTestRig.png(20));
        Map<String, String> params = Map.of("date", THU.toString(), "task_id", "d1", "period_kind", "DAY", "period_key", THU.toString());
        MockHttpSession s = member(10, TEAM, "USER");
        for (int i = 0; i < 35; i++) {   // dakikada 30: reddedilenler sayılsaydı 31.'de 429 dönerdi (istisna değil)
            assertThatThrownBy(() -> ctrl.uploadItemImage(TEAM, png, params, s)).as("deneme " + i)
                    .isInstanceOf(RuntimeException.class);
        }
    }

    @Autowired com.sitemonitor.repository.PingMonitorRepository pingRepo;
    @Autowired com.sitemonitor.repository.CertificateInventoryRepository invRepo;

    static Map<String, Object> linkBody(int version, String kind, String type, Long id) {
        Map<String, Object> b = new HashMap<>();
        b.put("version", version);
        Map<String, Object> l = new HashMap<>();
        l.put("kind", kind);
        if (type != null) l.put("type", type);
        l.put("id", id);
        b.put("link", l);
        return b;
    }

    @Test
    @DisplayName("inceleme B11 + B8 (2026-12-11): aynı bağ tekrar gönderilince denetim satırı yazılmaz; SSL bağı envanter izni ister")
    void linkAuditOnlyOnChangeAndSslNeedsInventoryPermission() {
        configure();
        OnCallRoutineProblemLinks links = new OnCallRoutineProblemLinks(jdbc);
        org.springframework.test.util.ReflectionTestUtils.setField(ctrl, "problemLinks", links);
        rig.svc.problemLinks = links;
        com.sitemonitor.model.PingMonitor m = new com.sitemonitor.model.PingMonitor();
        m.setName("Ağ geçidi");
        m.setHost("gw.example.com");
        m.setTeamId(TEAM);
        m = pingRepo.save(m);
        com.sitemonitor.model.CertificateInventory ci = new com.sitemonitor.model.CertificateInventory();
        ci.setDomain("www.example.com");
        ci.setTeamId(TEAM);
        ci.setActive(true);
        ci.setCreatedAt("2026-11-01T00:00:00");
        ci.setUpdatedAt("2026-11-01T00:00:00");
        ci = invRepo.save(ci);
        long pid = rig.svc.createProblem(rig.ctx(), THU, "d1", "DAY", "2026-11-26", "HIGH", "Kuyruk", false,
                OnCallRoutineTestRig.A).problem().id();
        MockHttpSession s = member(10, TEAM, "USER");
        when(ps.allows(any(HttpSession.class), eq("monitoring.read"), eq("view"))).thenReturn(true);
        try {
            Map<String, Object> first = data(ctrl.linkProblem(pid, linkBody(rig.svc.problemOrThrow(pid).version(),
                    "MONITOR", "ping", m.getId()), s, new MockHttpServletRequest()));
            assertThat(first).containsEntry("changed", true);
            assertThat(auditCount(OnCallRoutineCodes.AUDIT_PROBLEM_LINK)).isEqualTo(1);
            Map<String, Object> again = data(ctrl.linkProblem(pid, linkBody(rig.svc.problemOrThrow(pid).version(),
                    "MONITOR", "ping", m.getId()), s, new MockHttpServletRequest()));
            assertThat(again).containsEntry("changed", false);
            assertThat(auditCount(OnCallRoutineCodes.AUDIT_PROBLEM_LINK)).as("değişmeyen bağ denetim yazmaz").isEqualTo(1);

            // monitoring.read var, inventory.list yok → sertifika kaydı görünmez (400 link)
            Long ciId = ci.getId();
            assertThatThrownBy(() -> ctrl.linkProblem(pid, linkBody(rig.svc.problemOrThrow(pid).version(), "MONITOR", "ssl", ciId),
                    s, new MockHttpServletRequest())).isInstanceOf(FieldValidationException.class);
            when(ps.allows(any(HttpSession.class), eq("inventory.list"), eq("view"))).thenReturn(true);
            when(ps.allows(any(HttpSession.class), eq("monitoring.read"), eq("view"))).thenReturn(false);
            Map<String, Object> ssl = data(ctrl.linkProblem(pid, linkBody(rig.svc.problemOrThrow(pid).version(), "MONITOR", "ssl", ciId),
                    s, new MockHttpServletRequest()));
            assertThat(ssl).containsEntry("changed", true);
            @SuppressWarnings("unchecked") Map<String, Object> link = (Map<String, Object>)
                    ((Map<String, Object>) ssl.get("problem")).get("link");
            assertThat(link).containsEntry("type", "ssl").containsEntry("name", "www.example.com");
        } finally {
            rig.svc.problemLinks = null;
            jdbc.update("DELETE FROM ping_monitors");
            jdbc.update("DELETE FROM certificate_inventory");
        }
    }

    @Test
    @DisplayName("görsel yükleme: doğrulamada / sınırda reddedilen deneme dakika hakkını harcamaz (inceleme #8); geçerli yükleme yine geçer")
    void uploadRefusedInValidationDoesNotSpendQuota() throws Exception {
        configure();
        var created = rig.svc.createProblem(rig.ctx(), THU, "d1", "DAY", "2026-11-26", "HIGH", "Kuyruk birikti", false,
                OnCallRoutineTestRig.A);
        long pid = created.problem().id();
        org.springframework.mock.web.MockMultipartFile notImage = new org.springframework.mock.web.MockMultipartFile(
                "file", "bozuk.png", "image/png", "bu bir görsel değil".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        MockHttpSession s = member(10, TEAM, "USER");
        for (int i = 0; i < 35; i++) {   // sınır dakikada 30: reddedilenler sayılsaydı 31.'de 429 olurdu
            assertThatThrownBy(() -> ctrl.uploadProblemImage(pid, notImage, s))
                    .as("deneme " + i).isInstanceOf(IllegalArgumentException.class);
        }
        org.springframework.mock.web.MockMultipartFile png = new org.springframework.mock.web.MockMultipartFile(
                "file", "ekran.png", "image/png", OnCallRoutineTestRig.png(20));
        ResponseEntity<Map<String, Object>> ok = ctrl.uploadProblemImage(pid, png, s);
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        // sorun başına 4 görsel sınırı: sınırda reddedilen deneme de sayılmaz
        for (int i = 0; i < 3; i++) assertThat(ctrl.uploadProblemImage(pid, png, s).getStatusCode().value()).isEqualTo(200);
        for (int i = 0; i < 30; i++) {
            assertThatThrownBy(() -> ctrl.uploadProblemImage(pid, png, s)).as("sınır " + i)
                    .isInstanceOf(com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException.class);
        }
        // 4 başarılı yükleme sayıldı; başka soruna yükleme hâlâ serbest
        var other = rig.svc.createProblem(rig.ctx(), THU, null, null, null, "LOW", "Genel bir gözlem", false,
                OnCallRoutineTestRig.A);
        assertThat(ctrl.uploadProblemImage(other.problem().id(), png, s).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("sorun görseli: hiçbir şey kaydedilmeden reddedilen HER yükleme (kilit çakışması, veritabanı hatası, silinmiş "
            + "rutin, bulunamayan sorun, okuma hatası) dakika hakkını geri verir; yalnız kaydedilen yükleme hak tüketir")
    void everyRefusedUploadGivesTheQuotaBack() throws Exception {
        configure();
        var created = rig.svc.createProblem(rig.ctx(), THU, "d1", "DAY", "2026-11-26", "HIGH", "Kuyruk birikti", false,
                OnCallRoutineTestRig.A);
        long pid = created.problem().id();
        OnCallRoutineService spy = org.mockito.Mockito.spy(rig.svc);
        java.util.concurrent.atomic.AtomicInteger kind = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(i -> {
            switch (kind.getAndIncrement() % 4) {
                case 0 -> throw new org.springframework.dao.PessimisticLockingFailureException("kilit çakışması");
                case 1 -> throw new org.springframework.dao.DataAccessResourceFailureException("veritabanı yok");
                case 2 -> throw OnCallRoutineErrors.routineDeleted();
                default -> throw OnCallRoutineErrors.problemNotFound();
            }
        }).when(spy).uploadImage(any(), any(), any(), any());
        OnCallRoutineController c2 = new OnCallRoutineController(spy, mock(OnCallRoutineStatsService.class), ps, audit);
        org.springframework.mock.web.MockMultipartFile png = new org.springframework.mock.web.MockMultipartFile(
                "file", "ekran.png", "image/png", OnCallRoutineTestRig.png(20));
        MockHttpSession s = member(10, TEAM, "USER");
        for (int i = 0; i < 40; i++) {   // sınır dakikada 30: reddedilenler sayılsaydı 31.'de 429 dönerdi
            assertThatThrownBy(() -> c2.uploadProblemImage(pid, png, s)).as("ret " + i).isInstanceOf(RuntimeException.class);
        }
        // dosya okuma hatası (IOException) da sayılmaz
        org.springframework.web.multipart.MultipartFile broken = mock(org.springframework.web.multipart.MultipartFile.class);
        when(broken.isEmpty()).thenReturn(false);
        when(broken.getSize()).thenReturn(100L);
        when(broken.getBytes()).thenThrow(new java.io.IOException("akış koptu"));
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> c2.uploadProblemImage(pid, broken, s)).isInstanceOf(java.io.IOException.class);
        }
        // Gerçekten kaydedilen yükleme sayılır: 30 kayıttan sonra 31.si 429
        org.mockito.Mockito.doCallRealMethod().when(spy).uploadImage(any(), any(), any(), any());
        jdbc.update("DELETE FROM oncall_routine_problem_images");
        for (int i = 0; i < 30; i++) {
            var p = rig.svc.createProblem(rig.ctx(), THU, null, null, null, "LOW", "Gözlem " + i, false, OnCallRoutineTestRig.A);
            assertThat(c2.uploadProblemImage(p.problem().id(), png, s).getStatusCode().value()).as("kayıt " + i).isEqualTo(200);
        }
        assertThat(c2.uploadProblemImage(pid, png, s).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    @DisplayName("sorun görseli: başka takımın görseli IMAGE_NOT_FOUND (varlık sızmaz); ETag + nosniff; If-None-Match → 304")
    void problemImageScope() {
        configure();
        var created = rig.svc.createProblem(rig.ctx(), THU, "d1", "DAY", "2026-11-26", "HIGH", "Kuyruk birikti", false,
                OnCallRoutineTestRig.A);
        long pid = created.problem().id();
        long imageId = rig.svc.uploadImage(created.problem(), OnCallRoutineTestRig.png(20), "ekran.png",
                OnCallRoutineTestRig.A).id();
        assertThatThrownBy(() -> ctrl.image(pid, imageId, null, member(40, 8L, "USER")))
                .isInstanceOf(CodedNotFoundException.class)
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("IMAGE_NOT_FOUND"));
        ResponseEntity<byte[]> ok = ctrl.image(pid, imageId, null, member(10, TEAM, "USER"));
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getBody()).isNotEmpty();
        assertThat(ok.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        String etag = ok.getHeaders().getETag();
        assertThat(etag).startsWith("\"or-img-" + imageId + "-");
        assertThat(ctrl.image(pid, imageId, etag, member(10, TEAM, "USER")).getStatusCode().value()).isEqualTo(304);
        // inceleme 2026-12-11 #9: kimlik + boyut aynı, oluşturma anı farklı (kimliği yeniden kullanan geri yükleme) → 200
        jdbc.update("UPDATE oncall_routine_problem_images SET created_at = '2027-01-01T00:00:00' WHERE id = ?", imageId);
        ResponseEntity<byte[]> restored = ctrl.image(pid, imageId, etag, member(10, TEAM, "USER"));
        assertThat(restored.getStatusCode().value()).isEqualTo(200);
        assertThat(restored.getHeaders().getETag()).isNotEqualTo(etag)
                .isEqualTo(OnCallRoutineController.imageEtag("or-img", imageId, restored.getBody().length,
                        "2027-01-01T00:00:00"));
        // görsel başka sorunun kimliğiyle istenirse yok sayılır
        var other = rig.svc.createProblem(rig.ctx(), THU, null, null, null, "LOW", "Genel", false, OnCallRoutineTestRig.A);
        assertThatThrownBy(() -> ctrl.image(other.problem().id(), imageId, null, member(10, TEAM, "USER")))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("IMAGE_NOT_FOUND"));
        assertThatThrownBy(() -> ctrl.image(pid + 1000, imageId, null, member(10, TEAM, "USER")))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("IMAGE_NOT_FOUND"));
    }

    @Test
    @DisplayName("gün tamamla: yanıt gün + ilerleme + bildirim durumu; denetim kaydı bir kez; skip_pending nesne olmalı")
    void completeDay() {
        configure();
        ctrl.setItemState(TEAM, tick("d1", "DONE"), member(10, TEAM, "USER"));
        ctrl.setItemState(TEAM, tick("d2", "DONE"), member(10, TEAM, "USER"));
        Map<String, Object> body = new HashMap<>();
        body.put("version", 0);
        Map<String, Object> d = data(ctrl.completeDay(TEAM, "2026-11-26", body, member(10, TEAM, "USER"),
                new MockHttpServletRequest()));
        assertThat(d).containsKeys("day", "progress", "notice");
        @SuppressWarnings("unchecked")
        Map<String, Object> day = (Map<String, Object>) d.get("day");
        assertThat(day).containsEntry("status", "COMPLETED");
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_DAY_COMPLETE)).isEqualTo(1);
        Map<String, Object> skip = new HashMap<>();
        skip.put("version", 1);
        skip.put("skip_pending", "neden");
        assertThatThrownBy(() -> ctrl.completeDay(TEAM, "2026-11-26", skip, member(10, TEAM, "USER"), new MockHttpServletRequest()))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("skip_pending.reason"));
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_DAY_COMPLETE)).isEqualTo(1);
        assertThatThrownBy(() -> ctrl.completeDay(TEAM, "2026-11-26", body, global("AUDIT"), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
    }

    // ── Yumuşak silme / geri getirme (2026-12-02) ────────────────────────────────────────────

    static String anyCode(Throwable e) {
        if (e instanceof com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException c) return c.getCode();
        return codeOf(e);
    }

    @Test
    @DisplayName("silme yetki matrisi: takım yöneticisi (TEAM_ADMIN, kapsamlı müdür) + global admin siler; üye (USER), AUDIT, "
            + "paylaşım ve 7/24 silemez")
    void deleteRoutineMatrix() {
        configure();
        // Üye — şablonu düzenleyebilse bile (izin yok) — 403
        assertThatThrownBy(() -> ctrl.deleteRoutine(TEAM, member(10, TEAM, "USER"), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
        // AUDIT okur, silemez
        assertThatThrownBy(() -> ctrl.deleteRoutine(TEAM, global("AUDIT"), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
        // Paylaşım (EDIT) ve 7/24 operatörü takımı hiç görmez — 404
        MockHttpSession grant = member(41, 8L, "TEAM_ADMIN");
        grant.setAttribute("grantViewTeamIds", List.of(TEAM));
        grant.setAttribute("grantEditTeamIds", List.of(TEAM));
        grant.setAttribute("grantDeleteTeamIds", List.of(TEAM));
        assertThatThrownBy(() -> ctrl.deleteRoutine(TEAM, grant, new MockHttpServletRequest()))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TEAM_NOT_FOUND"));
        MockHttpSession noc = member(42, 8L, "TEAM_ADMIN");
        noc.setAttribute("nocOperator", true);
        assertThatThrownBy(() -> ctrl.deleteRoutine(TEAM, noc, new MockHttpServletRequest()))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TEAM_NOT_FOUND"));
        assertThat(rig.store.team(TEAM).deleted()).isFalse();
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_DELETE)).isZero();

        // Kapsamlı müdür siler — tek denetim; ikinci silme değişiklik yok, denetim yok
        Map<String, Object> d = data(ctrl.deleteRoutine(TEAM, scopedManager(), new MockHttpServletRequest()));
        assertThat(d).containsEntry("changed", true).containsEntry("deleted", true);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_DELETE)).isEqualTo(1);
        assertThat(data(ctrl.deleteRoutine(TEAM, global("ADMIN"), new MockHttpServletRequest()))).containsEntry("changed", false);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_DELETE)).isEqualTo(1);

        // Geri getirme aynı kapı: üye 403, TEAM_ADMIN (takımın yöneticisi) getirir
        assertThatThrownBy(() -> ctrl.restoreRoutine(TEAM, member(10, TEAM, "USER"), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
        assertThat(data(ctrl.restoreRoutine(TEAM, member(12, TEAM, "TEAM_ADMIN"), new MockHttpServletRequest())))
                .containsEntry("changed", true).containsEntry("deleted", false);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_RESTORE)).isEqualTo(1);
    }

    @Test
    @DisplayName("silinmişken: GET'ler 200 + deleted (can_restore yalnız yöneticide), yazma uçları 409 ROUTINE_DELETED, "
            + "can_work / can_edit_template false")
    void deletedRoutineIsReadOnly() {
        configure();
        ctrl.deleteRoutine(TEAM, global("ADMIN"), new MockHttpServletRequest());
        Map<String, Object> memberDay = data(ctrl.day(TEAM, "2026-11-26", member(10, TEAM, "USER")));
        assertThat(memberDay).containsEntry("can_work", false).containsEntry("can_edit_template", false)
                .containsEntry("locked_reason", "DELETED");
        @SuppressWarnings("unchecked")
        Map<String, Object> del = (Map<String, Object>) memberDay.get("deleted");
        assertThat(del).containsEntry("can_restore", false).containsEntry("by_name", "Yönetici");
        @SuppressWarnings("unchecked")
        Map<String, Object> mgr = (Map<String, Object>) data(ctrl.day(TEAM, "2026-11-26", scopedManager())).get("deleted");
        assertThat(mgr).containsEntry("can_restore", true);
        Map<String, Object> tpl = data(ctrl.template(TEAM, scopedManager()));
        assertThat(tpl).containsEntry("can_delete", true).containsEntry("can_edit_template", false);
        assertThat(tpl.get("deleted")).isNotNull();
        assertThat(data(ctrl.template(TEAM, member(10, TEAM, "USER")))).containsEntry("can_delete", false);

        assertThatThrownBy(() -> ctrl.setItemState(TEAM, tick("d1", "DONE"), member(10, TEAM, "USER")))
                .satisfies(e -> assertThat(anyCode(e)).isEqualTo("ROUTINE_DELETED"));
        assertThatThrownBy(() -> ctrl.saveTemplate(TEAM, templateBody(1), scopedManager(), new MockHttpServletRequest()))
                .satisfies(e -> assertThat(anyCode(e)).isEqualTo("ROUTINE_DELETED"));
        Map<String, Object> settings = new HashMap<>();
        settings.put("version", 0);
        settings.put("settings", Map.of("enabled", false));
        assertThatThrownBy(() -> ctrl.saveSettings(TEAM, settings, scopedManager(), new MockHttpServletRequest()))
                .satisfies(e -> assertThat(anyCode(e)).isEqualTo("ROUTINE_DELETED"));
        assertThat(rig.store.item(TEAM, "DAY", "2026-11-26", "d1")).isNull();

        // Genel bakış satırı silinmiş durumu taşır; rozet (/me) silinmiş takımı saymaz
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> teams = (List<Map<String, Object>>) data(ctrl.overview(member(10, TEAM, "USER"))).get("teams");
        assertThat(teams).singleElement().satisfies(t -> {
            assertThat(t.get("deleted")).isNotNull();
            assertThat(t).containsEntry("enabled", false);
        });
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> me = (List<Map<String, Object>>) data(ctrl.me(member(10, TEAM, "USER"))).get("teams");
        assertThat(me).isEmpty();
    }

    @Test
    @DisplayName("sıfırdan başla: yalnız yönetici ve yalnız silinmiş rutinde (yoksa 409 ROUTINE_NOT_DELETED); denetim bir kez")
    void startFreshGate() {
        configure();
        assertThatThrownBy(() -> ctrl.startFresh(TEAM, global("ADMIN"), new MockHttpServletRequest()))
                .satisfies(e -> assertThat(anyCode(e)).isEqualTo("ROUTINE_NOT_DELETED"));
        ctrl.deleteRoutine(TEAM, global("ADMIN"), new MockHttpServletRequest());
        assertThatThrownBy(() -> ctrl.startFresh(TEAM, member(10, TEAM, "USER"), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
        Map<String, Object> d = data(ctrl.startFresh(TEAM, scopedManager(), new MockHttpServletRequest()));
        assertThat(d).containsEntry("deleted", false).containsEntry("template_version", 2).containsEntry("tasks_active", 0);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_START_FRESH)).isEqualTo(1);
        // Boş şablon: rutin yapılandırılmamış — üye şablonu yeniden doldurabilir (silinmiş değil)
        assertThat(data(ctrl.template(TEAM, scopedManager()))).containsEntry("configured", false).containsEntry("deleted", null);
    }

    @Test
    @DisplayName("modül kapalı takımda global admin bile silemez (403 ROUTINE_MODULE_HIDDEN)")
    void deleteNeedsVisibleModule() {
        configure();
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getString(eq(OnCallRoutineVisibility.KEY_TEAM_IDS), anyString())).thenReturn("8");
        OnCallRoutineVisibility.setCurrent(new OnCallRoutineVisibility(settings));
        assertThatThrownBy(() -> ctrl.deleteRoutine(TEAM, global("ADMIN"), new MockHttpServletRequest()))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_MODULE_HIDDEN"));
        assertThat(rig.store.team(TEAM).deleted()).isFalse();
    }

    static Map<String, Object> purgeBody(Object name) {
        Map<String, Object> b = new HashMap<>();
        b.put("confirm_name", name);
        return b;
    }

    @Test
    @DisplayName("kalıcı silme: silmeyle aynı kapı (üye / AUDIT 403, paylaşım / 7/24 404, modül kapalı 403); silinmemiş 409; "
            + "yanlış ad 400 confirm_name; doğru ad (Türkçe katlama) siler, tek denetim; sonra rutin hiç yok ve yeniden kurulur")
    void purgeMatrix() {
        configure();
        MockHttpServletRequest req = new MockHttpServletRequest();
        // Silinmemiş rutin kalıcı silinmez
        assertThatThrownBy(() -> ctrl.purgeRoutine(TEAM, purgeBody(OnCallRoutineTestRig.TEAM_NAME), global("ADMIN"), req))
                .satisfies(e -> assertThat(anyCode(e)).isEqualTo("ROUTINE_NOT_DELETED"));
        ctrl.deleteRoutine(TEAM, global("ADMIN"), req);
        // Üye ve AUDIT 403; paylaşım ve 7/24 takımı görmez
        assertThatThrownBy(() -> ctrl.purgeRoutine(TEAM, purgeBody(OnCallRoutineTestRig.TEAM_NAME), member(10, TEAM, "USER"), req))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> ctrl.purgeRoutine(TEAM, purgeBody(OnCallRoutineTestRig.TEAM_NAME), global("AUDIT"), req))
                .isInstanceOf(SecurityException.class);
        MockHttpSession grant = member(41, 8L, "TEAM_ADMIN");
        grant.setAttribute("grantViewTeamIds", List.of(TEAM));
        grant.setAttribute("grantEditTeamIds", List.of(TEAM));
        grant.setAttribute("grantDeleteTeamIds", List.of(TEAM));
        assertThatThrownBy(() -> ctrl.purgeRoutine(TEAM, purgeBody(OnCallRoutineTestRig.TEAM_NAME), grant, req))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TEAM_NOT_FOUND"));
        MockHttpSession noc = member(42, 8L, "TEAM_ADMIN");
        noc.setAttribute("nocOperator", true);
        assertThatThrownBy(() -> ctrl.purgeRoutine(TEAM, purgeBody(OnCallRoutineTestRig.TEAM_NAME), noc, req))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TEAM_NOT_FOUND"));
        // Yanlış / boş / eksik ad → 400 confirm_name, hiçbir şey silinmez
        for (Object bad : new Object[] {"Ödeme", "", null, 42}) {
            assertThatThrownBy(() -> ctrl.purgeRoutine(TEAM, purgeBody(bad), scopedManager(), req))
                    .isInstanceOf(FieldValidationException.class)
                    .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("confirm_name"));
        }
        assertThatThrownBy(() -> ctrl.purgeRoutine(TEAM, null, scopedManager(), req))
                .isInstanceOf(FieldValidationException.class);
        assertThat(rig.store.team(TEAM)).isNotNull();
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_PURGE)).isZero();
        // Modül kapalı → 403 (global admin bile)
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getString(eq(OnCallRoutineVisibility.KEY_TEAM_IDS), anyString())).thenReturn("8");
        OnCallRoutineVisibility.setCurrent(new OnCallRoutineVisibility(settings));
        assertThatThrownBy(() -> ctrl.purgeRoutine(TEAM, purgeBody(OnCallRoutineTestRig.TEAM_NAME), global("ADMIN"), req))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("ROUTINE_MODULE_HIDDEN"));
        OnCallRoutineVisibility.setCurrent(null);
        // Takım yöneticisi, büyük harf ve boşlukla yazılmış adla siler (İ / ı katlaması)
        Map<String, Object> d = data(ctrl.purgeRoutine(TEAM, purgeBody("  ÖDEME SİSTEMLERİ "), member(12, TEAM, "TEAM_ADMIN"), req));
        assertThat(d).containsEntry("purged", true).containsEntry("deleted", false);
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_PURGE)).isEqualTo(1);
        assertThat(rig.store.team(TEAM)).isNull();
        assertThat(data(ctrl.template(TEAM, scopedManager()))).containsEntry("configured", false).containsEntry("deleted", null);
        // İkinci kalıcı silme: rutin yok → 409
        assertThatThrownBy(() -> ctrl.purgeRoutine(TEAM, purgeBody(OnCallRoutineTestRig.TEAM_NAME), global("ADMIN"), req))
                .satisfies(e -> assertThat(anyCode(e)).isEqualTo("ROUTINE_NOT_CONFIGURED"));
        // Sıfırdan kurulur
        data(ctrl.saveTemplate(TEAM, templateBody(0), scopedManager(), req));
        assertThat(rig.store.team(TEAM).configured()).isTrue();
    }

    @Test
    @DisplayName("hazır mesaj kalıplarını yalnız takım yöneticisi / genel yönetici değiştirir; üye aynı listeyle diğer ayarları kaydeder")
    void messageTemplatesManagerOnly() {
        configure();
        // Şablon ve ayar düzenleme yetkisi olan ama takımı YÖNETMEYEN üye
        MockHttpSession editor = member(12, TEAM, "TEAM_ADMIN");
        editor.setAttribute("manageTeamIds", List.of());
        Map<String, Object> change = new HashMap<>();
        change.put("version", settingsVersion());
        change.put("settings", Map.of("message_templates", List.of("Sabah ilk iş bakabilir misin?")));
        assertThatThrownBy(() -> ctrl.saveSettings(TEAM, change, editor, new MockHttpServletRequest()))
                .isInstanceOf(CodedForbiddenException.class)
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("MESSAGE_TEMPLATES_MANAGER_ONLY"));
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_SETTINGS_SAVE)).isZero();

        // Aynı (boş) listeyi gönderen üye diğer ayarları kaydedebilir
        Map<String, Object> same = new HashMap<>();
        same.put("version", settingsVersion());
        same.put("settings", Map.of("message_templates", List.of(), "enabled", true));
        data(ctrl.saveSettings(TEAM, same, editor, new MockHttpServletRequest()));

        // Takımın yöneticisi değiştirir; denetim yazılır
        Map<String, Object> byManager = new HashMap<>();
        byManager.put("version", settingsVersion());
        byManager.put("settings", Map.of("message_templates", List.of("Sabah ilk iş bakabilir misin?")));
        data(ctrl.saveSettings(TEAM, byManager, member(13, TEAM, "TEAM_ADMIN"), new MockHttpServletRequest()));
        assertThat(auditCount(OnCallRoutineCodes.AUDIT_SETTINGS_SAVE)).isPositive();
        assertThat(rig.store.team(TEAM).settingsJson()).contains("Sabah ilk iş bakabilir misin?");

        // Kayıtlı listeyle aynısını gönderen yönetici olmayan üye de engellenmez
        Map<String, Object> keep = new HashMap<>();
        keep.put("version", settingsVersion());
        keep.put("settings", Map.of("message_templates", List.of("Sabah ilk iş bakabilir misin?"), "enabled", true));
        data(ctrl.saveSettings(TEAM, keep, editor, new MockHttpServletRequest()));
    }

    int settingsVersion() {
        Integer v = jdbc.queryForObject("SELECT settings_version FROM oncall_routine_teams WHERE team_id = ?", Integer.class, TEAM);
        return v == null ? 0 : v;
    }

    // ── "Sorunlar ve notlar" paneli (2026-12-10) ──────────────────────────────────────────────

    @Test
    @DisplayName("notlar paneli: gün notu, görev notu + atlama gerekçesi, sorun (görsel kimliğiyle) ve gün gün sıra; aralık ≤ 7 gün, "
            + "bitiş bugünden sonra olamaz; paylaşım 404, AUDIT okur")
    @SuppressWarnings("unchecked")
    void notesPanel() {
        configure();
        rig.at(java.time.Instant.parse("2026-11-26T07:00:00Z"));   // Perşembe 10:00
        OnCallRoutineService.TeamCtx c = rig.ctx();
        java.time.LocalDate thu = java.time.LocalDate.parse("2026-11-26");
        rig.svc.applyState(c, thu, "d2", "DAY", "2026-11-26", "SKIPPED", null, "Bakım penceresi", OnCallRoutineTestRig.A, true);
        rig.svc.saveItemNote(c, thu, "d1", "DAY", "2026-11-26", "Kuyrukta 3 iş bekliyordu", 0, OnCallRoutineTestRig.A);
        rig.svc.saveDayNote(c, thu, "Sakin bir gün", 0, OnCallRoutineTestRig.A);
        OnCallRoutineStore.ProblemRow pr = rig.svc.createProblem(c, thu, null, null, null, "HIGH", "Disk doluyor", false,
                OnCallRoutineTestRig.A).problem();
        rig.svc.uploadImage(pr, OnCallRoutineTestRig.png(20), "ekran.png", OnCallRoutineTestRig.A);

        Map<String, Object> d = data(ctrl.notes(TEAM, "2026-11-20", "2026-11-26", member(10, TEAM, "USER")));
        List<Map<String, Object>> days = (List<Map<String, Object>>) d.get("days");
        assertThat(days).hasSize(7);
        assertThat(days.get(0)).containsEntry("date", "2026-11-26").containsEntry("workday", true);
        assertThat((Map<String, Object>) days.get(0).get("day_note")).containsEntry("text", "Sakin bir gün")
                .containsEntry("by_name", "Kişi A");
        List<Map<String, Object>> items = (List<Map<String, Object>>) days.get(0).get("items");
        assertThat(items).extracting(m -> m.get("task_id")).containsExactlyInAnyOrder("d1", "d2");
        assertThat(items.stream().filter(m -> "d2".equals(m.get("task_id"))).findFirst().orElseThrow())
                .containsEntry("skip_reason", "Bakım penceresi").containsEntry("section_title", "Sabah kontrolleri");
        assertThat(days.get(1)).containsEntry("date", "2026-11-25").containsEntry("day_note", null);
        assertThat(days.stream().filter(x -> "2026-11-22".equals(x.get("date"))).findFirst().orElseThrow())
                .containsEntry("workday", false).containsEntry("non_workday_reason", "WEEKEND");
        List<Map<String, Object>> probs = (List<Map<String, Object>>) d.get("problems");
        assertThat(probs).singleElement().satisfies(m -> {
            assertThat(m).containsEntry("day", "2026-11-26").containsEntry("status", "OPEN").containsEntry("image_count", 1)
                    .containsEntry("created_by_name", "Kişi A").doesNotContainKey("created_by_id");
            assertThat((List<?>) m.get("image_ids")).hasSize(1);
        });
        // Tek gün (varsayılan: bitiş = bugün, başlangıç = bitiş)
        assertThat((List<?>) data(ctrl.notes(TEAM, null, null, global("AUDIT"))).get("days")).hasSize(1);

        assertThatThrownBy(() -> ctrl.notes(TEAM, "2026-11-19", "2026-11-26", member(10, TEAM, "USER")))
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("from"));
        assertThatThrownBy(() -> ctrl.notes(TEAM, null, "2026-11-27", member(10, TEAM, "USER")))
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("to"));
        assertThatThrownBy(() -> ctrl.notes(TEAM, "2026-11-26", "2026-11-25", member(10, TEAM, "USER")))
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("from"));
        MockHttpSession grant = member(41, 8L, "USER");
        grant.setAttribute("grantViewTeamIds", List.of(TEAM));
        assertThatThrownBy(() -> ctrl.notes(TEAM, null, null, grant))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo("TEAM_NOT_FOUND"));
    }

    @Test
    @DisplayName("esnek görevler (N-A): tek seferlik görevin geçmiş / iş günü olmayan günü 400 alan hatası; geçerli gün kaydedilir, gün sayfası alanları taşır")
    void flexibleTasksTemplateAndDayWire() {
        Map<String, Object> past = new HashMap<>();
        past.put("version", 0);
        past.put("template", Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", List.of(
                Map.of("id", "d1", "title", "Kuyruklar"),
                Map.of("id", "o1", "title", "Sertifika yenileme", "frequency", "ONCE", "once_date", "2026-11-20"))))));
        assertThatThrownBy(() -> ctrl.saveTemplate(TEAM, past, member(12, TEAM, "TEAM_ADMIN"), new MockHttpServletRequest()))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("template.s1.o1.once_date"));
        assertThat(rig.store.team(TEAM)).isNull();
        Map<String, Object> ok = new HashMap<>();
        ok.put("version", 0);
        ok.put("template", Map.of("sections", List.of(Map.of("id", "s1", "title", "Sabah", "tasks", List.of(
                Map.of("id", "d1", "title", "Kuyruklar"),
                Map.of("id", "o1", "title", "Sertifika yenileme", "frequency", "ONCE", "once_date", "2026-11-26"),
                Map.of("id", "c1", "title", "Dünkü kritik alarmlar", "condition", "AFTER_CRITICAL_ALERT"))))));
        Map<String, Object> saved = data(ctrl.saveTemplate(TEAM, ok, member(12, TEAM, "TEAM_ADMIN"), new MockHttpServletRequest()));
        assertThat(saved).containsEntry("changed", true);
        String wire = String.valueOf(data(ctrl.day(TEAM, "2026-11-26", member(10, TEAM, "USER"))));
        assertThat(wire).contains("once_date=2026-11-26").contains("condition=AFTER_CRITICAL_ALERT")
                .contains("condition_state=U");
    }
}
