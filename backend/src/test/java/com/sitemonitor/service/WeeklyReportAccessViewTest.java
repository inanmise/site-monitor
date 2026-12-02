package com.sitemonitor.service;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.EscalationContact;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.EscalationContactRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.WeeklyReportImageRepository;
import com.sitemonitor.repository.WeeklyReportMailRepository;
import com.sitemonitor.repository.WeeklyReportRepository;
import com.sitemonitor.service.WeeklyReportService.AccessView;
import com.sitemonitor.service.WeeklyReportService.Actor;
import com.sitemonitor.service.WeeklyReportService.Approver;
import com.sitemonitor.service.WeeklyReportService.Approvers;
import com.sitemonitor.service.loginpolicy.UsernamePrefixPolicy;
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

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Liste / detay bayrakları ve onaylayıcı listesi (2026-11-26, P1 / P3 / P4) — TEK kural kümesi
 * ({@link WeeklyReportService.AccessView}); servisin {@code requireCan*} kapılarıyla aynı kararlar.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WeeklyReportAccessViewTest {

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

    private WeeklyReportService service;

    private static final Actor ADMIN       = new Actor(1L, "admin", "Admin", null, "ADMIN");
    private static final Actor AUDIT       = new Actor(2L, "audit", "Denetçi", null, "AUDIT");
    private static final Actor USER_T2     = new Actor(10L, "user2", "Kullanıcı", 2L, "USER");
    private static final Actor PO_T2       = new Actor(13L, "po2", "PO", 2L, "USER");
    private static final Actor TADMIN_T2   = new Actor(12L, "tadmin", "Takım Admin", 2L, "TEAM_ADMIN");
    private static final Actor SCOPED_T2   = new Actor(14L, "mudur", "Müdür", 2L, "ADMIN", false);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        service = new WeeklyReportService(reportRepo, imageRepo, mailRepo, teamRepo, userRepo, contactRepo, emailService,
                new ObjectMapper(), appSettings, permissionService, kpiService, monitoringStatsService,
                mock(com.sitemonitor.repository.DomainMonitorRepository.class),
                mock(com.sitemonitor.repository.DomainCheckRepository.class));
        when(permissionService.allows("TEAM_ADMIN", "weekly_reports.approve", "execute")).thenReturn(true);
        AppUser po = new AppUser(); po.setId(13L); po.setTeamId(2L); po.setOrgRole("PO");
        when(userRepo.findById(13L)).thenReturn(Optional.of(po));
        AppUser plain = new AppUser(); plain.setId(10L); plain.setTeamId(2L); plain.setOrgRole("TECH");
        when(userRepo.findById(10L)).thenReturn(Optional.of(plain));
        // Onay yetkisi yalnız org rolünü okur (inceleme O2)
        when(userRepo.findOrgRoleById(13L)).thenReturn(List.of("PO"));
        when(userRepo.findOrgRoleById(10L)).thenReturn(List.of("TECH"));
        when(appSettings.getInt(eq(WeeklyReportEditRule.KEY), anyInt())).thenReturn(7);
        // Yazma uçlarının matris izni (D6) — varsayılan matriste USER / TEAM_ADMIN / ADMIN açık
        when(permissionService.allows(anyString(), eq("weekly_reports.crud"), eq("edit"))).thenReturn(true);
    }

    private static WeeklyReport report(Long team, String status, LocalDate week) {
        WeeklyReport r = new WeeklyReport();
        r.setId(5L); r.setTeamId(team); r.setStatus(status);
        r.setReportYear(week.get(WeekFields.ISO.weekBasedYear()));
        r.setWeekNo(week.get(WeekFields.ISO.weekOfWeekBasedYear()));
        return r;
    }

    private static LocalDate thisWeek() { return WeeklyReportService.today(); }
    private static LocalDate oldWeek() { return WeeklyReportService.today().minusWeeks(4); }

    @Test
    @DisplayName("takım üyesi (onay yetkisi yok): bu haftanın taslağını düzenler, bekleyenini geri çeker, onaylayamaz; başka takım hiçbir şey")
    void member() {
        AccessView v = service.accessView(USER_T2);
        assertThat(v.ownTeamApprover()).isFalse();
        assertThat(v.graceDays()).isEqualTo(7);
        WeeklyReport draft = report(2L, "DRAFT", thisWeek());
        WeeklyReport pending = report(2L, "PENDING_APPROVAL", thisWeek());
        WeeklyReport approved = report(2L, "APPROVED", thisWeek());
        assertThat(v.canEdit(draft)).isTrue();
        assertThat(v.canEdit(report(2L, "REJECTED", thisWeek()))).isTrue();
        assertThat(v.canEdit(pending)).isFalse();
        assertThat(v.canEdit(approved)).isFalse();
        assertThat(v.canWithdraw(pending)).isTrue();
        assertThat(v.canWithdraw(draft)).isFalse();
        assertThat(v.canApprove(pending)).isFalse();

        WeeklyReport otherTeam = report(7L, "PENDING_APPROVAL", thisWeek());
        assertThat(v.canEdit(report(7L, "DRAFT", thisWeek()))).isFalse();
        assertThat(v.canWithdraw(otherTeam)).isFalse();
        assertThat(v.canApprove(otherTeam)).isFalse();
    }

    @Test
    @DisplayName("P4: pencere dışı rapor yalnız iade süresinde (rejected_at + 7 gün) düzenlenir; onay bekleyeni süre AÇMAZ (D3); edit_until süre bitince null")
    void graceWindow() {
        AccessView v = service.accessView(USER_T2);
        WeeklyReport old = report(2L, "DRAFT", oldWeek());
        assertThat(v.canEdit(old)).isFalse();
        assertThat(v.editUntil(old)).isNull();

        Instant rejected = Instant.now().minusSeconds(2 * 86_400L);
        old.setRejectedAt(ISO.format(rejected));
        assertThat(v.canEdit(old)).isTrue();                   // ilk kayıt REJECTED'ı DRAFT'a çevirdi — süre rejected_at'e bakar
        assertThat(v.editUntil(old)).isEqualTo(ISO.format(rejected.plusSeconds(7 * 86_400L)));
        WeeklyReport oldPending = report(2L, "PENDING_APPROVAL", oldWeek());
        oldPending.setRejectedAt(ISO.format(rejected));
        oldPending.setSubmittedAt(ISO.format(rejected.plusSeconds(3_600)));   // iadeden sonra yeniden gönderildi
        assertThat(v.canWithdraw(oldPending)).as("D3: iade son karar değil").isFalse();
        assertThat(v.editUntil(oldPending)).isNull();

        old.setRejectedAt(ISO.format(Instant.now().minusSeconds(8 * 86_400L)));
        assertThat(v.canEdit(old)).isFalse();
        assertThat(v.editUntil(old)).isNull();

        // Ayar 0 → bugünkü kural (yalnız pencere)
        when(appSettings.getInt(eq(WeeklyReportEditRule.KEY), anyInt())).thenReturn(0);
        AccessView strict = service.accessView(USER_T2);
        old.setRejectedAt(ISO.format(rejected));
        assertThat(strict.canEdit(old)).isFalse();
        assertThat(strict.editUntil(old)).isNull();
    }

    @Test
    @DisplayName("can_delete = requireCanDelete: global yönetici her rapor; TEAM_ADMIN kendi takımı + pencere içi + DRAFT/REJECTED; "
            + "iade süresi silmeyi AÇMAZ; USER / PO / AUDIT / kapsamlı müdür asla")
    void canDeleteMirrorsTheGate() {
        WeeklyReport draft = report(2L, "DRAFT", thisWeek());
        WeeklyReport rejected = report(2L, "REJECTED", thisWeek());
        WeeklyReport pending = report(2L, "PENDING_APPROVAL", thisWeek());
        WeeklyReport approvedOld = report(2L, "APPROVED", oldWeek());
        WeeklyReport oldInGrace = report(2L, "DRAFT", oldWeek());
        oldInGrace.setRejectedAt(ISO.format(Instant.now().minusSeconds(86_400L)));

        AccessView admin = service.accessView(ADMIN);
        assertThat(admin.canDelete(approvedOld)).isTrue();
        assertThat(admin.canDelete(report(7L, "DRAFT", oldWeek()))).isTrue();

        AccessView ta = service.accessView(TADMIN_T2);
        assertThat(ta.canDelete(draft)).isTrue();
        assertThat(ta.canDelete(rejected)).isTrue();
        assertThat(ta.canDelete(pending)).isFalse();
        assertThat(ta.canDelete(approvedOld)).isFalse();
        assertThat(ta.canDelete(oldInGrace)).as("iade süresi silmeyi açmaz").isFalse();
        assertThat(ta.canEdit(oldInGrace)).as("ama düzenlemeyi açar").isTrue();
        assertThat(ta.canDelete(report(7L, "DRAFT", thisWeek()))).isFalse();

        assertThat(service.accessView(USER_T2).canDelete(draft)).isFalse();
        assertThat(service.accessView(PO_T2).canDelete(draft)).isFalse();
        assertThat(service.accessView(AUDIT).canDelete(draft)).isFalse();
        assertThat(service.accessView(SCOPED_T2).canDelete(draft)).isFalse();

        WeeklyReport noWeek = report(2L, "DRAFT", thisWeek());
        noWeek.setWeekNo(null);
        assertThat(ta.canDelete(noWeek)).isFalse();
    }

    @Test
    @DisplayName("onay yetkisi: org rolü PO ve TEAM_ADMIN (matris) yalnız kendi takımında; global yönetici her takımda; AUDIT hiçbir şey")
    void approvers() {
        WeeklyReport own = report(2L, "PENDING_APPROVAL", thisWeek());
        WeeklyReport other = report(7L, "PENDING_APPROVAL", thisWeek());
        AccessView po = service.accessView(PO_T2);
        assertThat(po.ownTeamApprover()).isTrue();
        assertThat(po.canApprove(own)).isTrue();
        assertThat(po.canApprove(other)).isFalse();
        assertThat(service.accessView(TADMIN_T2).canApprove(own)).isTrue();

        AccessView admin = service.accessView(ADMIN);
        assertThat(admin.canApprove(other)).isTrue();
        assertThat(admin.canEdit(report(7L, "APPROVED", oldWeek()))).isTrue();
        assertThat(admin.canWithdraw(report(7L, "PENDING_APPROVAL", oldWeek()))).isTrue();
        assertThat(admin.canWithdraw(report(7L, "APPROVED", oldWeek()))).isFalse();   // yalnız onay bekleyen

        AccessView audit = service.accessView(AUDIT);
        assertThat(audit.canApprove(own)).isFalse();
        assertThat(audit.canEdit(report(2L, "DRAFT", thisWeek()))).isFalse();
        assertThat(audit.canWithdraw(own)).isFalse();

        // Kapsamlı müdür (AD ADMIN, global değil): kendi takımının kullanıcısı gibi — onay matris izniyle
        when(permissionService.allows("ADMIN", "weekly_reports.approve", "execute")).thenReturn(true);
        AccessView scoped = service.accessView(SCOPED_T2);
        assertThat(scoped.canApprove(own)).isTrue();
        assertThat(scoped.canApprove(other)).isFalse();

        // Servisin istisna atmayan yardımcıları aynı kuralı söyler
        assertThat(service.canApprove(own, PO_T2)).isTrue();
        assertThat(service.canApprove(other, PO_T2)).isFalse();
        assertThat(service.approverOfOwnTeam(PO_T2)).isTrue();
        assertThat(service.approverOfOwnTeam(USER_T2)).isFalse();
        assertThat(service.approverOfOwnTeam(ADMIN)).isTrue();
        assertThat(service.approverOfOwnTeam(null)).isFalse();
    }

    @Test
    @DisplayName("onay yetkisi okunamazsa bayrak görünümü yine kurulur (onaylayıcı değil sayılır); global yöneticide hiç okunmaz")
    void approverReadFailure() {
        when(userRepo.findOrgRoleById(13L)).thenThrow(new org.springframework.dao.QueryTimeoutException("yavaş"));
        assertThat(service.accessView(PO_T2).ownTeamApprover()).isFalse();
        service.accessView(ADMIN);
        verify(userRepo, never()).findOrgRoleById(1L);
        verify(userRepo, never()).findById(any());
        // ayar okunamazsa iade süresi 0 (temkinli: bugünkü kural)
        org.mockito.Mockito.doThrow(new IllegalStateException("db")).when(appSettings).getInt(eq(WeeklyReportEditRule.KEY), anyInt());
        assertThat(service.rejectedEditDays()).isZero();
        // aralık dışı kayıt kırpılır
        org.mockito.Mockito.doReturn(500).when(appSettings).getInt(eq(WeeklyReportEditRule.KEY), anyInt());
        assertThat(service.rejectedEditDays()).isEqualTo(60);
    }

    @Test
    @DisplayName("D3: iade süresi yalnız iade SON kararsa — iadeden sonra gönderilmiş / onaylanmış / revizyona açılmış rapor süreyle açılmaz")
    void graceOnlyWhenRejectionIsLatest() {
        AccessView v = service.accessView(USER_T2);
        Instant rejected = Instant.now().minusSeconds(2 * 86_400L);
        String rej = ISO.format(rejected);

        WeeklyReport rejectedRow = report(2L, "REJECTED", oldWeek());
        rejectedRow.setRejectedAt(rej);
        rejectedRow.setSubmittedAt(ISO.format(rejected.minusSeconds(3_600)));   // gönderim iadeden önce
        assertThat(v.canEdit(rejectedRow)).isTrue();
        assertThat(v.editUntil(rejectedRow)).isEqualTo(ISO.format(rejected.plusSeconds(7 * 86_400L)));

        // iade → yeniden gönder → onayla → revizyona aç (DRAFT): son karar onay, iade süresi YOK
        WeeklyReport reopened = report(2L, "DRAFT", oldWeek());
        reopened.setRejectedAt(rej);
        reopened.setSubmittedAt(ISO.format(rejected.plusSeconds(600)));
        assertThat(v.canEdit(reopened)).isFalse();
        assertThat(v.editUntil(reopened)).isNull();
        // revizyon onay anını siler ama gönderim anı iadeden sonra — yine YOK; onay anı iadeden sonraysa da YOK
        WeeklyReport approvedAfter = report(2L, "DRAFT", oldWeek());
        approvedAfter.setRejectedAt(rej);
        approvedAfter.setApprovedAt(ISO.format(rejected.plusSeconds(60)));
        assertThat(v.canEdit(approvedAfter)).isFalse();

        // onaylı / onay bekleyen durum hiçbir zaman süreyle açılmaz
        WeeklyReport approved = report(2L, "APPROVED", oldWeek());
        approved.setRejectedAt(rej);
        assertThat(v.editUntil(approved)).isNull();

        // Saf kural (doğruluk tablosu)
        assertThat(WeeklyReportEditRule.graceRejectedAt("REJECTED", rej, null, null)).isEqualTo(rej);
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", rej, ISO.format(rejected.minusSeconds(1)), null)).isEqualTo(rej);
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", rej, rej, rej)).as("aynı an: iade sonrası değil").isEqualTo(rej);
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", rej, ISO.format(rejected.plusSeconds(1)), null)).isNull();
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", rej, null, ISO.format(rejected.plusSeconds(1)))).isNull();
        assertThat(WeeklyReportEditRule.graceRejectedAt("PENDING_APPROVAL", rej, null, null)).isNull();
        assertThat(WeeklyReportEditRule.graceRejectedAt("APPROVED", rej, null, null)).isNull();
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", null, null, null)).isNull();
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", rej, "bozuk", null)).as("okunamayan karşı damga → temkinli").isNull();
        assertThat(WeeklyReportEditRule.graceRejectedAt("DRAFT", "bozuk", null, null)).isNull();
    }

    @Test
    @DisplayName("D6: rolün weekly_reports.crud/edit izni kapalıysa düzenle / geri çek / sil bayrakları false (buton 403 vermesin); global yönetici etkilenmez")
    void crudPermissionGatesFlags() {
        when(permissionService.allows(anyString(), eq("weekly_reports.crud"), eq("edit"))).thenReturn(false);
        WeeklyReport draft = report(2L, "DRAFT", thisWeek());
        WeeklyReport pending = report(2L, "PENDING_APPROVAL", thisWeek());

        AccessView user = service.accessView(USER_T2);
        assertThat(user.crudAllowed()).isFalse();
        assertThat(user.canEdit(draft)).isFalse();
        assertThat(user.canWithdraw(pending)).isFalse();
        AccessView ta = service.accessView(TADMIN_T2);
        assertThat(ta.canDelete(draft)).isFalse();
        assertThat(ta.canApprove(pending)).as("onay ayrı izin (approve) — etkilenmez").isTrue();

        AccessView admin = service.accessView(ADMIN);
        assertThat(admin.crudAllowed()).isTrue();
        assertThat(admin.canEdit(draft)).isTrue();
        assertThat(admin.canDelete(draft)).isTrue();
        verify(permissionService, never()).allows(eq("ADMIN"), eq("weekly_reports.crud"), anyString());

        // izin okunamazsa izin yok sayılır (temkinli)
        when(permissionService.allows(anyString(), eq("weekly_reports.crud"), eq("edit"))).thenThrow(new IllegalStateException("db"));
        assertThat(service.accessView(USER_T2).canEdit(draft)).isFalse();
    }

    @Test
    @DisplayName("O2: onay yetkisi yalnız org rolünü okur (findOrgRoleById) — fotoğraflı tam kullanıcı satırı (findById) ASLA")
    void approverReadsOnlyOrgRole() {
        assertThat(service.approverOfOwnTeam(PO_T2)).isTrue();
        assertThat(service.accessView(PO_T2).ownTeamApprover()).isTrue();
        assertThat(service.approverOfOwnTeam(USER_T2)).isFalse();
        when(userRepo.findOrgRoleById(30L)).thenReturn(List.of());   // satır yok
        assertThat(service.approverOfOwnTeam(new Actor(30L, "yok", "Yok", 2L, "USER"))).isFalse();
        verify(userRepo, never()).findById(any());
        verify(userRepo, times(2)).findOrgRoleById(13L);
    }

    // ── Onaylayıcı listesi ───────────────────────────────────────────────────────────────────────────────────────

    private static Object[] row(long id, String username, String display, String email, String orgRole, String systemRole) {
        return new Object[] { id, username, display, null, null, email, orgRole, systemRole };
    }

    private static EscalationContact poContact(String name, String email) {
        EscalationContact c = new EscalationContact();
        c.setRole("PO"); c.setName(name); c.setEmail(email); c.setActive(true); c.setTeamId(2L);
        return c;
    }

    @Test
    @DisplayName("onaylayıcı listesi (D7): PO kullanıcıları, PO kişileri, TEAM_ADMIN'ler; ADMIN (global / kapsamlı) ve matristen izin almış diğer roller YOK; aynı kişi bir kez; e-postasız / yalnız pasife ait kişi yok; ön ek kuralıyla girişe kapalı hesap yok")
    void approverList() {
        when(userRepo.findActiveApproverRowsByTeam(eq(2L), any())).thenReturn(List.of(
                row(20, "ayse", "Ayşe PO", "ayse@x.com", "PO", "USER"),
                row(21, "ali", null, "ali@x.com", "TECH", "TEAM_ADMIN"),
                row(22, "veli", "Veli", "veli@x.com", "TECH", "USER"),        // onay yetkisi yok
                row(23, "MPayse", "Ayşe (MP)", "AYSE@x.com", "PO", "USER"),  // aynı e-posta → bir kez
                row(24, "MPkemal", "Kemal", "kemal@x.com", "PO", "USER"),    // ön ek kuralı reddeder
                row(25, "boss", "Genel Yönetici", "boss@x.com", "TECH", "ADMIN"),   // ADMIN listelenmez (D7)
                row(26, "dnt", "Denetçi", "dnt@x.com", null, "AUDIT")));
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "PO")).thenReturn(List.of(
                poContact("Ayşe Kişi", "ayse@x.com"),     // kullanıcıyla aynı adres → bir kez
                poContact("Posta Kutusu", "po-kutu@x.com"),
                poContact("Pasif Kişi", "pasif@x.com"),   // yalnız pasife ait
                poContact("Adressiz", " ")));
        UsernamePrefixPolicy prefix = mock(UsernamePrefixPolicy.class);
        when(prefix.active()).thenReturn(true);
        when(prefix.allows(anyString())).thenAnswer(i -> !String.valueOf((Object) i.getArgument(0)).startsWith("MPkemal"));
        InactiveRecipientGuard guard = mock(InactiveRecipientGuard.class);
        when(guard.withoutInactive(any(), any())).thenAnswer(i -> i.getArgument(0));
        when(guard.isInactiveOnlyEmail("pasif@x.com")).thenReturn(true);
        ReflectionTestUtils.setField(service, "usernamePrefix", prefix);
        ReflectionTestUtils.setField(service, "inactiveGuard", guard);

        Approvers a = service.approvers(2L);
        assertThat(a.items()).extracting(Approver::kind).containsExactly("po", "po_contact", "team_admin");
        assertThat(a.items()).extracting(Approver::name).containsExactly("Ayşe PO", "Posta Kutusu", "ali");
        assertThat(a.total()).isEqualTo(3);
        // matris izni yalnız TEAM_ADMIN için ve rol başına bir kez sorulur; USER / ADMIN / AUDIT matrisle onaylayıcı OLMAZ
        verify(permissionService, times(1)).allows("TEAM_ADMIN", "weekly_reports.approve", "execute");
        verify(permissionService, never()).allows("USER", "weekly_reports.approve", "execute");
        verify(permissionService, never()).allows("ADMIN", "weekly_reports.approve", "execute");
        assertThat(service.approvers(null).items()).isEmpty();
    }

    @Test
    @DisplayName("D7: TEAM_ADMIN'in onay matris izni kapatılmışsa listelenmez (onaylayamaz — liste onay ucunun kapısıyla aynı)")
    void teamAdminWithoutApproveNotListed() {
        when(permissionService.allows("TEAM_ADMIN", "weekly_reports.approve", "execute")).thenReturn(false);
        when(userRepo.findActiveApproverRowsByTeam(eq(2L), any())).thenReturn(List.<Object[]>of(
                row(21, "ali", "Ali", "ali@x.com", "TECH", "TEAM_ADMIN")));
        assertThat(service.approvers(2L).items()).isEmpty();
    }

    @Test
    @DisplayName("onaylayıcı listesi en çok 20 satır; total kırpmadan önceki sayı; okuma hatası FIRLAR (çağıran 'okunamadı' der)")
    void approverListCapAndFailure() {
        List<Object[]> many = new ArrayList<>();
        for (int i = 0; i < 30; i++) many.add(row(100 + i, "po" + i, "PO " + i, "po" + i + "@x.com", "PO", "USER"));
        when(userRepo.findActiveApproverRowsByTeam(eq(2L), any())).thenReturn(many);
        Approvers a = service.approvers(2L);
        assertThat(a.items()).hasSize(WeeklyReportService.APPROVERS_MAX);
        assertThat(a.total()).isEqualTo(30);

        when(userRepo.findActiveApproverRowsByTeam(anyLong(), any())).thenThrow(new org.springframework.dao.QueryTimeoutException("x"));
        assertThatThrownBy(() -> service.approvers(2L)).isInstanceOf(org.springframework.dao.DataAccessException.class);
    }
}
