package com.sitemonitor.service;

import com.sitemonitor.model.EscalationContact;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.EscalationContactRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.WeeklyReportCommentRepository;
import com.sitemonitor.repository.WeeklyReportImageRepository;
import com.sitemonitor.repository.WeeklyReportMailRepository;
import com.sitemonitor.repository.WeeklyReportRepository;
import com.sitemonitor.service.WeeklyReportService.Actor;
import com.sitemonitor.service.WeeklyReportService.StateChangedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/**
 * Onaydan geri çekme (2026-11-26, P3) İKİ İSTEK yarışında — gerçek SQL (H2), test işlemi KAPALI ({@code NOT_SUPPORTED}):
 * her sahiplenme kendi işleminde kesinleşir. Bir engel iki isteği de durum denetiminden SONRA, sahiplenmeden ÖNCE
 * bekletir (ikisi de raporu "onay bekliyor" okumuştur). Yalnız biri kazanır; kaybeden açıklayıcı 409 alır ve hiçbir şey
 * göndermez / yazmaz.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class WeeklyReportWithdrawRaceTest {

    @Autowired WeeklyReportRepository reportRepo;
    @Autowired WeeklyReportMailRepository mailRepo;
    @Autowired WeeklyReportImageRepository imageRepo;
    @Autowired WeeklyReportCommentRepository commentRepo;

    private final TeamRepository teamRepo = mock(TeamRepository.class);
    private final AppUserRepository userRepo = mock(AppUserRepository.class);
    private final EscalationContactRepository contactRepo = mock(EscalationContactRepository.class);
    private final EmailNotificationService email = mock(EmailNotificationService.class);
    private final AppSettingsService appSettings = mock(AppSettingsService.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final WeeklyReportKpiService kpi = mock(WeeklyReportKpiService.class);
    private final UserPushService push = mock(UserPushService.class);

    private WeeklyReportService pod1;
    private WeeklyReportService pod2;
    private ExecutorService pool;
    private CyclicBarrier barrier;
    private final AtomicInteger hits = new AtomicInteger();
    /** Engel noktaları: geri çekme ayar okuması (iade süresi), müdür okuması (onay), PO adı okuması (bağlantı iadesi). */
    private volatile boolean hookSettings;
    private volatile boolean hookManager;
    private volatile boolean hookPoName;

    private static final Actor ADMIN_B = new Actor(2L, "admin2", "Admin B", null, "ADMIN");
    private static final Actor USER_T2 = new Actor(10L, "user2", "Kullanıcı İki", 2L, "USER");
    private static final Actor USER_T2_TAB2 = new Actor(10L, "user2", "Kullanıcı İki", 2L, "USER");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        commentRepo.deleteAll();
        mailRepo.deleteAll();
        imageRepo.deleteAll();
        reportRepo.deleteAll();
        pod1 = service();
        pod2 = service();
        pool = Executors.newFixedThreadPool(2);
        barrier = new CyclicBarrier(2);
        hits.set(0);
        hookSettings = hookManager = hookPoName = false;

        Team t = new Team();
        t.setId(2L); t.setName("TakimA"); t.setEmail("takim@test.com"); t.setWeeklyReportsEnabled(true);
        when(teamRepo.findById(2L)).thenReturn(Optional.of(t));
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "MANAGER")).thenAnswer(inv -> {
            if (hookManager) hook();
            return List.of(contact("MANAGER", "Ali Müdür", "mudur@test.com"));
        });
        when(contactRepo.findByTeamIdAndRoleAndActiveTrue(2L, "PO")).thenReturn(List.of(contact("PO", "PO", "po@test.com")));
        when(userRepo.findByTeamIdAndOrgRoleAndActiveTrue(anyLong(), anyString())).thenAnswer(inv -> {
            if (hookPoName) hook();
            return List.of();
        });
        when(appSettings.getString(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        when(appSettings.getInt(eq(WeeklyReportEditRule.KEY), anyInt())).thenAnswer(inv -> {
            if (hookSettings) hook();
            return 7;
        });
        when(email.fromAddress()).thenReturn("sitemonitor@test");
        when(email.sendHtml(any(), any(), anyString(), anyString(), any())).thenReturn("SENT");
        when(email.buildWeeklyReportRejectedHtml(any(), any(), any(), any(), anyBoolean())).thenReturn("<html>iade</html>");
        when(email.buildWeeklyReportHtml(any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(), any(), any()))
                .thenReturn("<html>rapor</html>");
        when(push.weeklyManagerEnabled()).thenReturn(true);
        when(push.weeklyTeamEnabled()).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    private WeeklyReportService service() {
        WeeklyReportService s = new WeeklyReportService(reportRepo, imageRepo, mailRepo, teamRepo, userRepo, contactRepo,
                email, new ObjectMapper(), appSettings, permissions, kpi, mock(MonitoringWeeklyStatsService.class),
                mock(com.sitemonitor.repository.DomainMonitorRepository.class),
                mock(com.sitemonitor.repository.DomainCheckRepository.class));
        ReflectionTestUtils.setField(s, "imageMaxBytes", 2L * 1024 * 1024);
        ReflectionTestUtils.setField(s, "commentRepo", commentRepo);
        ReflectionTestUtils.setField(s, "userPushService", push);
        return s;
    }

    /** İlk iki engel noktası buluşur (iki istek de denetimi geçti, sahiplenmeye uzanıyor); sonrakiler beklemez. */
    private void hook() {
        if (hits.incrementAndGet() > 2) return;
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("engel beklenemedi", e);
        }
    }

    private static EscalationContact contact(String role, String name, String mail) {
        EscalationContact c = new EscalationContact();
        c.setRole(role); c.setName(name); c.setEmail(mail); c.setActive(true); c.setTeamId(2L);
        return c;
    }

    /** Bu haftanın onay bekleyen raporu (takım üyesi için pencere içi). */
    private Long pending(String token) {
        LocalDate today = WeeklyReportService.today();
        WeeklyReport r = new WeeklyReport();
        r.setTeamId(2L);
        r.setReportYear(today.get(WeekFields.ISO.weekBasedYear()));
        r.setWeekNo(today.get(WeekFields.ISO.weekOfWeekBasedYear()));
        r.setWeekLabel("bu hafta");
        r.setStatus("PENDING_APPROVAL");
        r.setContentJson(WeeklyReportService.DEFAULT_TEMPLATE_JSON);
        r.setVersion(3);
        r.setApprovalToken(token);
        r.setApprovalTokenExpiresAt(ISO.format(Instant.now().plusSeconds(86_400)));
        r.setSubmittedAt(ISO.format(Instant.now().minusSeconds(120)));
        r.setSubmittedBy("Kullanıcı İki");
        return reportRepo.save(r).getId();
    }

    private List<Object> race(Callable<Object> a, Callable<Object> b) throws Exception {
        List<Future<Object>> fs = new ArrayList<>();
        for (Callable<Object> c : List.of(a, b)) {
            fs.add(pool.submit(() -> {
                try {
                    return c.call();
                } catch (Exception e) {
                    return e;
                }
            }));
        }
        List<Object> out = new ArrayList<>();
        for (Future<Object> f : fs) out.add(f.get(30, TimeUnit.SECONDS));
        return out;
    }

    private static List<StateChangedException> losers(List<Object> results) {
        return results.stream().filter(StateChangedException.class::isInstance).map(StateChangedException.class::cast).toList();
    }

    private static void noUnexpectedErrors(List<Object> results) {
        for (Object o : results) {
            if (o instanceof Exception e && !(e instanceof StateChangedException)) {
                throw new AssertionError("beklenmeyen hata: " + e, e);
            }
        }
    }

    private long managerMails() {
        return mockingDetails(email).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("sendHtml"))
                .filter(i -> String.valueOf((Object) i.getArgument(2)).contains("Haftalık Rapor —"))
                .count();
    }

    private long teamMails() {
        return mockingDetails(email).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("sendHtml"))
                .filter(i -> String.valueOf((Object) i.getArgument(2)).contains("iade edildi"))
                .count();
    }

    private List<String> commentKinds(Long id) {
        return commentRepo.findByReportIdOrderByCreatedAtAsc(id).stream().map(c -> c.getKind()).toList();
    }

    @Test
    @DisplayName("geri çekme ∥ uygulama içi onay → TEK kazanan; geri çekme kazanırsa müdüre posta YOK, kaybeden onay 'takım geri çekti' der")
    void withdrawVsApprove() throws Exception {
        hookSettings = true;
        hookManager = true;
        Long id = pending("TOKA");

        List<Object> res = race(() -> pod1.withdraw(id, USER_T2), () -> pod2.approve(id, ADMIN_B));

        noUnexpectedErrors(res);
        assertThat(losers(res)).hasSize(1);
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getVersion()).isEqualTo(4);   // tek geçiş: 3 → 4
        boolean withdrawWon = !(res.get(0) instanceof Exception);
        if (withdrawWon) {
            assertThat(db.getStatus()).isEqualTo("DRAFT");
            assertThat(db.getApprovalToken()).isEqualTo("TOKA");   // belirteç kalır, süresi biter
            assertThat(db.getApprovalTokenExpiresAt()).isNull();
            assertThat(managerMails()).isZero();
            assertThat(losers(res).get(0).currentStatus()).isEqualTo("DRAFT");
            assertThat(losers(res).get(0).getMessage()).contains("geri çekildi");
            assertThat(commentKinds(id)).containsExactly("WITHDRAW");
        } else {
            assertThat(db.getStatus()).isEqualTo("APPROVED");
            assertThat(managerMails()).isEqualTo(1);
            assertThat(losers(res).get(0).currentStatus()).isEqualTo("APPROVED");
            assertThat(losers(res).get(0).getMessage()).contains("onaylandı");
            assertThat(commentKinds(id)).containsExactly("APPROVE");
        }
    }

    @Test
    @DisplayName("geri çekme ∥ e-posta bağlantısıyla onay → TEK kazanan; geri çekme kazanırsa bağlantı 'takım geri çekti' der, posta YOK")
    void withdrawVsLinkApprove() throws Exception {
        hookSettings = true;
        hookManager = true;
        Long id = pending("TOKB");

        List<Object> res = race(() -> pod1.withdraw(id, USER_T2), () -> pod2.approveViaToken("TOKB"));

        noUnexpectedErrors(res);
        assertThat(losers(res)).hasSize(1);
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getVersion()).isEqualTo(4);
        if (!(res.get(0) instanceof Exception)) {
            assertThat(db.getStatus()).isEqualTo("DRAFT");
            assertThat(managerMails()).isZero();
            assertThat(losers(res).get(0).getMessage()).contains("onaydan geri çekildi");   // bağlantının nötr metni
            assertThat(commentKinds(id)).containsExactly("WITHDRAW");
            // Belirteç satırda kaldı → bağlantı sayfası da "geri çekildi" der
            assertThat(pod1.approvalTokenStatus("TOKB").get("reason")).isEqualTo("withdrawn");
        } else {
            assertThat(db.getStatus()).isEqualTo("APPROVED");
            assertThat(managerMails()).isEqualTo(1);
            assertThat(losers(res).get(0).currentStatus()).isEqualTo("APPROVED");
            assertThat(commentKinds(id)).containsExactly("APPROVE");
            assertThat(commentRepo.findByReportIdOrderByCreatedAtAsc(id).get(0).getAuthor()).endsWith("(e-posta bağlantısı)");
        }
    }

    @Test
    @DisplayName("geri çekme ∥ e-posta bağlantısıyla iade → TEK kazanan; geri çekme kazanırsa ekibe iade postası YOK")
    void withdrawVsLinkReject() throws Exception {
        hookSettings = true;
        hookPoName = true;
        Long id = pending("TOKC");

        List<Object> res = race(() -> pod1.withdraw(id, USER_T2), () -> pod2.rejectViaToken("TOKC", "eksik"));

        noUnexpectedErrors(res);
        assertThat(losers(res)).hasSize(1);
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getVersion()).isEqualTo(4);
        if (!(res.get(0) instanceof Exception)) {
            assertThat(db.getStatus()).isEqualTo("DRAFT");
            assertThat(db.getRejectNote()).isNull();
            assertThat(teamMails()).isZero();
            assertThat(losers(res).get(0).getMessage()).contains("onaydan geri çekildi");
            assertThat(commentKinds(id)).containsExactly("WITHDRAW");
        } else {
            assertThat(db.getStatus()).isEqualTo("REJECTED");
            assertThat(teamMails()).isEqualTo(1);
            assertThat(losers(res).get(0).getMessage()).contains("iade edildi");
            assertThat(commentKinds(id)).containsExactly("REJECT");
        }
    }

    @Test
    @DisplayName("çift tık / iki sekme: iki geri çekme → TEK geçiş, TEK WITHDRAW yorumu; kaybeden 'zaten geri çekilmiş'")
    void doubleWithdraw() throws Exception {
        hookSettings = true;
        Long id = pending("TOKD");

        List<Object> res = race(() -> pod1.withdraw(id, USER_T2), () -> pod2.withdraw(id, USER_T2_TAB2));

        noUnexpectedErrors(res);
        assertThat(losers(res)).hasSize(1);
        assertThat(losers(res).get(0).getMessage()).contains("zaten onaydan geri çekilmiş");
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getStatus()).isEqualTo("DRAFT");
        assertThat(db.getVersion()).isEqualTo(4);
        assertThat(commentKinds(id)).containsExactly("WITHDRAW");
    }

    @Test
    @DisplayName("sırayla: geri çek → eski bağlantı 'withdrawn' → yeniden onaya gönder → eski bağlantı 'superseded' (nötr, karar YOK), yeni belirteç geçerli")
    void withdrawThenResubmit_oldLinkDead() {
        Long id = pending("OLD");
        pod1.withdraw(id, USER_T2);
        assertThat(pod1.approvalTokenStatus("OLD").get("reason")).isEqualTo("withdrawn");

        pod1.submit(id, USER_T2);
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getStatus()).isEqualTo("PENDING_APPROVAL");
        assertThat(db.getApprovalToken()).isNotNull().isNotEqualTo("OLD");
        assertThat(db.getApprovalTokenExpiresAt()).isNotNull();
        assertThat(db.getSupersededApprovalToken()).isEqualTo("OLD");
        java.util.Map<String, Object> st = pod1.approvalTokenStatus("OLD");
        assertThat(st.get("reason")).isEqualTo("superseded");
        assertThat(st.get("valid")).isEqualTo(false);
        assertThat(st.get("status")).isEqualTo("PENDING_APPROVAL");
        assertThat(pod1.approvalTokenStatus(db.getApprovalToken()).get("valid")).isEqualTo(true);
        assertThat(pod1.approvalTokenStatus("HIC-YOK").get("reason")).isEqualTo("not_found");
        assertThat(commentKinds(id)).containsExactlyInAnyOrder("WITHDRAW", "SUBMIT");   // aynı saniye olabilir

        // D4: eski bağlantıyla onay / iade karar VERMEZ — nötr 409 (StateChanged: güvenlik olayı değil); posta YOK
        long mailsBefore = managerMails() + teamMails();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> pod2.approveViaToken("OLD"))
                .isInstanceOf(StateChangedException.class).hasMessageContaining("yeniden onaya gönderildi");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> pod2.rejectViaToken("OLD", "x"))
                .isInstanceOf(StateChangedException.class).hasMessageContaining("yeniden onaya gönderildi");
        // bilinmeyen belirteç hâlâ geçersiz bağlantı (güvenlik olayı yazılan yol)
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> pod2.approveViaToken("HIC-YOK"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(managerMails() + teamMails()).isEqualTo(mailsBefore);
        assertThat(reportRepo.findById(id).orElseThrow().getStatus()).isEqualTo("PENDING_APPROVAL");
    }

    @Test
    @DisplayName("D1: eski sekme (sürüm 3) → geri çek + yeniden gönder (sürüm 5) → eski sekmenin onay / iade / geri çekmesi 409 'rapor değişti'; posta YOK; güncel sürüm kazanır")
    void staleTabCannotActOnNewerSubmission() {
        Long id = pending("TOKS");   // sürüm 3: PO ve takımın ikinci sekmesi bu sürümü açtı
        pod1.withdraw(id, USER_T2);
        pod1.submit(id, USER_T2);
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getStatus()).isEqualTo("PENDING_APPROVAL");
        assertThat(db.getVersion()).isEqualTo(5);
        long before = managerMails() + teamMails();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> pod2.approve(id, ADMIN_B, 3))
                .isInstanceOf(StateChangedException.class).hasMessageContaining("siz açtıktan sonra değişti")
                .satisfies(e -> assertThat(((StateChangedException) e).currentStatus()).isEqualTo("PENDING_APPROVAL"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> pod2.reject(id, "eski sekme", ADMIN_B, 3))
                .isInstanceOf(StateChangedException.class).hasMessageContaining("siz açtıktan sonra değişti");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> pod2.withdraw(id, USER_T2_TAB2, 3))
                .isInstanceOf(StateChangedException.class).hasMessageContaining("onaydan geri çekilmedi");
        WeeklyReport still = reportRepo.findById(id).orElseThrow();
        assertThat(still.getStatus()).isEqualTo("PENDING_APPROVAL");
        assertThat(still.getVersion()).isEqualTo(5);
        assertThat(managerMails() + teamMails()).isEqualTo(before);
        assertThat(commentKinds(id)).containsExactlyInAnyOrder("WITHDRAW", "SUBMIT");

        pod2.approve(id, ADMIN_B, 5);
        assertThat(reportRepo.findById(id).orElseThrow().getStatus()).isEqualTo("APPROVED");
        assertThat(managerMails()).isEqualTo(1);
    }

    @Test
    @DisplayName("D1 yarış: aynı sürümü açmış iki sekme — sürümlü onay ∥ sürümlü geri çekme → TEK kazanan, kaybeden 409")
    void versionedApproveVsVersionedWithdraw() throws Exception {
        hookSettings = true;
        hookManager = true;
        Long id = pending("TOKV");

        List<Object> res = race(() -> pod1.withdraw(id, USER_T2, 3), () -> pod2.approve(id, ADMIN_B, 3));

        noUnexpectedErrors(res);
        assertThat(losers(res)).hasSize(1);
        WeeklyReport db = reportRepo.findById(id).orElseThrow();
        assertThat(db.getVersion()).isEqualTo(4);
        if (!(res.get(0) instanceof Exception)) {
            assertThat(db.getStatus()).isEqualTo("DRAFT");
            assertThat(managerMails()).isZero();
        } else {
            assertThat(db.getStatus()).isEqualTo("APPROVED");
            assertThat(managerMails()).isEqualTo(1);
        }
    }
}
