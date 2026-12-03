package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.controller.OnCallRoutineController;
import com.sitemonitor.controller.OnCallRoutineShareController;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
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

import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.A;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.B;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * "Kişiye bildir" uçları (2026-12-02) — gerçek servis + H2: bildirmek / yanıt yazmak / sorumlu atamak çalışma yetkisi ister
 * (AUDIT 403; başka takım, erişim paylaşımı ve 7/24 operatörü takımı görmez — 404), silinmiş rutine yazılamaz, saatlik sınır
 * 429 + Retry-After, gelen kutusu yalnız kişinin kendi satırları, "Gördüm" boş istekte alan hatası, kişi araması dakikada 30.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineShareControllerTest {

    static final Long TEAM = OnCallRoutineTestRig.TEAM;
    static final LocalDate THU = LocalDate.parse("2026-11-26");

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;

    OnCallRoutineTestRig rig;
    OnCallRoutineShareService shares;
    final PermissionService ps = mock(PermissionService.class);
    OnCallRoutineShareController ctrl;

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
        OnCallRoutineController routines = new OnCallRoutineController(rig.svc, mock(OnCallRoutineStatsService.class), ps,
                mock(AuditService.class));
        shares = new OnCallRoutineShareService(rig.shares, rig.store, rig.svc, rig.users, rig.teams, txm);
        ctrl = new OnCallRoutineShareController(routines, shares, rig.svc, ps);
        rig.at(OnCallRoutineTestRig.MON_0900);
        rig.saveTemplate(OnCallRoutineTestRig.template());
        rig.at(OnCallRoutineTestRig.THU_0930);
    }

    @AfterEach
    void tearDown() {
        OnCallRoutineVisibility.setCurrent(null);
        rig.clean();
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

    static MockHttpSession global(String role) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", 1L);
        s.setAttribute("username", "admin");
        s.setAttribute("displayName", "Yönetici");
        s.setAttribute("systemRole", role);
        return s;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> data(ResponseEntity<Map<String, Object>> r) {
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getBody()).containsEntry("success", true);
        return (Map<String, Object>) r.getBody().get("data");
    }

    ProblemRow problem() {
        TeamCtx c = rig.ctx();
        return rig.svc.createProblem(c, THU, "d1", "DAY", "2026-11-26", "HIGH", "Kuyruk 500'ü geçti", false, A).problem();
    }

    static Map<String, Object> shareBody(Long problemId, Object... userIds) {
        Map<String, Object> b = new HashMap<>();
        b.put("source", "PROBLEM");
        b.put("problem_id", problemId);
        b.put("user_ids", List.of(userIds));
        b.put("message", "Bakabilir misin?");
        return b;
    }

    @Test
    @DisplayName("bildir: üye 200; AUDIT 403; başka takım / paylaşım / 7/24 404; silinmiş rutin 409 ROUTINE_DELETED")
    void shareMatrix() {
        ProblemRow pr = problem();
        Map<String, Object> d = data(ctrl.share(TEAM, shareBody(pr.id(), 11), member(10, TEAM, "USER")));
        assertThat(d).containsEntry("sent", 1).containsEntry("source", "PROBLEM");

        assertThatThrownBy(() -> ctrl.share(TEAM, shareBody(pr.id(), 11), global("AUDIT"))).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> ctrl.share(TEAM, shareBody(pr.id(), 11), member(40, 8L, "USER")))
                .isInstanceOf(CodedNotFoundException.class);
        MockHttpSession grant = member(41, 8L, "USER");
        grant.setAttribute("grantViewTeamIds", List.of(TEAM));
        grant.setAttribute("grantEditTeamIds", List.of(TEAM));
        assertThatThrownBy(() -> ctrl.share(TEAM, shareBody(pr.id(), 11), grant)).isInstanceOf(CodedNotFoundException.class);
        MockHttpSession noc = member(42, 8L, "USER");
        noc.setAttribute("nocOperator", true);
        noc.setAttribute("nocTeamIds", List.of(8L));
        assertThatThrownBy(() -> ctrl.share(TEAM, shareBody(pr.id(), 11), noc)).isInstanceOf(CodedNotFoundException.class);

        jdbc.update("UPDATE oncall_routine_teams SET deleted_at = ? WHERE team_id = ?", "2026-11-26T06:00:00", TEAM);
        assertThatThrownBy(() -> ctrl.share(TEAM, shareBody(pr.id(), 11), member(10, TEAM, "USER")))
                .isInstanceOf(CodedConflictException.class)
                .satisfies(e -> assertThat(((CodedConflictException) e).getCode()).isEqualTo("ROUTINE_DELETED"));
    }

    @Test
    @DisplayName("bildir: user_ids liste değilse ve mesaj metin değilse alan hatası; çözülemeyen kimlik NOT_FOUND sayılır")
    void shareValidation() {
        ProblemRow pr = problem();
        Map<String, Object> notList = shareBody(pr.id(), 11);
        notList.put("user_ids", "11");
        assertThatThrownBy(() -> ctrl.share(TEAM, notList, member(10, TEAM, "USER")))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("user_ids"));
        Map<String, Object> badMsg = shareBody(pr.id(), 11);
        badMsg.put("message", 5);
        assertThatThrownBy(() -> ctrl.share(TEAM, badMsg, member(10, TEAM, "USER")))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey("message"));
        Map<String, Object> d = data(ctrl.share(TEAM, shareBody(pr.id(), 11, "yok-boyle-biri"), member(10, TEAM, "USER")));
        assertThat(d).containsEntry("sent", 1).containsEntry("skipped", 1);
    }

    @Test
    @DisplayName("saatte 30 bildirim aşılınca 429 RATE_LIMITED + Retry-After; hiçbir şey yazılmaz")
    void shareRateLimit() {
        ProblemRow pr = problem();
        String at = OnCallRoutineStore.ts(OnCallRoutineTestRig.THU_0930.minusSeconds(60));
        for (int i = 0; i < OnCallRoutineCodes.SHARES_PER_HOUR; i++) {
            rig.shares.insertShare(TEAM, "SHARE", "PROBLEM", pr.id(), null, null, "2026-11-26", null, null, null, null, null, null,
                    10L, "Kişi A", at);
        }
        ResponseEntity<Map<String, Object>> r = ctrl.share(TEAM, shareBody(pr.id(), 11), member(10, TEAM, "USER"));
        assertThat(r.getStatusCode().value()).isEqualTo(429);
        assertThat(r.getBody()).containsEntry("code", "RATE_LIMITED");
        assertThat(r.getHeaders().getFirst("Retry-After")).isNotBlank();
        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_share_recipients", Integer.class);
        assertThat(rows).isZero();
    }

    @Test
    @DisplayName("gelen kutusu yalnız kendi satırları (can_open ile); Gördüm boş istekte alan hatası, sonra okunmamış 0")
    void inboxAndSeen() {
        ProblemRow pr = problem();
        data(ctrl.share(TEAM, shareBody(pr.id(), 11), member(10, TEAM, "USER")));
        Map<String, Object> mine = data(ctrl.inbox("unseen", member(11, TEAM, "USER")));
        assertThat(mine).containsEntry("unseen", 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) mine.get("items");
        assertThat(items).singleElement().satisfies(i -> assertThat(i).containsEntry("can_open", true)
                .containsEntry("sender_name", "Kişi 10").containsEntry("message", "Bakabilir misin?"));
        assertThat(data(ctrl.inbox(null, member(10, TEAM, "USER")))).containsEntry("unseen", 0);

        assertThatThrownBy(() -> ctrl.seen(new HashMap<>(), member(11, TEAM, "USER"))).isInstanceOf(FieldValidationException.class);
        Map<String, Object> body = new HashMap<>();
        body.put("ids", List.of(items.get(0).get("id")));
        // başkası işaretleyemez
        assertThat(data(ctrl.seen(body, member(10, TEAM, "USER")))).containsEntry("seen", 0);
        assertThat(data(ctrl.seen(body, member(11, TEAM, "USER")))).containsEntry("seen", 1).containsEntry("unseen", 0);
    }

    @Test
    @DisplayName("yanıtlar: okuyan görür (can_write AUDIT'te false); yazar siler, başkası 403; AUDIT yazamaz")
    void comments() {
        ProblemRow pr = problem();
        Map<String, Object> body = new HashMap<>();
        body.put("body", "Baktım, düşüyor.");
        @SuppressWarnings("unchecked")
        Map<String, Object> c = (Map<String, Object>) data(ctrl.addComment(pr.id(), body, member(11, TEAM, "USER"))).get("comment");
        assertThat(c).containsEntry("body", "Baktım, düşüyor.").containsEntry("can_delete", true);
        assertThat(data(ctrl.comments(pr.id(), global("AUDIT")))).containsEntry("total", 1).containsEntry("can_write", false);
        assertThatThrownBy(() -> ctrl.addComment(pr.id(), body, global("AUDIT"))).isInstanceOf(SecurityException.class);
        Long cid = (Long) c.get("id");
        assertThatThrownBy(() -> ctrl.deleteComment(pr.id(), cid, member(10, TEAM, "USER"))).isInstanceOf(SecurityException.class);
        assertThat(data(ctrl.deleteComment(pr.id(), cid, member(11, TEAM, "USER")))).containsEntry("deleted", true);
        assertThatThrownBy(() -> ctrl.comments(pr.id(), member(40, 8L, "USER"))).isInstanceOf(CodedNotFoundException.class);
    }

    @Test
    @DisplayName("sorumlu: etkin üye atanır (kart alanıyla döner); üye olmayan ASSIGNEE_NOT_MEMBER; sürüm eksik alan hatası")
    void assignee() {
        ProblemRow pr = problem();
        Map<String, Object> body = new HashMap<>();
        body.put("version", pr.version());
        body.put("user_id", 11);
        @SuppressWarnings("unchecked")
        Map<String, Object> p = (Map<String, Object>) data(ctrl.assign(pr.id(), body, member(10, TEAM, "USER"))).get("problem");
        @SuppressWarnings("unchecked")
        Map<String, Object> a = (Map<String, Object>) p.get("assignee");
        assertThat(a).containsEntry("user_id", 11L).containsEntry("name", "Kişi B");
        Map<String, Object> outsider = new HashMap<>();
        outsider.put("version", rig.store.problem(pr.id()).version());
        outsider.put("user_id", 999);
        assertThatThrownBy(() -> ctrl.assign(pr.id(), outsider, member(10, TEAM, "USER")))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getCode()).isEqualTo("ASSIGNEE_NOT_MEMBER"));
        Map<String, Object> noVersion = new HashMap<>();
        noVersion.put("user_id", 10);
        assertThatThrownBy(() -> ctrl.assign(pr.id(), noVersion, member(10, TEAM, "USER")))
                .isInstanceOf(FieldValidationException.class);
        Map<String, Object> clear = new HashMap<>();
        clear.put("version", rig.store.problem(pr.id()).version());
        clear.put("user_id", null);
        @SuppressWarnings("unchecked")
        Map<String, Object> cleared = (Map<String, Object>) data(ctrl.assign(pr.id(), clear, member(10, TEAM, "USER"))).get("problem");
        assertThat(cleared.get("assignee")).isNull();
        // "Kendime ata": "@me" oturumdaki kişiyi atar (istemci kendi opak kimliğini bilmek zorunda kalmaz)
        Map<String, Object> self = new HashMap<>();
        self.put("version", rig.store.problem(pr.id()).version());
        self.put("user_id", OnCallRoutineShareController.ME);
        @SuppressWarnings("unchecked")
        Map<String, Object> mine = (Map<String, Object>) data(ctrl.assign(pr.id(), self, member(10, TEAM, "USER"))).get("problem");
        @SuppressWarnings("unchecked")
        Map<String, Object> me = (Map<String, Object>) mine.get("assignee");
        assertThat(me).containsEntry("user_id", 10L).containsEntry("is_me", true);
        assertThat(B.id()).isEqualTo(11L);
    }

    @Test
    @DisplayName("seçenekler çalışma yetkisi ister; kişi araması dakikada 30 (31. istek 429)")
    void optionsAndSearchLimit() {
        assertThat(data(ctrl.options(TEAM, "d1", member(10, TEAM, "USER")))).containsKeys("people", "limits", "message_templates");
        assertThatThrownBy(() -> ctrl.options(TEAM, null, global("AUDIT"))).isInstanceOf(SecurityException.class);
        MockHttpSession s = member(10, TEAM, "USER");
        for (int i = 0; i < 30; i++) {
            assertThat(data(ctrl.search(TEAM, "a", s))).containsEntry("truncated", false);
        }
        ResponseEntity<Map<String, Object>> r = ctrl.search(TEAM, "a", s);
        assertThat(r.getStatusCode().value()).isEqualTo(429);
        assertThat(r.getBody()).containsEntry("code", "RATE_LIMITED");
    }
}
