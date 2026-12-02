package com.sitemonitor.service;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.EscalationContact;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.EscalationContactRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.WeeklyReportImageRepository;
import com.sitemonitor.repository.WeeklyReportMailRepository;
import com.sitemonitor.repository.WeeklyReportRepository;
import com.sitemonitor.service.WeeklyReportService.Actor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Alıcı önizlemesi (2026-11-26, P12): onaya gönder / onayla / iade postalarının alıcıları — gönderimle AYNI seçim
 * ({@code poRecipients}, {@code managerCandidates}), yalnız pasife ait adres gizlenir ve sayılır, sorun kodları; bir blok
 * okunamazsa {@code unreadable} — asla "alıcı yok". Hiçbir şey yazmaz / göndermez.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WeeklyReportRecipientsTest {

    @Mock WeeklyReportRepository reportRepo;
    @Mock WeeklyReportImageRepository imageRepo;
    @Mock WeeklyReportMailRepository mailRepo;
    @Mock TeamRepository teamRepo;
    @Mock AppUserRepository userRepo;
    @Mock EscalationContactRepository contactRepo;
    @Mock EmailNotificationService emailService;
    @Mock AppSettingsService appSettings;
    @Mock PermissionService permissionService;
    @Mock WeeklyReportKpiService kpiService;
    @Mock MonitoringWeeklyStatsService monitoringStatsService;
    @Mock InactiveRecipientGuard guard;

    private WeeklyReportService service;
    private static final Actor ADMIN = new Actor(1L, "admin", "Admin", null, "ADMIN");
    private static final Actor USER_T7 = new Actor(11L, "u7", "Yedi", 7L, "USER");

    @BeforeEach
    void setUp() {
        service = new WeeklyReportService(reportRepo, imageRepo, mailRepo, teamRepo, userRepo, contactRepo, emailService,
                new ObjectMapper(), appSettings, permissionService, kpiService, monitoringStatsService,
                mock(com.sitemonitor.repository.DomainMonitorRepository.class),
                mock(com.sitemonitor.repository.DomainCheckRepository.class));
        ReflectionTestUtils.setField(service, "inactiveGuard", guard);
        when(guard.withoutInactive(any(), any())).thenAnswer(i -> i.getArgument(0));
        WeeklyReport r = new WeeklyReport();
        r.setId(5L); r.setTeamId(2L); r.setStatus("DRAFT"); r.setReportYear(2026); r.setWeekNo(46);
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));
        when(teamRepo.findById(2L)).thenReturn(Optional.of(team("takim@x.com")));
        when(userRepo.findActivePoRecipientRows(any(), any())).thenReturn(List.of());
        when(userRepo.findActiveMemberManagerIds(any(), any())).thenReturn(List.of());
        when(userRepo.findActiveContactRowsByIds(any())).thenReturn(List.of());
    }

    private static Team team(String email) {
        Team t = new Team();
        t.setId(2L); t.setName("TakimA"); t.setEmail(email); t.setWeeklyReportsEnabled(true);
        return t;
    }

    private static EscalationContact contact(String role, String name, String email) {
        EscalationContact c = new EscalationContact();
        c.setRole(role); c.setName(name); c.setEmail(email); c.setActive(true); c.setTeamId(2L);
        return c;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> block(Map<String, Object> out, String key) {
        return (Map<String, Object>) out.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> block, String key) {
        return (List<Map<String, Object>>) block.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<String> problems(Map<String, Object> out) {
        return (List<String>) out.get("problems");
    }

    @Test
    @DisplayName("tam kurulum: PO alıcıları, müdür + takım CC, iade takım adresine; aynı adres bir kez; yalnız pasife ait adres gizlenip sayılır; sorun yok")
    void fullSetup() {
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "PO")).thenReturn(List.of(
                contact("PO", "Ayşe", " po@x.com "), contact("PO", "Ayşe kopya", "PO@x.com"), contact("PO", "Pasif", "pasif@x.com")));
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "MANAGER")).thenReturn(List.of(contact("MANAGER", "Ali Müdür", "mudur@x.com")));
        when(guard.isInactiveOnlyEmail("pasif@x.com")).thenReturn(true);

        Map<String, Object> out = service.recipients(5L, ADMIN);
        Map<String, Object> submit = block(out, "submit");
        assertThat(list(submit, "to")).extracting(m -> m.get("email")).containsExactly("po@x.com");
        assertThat(list(submit, "to").get(0).get("name")).isEqualTo("Ayşe");
        assertThat(submit.get("cc")).isEqualTo(List.of());
        assertThat(submit.get("passive_hidden")).isEqualTo(1);

        Map<String, Object> approve = block(out, "approve");
        assertThat(list(approve, "to")).extracting(m -> m.get("email")).containsExactly("mudur@x.com");
        assertThat(list(approve, "cc")).extracting(m -> m.get("email")).containsExactly("takim@x.com");
        assertThat(list(approve, "cc").get(0).get("name")).isEqualTo("TakimA");
        assertThat(approve.get("passive_hidden")).isEqualTo(0);

        Map<String, Object> reject = block(out, "reject");
        assertThat(list(reject, "to")).extracting(m -> m.get("email")).containsExactly("takim@x.com");
        assertThat(reject).doesNotContainKey("cc");
        assertThat(problems(out)).isEmpty();
        assertThat(out).doesNotContainKey("unreadable");
        verify(emailService, never()).sendHtml(any(), any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("yedekler gönderimle aynı: PO kişisi yoksa org rolü PO kullanıcıları, MANAGER yoksa AD müdürleri — DAR okumalar (D10)")
    void fallbacks() {
        // [username, displayName, firstName, lastName, email]
        when(userRepo.findActivePoRecipientRows(eq(2L), any())).thenReturn(List.<Object[]>of(
                new Object[]{"ayse", "Ayşe Yılmaz", null, null, "ayse@x.com"},
                new Object[]{"zeynep", null, "Zeynep", "Kaya", " zeynep@x.com "},
                new Object[]{"adsiz", null, null, null, null}));              // e-postasız → alıcı değil
        // üyelerin müdür kimlikleri (üye kullanıcı adı sırasıyla, tekrar edebilir) + müdür satırları [id, username, displayName, email]
        when(userRepo.findActiveMemberManagerIds(eq(2L), any())).thenReturn(List.of(71L, 70L, 71L));
        when(userRepo.findActiveContactRowsByIds(any())).thenReturn(List.<Object[]>of(
                new Object[]{70L, "mgr", "Mehmet Müdür", "mehmet@x.com"},
                new Object[]{71L, "mgr2", null, "can@x.com"}));

        Map<String, Object> out = service.recipients(5L, ADMIN);
        assertThat(list(block(out, "submit"), "to")).extracting(m -> m.get("name"), m -> m.get("email")).containsExactly(
                org.assertj.core.groups.Tuple.tuple("Ayşe Yılmaz", "ayse@x.com"),
                org.assertj.core.groups.Tuple.tuple("Zeynep Kaya", "zeynep@x.com"));
        // müdürler üye sırasında, bir kez (71 önce, sonra 70); görünen ad yoksa kullanıcı adı
        assertThat(list(block(out, "approve"), "to")).extracting(m -> m.get("name"), m -> m.get("email")).containsExactly(
                org.assertj.core.groups.Tuple.tuple("mgr2", "can@x.com"),
                org.assertj.core.groups.Tuple.tuple("Mehmet Müdür", "mehmet@x.com"));
        assertThat(problems(out)).isEmpty();

        // fotoğraflı tam kullanıcı varlıkları ve müdür başına findById okunmaz
        verify(userRepo, never()).findByTeamIdAndOrgRoleAndActiveTrue(any(), anyString());
        verify(userRepo, never()).findByTeamIdOrderByUsernameAsc(any());
        verify(userRepo, never()).findById(any());
        // tekrar eden müdür kimliği IN sorgusuna bir kez girer
        org.mockito.ArgumentCaptor<java.util.Collection<Long>> ids = org.mockito.ArgumentCaptor.forClass(java.util.Collection.class);
        verify(userRepo).findActiveContactRowsByIds(ids.capture());
        assertThat(ids.getValue()).containsExactly(71L, 70L);
    }

    @Test
    @DisplayName("D10: çok müdürlü takımda IN sorgusu 500'lük parçalarla (tavan sınırlı); sıra korunur")
    void managerRowsAreChunked() {
        List<Long> many = new java.util.ArrayList<>();
        for (long i = 1; i <= 1_200; i++) many.add(1_000 + i);
        when(userRepo.findActiveMemberManagerIds(eq(2L), any())).thenReturn(many);
        when(userRepo.findActiveContactRowsByIds(any())).thenAnswer(inv -> {
            java.util.Collection<Long> c = inv.getArgument(0);
            return c.stream().map(id -> new Object[]{id, "u" + id, null, "m" + id + "@x.com"}).toList();
        });
        Map<String, Object> out = service.recipients(5L, ADMIN);
        List<Map<String, Object>> to = list(block(out, "approve"), "to");
        assertThat(to).hasSize(1_200);
        assertThat(to.get(0)).containsEntry("email", "m1001@x.com");
        assertThat(to.get(1_199)).containsEntry("email", "m2200@x.com");
        verify(userRepo, org.mockito.Mockito.times(3)).findActiveContactRowsByIds(any());
    }

    @Test
    @DisplayName("sorun kodları: PO / müdür kişisi yok, takım adresi yok (bir kez), yalnız pasif alıcılar")
    void problemCodes() {
        when(teamRepo.findById(2L)).thenReturn(Optional.of(team(null)));
        Map<String, Object> out = service.recipients(5L, ADMIN);
        assertThat(problems(out)).containsExactly("PO_CONTACT_MISSING", "MANAGER_CONTACT_MISSING", "TEAM_EMAIL_MISSING");
        assertThat(list(block(out, "reject"), "to")).isEmpty();
        assertThat(list(block(out, "approve"), "cc")).isEmpty();

        when(teamRepo.findById(2L)).thenReturn(Optional.of(team("takim@x.com")));
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "PO")).thenReturn(List.of(contact("PO", "P", "p@x.com")));
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "MANAGER")).thenReturn(List.of(contact("MANAGER", "M", "m@x.com")));
        when(guard.isInactiveOnlyEmail(anyString())).thenReturn(true);
        Map<String, Object> passive = service.recipients(5L, ADMIN);
        assertThat(problems(passive)).containsExactly("PO_RECIPIENTS_PASSIVE", "MANAGER_RECIPIENTS_PASSIVE", "TEAM_EMAIL_PASSIVE");
        assertThat(block(passive, "submit").get("passive_hidden")).isEqualTo(1);
        assertThat(block(passive, "approve").get("passive_hidden")).isEqualTo(2);   // müdür + takım CC
        assertThat(list(block(passive, "submit"), "to")).isEmpty();
    }

    @Test
    @DisplayName("okuma hatası: blok 'unreadable' + *_UNREADABLE kodu — asla 'alıcı yok'; takım okunamazsa onay ve iade blokları da")
    void unreadable() {
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "PO")).thenThrow(new org.springframework.dao.QueryTimeoutException("x"));
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "MANAGER")).thenReturn(List.of(contact("MANAGER", "M", "m@x.com")));
        Map<String, Object> out = service.recipients(5L, ADMIN);
        assertThat(block(out, "submit")).containsEntry("unreadable", true).containsEntry("passive_hidden", 0);
        assertThat(list(block(out, "submit"), "to")).isEmpty();
        assertThat(problems(out)).containsExactly("SUBMIT_UNREADABLE");
        assertThat(block(out, "approve")).doesNotContainKey("unreadable");

        when(teamRepo.findById(2L)).thenThrow(new org.springframework.dao.QueryTimeoutException("x"));
        Map<String, Object> noTeam = service.recipients(5L, ADMIN);
        assertThat(block(noTeam, "approve")).containsEntry("unreadable", true);
        assertThat(block(noTeam, "reject")).containsEntry("unreadable", true).doesNotContainKey("cc");
        assertThat(problems(noTeam)).contains("APPROVE_UNREADABLE", "REJECT_UNREADABLE").doesNotContain("TEAM_EMAIL_MISSING");
    }

    @Test
    @DisplayName("okuma kapısı: başka takımın raporu 403 (hiçbir alıcı okunmaz)")
    void readGate() {
        assertThatThrownBy(() -> service.recipients(5L, USER_T7)).isInstanceOf(SecurityException.class);
        verify(contactRepo, never()).findByTeamIdAndRoleAndActiveTrue(any(), anyString());
    }
}
