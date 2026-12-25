package com.sitemonitor.service.techerror;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.TechErrorApprovalToken;
import com.sitemonitor.model.TechErrorChannel;
import com.sitemonitor.model.TechErrorReport;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TechErrorApprovalTokenRepository;
import com.sitemonitor.repository.TechErrorChannelRepository;
import com.sitemonitor.repository.TechErrorReportEventRepository;
import com.sitemonitor.repository.TechErrorReportRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.PermissionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PO onayı (2026-10-17, S6) — H2 üzerinde gerçek koşullu JPQL: istek / onay / red geçişleri, eskimiş istek, belirteçler
 * (özet, tek kullanım, yeni istekte eskiler ölür), onaylayıcı kümesi (aktif PO üye — birincil ya da ek üyelik), postalar
 * (onaylayıcı başına bağlantı, isteyene karar) ve onay sonrası yöneticilere gönderim.
 */
@DataJpaTest
@Import({TechErrorReportService.class, TechErrorHistoryService.class, TechErrorApprovalService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TechErrorApprovalServiceTest {

    @Autowired TechErrorReportService service;
    @Autowired TechErrorApprovalService approvals;
    @Autowired TechErrorChannelRepository channels;
    @Autowired TechErrorReportRepository reports;
    @Autowired TechErrorApprovalTokenRepository tokens;
    @Autowired TechErrorReportEventRepository events;
    @Autowired AppUserRepository users;
    @Autowired NotificationLogRepository logs;
    @Autowired com.sitemonitor.repository.TechErrorReportImageRepository images;
    @Autowired com.sitemonitor.repository.TechErrorTemplateVersionRepository versions;
    @Autowired TechErrorHistoryService history;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    @MockitoBean TechErrorReportSender sender;
    @MockitoBean EmailNotificationService email;
    @MockitoBean AppSettingsService appSettings;
    /** A1: yetki matrisi — varsayılan stub izni AÇIK (üretimdeki seed gibi); ilgili test kapatır. */
    @MockitoBean PermissionService permissions;

    private static final Pattern LINK = Pattern.compile("approve-link\\?token=([A-Za-z0-9_-]+)");

    private Team team;
    private AppUser po1, po2, tech, passivePo;

    @BeforeEach
    void setUp() {
        tokens.deleteAll();
        events.deleteAll();
        versions.deleteAll();
        images.deleteAll();
        reports.deleteAll();
        channels.deleteAll();
        logs.deleteAll();
        users.deleteAll();
        service.useClock(Clock.fixed(Instant.parse("2026-10-13T09:00:00Z"), ZoneOffset.UTC));
        when(appSettings.getString(eq("site.monitor.app.base-url"), any())).thenReturn("https://sm.example/");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), anyBoolean(), any())).thenReturn("SENT");
        when(sender.maxMailBytes()).thenReturn(15L * 1024 * 1024);
        when(permissions.allows(org.mockito.ArgumentMatchers.nullable(String.class), eq(TechErrorApprovalService.APPROVE_PERMISSION), eq("execute"))).thenReturn(true);
        // Bağlantı uygulama içi kararla aynı kapılardan geçer: okuma izni de açık (seed gibi); ilgili test kapatır
        when(permissions.allows(org.mockito.ArgumentMatchers.nullable(String.class), eq(TechErrorApprovalService.READ_PERMISSION), eq("view"))).thenReturn(true);
        approvals.visibility = null;
        team = new Team();
        team.setId(1L);
        team.setName("Dijital");
        team.setEmail("dijital@example.com");
        po1 = user("po1", "PO Bir", "po1@example.com", "PO", 1L, Set.of(1L), true);
        po2 = user("po2", "PO İki", "po2@example.com", "PO", 9L, Set.of(9L, 1L), true);   // ek üyelikle takımda
        tech = user("tech", "Teknik", "tech@example.com", "TECH", 1L, Set.of(1L), true);
        passivePo = user("po3", "Pasif PO", "po3@example.com", "PO", 1L, Set.of(1L), false);
        user("po-other", "Başka takım PO", "other@example.com", "PO", 2L, Set.of(2L), true);
    }

    private AppUser user(String name, String display, String mail, String role, Long teamId, Set<Long> teamIds, boolean active) {
        AppUser u = new AppUser();
        u.setUsername(name);
        u.setDisplayName(display);
        u.setEmail(mail);
        u.setOrgRole(role);
        u.setTeamId(teamId);
        u.setTeamIds(new LinkedHashSet<>(teamIds));
        u.setActive(active);
        return users.save(u);
    }

    private int seq = 0;

    private TechErrorChannel channelWithExecs(String execs) {
        TechErrorChannel ch = service.createChannel(1L, seq++ == 0 ? "Mobil" : "Mobil " + seq, null, TechErrorTemplate.defaults("tr"), tech.getId());
        if (execs != null) service.updateChannel(ch.getId(), Map.of("executive_emails", execs), tech.getId());
        return service.channel(ch.getId());
    }

    @Test
    @DisplayName("onaylayıcılar: aktif PO üyeler (birincil ya da ek üyelik); TECH, pasif PO ve başka takımın PO'su değil; akış yalnız yönetici alıcısı varken")
    void approversAndRequirement() {
        assertThat(approvals.approvers(1L)).extracting(TechErrorApprovalService.Approver::name).containsExactly("PO Bir", "PO İki");
        assertThat(approvals.isApprover(po1.getId(), 1L)).isTrue();
        assertThat(approvals.isApprover(po2.getId(), 1L)).isTrue();
        assertThat(approvals.isApprover(tech.getId(), 1L)).isFalse();
        assertThat(approvals.isApprover(passivePo.getId(), 1L)).isFalse();
        assertThat(approvals.isApprover(null, 1L)).isFalse();
        assertThat(TechErrorApprovalService.approvalRequired(channelWithExecs(null))).isFalse();
        TechErrorChannel ch = channelWithExecs("ceo@example.com; cto@example.com, ceo@example.com");
        assertThat(ch.getExecutiveEmails()).isEqualTo("ceo@example.com, cto@example.com");
        assertThat(TechErrorApprovalService.approvalRequired(ch)).isTrue();
    }

    @Test
    @DisplayName("onaylayıcı kimlikleri TOPLU (inceleme 2026-11-17): her takımda approvers() ile AYNI kişiler (birincil + ek üyelik, aktif PO, ön ek kuralı), takım sayısından bağımsız iki sorgu")
    void approverIdsByTeamMatchesApprovers() {
        java.util.List<Long> teamIds = java.util.List.of(1L, 2L, 9L, 77L);
        java.util.Map<Long, java.util.Set<Long>> byTeam = approvals.approverIdsByTeam(teamIds);
        assertThat(byTeam.keySet()).containsExactlyInAnyOrderElementsOf(teamIds);
        for (Long t : teamIds) {
            assertThat(byTeam.get(t)).as("takım %s", t).containsExactlyInAnyOrderElementsOf(
                    approvals.approvers(t).stream().map(TechErrorApprovalService.Approver::id).toList());
        }
        assertThat(byTeam.get(1L)).containsExactlyInAnyOrder(po1.getId(), po2.getId());   // pasif PO ve TECH yok
        assertThat(byTeam.get(9L)).containsExactly(po2.getId());
        assertThat(byTeam.get(77L)).isEmpty();
        assertThat(approvals.approverIdsByTeam(java.util.List.of())).isEmpty();
        // Kullanıcı adı ön eki kuralının girişe kapattığı hesap toplu okumada da sayılmaz
        com.sitemonitor.service.loginpolicy.UsernamePrefixPolicy prefix =
                org.mockito.Mockito.mock(com.sitemonitor.service.loginpolicy.UsernamePrefixPolicy.class);
        when(prefix.allows(any())).thenAnswer(i -> !"po2".equals(i.getArgument(0)));
        approvals.setUsernamePrefix(prefix);
        try {
            assertThat(approvals.approverIdsByTeam(java.util.List.of(1L)).get(1L)).containsExactly(po1.getId());
            assertThat(approvals.approvers(1L)).extracting(TechErrorApprovalService.Approver::id).containsExactly(po1.getId());
        } finally {
            approvals.setUsernamePrefix(null);
        }
    }

    @Test
    @DisplayName("kanal yönetici alıcıları: geçersiz adres 400 (alan), ≤ 20, tekilleşir ve normalize edilir; boş = akış yok")
    void executiveEmailsValidation() {
        TechErrorChannel ch = service.createChannel(1L, "Mobil", null, TechErrorTemplate.defaults("tr"), tech.getId());
        assertThatThrownBy(() -> service.updateChannel(ch.getId(), Map.of("executive_emails", "ceo@example.com, bozuk"), tech.getId()))
                .isInstanceOf(FieldValidationException.class);
        service.updateChannel(ch.getId(), Map.of("executive_emails", " ceo@example.com ;CTO@example.com, ceo@example.com "), tech.getId());
        assertThat(service.channel(ch.getId()).getExecutiveEmails()).isEqualTo("ceo@example.com, CTO@example.com");
        assertThat(TechErrorReportSender.executiveRecipients(service.channel(ch.getId()))).containsExactly("ceo@example.com", "CTO@example.com");
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 21; i++) many.append("e").append(i).append("@example.com,");
        assertThatThrownBy(() -> service.updateChannel(ch.getId(), Map.of("executive_emails", many.toString()), tech.getId()))
                .isInstanceOf(FieldValidationException.class);
        service.updateChannel(ch.getId(), Map.of("executive_emails", ""), tech.getId());
        assertThat(service.channel(ch.getId()).getExecutiveEmails()).isNull();
        assertThat(TechErrorApprovalService.approvalRequired(service.channel(ch.getId()))).isFalse();
    }

    @Test
    @DisplayName("istek: alıcısız kanal 409 EXEC_RECIPIENTS_MISSING; PO'suz takım 409 NO_APPROVER; başarı → PENDING, rev bağlandı, PO başına özetli belirteç + bağlantılı posta + günlük, geçmiş olayı; aynı içerik için ikinci istek 409 APPROVAL_PENDING")
    void request() {
        TechErrorChannel plain = channelWithExecs(null);
        TechErrorReport r0 = service.createReport(plain, 2026, 9, tech.getId());
        assertThatThrownBy(() -> approvals.request(r0, plain, team, tech.getId()))
                .isInstanceOf(CodedConflictException.class).extracting(e -> ((CodedConflictException) e).getCode()).isEqualTo("EXEC_RECIPIENTS_MISSING");

        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        Team noPo = new Team();
        noPo.setId(2L);
        noPo.setName("Yalnız");
        users.findAll().forEach(u -> { if (u.getTeamId() == 2L) users.delete(u); });
        assertThatThrownBy(() -> approvals.request(r, ch, noPo, tech.getId()))
                .isInstanceOf(CodedConflictException.class).extracting(e -> ((CodedConflictException) e).getCode()).isEqualTo("NO_APPROVER");

        TechErrorApprovalService.RequestResult res = approvals.request(r, ch, team, tech.getId());
        assertThat(res.approvers()).hasSize(2);
        assertThat(res.mailed()).isEqualTo(2);
        assertThat(res.failed()).isZero();
        assertThat(res.mailProblem()).isNull();
        TechErrorReport after = service.report(r.getId());
        assertThat(after.getApprovalState()).isEqualTo("PENDING");
        assertThat(after.getApprovalRev()).isEqualTo(after.getContentRev());
        assertThat(after.getApprovalRequestedById()).isEqualTo(tech.getId());
        List<TechErrorApprovalToken> toks = tokens.findByReportIdOrderByIdAsc(r.getId());
        assertThat(toks).hasSize(2);
        assertThat(toks).allSatisfy(t -> {
            assertThat(t.getTokenHash()).hasSize(64);
            assertThat(t.getUsedAt()).isNull();
            assertThat(t.getExpiresAt()).isEqualTo(service.now().plus(TechErrorApprovalService.TOKEN_TTL));
            assertThat(t.getMailedAt()).as("bağlantılı posta ulaştı (SENT)").isEqualTo(service.now());
        });
        // Postalar: PO başına bir posta, kendi bağlantısıyla, PDF ekli, "[Onay bekliyor]" konu; ham belirteç DB'de yok
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked") ArgumentCaptor<List<EmailNotificationService.MailAttachment>> att = ArgumentCaptor.forClass(List.class);
        verify(email, times(2)).sendHtml(to.capture(), any(), subject.capture(), html.capture(), anyString(), any(), eq(false), att.capture());
        assertThat(to.getAllValues()).extracting(a -> a[0]).containsExactlyInAnyOrder("po1@example.com", "po2@example.com");
        assertThat(subject.getAllValues()).allMatch(s -> s.startsWith("[Onay bekliyor] Mobil"));
        assertThat(att.getAllValues()).allSatisfy(l -> assertThat(l.get(0).fileName()).endsWith(".pdf"));
        List<String> raws = html.getAllValues().stream().map(h -> {
            Matcher m = LINK.matcher(h);
            assertThat(m.find()).as("bağlantı").isTrue();
            return m.group(1);
        }).toList();
        assertThat(raws).hasSize(2).doesNotHaveDuplicates();
        for (String raw : raws) {
            assertThat(toks).extracting(TechErrorApprovalToken::getTokenHash).contains(TechErrorApprovalService.hash(raw))
                    .doesNotContain(raw);
            assertThat(approvals.status(raw).valid()).isTrue();
        }
        assertThat(html.getAllValues().get(0)).contains("data-slot=\"te-mail-band\"").contains("Onayınız bekleniyor");
        List<NotificationLog> rows = logs.findAll();
        assertThat(rows).hasSize(2).allMatch(n -> TechErrorApprovalService.TRIGGER.equals(n.getTrigger()) && "SENT".equals(n.getEmailStatus()));
        // R18 / E22: onay postası satırları kanala / rapora bağlı → kanalın gönderim günlüğünde görünür
        assertThat(rows).allSatisfy(n -> {
            assertThat(n.getTechErrorChannelId()).isEqualTo(ch.getId());
            assertThat(n.getTechErrorReportId()).isEqualTo(r.getId());
        });
        assertThat(events.findAll()).extracting(e -> e.getKind()).contains("APPROVAL_REQUEST");
        assertThatThrownBy(() -> approvals.request(service.report(r.getId()), ch, team, tech.getId()))
                .isInstanceOf(CodedConflictException.class).extracting(e -> ((CodedConflictException) e).getCode()).isEqualTo("APPROVAL_PENDING");
        // İçerik değişti → yeni istek: eski belirteçler SİLİNMEZ, "yerine geçti" olur (A2) — eski bağlantı sebebini söyler
        reports.touchContent(r.getId(), service.now());
        approvals.request(service.report(r.getId()), ch, team, tech.getId());
        for (String raw : raws) assertThat(approvals.status(raw).reason()).isEqualTo("superseded");
        List<TechErrorApprovalToken> all = tokens.findByReportIdOrderByIdAsc(r.getId());
        assertThat(all).hasSize(4);
        assertThat(all.stream().filter(t -> t.getSupersededAt() == null)).hasSize(2);
        assertThat(all.stream().filter(t -> t.getSupersededAt() != null)).hasSize(2)
                .allSatisfy(t -> assertThat(t.getSupersededAt()).isEqualTo(service.now()));
    }

    @Test
    @DisplayName("karar: PO olmayan 403; onay → APPROVED, belirteçler kapanır, yöneticilere EXECUTIVE gönderim, isteyene '[Onaylandı]' posta; değişmiş içerik 409 APPROVAL_STALE; bekleyen istek yokken 409")
    void approve() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        assertThatThrownBy(() -> approvals.decide(r, ch, team, po1.getId(), true, null, "app"))
                .isInstanceOf(CodedConflictException.class).extracting(e -> ((CodedConflictException) e).getCode()).isEqualTo("APPROVAL_NOT_PENDING");
        approvals.request(r, ch, team, tech.getId());
        assertThatThrownBy(() -> approvals.decide(service.report(r.getId()), ch, team, tech.getId(), true, null, "app"))
                .isInstanceOf(SecurityException.class);
        when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
        TechErrorApprovalService.Decision d = approvals.decide(service.report(r.getId()), ch, team, po2.getId(), true, "Uygun", "app");
        assertThat(d.state()).isEqualTo("APPROVED");
        assertThat(d.send().state()).isEqualTo("SENT");
        assertThat(d.sendError()).isNull();
        TechErrorReport after = service.report(r.getId());
        assertThat(after.getApprovalState()).isEqualTo("APPROVED");
        assertThat(after.getApprovalDecidedById()).isEqualTo(po2.getId());
        assertThat(after.getApprovalNote()).isEqualTo("Uygun");
        assertThat(tokens.findByReportIdOrderByIdAsc(r.getId())).allMatch(t -> t.getUsedAt() != null);
        verify(sender).send(any(), eq(ch), eq(team), eq(po2.getId()), eq(TechErrorReportSender.Delivery.EXECUTIVE));
        // R18 / C13: onay sonrası otomatik gönderim ek Bilgi (CC) taşımaz — 6 argümanlı ek Bilgi yolu hiç çağrılmaz
        verify(sender, org.mockito.Mockito.never()).send(any(), any(), any(), any(), any(), any());
        // Karar postası (isteyene) da kanala / rapora bağlı
        assertThat(logs.findAll().stream().filter(n -> "REQUESTER".equals(n.getRecipientRole())))
                .isNotEmpty().allSatisfy(n -> assertThat(n.getTechErrorChannelId()).isEqualTo(ch.getId()));
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        // 2 istek + isteyene karar + kararı vermeyen PO'ya bilgi (12. sürüm, C10)
        verify(email, times(4)).sendHtml(to.capture(), any(), subject.capture(), anyString(), any(), any(), eq(false), any());
        assertThat(subject.getAllValues().get(2)).startsWith("[Onaylandı] Mobil Kanalı");
        assertThat(to.getAllValues().get(2)[0]).isEqualTo("tech@example.com");
        assertThat(subject.getAllValues().get(3)).startsWith("[Site Monitor] Onaylandı, işlem gerekmez — Mobil Kanalı");
        assertThat(to.getAllValues().get(3)[0]).isEqualTo("po1@example.com");
        assertThat(events.findAll()).extracting(e -> e.getKind()).contains("APPROVAL_REQUEST", "APPROVAL");
        // Eskimiş istek: içerik değişti → onaylanamaz
        TechErrorReport r2 = service.createReport(ch, 2026, 8, tech.getId());
        approvals.request(r2, ch, team, tech.getId());
        reports.touchContent(r2.getId(), service.now());
        assertThatThrownBy(() -> approvals.decide(service.report(r2.getId()), ch, team, po1.getId(), true, null, "app"))
                .isInstanceOf(CodedConflictException.class).extracting(e -> ((CodedConflictException) e).getCode()).isEqualTo("APPROVAL_STALE");
        assertThat(service.report(r2.getId()).getApprovalState()).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("onay sonrası gönderim başarısız: onay KALIR (APPROVED), sendError kodu döner, isteyene 'henüz gönderilmedi' postası; red: not zorunlu, REJECTED + not, '[Reddedildi]' posta; değişmiş içerik yine reddedilebilir")
    void approveSendFailureAndReject() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                .thenThrow(new CodedConflictException("PDF_TOO_LARGE", "büyük"));
        TechErrorApprovalService.Decision d = approvals.decide(service.report(r.getId()), ch, team, po1.getId(), true, null, "email_token");
        assertThat(d.state()).isEqualTo("APPROVED");
        assertThat(d.send()).isNull();
        assertThat(d.sendError()).isEqualTo("PDF_TOO_LARGE");
        assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("APPROVED");
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(email, times(4)).sendHtml(any(String[].class), any(), anyString(), html.capture(), any(), any(), eq(false), any());
        assertThat(html.getAllValues().get(2)).contains("Henüz gönderilmedi").contains("PDF_TOO_LARGE");

        TechErrorReport r2 = service.createReport(ch, 2026, 8, tech.getId());
        approvals.request(r2, ch, team, tech.getId());
        assertThatThrownBy(() -> approvals.decide(service.report(r2.getId()), ch, team, po1.getId(), false, "  ", "app"))
                .isInstanceOf(FieldValidationException.class);
        reports.touchContent(r2.getId(), service.now());        // değişmiş içerik de reddedilir
        TechErrorApprovalService.Decision rej = approvals.decide(service.report(r2.getId()), ch, team, po1.getId(), false, "Rakamlar eksik", "app");
        assertThat(rej.state()).isEqualTo("REJECTED");
        assertThat(rej.send()).isNull();
        TechErrorReport after = service.report(r2.getId());
        assertThat(after.getApprovalState()).isEqualTo("REJECTED");
        assertThat(after.getApprovalNote()).isEqualTo("Rakamlar eksik");
        verify(sender, never()).send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.TEAM));
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(email, times(8)).sendHtml(any(String[].class), any(), subject.capture(), anyString(), any(), any(), eq(false), any());
        assertThat(subject.getAllValues().get(6)).startsWith("[Reddedildi] Mobil Kanalı");
        assertThat(subject.getAllValues().get(7)).startsWith("[Site Monitor] Reddedildi, işlem gerekmez — Mobil Kanalı");
        // Reddedilen rapor yeniden istenebilir
        approvals.request(service.report(r2.getId()), ch, team, tech.getId());
        assertThat(service.report(r2.getId()).getApprovalState()).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("bağlantı: geçersiz / kullanılmış / süresi dolmuş / eskimiş / karar verilmiş / onaylayıcı pasif sebepleri; tek kullanım — ikinci tıklama 'used'; karar e-posta belirteciyle")
    void tokenFlow() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(email, times(2)).sendHtml(to.capture(), any(), anyString(), html.capture(), any(), any(), eq(false), any());
        String rawPo1 = null, rawPo2 = null;
        for (int i = 0; i < 2; i++) {
            Matcher m = LINK.matcher(html.getAllValues().get(i));
            assertThat(m.find()).isTrue();
            if (to.getAllValues().get(i)[0].startsWith("po1")) rawPo1 = m.group(1); else rawPo2 = m.group(1);
        }
        assertThat(approvals.status("yok").reason()).isEqualTo("not_found");
        assertThat(approvals.status(null).reason()).isEqualTo("not_found");
        TechErrorApprovalService.TokenStatus ok = approvals.status(rawPo1);
        assertThat(ok.valid()).isTrue();
        assertThat(ok.user().getId()).isEqualTo(po1.getId());
        assertThat(ok.report().getId()).isEqualTo(r.getId());
        // Onaylayıcı pasifleşti → approver_inactive
        po2.setActive(false);
        users.save(po2);
        assertThat(approvals.status(rawPo2).reason()).isEqualTo("approver_inactive");
        po2.setActive(true);
        users.save(po2);
        // İçerik değişti → bağlantı geçerli ama eskimiş: onaylanamaz, reddedilebilir
        reports.touchContent(r.getId(), service.now());
        assertThat(approvals.status(rawPo1).valid()).isTrue();
        assertThat(approvals.status(rawPo1).stale()).isTrue();
        // Yeni istek → eski bağlantı "yerine geçti" (A2): silinmez, sebebini söyler, raporu / onaylayıcısı hâlâ okunur
        approvals.request(service.report(r.getId()), ch, team, tech.getId());
        TechErrorApprovalService.TokenStatus old = approvals.status(rawPo1);
        assertThat(old.valid()).isFalse();
        assertThat(old.reason()).isEqualTo("superseded");
        assertThat(old.report().getId()).isEqualTo(r.getId());
        assertThat(old.user().getId()).isEqualTo(po1.getId());
        ArgumentCaptor<String> html2 = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String[]> to2 = ArgumentCaptor.forClass(String[].class);
        verify(email, times(4)).sendHtml(to2.capture(), any(), anyString(), html2.capture(), any(), any(), eq(false), any());
        String fresh = null;
        for (int i = 2; i < 4; i++) {
            Matcher m = LINK.matcher(html2.getAllValues().get(i));
            assertThat(m.find()).isTrue();
            if (to2.getAllValues().get(i)[0].startsWith("po1")) fresh = m.group(1);
        }
        assertThat(fresh).isNotNull();
        when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
        TechErrorApprovalService.Decision d = approvals.decideViaToken(fresh, team, true, null);
        assertThat(d.state()).isEqualTo("APPROVED");
        assertThat(service.report(r.getId()).getApprovalDecidedById()).isEqualTo(po1.getId());
        // İkinci tıklama: kullanıldı; diğer PO'nun bağlantısı da kapandı (not_pending ya da used)
        String finalFresh = fresh;
        assertThatThrownBy(() -> approvals.decideViaToken(finalFresh, team, true, null))
                .isInstanceOf(IllegalStateException.class).hasMessage("used");
        // Süresi dolmuş belirteç
        TechErrorReport r2 = service.createReport(ch, 2026, 8, tech.getId());
        approvals.request(r2, ch, team, tech.getId());
        service.useClock(Clock.fixed(Instant.parse("2026-10-13T09:00:00Z").plus(TechErrorApprovalService.TOKEN_TTL).plusSeconds(60), ZoneOffset.UTC));
        ArgumentCaptor<String> html3 = ArgumentCaptor.forClass(String.class);
        verify(email, times(8)).sendHtml(any(String[].class), any(), anyString(), html3.capture(), any(), any(), eq(false), any());
        Matcher m = LINK.matcher(html3.getAllValues().get(6));
        assertThat(m.find()).isTrue();
        assertThat(approvals.status(m.group(1)).reason()).isEqualTo("expired");
    }

    /** Son postaların arasından verilen alıcıya giden EN SON bağlantının ham belirteci (istek postaları onaylayıcı başına). */
    private String rawTokenOf(String recipientPrefix) {
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(email, org.mockito.Mockito.atLeastOnce()).sendHtml(to.capture(), any(), anyString(), html.capture(), any(), any(), eq(false), any());
        String found = null;
        for (int i = 0; i < to.getAllValues().size(); i++) {
            if (!to.getAllValues().get(i)[0].startsWith(recipientPrefix)) continue;
            Matcher m = LINK.matcher(html.getAllValues().get(i));
            if (m.find()) found = m.group(1);
        }
        assertThat(found).as("bağlantı: " + recipientPrefix).isNotNull();
        return found;
    }

    @Test
    @DisplayName("A1 (inceleme 2026-10-17): yetki matrisi — rolü için tech_error_reports.approve KAPALI PO bağlantıdan da onaylayamaz: status no_permission, decideViaToken no_permission, belirteç tüketilmez, rapor PENDING kalır, onay olayı yok; izin açılınca aynı bağlantı çalışır; fasulye yoksa izin var")
    void approvePermissionGate() {
        po1.setSystemRole("USER");
        users.save(po1);
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        String raw = rawTokenOf("po1");
        assertThat(approvals.status(raw).valid()).isTrue();
        // Rolün izni kapatıldı (matris): bağlantı sayfası sebebini söyler, karar yazılmaz, belirteç durur
        when(permissions.allows(eq("USER"), eq(TechErrorApprovalService.APPROVE_PERMISSION), eq("execute"))).thenReturn(false);
        TechErrorApprovalService.TokenStatus st = approvals.status(raw);
        assertThat(st.valid()).isFalse();
        assertThat(st.reason()).isEqualTo("no_permission");
        assertThat(st.report().getId()).isEqualTo(r.getId());
        assertThat(st.user().getId()).isEqualTo(po1.getId());
        assertThatThrownBy(() -> approvals.decideViaToken(raw, team, true, null)).isInstanceOf(IllegalStateException.class).hasMessage("no_permission");
        assertThatThrownBy(() -> approvals.decideViaToken(raw, team, false, "Eksik")).isInstanceOf(IllegalStateException.class).hasMessage("no_permission");
        assertThat(tokens.findByTokenHash(TechErrorApprovalService.hash(raw)).orElseThrow().getUsedAt()).isNull();
        assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
        assertThat(events.findAll()).extracting(e -> e.getKind()).doesNotContain(TechErrorApprovalService.KIND_DECISION);
        verify(sender, never()).send(any(), any(), any(), any(), any());
        verify(permissions, org.mockito.Mockito.atLeastOnce()).allows(eq("USER"), eq(TechErrorApprovalService.APPROVE_PERMISSION), eq("execute"));
        // İzin açıldı → aynı bağlantı karar verir
        when(permissions.allows(eq("USER"), eq(TechErrorApprovalService.APPROVE_PERMISSION), eq("execute"))).thenReturn(true);
        when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
        assertThat(approvals.decideViaToken(raw, team, true, null).state()).isEqualTo("APPROVED");
        // Dikiş: fasulye yoksa (dilim testleri) izin var sayılır; kullanıcı yoksa yok
        TechErrorApprovalService bare = new TechErrorApprovalService(service, reports, tokens, users, sender, email, logs, appSettings);
        assertThat(bare.hasApprovePermission(po1)).isTrue();
        assertThat(bare.hasApprovePermission(null)).isFalse();
        assertThat(approvals.hasApprovePermission(null)).isFalse();
    }

    @Test
    @DisplayName("A2 (inceleme 2026-10-17): yeniden istek eski bağlantıları silmez — status 'superseded' (rapor / onaylayıcı okunur), yerine geçilmiş belirteç onay da red de veremez (tüketilmez, karar yok), yeni bağlantı çalışır; karar eski satırı da kapatır; süresi de dolmuş yerine geçilmişler istekte budanır")
    void resendSupersedesOldLinks() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        String old = rawTokenOf("po1");
        reports.touchContent(r.getId(), service.now());
        approvals.request(service.report(r.getId()), ch, team, tech.getId());
        String fresh = rawTokenOf("po1");
        assertThat(fresh).isNotEqualTo(old);
        TechErrorApprovalService.TokenStatus st = approvals.status(old);
        assertThat(st.valid()).isFalse();
        assertThat(st.reason()).isEqualTo("superseded");
        assertThat(st.report().getId()).isEqualTo(r.getId());
        assertThat(st.channel()).isNotNull();
        assertThat(st.user().getId()).isEqualTo(po1.getId());
        assertThatThrownBy(() -> approvals.decideViaToken(old, team, true, null)).isInstanceOf(IllegalStateException.class).hasMessage("superseded");
        assertThatThrownBy(() -> approvals.decideViaToken(old, team, false, "Eksik")).isInstanceOf(IllegalStateException.class).hasMessage("superseded");
        TechErrorApprovalToken oldRow = tokens.findByTokenHash(TechErrorApprovalService.hash(old)).orElseThrow();
        assertThat(oldRow.getUsedAt()).isNull();
        assertThat(oldRow.getSupersededAt()).isEqualTo(service.now());
        assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
        assertThat(events.findAll()).extracting(e -> e.getKind()).doesNotContain(TechErrorApprovalService.KIND_DECISION);
        // Süresi dolmamış yerine geçilmişler budanmaz (sayfa sebebini söylemeye devam eder)
        assertThat(tokens.findByReportIdOrderByIdAsc(r.getId())).hasSize(4);
        // Yeni bağlantı karar verir; karar raporun BÜTÜN açık satırlarını kapatır → eski artık "used"
        when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
        assertThat(approvals.decideViaToken(fresh, team, true, null).state()).isEqualTo("APPROVED");
        assertThat(approvals.status(old).reason()).isEqualTo("used");
        assertThat(approvals.status(fresh).reason()).isEqualTo("used");
        // Budama: 14 gün geçmiş istek yeniden gönderilince eskiler yerine geçer VE süresi dolduğu için silinir
        TechErrorReport r2 = service.createReport(ch, 2026, 8, tech.getId());
        approvals.request(r2, ch, team, tech.getId());
        List<Long> firstIds = tokens.findByReportIdOrderByIdAsc(r2.getId()).stream().map(TechErrorApprovalToken::getId).toList();
        assertThat(firstIds).hasSize(2);
        service.useClock(Clock.fixed(Instant.parse("2026-10-13T09:00:00Z").plus(TechErrorApprovalService.TOKEN_TTL).plusSeconds(3600), ZoneOffset.UTC));
        approvals.request(service.report(r2.getId()), ch, team, tech.getId());
        List<TechErrorApprovalToken> after = tokens.findByReportIdOrderByIdAsc(r2.getId());
        assertThat(after).hasSize(2).allSatisfy(t -> assertThat(t.getSupersededAt()).isNull());
        assertThat(after).extracting(TechErrorApprovalToken::getId).doesNotContainAnyElementsOf(firstIds);
        assertThat(tokens.findAllById(firstIds)).isEmpty();
    }

    @Test
    @DisplayName("yarış (inceleme 2026-10-17): durum okuması ile tek kullanım damgası arasında yeni bir istek eski bağlantıyı yerine geçirirse markUsed tutmaz (supersededAt IS NULL) — onay da red de yazılmaz, belirteç tüketilmez, sebep satır yeniden okunarak 'superseded'; yerine geçilmiş satır doğrudan da damgalanmaz")
    void supersededBetweenStatusAndMarkUsed() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        String raw = rawTokenOf("po1");
        Long tokenId = tokens.findByTokenHash(TechErrorApprovalService.hash(raw)).orElseThrow().getId();
        assertThat(approvals.status(raw).valid()).isTrue();
        // status() satırı okuduktan SONRA (izin denetimi sırasında) yeni istek satırı yerine geçirir — gerçek yarışın sırası
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(permissions.allows(org.mockito.ArgumentMatchers.nullable(String.class), eq(TechErrorApprovalService.APPROVE_PERMISSION), eq("execute")))
                .thenAnswer(inv -> {
                    if (armed.getAndSet(false)) tokens.supersedeByReportId(r.getId(), service.now());
                    return true;
                });
        assertThatThrownBy(() -> approvals.decideViaToken(raw, team, true, null))
                .isInstanceOf(IllegalStateException.class).hasMessage("superseded");
        TechErrorApprovalToken row = tokens.findById(tokenId).orElseThrow();
        assertThat(row.getUsedAt()).isNull();
        assertThat(row.getSupersededAt()).isNotNull();
        assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
        assertThat(events.findAll()).extracting(e -> e.getKind()).doesNotContain(TechErrorApprovalService.KIND_DECISION);
        verify(sender, never()).send(any(), any(), any(), any(), any());
        // Damga yerine geçilmiş satıra doğrudan da düşmez
        assertThat(tokens.markUsed(tokenId, service.now())).isZero();
        assertThat(tokens.findById(tokenId).orElseThrow().getUsedAt()).isNull();
        // Red yolu da aynı: ikinci PO'nun bağlantısı aynı yarışta yerine geçer → karar yok
        String raw2 = rawTokenOf("po2");
        jdbc.update("UPDATE tech_error_approval_tokens SET superseded_at = NULL WHERE report_id = ?", r.getId());
        armed.set(true);
        assertThatThrownBy(() -> approvals.decideViaToken(raw2, team, false, "Eksik"))
                .isInstanceOf(IllegalStateException.class).hasMessage("superseded");
        assertThat(tokens.findByTokenHash(TechErrorApprovalService.hash(raw2)).orElseThrow().getUsedAt()).isNull();
        assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
        assertThat(events.findAll()).extracting(e -> e.getKind()).doesNotContain(TechErrorApprovalService.KIND_DECISION);
    }

    @Test
    @DisplayName("bağlantı ↔ uygulama içi kapı eşliği (inceleme 2026-10-17): rolün OKUMA izni kapalıysa ya da modül raporun takımına kapalıysa status no_permission, decideViaToken onay / red no_permission — belirteç tüketilmez, karar yok; kapılar açılınca aynı bağlantı karar verir")
    void linkNeedsReadPermissionAndModuleVisibility() {
        po1.setSystemRole("USER");
        users.save(po1);
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        String raw = rawTokenOf("po1");
        assertThat(approvals.status(raw).valid()).isTrue();
        // 1) Okuma izni kapalı (onay izni açık): uygulama içinde raporu açamayan bağlantıdan da karar veremez
        when(permissions.allows(eq("USER"), eq(TechErrorApprovalService.READ_PERMISSION), eq("view"))).thenReturn(false);
        TechErrorApprovalService.TokenStatus st = approvals.status(raw);
        assertThat(st.valid()).isFalse();
        assertThat(st.reason()).isEqualTo("no_permission");
        assertThatThrownBy(() -> approvals.decideViaToken(raw, team, true, null)).isInstanceOf(IllegalStateException.class).hasMessage("no_permission");
        assertThatThrownBy(() -> approvals.decideViaToken(raw, team, false, "Eksik")).isInstanceOf(IllegalStateException.class).hasMessage("no_permission");
        assertThat(tokens.findByTokenHash(TechErrorApprovalService.hash(raw)).orElseThrow().getUsedAt()).isNull();
        when(permissions.allows(eq("USER"), eq(TechErrorApprovalService.READ_PERMISSION), eq("view"))).thenReturn(true);
        assertThat(approvals.status(raw).valid()).isTrue();
        // 2) Modül raporun takımına kapalı (S6): aynı sebep
        TechErrorVisibilityService vis = org.mockito.Mockito.mock(TechErrorVisibilityService.class);
        when(vis.teamVisible(1L)).thenReturn(false);
        approvals.visibility = vis;
        try {
            TechErrorApprovalService.TokenStatus hidden = approvals.status(raw);
            assertThat(hidden.valid()).isFalse();
            assertThat(hidden.reason()).isEqualTo("no_permission");
            assertThatThrownBy(() -> approvals.decideViaToken(raw, team, true, null)).isInstanceOf(IllegalStateException.class).hasMessage("no_permission");
            assertThatThrownBy(() -> approvals.decideViaToken(raw, team, false, "Eksik")).isInstanceOf(IllegalStateException.class).hasMessage("no_permission");
            assertThat(tokens.findByTokenHash(TechErrorApprovalService.hash(raw)).orElseThrow().getUsedAt()).isNull();
            assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
            assertThat(events.findAll()).extracting(e -> e.getKind()).doesNotContain(TechErrorApprovalService.KIND_DECISION);
            verify(sender, never()).send(any(), any(), any(), any(), any());
            // Görünürlük okunamıyor → kapalı say (fail-closed)
            when(vis.teamVisible(1L)).thenThrow(new IllegalStateException("ayar okunamadı"));
            assertThat(approvals.status(raw).reason()).isEqualTo("no_permission");
            // Takım açıldı → aynı bağlantı karar verir
            org.mockito.Mockito.reset(vis);
            when(vis.teamVisible(1L)).thenReturn(true);
            when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                    .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
            assertThat(approvals.decideViaToken(raw, team, true, null).state()).isEqualTo("APPROVED");
        } finally {
            approvals.visibility = null;
        }
    }

    @Test
    @DisplayName("kullanıcı adı ön eki (2026-10-21 inceleme): girişe kapalı PO onaylayıcı listesinde yok, yeni istek postası / belirteci almaz; kural sonradan açılırsa eski bağlantısı status username_prefix, decideViaToken username_prefix — belirteç tüketilmez, karar yok; kural kapanınca aynı bağlantı karar verir")
    void usernamePrefixRefusedApprover() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());   // kural yokken iki PO da bağlantı alır
        String raw = rawTokenOf("po1");
        var policy = mock(com.sitemonitor.service.loginpolicy.UsernamePrefixPolicy.class);
        var rule = new java.util.concurrent.atomic.AtomicReference<>(
                com.sitemonitor.service.loginpolicy.UsernamePrefixRule.of(true, "PO2", "", "admin"));
        when(policy.allows(any())).thenAnswer(inv -> rule.get().allows(inv.getArgument(0)));
        approvals.setUsernamePrefix(policy);
        try {
            // po1 kurala takılır (yalnız "PO2" ön eki izinli)
            assertThat(approvals.approvers(1L)).extracting(TechErrorApprovalService.Approver::id).containsExactly(po2.getId());
            assertThat(approvals.isApprover(po1.getId(), 1L)).isFalse();
            TechErrorApprovalService.TokenStatus st = approvals.status(raw);
            assertThat(st.valid()).isFalse();
            assertThat(st.reason()).isEqualTo("username_prefix");
            assertThat(approvals.linkDecisionAllowed(po1, 1L)).isFalse();
            assertThatThrownBy(() -> approvals.decideViaToken(raw, team, true, null)).isInstanceOf(IllegalStateException.class).hasMessage("username_prefix");
            assertThatThrownBy(() -> approvals.decideViaToken(raw, team, false, "Eksik")).isInstanceOf(IllegalStateException.class).hasMessage("username_prefix");
            assertThat(tokens.findByTokenHash(TechErrorApprovalService.hash(raw)).orElseThrow().getUsedAt()).isNull();
            assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
            assertThat(events.findAll()).extracting(e -> e.getKind()).doesNotContain(TechErrorApprovalService.KIND_DECISION);
            verify(sender, never()).send(any(), any(), any(), any(), any());

            // kural açıkken yeni istek: kurala takılan PO'ya belirteç / posta YOK
            TechErrorChannel ch2 = channelWithExecs("ceo@example.com");
            TechErrorReport r2 = service.createReport(ch2, 2026, 9, tech.getId());
            org.mockito.Mockito.clearInvocations(email);
            approvals.request(r2, ch2, team, tech.getId());
            assertThat(tokens.findByReportIdOrderByIdAsc(r2.getId())).extracting(TechErrorApprovalToken::getUserId)
                    .containsExactly(po2.getId());
            ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
            verify(email, org.mockito.Mockito.atLeastOnce()).sendHtml(to.capture(), any(), anyString(), anyString(), any(), any(), anyBoolean(), any());
            assertThat(to.getAllValues()).flatExtracting(java.util.Arrays::asList).doesNotContain("po1@example.com");

            // politika okunamıyor → kural yok sayılır (girişle aynı fail-open)
            when(policy.allows(any())).thenThrow(new IllegalStateException("ayar okunamadı"));
            assertThat(approvals.status(raw).valid()).isTrue();

            // kural kapandı → aynı bağlantı karar verir
            org.mockito.Mockito.reset(policy);
            when(policy.allows(any())).thenReturn(true);
            when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                    .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
            assertThat(approvals.decideViaToken(raw, team, true, null).state()).isEqualTo("APPROVED");
        } finally {
            approvals.setUsernamePrefix(null);
        }
    }

    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    @DisplayName("sayaçtan önceki satır (content_rev NULL, mevcut veri): istek ve onay çalışır (COALESCE) — inceleme 2026-10-17")
    void nullContentRevRows() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        jdbc.update("update tech_error_reports set content_rev = null where id = ?", r.getId());
        assertThat(service.report(r.getId()).getContentRev()).isNull();
        approvals.request(service.report(r.getId()), ch, team, tech.getId());
        TechErrorReport after = service.report(r.getId());
        assertThat(after.getApprovalState()).isEqualTo("PENDING");
        assertThat(after.getApprovalRev()).isZero();
        when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
        assertThat(approvals.decide(service.report(r.getId()), ch, team, po1.getId(), true, null, "app").state()).isEqualTo("APPROVED");
    }

    @Test
    @DisplayName("yeniden istek: aynı içerik için 10 dk içinde 409 APPROVAL_PENDING; 10 dk sonra yeniden gönderilir (eski bağlantılar ölür, PO yeniden posta alır) — yarıda kalan istek böyle kurtarılır")
    void resendAfterQuietPeriod() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        List<TechErrorApprovalToken> first = tokens.findByReportIdOrderByIdAsc(r.getId());
        assertThatThrownBy(() -> approvals.request(service.report(r.getId()), ch, team, tech.getId()))
                .isInstanceOf(CodedConflictException.class).extracting(e -> ((CodedConflictException) e).getCode()).isEqualTo("APPROVAL_PENDING");
        service.useClock(Clock.fixed(Instant.parse("2026-10-13T09:00:00Z").plus(TechErrorApprovalService.RESEND_AFTER).plusSeconds(1), ZoneOffset.UTC));
        TechErrorApprovalService.RequestResult res = approvals.request(service.report(r.getId()), ch, team, tech.getId());
        assertThat(res.mailed()).isEqualTo(2);
        // A2: eskiler durur ama "yerine geçti"; yalnız yeni ikisi geçerli
        List<TechErrorApprovalToken> second = tokens.findByReportIdOrderByIdAsc(r.getId()).stream().filter(t -> t.getSupersededAt() == null).toList();
        assertThat(second).hasSize(2);
        assertThat(second).extracting(TechErrorApprovalToken::getId).doesNotContainAnyElementsOf(first.stream().map(TechErrorApprovalToken::getId).toList());
        assertThat(tokens.findAllById(first.stream().map(TechErrorApprovalToken::getId).toList()))
                .hasSize(2).allSatisfy(t -> assertThat(t.getSupersededAt()).isNotNull());
        assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
        verify(email, times(4)).sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), eq(false), any());
    }

    @Test
    @DisplayName("onaylanmış ve değişmemiş rapor yeniden onaya gönderilmez (inceleme 2026-12-25): eski sekmenin isteği 409 APPROVAL_ALREADY_APPROVED,"
            + " karar silinmez, belirteç / posta yazılmaz, 'Yöneticilere gönder' yolu açık kalır; içerik değişince yeniden istenebilir")
    void approvedUnchangedIsNotRequestedAgain() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        // Onay sonrası otomatik gönderim başarısız: onay KALIR, takım "Yöneticilere gönder" ile yeniden dener
        when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                .thenThrow(new CodedConflictException("PDF_BUSY", "meşgul"));
        approvals.decide(service.report(r.getId()), ch, team, po1.getId(), true, "Uygun", "app");
        TechErrorReport approved = service.report(r.getId());
        assertThat(approved.getApprovalState()).isEqualTo("APPROVED");
        long tokensBefore = tokens.count();
        long mailsBefore = logs.count();
        // Hem hemen hem de 10 dk sonra (yeniden gönderim penceresi) — onay asla geri alınmaz
        for (Instant at : List.of(Instant.parse("2026-10-13T09:00:00Z"),
                Instant.parse("2026-10-13T09:00:00Z").plus(TechErrorApprovalService.RESEND_AFTER).plusSeconds(60))) {
            service.useClock(Clock.fixed(at, ZoneOffset.UTC));
            assertThatThrownBy(() -> approvals.request(service.report(r.getId()), ch, team, tech.getId()))
                    .isInstanceOf(CodedConflictException.class)
                    .extracting(e -> ((CodedConflictException) e).getCode()).isEqualTo("APPROVAL_ALREADY_APPROVED");
        }
        TechErrorReport after = service.report(r.getId());
        assertThat(after.getApprovalState()).isEqualTo("APPROVED");
        assertThat(after.getApprovalDecidedById()).isEqualTo(po1.getId());
        assertThat(after.getApprovalNote()).isEqualTo("Uygun");
        assertThat(after.getApprovalRev()).isEqualTo(approved.getApprovalRev());
        assertThat(tokens.count()).as("yeni belirteç yok").isEqualTo(tokensBefore);
        assertThat(logs.count()).as("PO'lara yeni posta yok").isEqualTo(mailsBefore);
        // İçerik değişti → onay eskidi, yeniden istek serbest
        reports.touchContent(r.getId(), service.now());
        approvals.request(service.report(r.getId()), ch, team, tech.getId());
        assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("PDF posta sınırına sığmıyor: onay postası eksiz gider ve bunu söyler; sebep PDF_TOO_LARGE; geçmiş olayı gerçek alıcıları ve sebebi taşır")
    void requestWhenPdfTooLarge() {
        when(sender.maxMailBytes()).thenReturn(1L);
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        TechErrorApprovalService.RequestResult res = approvals.request(r, ch, team, tech.getId());
        assertThat(res.mailed()).isEqualTo(2);
        assertThat(res.mailProblem()).isEqualTo("PDF_TOO_LARGE");
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked") ArgumentCaptor<List<EmailNotificationService.MailAttachment>> att = ArgumentCaptor.forClass(List.class);
        verify(email, times(2)).sendHtml(any(String[].class), any(), anyString(), html.capture(), any(), any(), eq(false), att.capture());
        assertThat(att.getAllValues()).allMatch(List::isEmpty);
        assertThat(html.getAllValues().get(0)).contains("PDF bu postanın boyut sınırına sığmadığından eklenmedi").doesNotContain("ekteki PDF&#39;tedir");
        var ev = events.findAll().stream().filter(e -> "APPROVAL_REQUEST".equals(e.getKind())).findFirst().orElseThrow();
        assertThat(ev.getDetailJson()).contains("PDF_TOO_LARGE").contains("po1@example.com");
    }

    @Test
    @DisplayName("inceleme 2026-10-18: PDF + gömülü görseller posta sınırını aşınca onay postasında görselli her yuva 'PDF ekinde' kutusu"
            + " alır — yedek İZİN İÇİNDE, görseller bellekteyken alınır (eskiden görselsiz girdiden türetiliyordu: şablon görseli"
            + " 'yüklenmedi', konu görseli hiç görünmüyordu)")
    void requestMailFallbackKeepsImageBoxes() throws Exception {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        TechErrorReport s1 = service.saveValues(r.getId(), r.getVersion(), Map.of("issues", Map.of("issues", List.of(
                Map.of("id", "k1", "topic", "Kart", "title_auto", true, "errors", 10)))), tech.getId());
        service.upload(r.getId(), "sla-shot-1", TechErrorImageValidatorTest.png(400, 200), "sla.png", tech.getId());
        service.upload(r.getId(), "iss:issues:k1:1", TechErrorImageValidatorTest.png(400, 200), "konu.png", tech.getId());
        // Hazırlanan görseller sınırı aşar (PDF + gömülü > posta sınırı) → yedek kullanılır
        var original = approvals.mailImagePreparer;
        approvals.mailImagePreparer = (in, budget) -> new com.sitemonitor.service.mail.TechErrorMailImages.Result(Map.of(), List.of(),
                List.of(), Long.MAX_VALUE / 4);
        try {
            approvals.request(service.report(s1.getId()), ch, team, tech.getId());
        } finally {
            approvals.mailImagePreparer = original;
        }
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(email, times(2)).sendHtml(any(String[].class), any(), anyString(), html.capture(), any(), any(), eq(false), any());
        String body = html.getAllValues().get(0);
        assertThat(body.split("data-slot=\"te-image-pdf\"", -1).length - 1).as("şablon + konu görseli kutusu").isEqualTo(2);
        assertThat(body).contains("Kart: Hata Artışı");
    }

    @Test
    @DisplayName("inceleme 2026-10-18: PDF posta sınırına sığmayıp EKLENMEDİĞİNDE sınıra yalnız gömülü görseller sayılır — sığan görseller"
            + " gövdede kalır (eskiden PDF'in boyu da sayılıp hepsi düşüyor, kutular 'ekteki PDF'te' diyordu); görseller de sığmazsa kutu"
            + " 'PDF eklenemedi — raporu Site Monitor'de açın' der")
    void requestPdfNotAttachedKeepsInlineImages() throws Exception {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        TechErrorReport s1 = service.saveValues(r.getId(), r.getVersion(), Map.of("issues", Map.of("issues", List.of(
                Map.of("id", "k1", "topic", "Kart", "title_auto", true, "errors", 10)))), tech.getId());
        service.upload(r.getId(), "sla-shot-1", TechErrorImageValidatorTest.png(400, 200), "sla.png", tech.getId());
        service.upload(r.getId(), "iss:issues:k1:1", TechErrorImageValidatorTest.png(400, 200), "konu.png", tech.getId());
        TechErrorReport fresh = service.report(s1.getId());
        int pdfLen = service.renderPdf(() -> service.pdfInput(fresh, ch, team.getName())).pdf().length;
        long imageBytes = images.findByReportIdOrderByIdAsc(r.getId()).stream().mapToLong(m -> m.getSizeBytes()).sum();
        long max = pdfLen / 2;
        assertThat(max).as("sınır PDF'ten küçük, görsellerden büyük").isGreaterThan(imageBytes * 4);
        when(sender.maxMailBytes()).thenReturn(max);

        TechErrorApprovalService.RequestResult res = approvals.request(fresh, ch, team, tech.getId());
        assertThat(res.mailProblem()).isEqualTo("PDF_TOO_LARGE");
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked") ArgumentCaptor<List<EmailNotificationService.InlineImage>> inline = ArgumentCaptor.forClass(List.class);
        @SuppressWarnings("unchecked") ArgumentCaptor<List<EmailNotificationService.MailAttachment>> att = ArgumentCaptor.forClass(List.class);
        verify(email, times(2)).sendHtml(any(String[].class), any(), anyString(), html.capture(), any(), inline.capture(), eq(false), att.capture());
        assertThat(att.getAllValues()).allMatch(List::isEmpty);
        String body = html.getAllValues().get(0);
        assertThat(body).contains("PDF bu postanın boyut sınırına sığmadığından eklenmedi")
                .contains("cid:te-img-sla-shot-1").contains("cid:te-img-iss.issues.k1.1")
                .doesNotContain("data-slot=\"te-image-pdf\"").doesNotContain("data-slot=\"te-image-no-pdf\"");
        assertThat(inline.getAllValues().get(0)).extracting(EmailNotificationService.InlineImage::cid)
                .contains("te-img-sla-shot-1", "te-img-iss.issues.k1.1");

        // Görseller de sınırı aşar (hazırlık çok büyük döndü) → yedek kutular "PDF eklenemedi", "ekteki PDF'te" DEĞİL. Aynı rapora
        // ikinci istek 10 dk dolmadan reddedilir (APPROVAL_PENDING) — ikinci kanalın raporu
        TechErrorChannel ch2 = channelWithExecs("ceo@example.com");
        TechErrorReport r2 = service.createReport(ch2, 2026, 9, tech.getId());
        TechErrorReport t2 = service.saveValues(r2.getId(), r2.getVersion(), Map.of("issues", Map.of("issues", List.of(
                Map.of("id", "k1", "topic", "Kart", "title_auto", true, "errors", 10)))), tech.getId());
        service.upload(r2.getId(), "sla-shot-1", TechErrorImageValidatorTest.png(400, 200), "sla.png", tech.getId());
        service.upload(r2.getId(), "iss:issues:k1:1", TechErrorImageValidatorTest.png(400, 200), "konu.png", tech.getId());
        org.mockito.Mockito.clearInvocations(email);
        var original = approvals.mailImagePreparer;
        approvals.mailImagePreparer = (in, budget) -> new com.sitemonitor.service.mail.TechErrorMailImages.Result(Map.of(), List.of(),
                List.of(), Long.MAX_VALUE / 4);
        try {
            approvals.request(service.report(t2.getId()), ch2, team, tech.getId());
        } finally {
            approvals.mailImagePreparer = original;
        }
        ArgumentCaptor<String> html2 = ArgumentCaptor.forClass(String.class);
        verify(email, org.mockito.Mockito.atLeastOnce()).sendHtml(any(String[].class), any(), anyString(), html2.capture(), any(), any(), eq(false), any());
        String b2 = html2.getAllValues().get(0);
        assertThat(b2.split("data-slot=\"te-image-no-pdf\"", -1).length - 1).as("şablon + konu görseli kutusu").isEqualTo(2);
        assertThat(b2).doesNotContain("data-slot=\"te-image-pdf\"").doesNotContain("cid:te-img-")
                .contains("Görsel bu postaya eklenmedi — görmek için PDF&#39;i Site Monitor&#39;den indirin (tam çözünürlük).");
    }

    @Test
    @DisplayName("bağlantı + eskimiş istek: onay reddedilir (belirteç TÜKETİLMEZ), red yine olur; uzun not belirteç tüketilmeden reddedilir; damga geri alma")
    void tokenStaleAndNoteRules() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(email, times(2)).sendHtml(any(String[].class), any(), anyString(), html.capture(), any(), any(), eq(false), any());
        Matcher m = LINK.matcher(html.getAllValues().get(0));
        assertThat(m.find()).isTrue();
        String raw = m.group(1);
        String longNote = "x".repeat(TechErrorApprovalService.MAX_NOTE + 1);
        assertThatThrownBy(() -> approvals.decideViaToken(raw, team, true, longNote)).isInstanceOf(FieldValidationException.class);
        assertThat(approvals.status(raw).valid()).as("uzun not belirteci tüketmez").isTrue();
        reports.touchContent(r.getId(), service.now());
        TechErrorApprovalService.TokenStatus st = approvals.status(raw);
        assertThat(st.valid()).isTrue();
        assertThat(st.stale()).isTrue();
        assertThatThrownBy(() -> approvals.decideViaToken(raw, team, true, null)).isInstanceOf(IllegalStateException.class).hasMessage("stale");
        assertThat(approvals.status(raw).valid()).as("eskimiş istekte onay denemesi belirteci tüketmez").isTrue();
        TechErrorApprovalService.Decision d = approvals.decideViaToken(raw, team, false, "Rakamlar değişti, yeniden bakın");
        assertThat(d.state()).isEqualTo("REJECTED");
        assertThat(approvals.status(raw).reason()).isEqualTo("used");
        // Damga geri alma: koşullu — yalnız aynı anla
        TechErrorApprovalToken t = tokens.findByReportIdOrderByIdAsc(r.getId()).get(0);
        assertThat(tokens.restoreUnused(t.getId(), Instant.EPOCH)).isZero();
        assertThat(tokens.restoreUnused(t.getId(), t.getUsedAt())).isEqualTo(1);
        assertThat(tokens.findById(t.getId()).orElseThrow().getUsedAt()).isNull();
    }

    @Test
    @DisplayName("PDF sırası dolu: istek yine PENDING kalır (uygulama içi onay mümkün), posta gitmez, sebep PDF_BUSY, günlükte SKIPPED")
    void requestWhenPdfBusy() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        // İzin kuyruğunu doldurmak yerine: proxy'siz bir servis kopyasının renderPdf'i PdfBusyException fırlatır
        TechErrorReportService plain = new TechErrorReportService(channels, reports, images, users, history);
        plain.useClock(Clock.fixed(Instant.parse("2026-10-13T09:00:00Z"), ZoneOffset.UTC));
        TechErrorReportService spy = org.mockito.Mockito.spy(plain);
        org.mockito.Mockito.doThrow(new TechErrorReportService.PdfBusyException("meşgul")).when(spy).renderPdf(any(), org.mockito.ArgumentMatchers.anyLong());
        TechErrorApprovalService a = new TechErrorApprovalService(spy, reports, tokens, users, sender, email, logs, appSettings);
        TechErrorApprovalService.RequestResult res = a.request(r, ch, team, tech.getId());
        assertThat(res.mailed()).isZero();
        assertThat(res.failed()).isEqualTo(2);
        assertThat(res.mailProblem()).isEqualTo("PDF_BUSY");
        assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
        verify(email, never()).sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), anyBoolean(), any());
        assertThat(logs.findAll()).hasSize(2).allMatch(n -> n.getEmailStatus().startsWith("SKIPPED"));
        var ev = events.findAll().stream().filter(e -> "APPROVAL_REQUEST".equals(e.getKind())).findFirst().orElseThrow();
        assertThat(ev.getDetailJson()).contains("PDF_BUSY").doesNotContain("po1@example.com");   // kimseye gitmedi
        // Bağlantı kimseye ulaşmadı: hatırlatma "özgün bağlantınız geçerli" demesin (inceleme 2026-10-18)
        assertThat(tokens.findByReportIdOrderByIdAsc(r.getId())).hasSize(2).allSatisfy(t -> assertThat(t.getMailedAt()).isNull());
    }

    @Test
    @DisplayName("inceleme 2026-10-18: bağlantı postası damgası (mailed_at) yalnız posta SENT / QUEUED döndüğünde VE posta bağlantıyı taşıdığında: FAILED / SKIPPED ya da boş uygulama adresi → NULL")
    void tokenMailedAtOnlyWhenTheLinkReachedThePo() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        when(email.sendHtml(eq(new String[] { "po1@example.com" }), any(), anyString(), anyString(), any(), any(), anyBoolean(), any()))
                .thenReturn("QUEUED_RETRY: 421");
        when(email.sendHtml(eq(new String[] { "po2@example.com" }), any(), anyString(), anyString(), any(), any(), anyBoolean(), any()))
                .thenReturn("FAILED: 550");
        approvals.request(r, ch, team, tech.getId());
        Map<Long, Instant> mailed = new java.util.HashMap<>();
        for (TechErrorApprovalToken t : tokens.findByReportIdOrderByIdAsc(r.getId())) mailed.put(t.getUserId(), t.getMailedAt());
        assertThat(mailed.get(po1.getId())).as("QUEUED: posta servisi aldı").isEqualTo(service.now());
        assertThat(mailed).containsEntry(po2.getId(), null);
        // Bu sürümün ürettiği her belirteç damgayı izler (mail_tracked): damgasız = gerçekten ulaşmadı (hatırlatma bunu söyler)
        assertThat(tokens.findByReportIdOrderByIdAsc(r.getId())).allSatisfy(t -> assertThat(t.getMailTracked()).isTrue());

        // Uygulama adresi boş: posta SENT ama bağlantı taşımıyordu → damga yok
        when(appSettings.getString(eq("site.monitor.app.base-url"), any())).thenReturn("");
        when(email.sendHtml(any(String[].class), any(), anyString(), anyString(), any(), any(), anyBoolean(), any())).thenReturn("SENT");
        TechErrorReport r2 = service.createReport(ch, 2026, 8, tech.getId());
        approvals.request(r2, ch, team, tech.getId());
        assertThat(tokens.findByReportIdOrderByIdAsc(r2.getId())).hasSize(2).allSatisfy(t -> assertThat(t.getMailedAt()).isNull());
    }

    @Test
    @DisplayName("inceleme 2026-10-18: diğer PO'lara bilgi postası İSTEKTE değil arka planda, karar yazıldıktan SONRA (işlem varsa commit'ten sonra; geri alınırsa hiç); her posta yine bir günlük satırı")
    void otherApproversInformedInBackgroundAfterCommit() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
        List<Runnable> queue = new java.util.ArrayList<>();
        approvals.setMailExecutor(queue::add);
        try {
            TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
            approvals.request(r, ch, team, tech.getId());
            TechErrorApprovalService.Decision d = approvals.decide(service.report(r.getId()), ch, team, po1.getId(), true, null, "app");
            assertThat(d.state()).isEqualTo("APPROVED");
            assertThat(queue).hasSize(1);
            assertThat(logs.findAll()).noneMatch(n -> TechErrorApprovalService.ROLE_APPROVER_INFO.equals(n.getRecipientRole()));
            queue.remove(0).run();
            assertThat(logs.findAll()).filteredOn(n -> TechErrorApprovalService.ROLE_APPROVER_INFO.equals(n.getRecipientRole()))
                    .singleElement().satisfies(n -> {
                        assertThat(n.getRecipientEmail()).isEqualTo("po2@example.com");
                        assertThat(n.getEmailStatus()).isEqualTo("SENT");
                    });

            // Etkin işlem içinde: iş commit'ten SONRA kuyruğa girer; geri alınan işlemde hiç girmez
            org.springframework.transaction.support.TransactionTemplate tx = new org.springframework.transaction.support.TransactionTemplate(txManager);
            List<Integer> seenInside = new java.util.ArrayList<>();
            tx.executeWithoutResult(s -> {
                approvals.afterDecision(1L, () -> { });
                seenInside.add(queue.size());
            });
            assertThat(seenInside).containsExactly(0);
            assertThat(queue).hasSize(1);
            queue.clear();
            tx.executeWithoutResult(s -> {
                approvals.afterDecision(1L, () -> { });
                s.setRollbackOnly();
            });
            assertThat(queue).isEmpty();
            // Havuz işi reddederse aynı iş parçacığında çalışır (bilgi kaybolmaz)
            approvals.setMailExecutor(task -> { throw new java.util.concurrent.RejectedExecutionException("dolu"); });
            boolean[] ran = { false };
            approvals.afterDecision(1L, () -> ran[0] = true);
            assertThat(ran[0]).isTrue();
        } finally {
            approvals.setMailExecutor(null);
        }
    }

    @Test
    @DisplayName("onaylayıcılar: aynı kutuyu paylaşan ikinci PO'nun e-postası yok (tek istek postası, tek belirteç); boş adres yok; her ikisi listede (uygulama içi onay)")
    void approversSharedMailboxDedupe() {
        user("po-ortak-a", "PO Üç", "ortak@example.com", "PO", 77L, Set.of(77L), true);
        user("po-ortak-b", "PO Dört", "ORTAK@example.com", "PO", 77L, Set.of(77L), true);
        user("po-adressiz", "PO Beş", "  ", "PO", 77L, Set.of(77L), true);
        java.util.List<TechErrorApprovalService.Approver> list = approvals.approvers(77L);
        assertThat(list).extracting(TechErrorApprovalService.Approver::name).containsExactlyInAnyOrder("PO Üç", "PO Dört", "PO Beş");
        assertThat(list.stream().map(TechErrorApprovalService.Approver::email).filter(java.util.Objects::nonNull).toList()).containsExactly("ortak@example.com");
    }

    @Test
    @DisplayName("12. sürüm (C10): karardan sonra kararı VERMEYEN PO'lara 'işlem gerekmez' bilgisi — karar veren, isteyen ve paylaşılan kutu almaz; posta hatası kararı değiştirmez (uygulama içi ve bağlantı)")
    void otherApproversInformed() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
        // İsteyen de PO (po1): karar postasını alır, bilgi postası ALMAZ — kimse iki posta almaz
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, po1.getId());
        approvals.decide(service.report(r.getId()), ch, team, po2.getId(), true, null, "app");
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(email, times(3)).sendHtml(to.capture(), any(), subject.capture(), anyString(), any(), any(), eq(false), any());
        assertThat(subject.getAllValues().get(2)).startsWith("[Onaylandı]");
        assertThat(to.getAllValues().get(2)[0]).isEqualTo("po1@example.com");
        assertThat(logs.findAll()).noneMatch(n -> TechErrorApprovalService.ROLE_APPROVER_INFO.equals(n.getRecipientRole()));

        // Bilgi postası başarısız: karar yine REJECTED, günlükte FAILED satırı (rol APPROVER_INFO)
        TechErrorReport r2 = service.createReport(ch, 2026, 8, tech.getId());
        approvals.request(r2, ch, team, tech.getId());
        when(email.sendHtml(eq(new String[] { "po2@example.com" }), any(), org.mockito.ArgumentMatchers.startsWith("[Site Monitor] Reddedildi"),
                anyString(), any(), any(), anyBoolean(), any())).thenThrow(new IllegalStateException("smtp yok"));
        TechErrorApprovalService.Decision d = approvals.decide(service.report(r2.getId()), ch, team, po1.getId(), false, "Eksik", "app");
        assertThat(d.state()).isEqualTo("REJECTED");
        assertThat(service.report(r2.getId()).getApprovalState()).isEqualTo("REJECTED");
        List<NotificationLog> info = logs.findAll().stream()
                .filter(n -> TechErrorApprovalService.ROLE_APPROVER_INFO.equals(n.getRecipientRole())).toList();
        assertThat(info).singleElement().satisfies(n -> {
            assertThat(n.getRecipientEmail()).isEqualTo("po2@example.com");
            assertThat(n.getEmailStatus()).startsWith("FAILED");
            assertThat(n.getTrigger()).isEqualTo(TechErrorApprovalService.TRIGGER);
        });

        // Bağlantıdan karar: diğer PO (po2) bilgi alır
        TechErrorReport r3 = service.createReport(ch, 2026, 7, tech.getId());
        approvals.request(r3, ch, team, tech.getId());
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String[]> to2 = ArgumentCaptor.forClass(String[].class);
        verify(email, org.mockito.Mockito.atLeastOnce()).sendHtml(to2.capture(), any(), anyString(), html.capture(), any(), any(), eq(false), any());
        String raw = null;
        for (int i = 0; i < html.getAllValues().size(); i++) {
            Matcher m = LINK.matcher(html.getAllValues().get(i));
            if (m.find() && to2.getAllValues().get(i)[0].startsWith("po1")) raw = m.group(1);
        }
        assertThat(raw).isNotNull();
        approvals.decideViaToken(raw, team, true, null);
        assertThat(logs.findAll()).filteredOn(n -> TechErrorApprovalService.ROLE_APPROVER_INFO.equals(n.getRecipientRole()))
                .extracting(NotificationLog::getEmailStatus).containsExactly(info.get(0).getEmailStatus(), "SENT");
    }

    // ── İnceleme 2026-10-18 (2. tur) ─────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("inceleme 2026-10-18: kanalın yönetici alıcıları kaldırıldı → bekleyen istek karar beklemez: uygulama içi karar 409 APPROVAL_FLOW_REMOVED (onay / red), bağlantı 'flow_removed' (belirteç TÜKETİLMEZ), istek PENDING kalır, gönderim denenmez; alıcılar geri gelince aynı bağlantı karar verir")
    void decideRefusedWhenFlowRemoved() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(email, times(2)).sendHtml(any(String[].class), any(), anyString(), html.capture(), any(), any(), eq(false), any());
        Matcher m = LINK.matcher(html.getAllValues().get(0));
        assertThat(m.find()).isTrue();
        String raw = m.group(1);
        service.updateChannel(ch.getId(), Map.of("executive_emails", ""), tech.getId());
        TechErrorChannel noFlow = service.channel(ch.getId());
        for (boolean approve : new boolean[] { true, false }) {
            assertThatThrownBy(() -> approvals.decide(service.report(r.getId()), noFlow, team, po1.getId(), approve, approve ? null : "Not", "app"))
                    .isInstanceOf(CodedConflictException.class).extracting(e -> ((CodedConflictException) e).getCode()).isEqualTo("APPROVAL_FLOW_REMOVED");
        }
        assertThat(approvals.status(raw).reason()).isEqualTo("flow_removed");
        // İnceleme 2026-10-18: kişi kapıları akış kapısından ÖNCE — pasif PO "onay gerekmiyor" değil kendi sebebini görür
        AppUser owner = users.findById(approvals.status(raw).user().getId()).orElseThrow();
        owner.setActive(false);
        users.save(owner);
        assertThat(approvals.status(raw).reason()).isEqualTo("approver_inactive");
        owner.setActive(true);
        users.save(owner);
        assertThat(approvals.status(raw).reason()).isEqualTo("flow_removed");
        assertThatThrownBy(() -> approvals.decideViaToken(raw, team, true, null)).isInstanceOf(IllegalStateException.class).hasMessage("flow_removed");
        assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
        verify(sender, never()).send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE));
        assertThat(tokens.findByReportIdOrderByIdAsc(r.getId())).allSatisfy(t -> assertThat(t.getUsedAt()).isNull());
        // Alıcılar geri: aynı bağlantı (süresi içinde) yine geçerli
        service.updateChannel(ch.getId(), Map.of("executive_emails", "ceo@example.com"), tech.getId());
        assertThat(approvals.status(raw).valid()).isTrue();
    }

    @Test
    @DisplayName("inceleme 2026-10-18: PDF onay postasına sığmadığında gövde görselleri yine gömülür (sınır PDF eklenmediyse görsellerin KENDİSİNE uygulanır); gövde 'ekteki PDF' demez; görseller tek başına da sığmazsa yuva 'görsel yüklenmedi' değil 'bu postaya eklenmedi' der")
    void requestWithoutPdfKeepsImagesThatFitAlone() throws Exception {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        service.upload(r.getId(), "monthly-tx", TechErrorImageValidatorTest.png(400, 200), "grafik.png", tech.getId());
        long pdfLen = service.renderPdf(() -> service.pdfInput(service.report(r.getId()), ch, team.getName())).pdf().length;
        long limit = 20L * 1024;
        assertThat(pdfLen).as("ön koşul: PDF sınırdan büyük").isGreaterThan(limit);
        when(sender.maxMailBytes()).thenReturn(limit);
        TechErrorApprovalService.RequestResult res = approvals.request(service.report(r.getId()), ch, team, tech.getId());
        assertThat(res.mailProblem()).isEqualTo("PDF_TOO_LARGE");
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked") ArgumentCaptor<List<EmailNotificationService.InlineImage>> inline = ArgumentCaptor.forClass(List.class);
        @SuppressWarnings("unchecked") ArgumentCaptor<List<EmailNotificationService.MailAttachment>> att = ArgumentCaptor.forClass(List.class);
        verify(email, times(2)).sendHtml(any(String[].class), any(), anyString(), html.capture(), any(), inline.capture(), eq(false), att.capture());
        assertThat(att.getAllValues()).allMatch(List::isEmpty);
        assertThat(inline.getAllValues()).allSatisfy(l -> assertThat(l).extracting(EmailNotificationService.InlineImage::cid).containsExactly("te-img-monthly-tx"));
        assertThat(html.getAllValues().get(0)).contains("cid:te-img-monthly-tx").doesNotContain("ekteki PDF").doesNotContain("PDF ekinde");
        // Sınır görselden de küçük: görsel düşer — kutu "bu postaya eklenmedi / Site Monitor'den indirin" der (asla "yüklenmedi")
        org.mockito.Mockito.clearInvocations(email);
        service.useClock(Clock.fixed(Instant.parse("2026-10-13T09:00:00Z").plus(TechErrorApprovalService.RESEND_AFTER).plusSeconds(1), ZoneOffset.UTC));
        when(sender.maxMailBytes()).thenReturn(10L);
        approvals.request(service.report(r.getId()), ch, team, tech.getId());
        verify(email, times(2)).sendHtml(any(String[].class), any(), anyString(), html.capture(), any(), inline.capture(), eq(false), att.capture());
        assertThat(inline.getValue()).isEmpty();
        assertThat(html.getValue()).contains("Görsel bu postaya eklenmedi").contains("data-slot=\"te-image-no-pdf\"").doesNotContain("ekteki PDF");
    }

    @Test
    @DisplayName("inceleme 2026-10-18: her istek kararı bir günlük satırı — PDF / gövde hazırlanamazsa her onaylayıcıya FAILED (sınıf adıyla, gönderim günlüğünde 'iç hata'); hiçbir PO'nun e-postası yoksa 'onaylayıcı e-postası yok' satırı; ikisi de kanala ve rapora bağlı")
    void everyRequestDecisionLeavesALogRow() {
        TechErrorChannel ch = channelWithExecs("ceo@example.com");
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        TechErrorReportService plain = new TechErrorReportService(channels, reports, images, users, history);
        plain.useClock(Clock.fixed(Instant.parse("2026-10-13T09:00:00Z"), ZoneOffset.UTC));
        TechErrorReportService spy = org.mockito.Mockito.spy(plain);
        org.mockito.Mockito.doThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR, "pdf"))
                .when(spy).renderPdf(any(), org.mockito.ArgumentMatchers.anyLong());
        TechErrorApprovalService a = new TechErrorApprovalService(spy, reports, tokens, users, sender, email, logs, appSettings);
        TechErrorApprovalService.RequestResult res = a.request(r, ch, team, tech.getId());
        assertThat(res.mailProblem()).isEqualTo("MAIL_FAILED");
        assertThat(res.failed()).isEqualTo(2);
        assertThat(logs.findAll()).hasSize(2).allSatisfy(n -> {
            assertThat(n.getTrigger()).isEqualTo(TechErrorApprovalService.TRIGGER);
            assertThat(n.getEmailStatus()).isEqualTo("FAILED: ResponseStatusException");
            assertThat(TechErrorSendLogService.reasonOf(n.getEmailStatus())).isEqualTo("INTERNAL_ERROR");
            assertThat(n.getTechErrorReportId()).isEqualTo(r.getId());
            assertThat(n.getTechErrorChannelId()).isEqualTo(ch.getId());
            assertThat(n.getSubject()).startsWith("[Onay bekliyor] ");
        });
        assertThat(logs.findAll()).extracting(NotificationLog::getRecipientEmail).containsExactlyInAnyOrder("po1@example.com", "po2@example.com");
        // Okunabilir sınır BİR kez okunur ve PDF merdivenine o değer verilir
        verify(spy).renderPdf(any(), eq(15L * 1024 * 1024));

        logs.deleteAll();
        po1.setEmail(null);
        po2.setEmail(" ");
        users.saveAll(List.of(po1, po2));
        TechErrorChannel ch2 = channelWithExecs("ceo@example.com");
        TechErrorReport r2 = service.createReport(ch2, 2026, 9, tech.getId());
        TechErrorApprovalService.RequestResult none = approvals.request(r2, ch2, team, tech.getId());
        assertThat(none.mailProblem()).isEqualTo("NO_APPROVER_EMAIL");
        assertThat(logs.findAll()).singleElement().satisfies(n -> {
            assertThat(n.getEmailStatus()).isEqualTo("SKIPPED: onaylayıcı e-postası yok");
            assertThat(TechErrorSendLogService.reasonOf(n.getEmailStatus())).isEqualTo("NO_APPROVER_EMAIL");
            assertThat(n.getTechErrorReportId()).isEqualTo(r2.getId());
            assertThat(n.getTechErrorChannelId()).isEqualTo(ch2.getId());
            assertThat(n.getRecipientName()).isEqualTo("Dijital");
        });
    }

    // ── Push bildirimleri (2026-10-18) ─────────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("push: istek → approvalRequested (postayla aynı onaylayıcılar, isteyen, postası ulaşan adresler); 10 dk sonra yeniden istek → resend; onay → gönderim 7 argümanla (isteyen 'gönderildi' bildiriminden düşülür) + decided(SENT); red → decided(not), gönderim yok")
    void pushWiring() {
        TechErrorPushService pushes = mock(TechErrorPushService.class);
        approvals.setPushes(pushes);
        try {
            TechErrorChannel ch = channelWithExecs("ceo@example.com");
            TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
            Instant t0 = service.now();
            approvals.request(r, ch, team, tech.getId());
            ArgumentCaptor<List<TechErrorApprovalService.Approver>> apps = ArgumentCaptor.forClass(List.class);
            ArgumentCaptor<java.util.Collection<String>> mailed = ArgumentCaptor.forClass(java.util.Collection.class);
            verify(pushes).approvalRequested(argThat(c -> r.getId().equals(c.reportId()) && Long.valueOf(1L).equals(c.teamId())
                            && "Mobil".equals(c.channelName()) && c.year() == 2026 && c.month() == 9),
                    apps.capture(), eq(tech.getId()), eq("Teknik"), eq(false), mailed.capture(), eq(t0));
            assertThat(apps.getValue()).extracting(TechErrorApprovalService.Approver::name).containsExactly("PO Bir", "PO İki");
            assertThat(mailed.getValue()).containsExactlyInAnyOrder("po1@example.com", "po2@example.com");

            // 10 dakikadan eski bekleyen istek yeniden gönderilir → resend bayrağı (ayrı metin + anahtar)
            Instant t1 = t0.plus(TechErrorApprovalService.RESEND_AFTER).plusSeconds(1);
            service.useClock(Clock.fixed(t1, ZoneOffset.UTC));
            approvals.request(service.report(r.getId()), ch, team, tech.getId());
            verify(pushes).approvalRequested(any(), any(), eq(tech.getId()), any(), eq(true), any(), eq(t1));

            // Onay: isteyen karar push'unu alacak → gönderim isteyeni "gönderildi" takım bildiriminden düşürür
            when(pushes.decisionGoesTo(tech.getId(), po1.getId())).thenReturn(true);
            when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE), isNull(), any()))
                    .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
            approvals.decide(service.report(r.getId()), ch, team, po1.getId(), true, null, "app");
            verify(sender).send(any(), eq(ch), eq(team), eq(po1.getId()), eq(TechErrorReportSender.Delivery.EXECUTIVE), isNull(),
                    eq(Set.of(tech.getId())));
            verify(sender, never()).send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE));
            verify(pushes).decided(any(), eq(tech.getId()), eq(po1.getId()), eq("PO Bir"), eq(true), isNull(), eq("SENT"), isNull(), eq(t1));

            // Red: gönderim yok, not push'a gider; karar push'u isteyene gitmeyecekse (kendi kararı) eski 5 argümanlı yol
            TechErrorReport r2 = service.createReport(ch, 2026, 8, tech.getId());
            approvals.request(r2, ch, team, tech.getId());
            approvals.decide(service.report(r2.getId()), ch, team, po2.getId(), false, "Tablo eksik", "app");
            verify(pushes).decided(any(), eq(tech.getId()), eq(po2.getId()), eq("PO İki"), eq(false), eq("Tablo eksik"), isNull(), isNull(), any());
            TechErrorReport r3 = service.createReport(ch, 2026, 7, tech.getId());
            approvals.request(r3, ch, team, po1.getId());                          // PO kendi isteyen
            when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                    .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
            approvals.decide(service.report(r3.getId()), ch, team, po1.getId(), true, null, "app");
            verify(sender).send(any(), eq(ch), eq(team), eq(po1.getId()), eq(TechErrorReportSender.Delivery.EXECUTIVE));
        } finally {
            approvals.setPushes(null);
        }
    }
}
