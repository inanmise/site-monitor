package com.sitemonitor.service;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.EscalationContact;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.model.WeeklyReportComment;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.EscalationContactRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.WeeklyReportCommentRepository;
import com.sitemonitor.repository.WeeklyReportImageRepository;
import com.sitemonitor.repository.WeeklyReportMailRepository;
import com.sitemonitor.repository.WeeklyReportRepository;
import com.sitemonitor.service.WeeklyReportService.Actor;
import com.sitemonitor.service.WeeklyReportService.StateChangedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Onaydan geri çekme (2026-11-26, P3) ve karar izi (P2) — servis kuralları (mock depo; gerçek SQL yarışı
 * {@code WeeklyReportWithdrawRaceTest}'te). Geri çekme: PENDING_APPROVAL → DRAFT, sürüm +1, belirtecin SÜRESİ biter ama
 * belirteç KALIR (PO'nun bağlantısı "takım geri çekti" der); posta yok; yorum dizisine WITHDRAW.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WeeklyReportWithdrawTest {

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
    @Mock WeeklyReportCommentRepository commentRepo;

    private WeeklyReportService service;

    private static final Actor ADMIN   = new Actor(1L, "admin", "Admin", null, "ADMIN");
    private static final Actor AUDIT   = new Actor(2L, "audit", "Denetçi", null, "AUDIT");
    private static final Actor USER_T2 = new Actor(10L, "user2", "Kullanıcı İki", 2L, "USER");
    private static final Actor USER_T7 = new Actor(11L, "user7", "Kullanıcı Yedi", 7L, "USER");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        service = new WeeklyReportService(reportRepo, imageRepo, mailRepo, teamRepo, userRepo, contactRepo, emailService,
                new ObjectMapper(), appSettings, permissionService, kpiService, monitoringStatsService,
                org.mockito.Mockito.mock(com.sitemonitor.repository.DomainMonitorRepository.class),
                org.mockito.Mockito.mock(com.sitemonitor.repository.DomainCheckRepository.class));
        ReflectionTestUtils.setField(service, "commentRepo", commentRepo);
        when(appSettings.getString(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        when(reportRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        WeeklyReportClaimStubs.allWin(reportRepo);
        when(mailRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(commentRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(emailService.fromAddress()).thenReturn("sitemonitor@test");
        when(emailService.sendHtml(any(), any(), anyString(), anyString(), any())).thenReturn("SENT");
        when(emailService.buildWeeklyReportRejectedHtml(any(), any(), any(), any(), anyBoolean())).thenReturn("<html/>");
        when(emailService.buildWeeklyReportHtml(any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(), any(), any()))
                .thenReturn("<html/>");
        when(imageRepo.findByReportIdOrderByIdAsc(anyLong())).thenReturn(List.of());
        Team t = new Team();
        t.setId(2L); t.setName("TakimA"); t.setEmail("takim@test.com"); t.setWeeklyReportsEnabled(true);
        when(teamRepo.findById(2L)).thenReturn(Optional.of(t));
        EscalationContact manager = new EscalationContact();
        manager.setRole("MANAGER"); manager.setName("Ali Müdür"); manager.setEmail("mudur@test.com"); manager.setActive(true);
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "MANAGER")).thenReturn(List.of(manager));
        when(userRepo.findByTeamIdAndOrgRoleAndActiveTrue(anyLong(), anyString())).thenReturn(List.of());
    }

    private static WeeklyReport report(Long id, String status, LocalDate week) {
        WeeklyReport r = new WeeklyReport();
        r.setId(id); r.setTeamId(2L);
        r.setReportYear(week.get(WeekFields.ISO.weekBasedYear()));
        r.setWeekNo(week.get(WeekFields.ISO.weekOfWeekBasedYear()));
        r.setWeekLabel("W" + r.getWeekNo());
        r.setStatus(status);
        r.setVersion(4);
        r.setContentJson(WeeklyReportService.DEFAULT_TEMPLATE_JSON);
        return r;
    }

    private static WeeklyReport pending(Long id) {
        WeeklyReport r = report(id, "PENDING_APPROVAL", WeeklyReportService.today());
        r.setApprovalToken("TOK"); r.setApprovalTokenExpiresAt(ISO.format(Instant.now().plusSeconds(86_400)));
        r.setSubmittedAt(ISO.format(Instant.now().minusSeconds(60))); r.setSubmittedBy("Kullanıcı İki");
        return r;
    }

    private List<WeeklyReportComment> savedComments(int expected) {
        ArgumentCaptor<WeeklyReportComment> c = ArgumentCaptor.forClass(WeeklyReportComment.class);
        verify(commentRepo, times(expected)).save(c.capture());
        return c.getAllValues();
    }

    // ── Geri çekme kuralları ─────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("takım üyesi kendi raporunu geri çeker: DRAFT + sürüm +1 + süre biter + belirteç KALIR; WITHDRAW yorumu; posta YOK")
    void teamMemberWithdraws() {
        WeeklyReport r = pending(5L);
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));

        WeeklyReport out = service.withdraw(5L, USER_T2);

        verify(reportRepo).claimWithdraw(eq(5L), eq("Kullanıcı İki"), anyString());
        assertThat(out.getStatus()).isEqualTo("DRAFT");
        assertThat(out.getVersion()).isEqualTo(5);
        assertThat(out.getApprovalToken()).isEqualTo("TOK");
        assertThat(out.getApprovalTokenExpiresAt()).isNull();
        assertThat(out.getUpdatedBy()).isEqualTo("Kullanıcı İki");
        List<WeeklyReportComment> cs = savedComments(1);
        assertThat(cs.get(0).getKind()).isEqualTo("WITHDRAW");
        assertThat(cs.get(0).getAuthor()).isEqualTo("Kullanıcı İki");
        assertThat(cs.get(0).getAuthorId()).isEqualTo(10L);
        verify(emailService, never()).sendHtml(any(), any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("global yönetici pencere dışındaki raporu da geri çeker")
    void adminOutsideWindow() {
        WeeklyReport r = pending(5L);
        LocalDate old = WeeklyReportService.today().minusWeeks(5);
        r.setReportYear(old.get(WeekFields.ISO.weekBasedYear())); r.setWeekNo(old.get(WeekFields.ISO.weekOfWeekBasedYear()));
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));
        assertThat(service.withdraw(5L, ADMIN).getStatus()).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("AUDIT, başka takım ve pencere dışı (iade süresi yok) 403; sahiplenme hiç denenmez")
    void refusedActors() {
        WeeklyReport r = pending(5L);
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));
        assertThatThrownBy(() -> service.withdraw(5L, AUDIT)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.withdraw(5L, USER_T7)).isInstanceOf(SecurityException.class);

        LocalDate old = WeeklyReportService.today().minusWeeks(3);
        r.setReportYear(old.get(WeekFields.ISO.weekBasedYear())); r.setWeekNo(old.get(WeekFields.ISO.weekOfWeekBasedYear()));
        assertThatThrownBy(() -> service.withdraw(5L, USER_T2))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("bir önceki haftanın");
        verify(reportRepo, never()).claimWithdraw(any(), any(), any());
        verify(commentRepo, never()).save(any());
    }

    @Test
    @DisplayName("D3: iadeden sonra YENİDEN gönderilmiş (onay bekleyen) rapor iade süresiyle açılmaz — pencere dışında takım 403, global yönetici geri çeker")
    void graceDoesNotOpenResubmittedReport() {
        when(appSettings.getInt(eq(WeeklyReportEditRule.KEY), anyInt())).thenReturn(7);
        WeeklyReport r = pending(5L);
        LocalDate old = WeeklyReportService.today().minusWeeks(4);
        r.setReportYear(old.get(WeekFields.ISO.weekBasedYear())); r.setWeekNo(old.get(WeekFields.ISO.weekOfWeekBasedYear()));
        r.setRejectedAt(ISO.format(Instant.now().minusSeconds(2 * 86_400L)));   // iade 2 gün önce, gönderim 1 dk önce
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));

        assertThatThrownBy(() -> service.withdraw(5L, USER_T2))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("bir önceki haftanın")
                .hasMessageNotContaining("7 gün");                      // süre bu raporu açmaz — metin onu vaat etmez
        verify(reportRepo, never()).claimWithdraw(any(), any(), any());
        WeeklyReportService.AccessView v = new WeeklyReportService.AccessView(USER_T2, 7, Instant.now(), false);
        assertThat(v.canWithdraw(r)).isFalse();
        assertThat(v.editUntil(r)).isNull();

        assertThat(service.withdraw(5L, ADMIN).getStatus()).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("yanlış durum → 409 WEEKLY_REPORT_STATE_CHANGED + açıklayıcı metin; hiç gönderilmemiş taslak 'onaydan geri çekilecek gönderim yok' (D5)")
    void wrongStatus409() {
        WeeklyReport draft = report(5L, "DRAFT", WeeklyReportService.today());          // hiç gönderilmemiş: belirteç yok
        WeeklyReport approved = report(6L, "APPROVED", WeeklyReportService.today());
        WeeklyReport rejected = report(7L, "REJECTED", WeeklyReportService.today());
        WeeklyReport withdrawn = report(8L, "DRAFT", WeeklyReportService.today());
        withdrawn.setApprovalToken("TOK");                                               // geri çekme belirteci bırakır
        when(reportRepo.findById(5L)).thenReturn(Optional.of(draft));
        when(reportRepo.findById(6L)).thenReturn(Optional.of(approved));
        when(reportRepo.findById(7L)).thenReturn(Optional.of(rejected));
        when(reportRepo.findById(8L)).thenReturn(Optional.of(withdrawn));

        assertThatThrownBy(() -> service.withdraw(5L, USER_T2)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("onaydan geri çekilecek bir gönderim yok")
                .hasMessageNotContaining("zaten onaydan geri çekilmiş")
                .satisfies(e -> assertThat(((StateChangedException) e).currentStatus()).isEqualTo("DRAFT"));
        assertThatThrownBy(() -> service.withdraw(8L, USER_T2)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("zaten onaydan geri çekilmiş");
        assertThatThrownBy(() -> service.withdraw(6L, USER_T2)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("revizyona açın");
        assertThatThrownBy(() -> service.withdraw(7L, USER_T2)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("geri çekmeye gerek yok");
        verify(reportRepo, never()).claimWithdraw(any(), any(), any());
    }

    @Test
    @DisplayName("yarış kaybı: sahiplenme 0 satır (bu arada onaylandı) → 409 güncel durum APPROVED; yorum YOK")
    void lostClaim409() {
        WeeklyReport r = pending(5L);
        WeeklyReport nowApproved = pending(5L);
        nowApproved.setStatus("APPROVED"); nowApproved.setApprovalToken(null);
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r), Optional.of(nowApproved));
        when(reportRepo.claimWithdraw(any(), any(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.withdraw(5L, USER_T2)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("onaylandı")
                .satisfies(e -> {
                    StateChangedException s = (StateChangedException) e;
                    assertThat(s.currentStatus()).isEqualTo("APPROVED");
                    assertThat(s.getCode()).isEqualTo(StateChangedException.CODE);
                });
        verify(commentRepo, never()).save(any());
    }

    @Test
    @DisplayName("onay isteği geri çekmeyle yarışı kaybederse (güncel DRAFT) 'takım geri çekti' der")
    void approveLostToWithdraw_message() {
        assertThat(WeeklyReportService.lostMessage("approve", "DRAFT")).contains("geri çekildi");
        assertThat(WeeklyReportService.lostMessage("reject", "DRAFT")).contains("geri çekildi");
        assertThat(WeeklyReportService.lostMessage("approve", "APPROVED")).contains("zaten onaylanmış");   // bugünkü metin
    }

    // ── E-posta bağlantısı geri çekilmiş raporda ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("geri çekilmiş raporun bağlantısı: durum 'withdrawn' (süre dolmuş sayılmadan önce); onay / iade nötr 409, sahiplenme YOK")
    void linkAfterWithdraw() {
        WeeklyReport r = report(5L, "DRAFT", WeeklyReportService.today());
        r.setApprovalToken("TOK"); r.setApprovalTokenExpiresAt(null);   // geri çekme süreyi bitirdi
        when(reportRepo.findByApprovalToken("TOK")).thenReturn(Optional.of(r));

        Map<String, Object> st = service.approvalTokenStatus("TOK");
        assertThat(st.get("valid")).isEqualTo(false);
        assertThat(st.get("reason")).isEqualTo("withdrawn");

        assertThatThrownBy(() -> service.approveViaToken("TOK")).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("onaydan geri çekildi");
        assertThatThrownBy(() -> service.rejectViaToken("TOK", "not")).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("onaydan geri çekildi");
        verify(reportRepo, never()).claimApproveByToken(any(), any(), any(), any());
        verify(reportRepo, never()).claimRejectByToken(any(), any(), any(), any(), any());
        verify(emailService, never()).sendHtml(any(), any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("bağlantı onayı geri çekmeyle yarışı kaybeder (sahiplenme 0, satır DRAFT + aynı belirteç) → 'takım geri çekti'")
    void linkLostToWithdraw() {
        WeeklyReport r = pending(5L);
        WeeklyReport withdrawn = pending(5L);
        withdrawn.setStatus("DRAFT"); withdrawn.setApprovalTokenExpiresAt(null);
        when(reportRepo.findByApprovalToken("TOK")).thenReturn(Optional.of(r));
        when(reportRepo.findById(5L)).thenReturn(Optional.of(withdrawn));
        when(reportRepo.claimApproveByToken(any(), any(), any(), any())).thenReturn(0);
        when(reportRepo.claimRejectByToken(any(), any(), any(), any(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.approveViaToken("TOK")).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("onaydan geri çekildi");
        assertThatThrownBy(() -> service.rejectViaToken("TOK", null)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("onaydan geri çekildi");
        verify(emailService, never()).sendHtml(any(), any(), anyString(), anyString(), any());
        verify(commentRepo, never()).save(any());
    }

    @Test
    @DisplayName("süresi dolmuş bağlantının metni çözümü söyler (geri çek + yeniden gönder → yeni bağlantı)")
    void expiredLinkTellsTheWayOut() {
        WeeklyReport r = pending(5L);
        r.setApprovalTokenExpiresAt(ISO.format(Instant.now().minusSeconds(60)));
        when(reportRepo.findByApprovalToken("TOK")).thenReturn(Optional.of(r));
        assertThatThrownBy(() -> service.approveViaToken("TOK")).isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(StateChangedException.class)
                .hasMessageContaining("süresi dolmuş").hasMessageContaining("geri çekip yeniden onaya");
        assertThat(service.approvalTokenStatus("TOK").get("reason")).isEqualTo("expired");
    }

    // ── Karar izi (P2) ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("P2: bağlantıyla onay APPROVE yorumu yazar — yazar '<PO adı> (e-posta bağlantısı)', kullanıcı kimliği YOK")
    void linkApproveWritesComment() {
        WeeklyReport r = pending(5L);
        when(reportRepo.findByApprovalToken("TOK")).thenReturn(Optional.of(r));
        AppUser po = new AppUser(); po.setId(40L); po.setUsername("ayse"); po.setDisplayName("Ayşe Yılmaz"); po.setOrgRole("PO");
        when(userRepo.findByTeamIdAndOrgRoleAndActiveTrue(2L, "PO")).thenReturn(List.of(po));

        service.approveViaToken("TOK");

        List<WeeklyReportComment> cs = savedComments(1);
        assertThat(cs.get(0).getKind()).isEqualTo("APPROVE");
        assertThat(cs.get(0).getAuthor()).isEqualTo("Ayşe Yılmaz (e-posta bağlantısı)");
        assertThat(cs.get(0).getAuthorId()).isNull();
        assertThat(cs.get(0).getText()).isNull();
    }

    @Test
    @DisplayName("P2: bağlantıyla iade REJECT yorumu yazar; not yalnız PO yazdıysa (boş notun varsayılan metni yoruma girmez); PO kullanıcısı yoksa yazar 'PO (e-posta bağlantısı)'")
    void linkRejectWritesComment() {
        WeeklyReport r = pending(5L);
        when(reportRepo.findByApprovalToken("TOK")).thenReturn(Optional.of(r));
        service.rejectViaToken("TOK", "  Madde 4 eksik  ");

        WeeklyReport r2 = pending(6L);
        r2.setApprovalToken("TOK2");
        when(reportRepo.findByApprovalToken("TOK2")).thenReturn(Optional.of(r2));
        service.rejectViaToken("TOK2", "   ");

        List<WeeklyReportComment> cs = savedComments(2);
        assertThat(cs).extracting(WeeklyReportComment::getKind).containsExactly("REJECT", "REJECT");
        assertThat(cs.get(0).getText()).isEqualTo("Madde 4 eksik");
        assertThat(cs.get(1).getText()).isNull();
        assertThat(cs).extracting(WeeklyReportComment::getAuthor).containsOnly("PO (e-posta bağlantısı)");
        assertThat(r2.getRejectNote()).contains("neden belirtilmedi");   // rapordaki not bugünkü gibi
    }

    @Test
    @DisplayName("P2: uzun PO adı yazar sütununa (120) sığar, son ek korunur")
    void linkAuthorFits() {
        Actor a = WeeklyReportService.linkCommentActor("A".repeat(300), 2L);
        assertThat(a.display()).hasSize(120).endsWith(" (e-posta bağlantısı)");
        assertThat(WeeklyReportService.linkCommentActor(null, 2L).display()).isEqualTo("PO (e-posta bağlantısı)");
        assertThat(WeeklyReportService.linkCommentActor(WeeklyReportService.PO_LINK_FALLBACK, 2L).display())
                .isEqualTo("PO (e-posta bağlantısı)");
        assertThat(a.userId()).isNull();
    }

    @Test
    @DisplayName("P2: yeniden gönderim RESEND yorumu yazar (kazanan istek); kaybeden yazmaz")
    void resendWritesComment() {
        WeeklyReport r = report(5L, "APPROVED", WeeklyReportService.today());
        r.setApprovedAt("2026-11-20T10:00:00"); r.setApprovedBy("Admin");
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));

        service.resend(5L, ADMIN);
        List<WeeklyReportComment> cs = savedComments(1);
        assertThat(cs.get(0).getKind()).isEqualTo("RESEND");
        assertThat(cs.get(0).getAuthor()).isEqualTo("Admin");

        when(reportRepo.claimResend(any(), anyInt(), any(), any())).thenReturn(0);
        assertThatThrownBy(() -> service.resend(5L, ADMIN)).isInstanceOf(StateChangedException.class);
        verify(commentRepo, times(1)).save(any());
    }

    // ── Sürüme bağlı karar / geri çekme (inceleme O1 / D1) ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("O1: PO'nun açtığı sürüm eskiyse onay / iade 409 'rapor değişti' + güncel durum; sahiplenme ve posta YOK")
    void staleVersionDecision409() {
        WeeklyReport r = pending(5L);   // sürüm 4
        when(reportRepo.findById(5L)).thenReturn(Optional.of(r));

        assertThatThrownBy(() -> service.approve(5L, ADMIN, 3)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("siz açtıktan sonra değişti").hasMessageContaining("karar verilmedi")
                .satisfies(e -> assertThat(((StateChangedException) e).currentStatus()).isEqualTo("PENDING_APPROVAL"));
        assertThatThrownBy(() -> service.reject(5L, "not", ADMIN, 2)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("siz açtıktan sonra değişti");
        assertThatThrownBy(() -> service.withdraw(5L, USER_T2, 3)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("onaydan geri çekilmedi");

        verify(reportRepo, never()).claimApprove(any(), any(), any());
        verify(reportRepo, never()).claimApproveAtVersion(any(), anyInt(), any(), any());
        verify(reportRepo, never()).claimRejectAtVersion(any(), anyInt(), any(), any(), any());
        verify(reportRepo, never()).claimWithdrawAtVersion(any(), anyInt(), any(), any());
        verify(emailService, never()).sendHtml(any(), any(), anyString(), anyString(), any());
        verify(commentRepo, never()).save(any());
    }

    @Test
    @DisplayName("O1: sürüm eşleşirse sürüme bağlı sahiplenme kullanılır; sürümsüz istek bugünkü sahiplenmeyi kullanır")
    void matchingVersionUsesBoundClaim() {
        when(reportRepo.findById(5L)).thenReturn(Optional.of(pending(5L)));
        service.approve(5L, ADMIN, 4);
        verify(reportRepo).claimApproveAtVersion(eq(5L), eq(4), eq("Admin"), anyString());
        verify(reportRepo, never()).claimApprove(any(), any(), any());

        when(reportRepo.findById(6L)).thenReturn(Optional.of(pending(6L)));
        service.reject(6L, "eksik", ADMIN, 4);
        verify(reportRepo).claimRejectAtVersion(eq(6L), eq(4), eq("eksik"), eq("Admin"), anyString());

        when(reportRepo.findById(7L)).thenReturn(Optional.of(pending(7L)));
        service.withdraw(7L, USER_T2, 4);
        verify(reportRepo).claimWithdrawAtVersion(eq(7L), eq(4), eq("Kullanıcı İki"), anyString());

        when(reportRepo.findById(8L)).thenReturn(Optional.of(pending(8L)));
        service.approve(8L, ADMIN, null);
        verify(reportRepo).claimApprove(eq(8L), eq("Admin"), anyString());
    }

    @Test
    @DisplayName("D1: sürüm denetimi geçti ama sahiplenme 0 satır ve rapor HÂLÂ onay bekliyor (arada geri çek + yeniden gönder) → 'rapor değişti'")
    void boundClaimLostToResubmission() {
        WeeklyReport opened = pending(5L);                  // sürüm 4 açıldı
        WeeklyReport resubmitted = pending(5L);
        resubmitted.setVersion(6); resubmitted.setApprovalToken("YENI");
        when(reportRepo.findById(5L)).thenReturn(Optional.of(opened), Optional.of(resubmitted));
        when(reportRepo.claimWithdrawAtVersion(any(), anyInt(), any(), any())).thenReturn(0);
        when(reportRepo.claimApproveAtVersion(any(), anyInt(), any(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.withdraw(5L, USER_T2, 4)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("onaydan geri çekilmedi")
                .satisfies(e -> assertThat(((StateChangedException) e).currentStatus()).isEqualTo("PENDING_APPROVAL"));

        when(reportRepo.findById(5L)).thenReturn(Optional.of(opened), Optional.of(resubmitted));
        assertThatThrownBy(() -> service.approve(5L, ADMIN, 4)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("karar verilmedi ve e-posta gönderilmedi");
        verify(emailService, never()).sendHtml(any(), any(), anyString(), anyString(), any());
        verify(commentRepo, never()).save(any());
    }

    @Test
    @DisplayName("sürümlü onay / iade bayat DRAFT'ta: geri çekilmişse 'takım geri çekti', belirteçsiz taslakta genel 'rapor değişti' (D5)")
    void versionedDecisionOnDraft() {
        WeeklyReport withdrawn = report(5L, "DRAFT", WeeklyReportService.today());
        withdrawn.setApprovalToken("TOK");
        WeeklyReport reopened = report(6L, "DRAFT", WeeklyReportService.today());
        when(reportRepo.findById(5L)).thenReturn(Optional.of(withdrawn));
        when(reportRepo.findById(6L)).thenReturn(Optional.of(reopened));
        assertThatThrownBy(() -> service.approve(5L, ADMIN, 4)).isInstanceOf(StateChangedException.class)
                .hasMessageContaining("onaydan geri çekildi");
        assertThatThrownBy(() -> service.reject(6L, "x", ADMIN, 4)).isInstanceOf(StateChangedException.class)
                .hasMessageNotContaining("geri çekildi")
                .hasMessageContaining("başka bir işlemle değişti");
    }
}
