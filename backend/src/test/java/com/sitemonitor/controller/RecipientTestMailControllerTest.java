package com.sitemonitor.controller;

import com.sitemonitor.model.NotificationGroup;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.NotificationGroupRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.lockout.RateLimitCounterService;
import com.sitemonitor.service.userlife.RecipientTestMailService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Test postası uçlarının kapıları (Y2 §10): yazma kapısı, kapsam dışı = 404 / kapsamda ama yazamaz = 403, kişi başı dakikalık
 * sınır = 429 + Retry-After, 25 adres sınırı, adres başına sınıf, denetim olay adları ve ham SMTP metninin yanıta / denetime
 * hiç sızmaması. Gerçek {@link RecipientTestMailService} (H2 damga tablosu) ile koşar — e-posta, iz satırı ve sayaç sahte.
 */
class RecipientTestMailControllerTest {

    EmailNotificationService email;
    RateLimitCounterService counters;
    NotificationGroupRepository groups;
    TeamRepository teams;
    PermissionService perms;
    AuditService audit;
    RecipientTestMailController c;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:rtc" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE recipient_test_stamps (id BIGINT AUTO_INCREMENT PRIMARY KEY, kind VARCHAR(10) NOT NULL, "
                + "target_id BIGINT NOT NULL, last_at VARCHAR(30), last_ok_at VARCHAR(30), last_by VARCHAR(120), "
                + "last_summary VARCHAR(200), CONSTRAINT uk_rts UNIQUE (kind, target_id))");
        email = mock(EmailNotificationService.class);
        counters = mock(RateLimitCounterService.class);
        RecipientTestMailService svc = new RecipientTestMailService(email, mock(NotificationLogRepository.class), counters, jdbc);
        groups = mock(NotificationGroupRepository.class);
        teams = mock(TeamRepository.class);
        perms = mock(PermissionService.class);
        audit = mock(AuditService.class);
        c = new RecipientTestMailController(svc, groups, teams, perms, audit);

        NotificationGroup g = new NotificationGroup();
        g.setId(5L);
        g.setTeamId(1L);
        g.setName("NOC nöbet");
        g.setEmails("a@x.com; c@x.com, bozuk-adres");
        g.setActive(true);
        when(groups.findById(5L)).thenReturn(Optional.of(g));
        NotificationGroup passive = new NotificationGroup();
        passive.setId(6L);
        passive.setTeamId(1L);
        passive.setName("Eski");
        passive.setEmails("a@x.com");
        passive.setActive(false);
        when(groups.findById(6L)).thenReturn(Optional.of(passive));

        Team t1 = new Team();
        t1.setId(1L);
        t1.setName("Ödeme Sistemleri");
        t1.setEmail("odeme@x.com");
        when(teams.findById(1L)).thenReturn(Optional.of(t1));
        Team t2 = new Team();
        t2.setId(2L);
        t2.setName("Adressiz");
        t2.setEmail("  ");
        when(teams.findById(2L)).thenReturn(Optional.of(t2));

        when(email.sendHtml(argThat(a -> a != null && a.length == 1 && "a@x.com".equals(a[0])), any(), any(), any(), any(),
                any(), anyBoolean(), any())).thenReturn("SENT");
        when(email.sendHtml(argThat(a -> a != null && a.length == 1 && "c@x.com".equals(a[0])), any(), any(), any(), any(),
                any(), anyBoolean(), any())).thenReturn("FAILED: 550 5.1.1 mailbox unavailable at smtp.corp.local");
        when(email.sendHtml(argThat(a -> a != null && a.length == 1 && "odeme@x.com".equals(a[0])), any(), any(), any(), any(),
                any(), anyBoolean(), any())).thenReturn("QUEUED_RETRY: 421 4.7.0 try again later");
    }

    static MockHttpSession globalAdmin() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "ADMIN");
        s.setAttribute("username", "admin");
        return s;
    }

    static MockHttpSession member(long team) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "USER");
        s.setAttribute("username", "uye");
        s.setAttribute("displayName", "Ayşe Yılmaz");
        s.setAttribute("teamId", team);
        s.setAttribute("memberTeamIds", List.of(team));
        s.setAttribute("viewTeamIds", List.of(team));
        s.setAttribute("manageTeamIds", List.of());
        return s;
    }

    static MockHttpSession scopedManager(List<Long> view, List<Long> manage) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "ADMIN");
        s.setAttribute("username", "mudur");
        s.setAttribute("viewTeamIds", view);
        s.setAttribute("manageTeamIds", manage);
        s.setAttribute("memberTeamIds", List.of());
        return s;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> data(ResponseEntity<Map<String, Object>> r) {
        return (Map<String, Object>) r.getBody().get("data");
    }

    @Test
    void groupTest_memberWrites_classesPerAddress_noRawSmtpText_audited() {
        MockHttpSession s = member(1L);
        MockHttpServletRequest req = new MockHttpServletRequest();
        ResponseEntity<Map<String, Object>> r = c.testGroup(5L, s, req);

        verify(perms).require(s, "notification.groups", "edit");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) data(r).get("results");
        assertThat(rows).extracting(m -> m.get("address") + "=" + m.get("result"))
                .containsExactly("a@x.com=accepted", "c@x.com=rejected", "bozuk-adres=invalid");
        assertThat(data(r).get("ok")).isEqualTo(false);
        // Ham SMTP metni (kod, sunucu adı) yanıtın hiçbir yerinde yok.
        assertThat(r.getBody().toString()).doesNotContain("550").doesNotContain("smtp.corp.local").doesNotContain("mailbox");

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).recordAction(eq("NOTIFICATION_GROUP_TEST"), same(s), same(req), eq("NOTIFICATION_GROUP"), eq("5"),
                detail.capture());
        assertThat(detail.getValue()).contains("\"team_id\"").doesNotContain("550").doesNotContain("smtp.corp.local")
                .doesNotContain("a@x.com");
        verify(audit, never()).recordAction(eq("TEAM_EMAIL_TEST"), any(), any(jakarta.servlet.http.HttpServletRequest.class), anyString(), anyString(), anyString());
    }

    @Test
    void groupTest_permissionRefused_nothingSent() {
        MockHttpSession s = member(1L);
        doThrow(new SecurityException("izin yok")).when(perms).require(s, "notification.groups", "edit");
        assertThatThrownBy(() -> c.testGroup(5L, s, new MockHttpServletRequest())).isInstanceOf(SecurityException.class);
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(counters, never()).hit(anyString(), any());
    }

    @Test
    void groupTest_missingOrInactiveGroup_404() {
        assertThatThrownBy(() -> c.testGroup(99L, globalAdmin(), new MockHttpServletRequest()))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> c.testGroup(6L, globalAdmin(), new MockHttpServletRequest()))
                .isInstanceOf(NoSuchElementException.class);
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void groupTest_outOfScope_404_visibleButNotWritable_403() {
        // Takımı görmüyor, üye değil → varlığı sızmaz.
        assertThatThrownBy(() -> c.testGroup(5L, member(2L), new MockHttpServletRequest()))
                .isInstanceOf(NoSuchElementException.class);
        // Kapsamlı müdür takımı GÖRÜYOR ama yönetmiyor ve üye değil → 403.
        assertThatThrownBy(() -> c.testGroup(5L, scopedManager(List.of(1L), List.of(3L)), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
        // AUDIT her şeyi görür ama yazamaz → 403.
        MockHttpSession auditor = new MockHttpSession();
        auditor.setAttribute("systemRole", "AUDIT");
        auditor.setAttribute("username", "denetci");
        assertThatThrownBy(() -> c.testGroup(5L, auditor, new MockHttpServletRequest())).isInstanceOf(SecurityException.class);
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(counters, never()).hit(anyString(), any());
        // Takımı yöneten müdür ve global yönetici yazar.
        assertThat(c.testGroup(5L, scopedManager(List.of(1L), List.of(1L)), new MockHttpServletRequest()).getStatusCode().value())
                .isEqualTo(200);
        assertThat(c.testGroup(5L, globalAdmin(), new MockHttpServletRequest()).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void rateLimit_429_retryAfter_nothingSentNothingAudited() {
        when(counters.blockedSeconds(anyString())).thenReturn(37L);
        ResponseEntity<Map<String, Object>> r = c.testGroup(5L, member(1L), new MockHttpServletRequest());
        assertThat(r.getStatusCode().value()).isEqualTo(429);
        assertThat(r.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("37");
        assertThat(r.getBody()).containsEntry("code", "RATE_LIMITED").containsEntry("retry_after_seconds", 37L)
                .containsEntry("success", false);
        assertThat((String) r.getBody().get("error")).contains(String.valueOf(RecipientTestMailService.PER_MINUTE));
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(audit, never()).recordAction(anyString(), any(), any(jakarta.servlet.http.HttpServletRequest.class), anyString(), anyString(), anyString());

        ResponseEntity<Map<String, Object>> t = c.testTeam(1L, globalAdmin(), new MockHttpServletRequest());
        assertThat(t.getStatusCode().value()).isEqualTo(429);
        assertThat(t.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("37");
    }

    @Test
    void rateLimit_countedPerUserCaseInsensitive_withPerMinuteLimit() {
        MockHttpSession s = member(1L);
        s.setAttribute("username", "UYE");
        c.testGroup(5L, s, new MockHttpServletRequest());
        verify(counters).hit(argThat(k -> k.contains("recipient-test") && k.contains("uye") && !k.contains("UYE")),
                argThat(l -> l.max() == RecipientTestMailService.PER_MINUTE));
    }

    @Test
    void addressCap_25Tried_restUntested() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < RecipientTestMailService.MAX_ADDRESSES + 3; i++) sb.append("u").append(i).append("@x.com,");
        NotificationGroup big = new NotificationGroup();
        big.setId(7L);
        big.setTeamId(1L);
        big.setName("Büyük");
        big.setEmails(sb.toString());
        big.setActive(true);
        when(groups.findById(7L)).thenReturn(Optional.of(big));
        when(email.sendHtml(argThat(a -> a != null && a.length == 1 && a[0].startsWith("u")), any(), any(), any(), any(), any(),
                anyBoolean(), any())).thenReturn("SENT");

        ResponseEntity<Map<String, Object>> r = c.testGroup(7L, globalAdmin(), new MockHttpServletRequest());
        assertThat(((List<?>) data(r).get("results"))).hasSize(RecipientTestMailService.MAX_ADDRESSES);
        assertThat(data(r).get("untested")).isEqualTo(3);
        verify(email, times(RecipientTestMailService.MAX_ADDRESSES)).sendHtml(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any());
    }

    @Test
    void teamTest_managerOnly_queuedClass_auditTeamEvent() {
        MockHttpSession s = scopedManager(List.of(1L), List.of(1L));
        MockHttpServletRequest req = new MockHttpServletRequest();
        ResponseEntity<Map<String, Object>> r = c.testTeam(1L, s, req);
        verify(perms).require(s, "teams.update", "edit");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) data(r).get("results");
        assertThat(rows).extracting(m -> m.get("address") + "=" + m.get("result")).containsExactly("odeme@x.com=queued");
        assertThat(data(r).get("ok")).isEqualTo(true);
        assertThat(r.getBody().toString()).doesNotContain("421").doesNotContain("try again");
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).recordAction(eq("TEAM_EMAIL_TEST"), same(s), same(req), eq("TEAM"), eq("1"), detail.capture());
        assertThat(detail.getValue()).doesNotContain("421").doesNotContain("odeme@x.com");

        // Takım üyesi takım adresini DENEYEMEZ (yalnız yöneten / global yönetici).
        assertThatThrownBy(() -> c.testTeam(1L, member(1L), new MockHttpServletRequest())).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> c.testTeam(1L, scopedManager(List.of(1L), List.of(2L)), new MockHttpServletRequest()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> c.testTeam(404L, globalAdmin(), new MockHttpServletRequest()))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void teamTest_blankEmail_409BeforeLimit() {
        ResponseEntity<Map<String, Object>> r = c.testTeam(2L, globalAdmin(), new MockHttpServletRequest());
        assertThat(r.getStatusCode().value()).isEqualTo(409);
        assertThat(r.getBody()).containsEntry("code", "TEAM_EMAIL_MISSING");
        // Adres yokken sınır SAYILMAZ, posta gitmez, denetim yazılmaz.
        verify(counters, never()).blockedSeconds(anyString());
        verify(counters, never()).hit(anyString(), any());
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(audit, never()).recordAction(anyString(), any(), any(jakarta.servlet.http.HttpServletRequest.class), anyString(), anyString(), anyString());
    }

    @Test
    void teamTest_permissionCheckedAfterScope_refusalSendsNothing() {
        MockHttpSession s = scopedManager(List.of(1L), List.of(1L));
        doThrow(new SecurityException("izin yok")).when(perms).require(s, "teams.update", "edit");
        assertThatThrownBy(() -> c.testTeam(1L, s, new MockHttpServletRequest())).isInstanceOf(SecurityException.class);
        verify(email, never()).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }
}
