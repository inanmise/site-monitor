package com.sitemonitor.service.techerror;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.TechErrorChannel;
import com.sitemonitor.model.TechErrorReport;
import com.sitemonitor.model.TechErrorReviewNote;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TechErrorApprovalTokenRepository;
import com.sitemonitor.repository.TechErrorChannelRepository;
import com.sitemonitor.repository.TechErrorReportEventRepository;
import com.sitemonitor.repository.TechErrorReportRepository;
import com.sitemonitor.repository.TechErrorReviewNoteRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.PermissionService;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PO bölüm notları ve "Değişiklik iste" (UX paket B, 2026-12-25) — H2 üzerinde gerçek koşullu JPQL ve satır kilidi:
 * yalnız BEKLEYEN ve eskimemiş istekte not, bölüm / alan / görsel yuvası doğrulaması, taslak sınırı, ret kazanınca
 * taslakların gönderilmesi (karar postasında bölüm bölüm), onay kazanınca taslakların silinip açıkların kapanması, yalnız
 * kendi taslağını silme, çözüldü işaretleme, aynı anda ret ve onay (tek kazanan), aynı anda not ve ret (taslak kalmaz),
 * rapor silinince notların gitmesi ve "son değiştiren" okumasının TEK deyim olması.
 */
@DataJpaTest
@Import({TechErrorReportService.class, TechErrorHistoryService.class, TechErrorApprovalService.class,
        TechErrorReviewNoteService.class})
@TestPropertySource(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TechErrorReviewNoteServiceTest {

    @Autowired TechErrorReportService service;
    @Autowired TechErrorApprovalService approvals;
    @Autowired TechErrorReviewNoteService reviewNotes;
    @Autowired TechErrorReviewNoteRepository noteRepo;
    @Autowired TechErrorHistoryService history;
    @Autowired TechErrorChannelRepository channels;
    @Autowired TechErrorReportRepository reports;
    @Autowired TechErrorApprovalTokenRepository tokens;
    @Autowired TechErrorReportEventRepository events;
    @Autowired AppUserRepository users;
    @Autowired NotificationLogRepository logs;
    @Autowired com.sitemonitor.repository.TechErrorReportImageRepository images;
    @Autowired com.sitemonitor.repository.TechErrorTemplateVersionRepository versions;
    @Autowired EntityManagerFactory emf;

    @MockitoBean TechErrorReportSender sender;
    @MockitoBean EmailNotificationService email;
    @MockitoBean AppSettingsService appSettings;
    @MockitoBean PermissionService permissions;

    private Team team;
    private AppUser po1, po2, tech;
    private int seq;

    @BeforeEach
    void setUp() {
        noteRepo.deleteAll();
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
        when(sender.send(any(), any(), any(), any(), eq(TechErrorReportSender.Delivery.EXECUTIVE)))
                .thenReturn(new TechErrorReportSender.Result("SENT", "SENT", List.of("ceo@example.com"), 100, "Konu"));
        when(permissions.allows(org.mockito.ArgumentMatchers.nullable(String.class), eq(TechErrorApprovalService.APPROVE_PERMISSION), eq("execute"))).thenReturn(true);
        when(permissions.allows(org.mockito.ArgumentMatchers.nullable(String.class), eq(TechErrorApprovalService.READ_PERMISSION), eq("view"))).thenReturn(true);
        approvals.visibility = null;
        team = new Team();
        team.setId(1L);
        team.setName("Dijital");
        team.setEmail("dijital@example.com");
        po1 = user("po1", "PO Bir", "po1@example.com", "PO");
        po2 = user("po2", "PO İki", "po2@example.com", "PO");
        tech = user("tech", "Teknik", "tech@example.com", "TECH");
    }

    private AppUser user(String name, String display, String mail, String role) {
        AppUser u = new AppUser();
        u.setUsername(name);
        u.setDisplayName(display);
        u.setEmail(mail);
        u.setOrgRole(role);
        u.setTeamId(1L);
        u.setTeamIds(new LinkedHashSet<>(Set.of(1L)));
        u.setActive(true);
        return users.save(u);
    }

    private TechErrorChannel channel() {
        TechErrorChannel ch = service.createChannel(1L, "Mobil " + (seq++), null, TechErrorTemplate.defaults("tr"), tech.getId());
        service.updateChannel(ch.getId(), Map.of("executive_emails", "ceo@example.com"), tech.getId());
        return service.channel(ch.getId());
    }

    /** Onay bekleyen rapor (PENDING, eskimemiş). */
    private TechErrorReport pending(TechErrorChannel ch, int month) {
        TechErrorReport r = service.createReport(ch, 2026, month, tech.getId());
        approvals.request(r, ch, team, tech.getId());
        TechErrorReport fresh = service.report(r.getId());
        assertThat(fresh.getApprovalState()).isEqualTo("PENDING");
        return fresh;
    }

    private static String code(Throwable e) {
        return ((CodedConflictException) e).getCode();
    }

    @Test
    @DisplayName("ekleme: istek yokken 409 APPROVAL_NOT_PENDING; bekleyende taslak; içerik değişince 409 APPROVAL_STALE; bölüm / alan doğrulaması; görsel yuvası ve özet kartına gömülü alan hedef olabilir")
    void addRules() {
        TechErrorChannel ch = channel();
        TechErrorReport draft = service.createReport(ch, 2026, 8, tech.getId());
        assertThatThrownBy(() -> reviewNotes.add(draft.getId(), "summary", null, "Toplam eksik", po1.getId(), "PO Bir"))
                .isInstanceOf(CodedConflictException.class).extracting(TechErrorReviewNoteServiceTest::code).isEqualTo("APPROVAL_NOT_PENDING");

        TechErrorReport r = pending(ch, 9);
        TechErrorReviewNote n = reviewNotes.add(r.getId(), " summary ", "total-tx", "  Toplam işlem adedi yanlış görünüyor  ", po1.getId(), "PO Bir");
        assertThat(n.getId()).isNotNull();
        assertThat(n.getSectionId()).isEqualTo("summary");
        assertThat(n.getFieldId()).isEqualTo("total-tx");
        assertThat(n.getNote()).isEqualTo("Toplam işlem adedi yanlış görünüyor");
        assertThat(n.getSubmittedAt()).as("taslak").isNull();
        assertThat(n.getCreatedAt()).isEqualTo(service.now());
        // Görsel yuvası hedef olabilir (ön yüz yuvaları da sunar)
        assertThat(reviewNotes.add(r.getId(), "sla-shots", "sla-shot-1", "Görsel güncel değil", po1.getId(), "PO Bir").getFieldId())
                .isEqualTo("sla-shot-1");

        assertThatThrownBy(() -> reviewNotes.add(r.getId(), "yok", null, "Not", po1.getId(), "PO Bir"))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsOnlyKeys("section_id"));
        assertThatThrownBy(() -> reviewNotes.add(r.getId(), null, null, "Not", po1.getId(), "PO Bir"))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsOnlyKeys("section_id"));
        assertThatThrownBy(() -> reviewNotes.add(r.getId(), "summary", "error-rate", "Not", po1.getId(), "PO Bir"))
                .as("oranlar bölümünün alanı, Verileri bölümünde değil")
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsOnlyKeys("field_id"));
        assertThatThrownBy(() -> reviewNotes.add(r.getId(), "summary", null, "   ", po1.getId(), "PO Bir"))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsOnlyKeys("note"));
        assertThatThrownBy(() -> reviewNotes.add(r.getId(), "summary", null, "x".repeat(TechErrorReviewNoteService.MAX_NOTE + 1), po1.getId(), "PO Bir"))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> assertThat(e.getFields()).containsOnlyKeys("note"));
        // Tam sınırda kabul
        assertThat(reviewNotes.add(r.getId(), "summary", null, "y".repeat(TechErrorReviewNoteService.MAX_NOTE), po1.getId(), "PO Bir").getNote())
                .hasSize(TechErrorReviewNoteService.MAX_NOTE);

        // İçerik onay isteğinden sonra değişti → eskimiş istek: not eklenmez
        reports.touchContent(r.getId(), service.now());
        assertThat(TechErrorReviewNoteService.isStale(service.report(r.getId()))).isTrue();
        assertThatThrownBy(() -> reviewNotes.add(r.getId(), "summary", null, "Not", po1.getId(), "PO Bir"))
                .isInstanceOf(CodedConflictException.class).extracting(TechErrorReviewNoteServiceTest::code).isEqualTo("APPROVAL_STALE");
    }

    @Test
    @DisplayName("özet kartına gömülü (host) gösterge bölümünün alanı özet bölümünün hedefi olabilir; etiketsiz hedef kimliğiyle")
    void hostedFieldIsSummaryTarget() {
        TechErrorTemplate.Template t = TechErrorTestTemplates.hostedDefaults("tr");
        TechErrorTemplate.Section summary = t.section("exec-summary");
        assertThat(TechErrorReviewNoteService.targetLabel(t, summary, "unmapped-count")).isEqualTo("Map yapılmamış hata adedi");
        assertThat(TechErrorReviewNoteService.targetLabel(t, summary, "yok")).isNull();
        TechErrorTemplate.Section shots = t.section("sla-shots");
        assertThat(TechErrorReviewNoteService.targetLabel(t, shots, "sla-shot-2")).contains("ikinci görüntü");
        assertThat(TechErrorReviewNoteService.targetLabel(t, shots, "total-tx")).isNull();
    }

    @Test
    @DisplayName("taslak sınırı: en çok 50 gönderilmemiş not, 51. 409 REVIEW_NOTE_LIMIT")
    void draftLimit() {
        TechErrorReport r = pending(channel(), 9);
        for (int i = 0; i < TechErrorReviewNoteService.MAX_DRAFTS; i++) {
            reviewNotes.add(r.getId(), "summary", null, "Not " + i, po1.getId(), "PO Bir");
        }
        assertThat(reviewNotes.draftCount(r.getId())).isEqualTo(TechErrorReviewNoteService.MAX_DRAFTS);
        assertThatThrownBy(() -> reviewNotes.add(r.getId(), "summary", null, "fazla", po2.getId(), "PO İki"))
                .isInstanceOf(CodedConflictException.class).extracting(TechErrorReviewNoteServiceTest::code).isEqualTo("REVIEW_NOTE_LIMIT");
    }

    @Test
    @DisplayName("Değişiklik iste (ret yolu): taslaklar gönderilir, karar postası bölüm bölüm listeler, geçmiş olayı notları sayar; ekip çözüldü işaretler (bir kez)")
    void rejectSubmitsDrafts() {
        TechErrorChannel ch = channel();
        TechErrorReport r = pending(ch, 9);
        reviewNotes.add(r.getId(), "summary", "total-tx", "Toplam yanlış", po1.getId(), "PO Bir");
        reviewNotes.add(r.getId(), "exec-summary", null, "Özet çok kısa", po2.getId(), "PO İki");
        TechErrorApprovalService.Decision d = approvals.decide(service.report(r.getId()), ch, team, po1.getId(), false, "Değişiklik istendi", "app");
        assertThat(d.state()).isEqualTo("REJECTED");
        assertThat(d.reviewNotes()).isEqualTo(2);
        List<TechErrorReviewNote> rows = reviewNotes.list(r.getId()).notes();
        assertThat(rows).hasSize(2).allSatisfy(n -> assertThat(n.getSubmittedAt()).isEqualTo(d.at()));
        assertThat(reviewNotes.drafts(r.getId())).isEmpty();
        // Karar postası: isteyene, "İstenen değişiklikler" kartı şablon sırasında (yönetici özeti önce)
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(email, atLeastOnce()).sendHtml(to.capture(), any(), anyString(), html.capture(), any(), any(), anyBoolean(), any());
        String decision = null;
        for (int i = 0; i < to.getAllValues().size(); i++) {
            if ("tech@example.com".equals(to.getAllValues().get(i)[0])) decision = html.getAllValues().get(i);
        }
        assertThat(decision).isNotNull().contains("İstenen değişiklikler").contains("Toplam yanlış").contains("Özet çok kısa")
                .contains("Toplam işlem adedi");
        assertThat(decision.indexOf("Özet çok kısa")).as("şablon sırası").isLessThan(decision.indexOf("Toplam yanlış"));
        Map<String, Object> detail = TechErrorHistoryService.detail(events.findAll().stream()
                .filter(e -> "APPROVAL".equals(e.getKind())).reduce((a, b) -> b).orElseThrow());
        assertThat(detail).containsEntry("review_notes", 2);
        // Ekip çözüldü işaretler: yalnız gönderilmiş ve açık not, bir kez
        Long id = rows.get(0).getId();
        assertThat(reviewNotes.resolve(r.getId(), id, tech.getId(), "Teknik")).isTrue();
        assertThat(reviewNotes.resolve(r.getId(), id, tech.getId(), "Teknik")).isFalse();
        TechErrorReviewNote done = reviewNotes.find(r.getId(), id);
        assertThat(done.getResolvedAt()).isNotNull();
        assertThat(done.getResolvedByName()).isEqualTo("Teknik");
        // Başka raporun kimliğiyle çözülmez
        assertThat(reviewNotes.resolve(r.getId() + 999, rows.get(1).getId(), tech.getId(), "Teknik")).isFalse();
        assertThat(reviewNotes.find(r.getId() + 999, rows.get(1).getId())).isNull();
    }

    @Test
    @DisplayName("notsuz ret: karar postası bugünkü gibi (İstenen değişiklikler kartı yok), olay ayrıntısında review_notes yok")
    void rejectWithoutNotesUnchanged() {
        TechErrorChannel ch = channel();
        TechErrorReport r = pending(ch, 9);
        TechErrorApprovalService.Decision d = approvals.decide(service.report(r.getId()), ch, team, po1.getId(), false, "Eksik", "app");
        assertThat(d.reviewNotes()).isZero();
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(email, atLeastOnce()).sendHtml(any(String[].class), any(), anyString(), html.capture(), any(), any(), anyBoolean(), any());
        assertThat(html.getAllValues()).noneMatch(h -> h.contains("İstenen değişiklikler"));
        Map<String, Object> detail = TechErrorHistoryService.detail(events.findAll().stream()
                .filter(e -> "APPROVAL".equals(e.getKind())).reduce((a, b) -> b).orElseThrow());
        assertThat(detail).doesNotContainKey("review_notes");
    }

    @Test
    @DisplayName("onay kazanırsa: taslaklar silinir, önceki turun açık notları onayla kapanır")
    void approveDeletesDraftsAndResolvesOpen() {
        TechErrorChannel ch = channel();
        TechErrorReport r = pending(ch, 9);
        reviewNotes.add(r.getId(), "summary", null, "Birinci tur notu", po1.getId(), "PO Bir");
        approvals.decide(service.report(r.getId()), ch, team, po1.getId(), false, "Düzeltin", "app");
        // Ekip düzeltti, yeniden onaya gönderdi; PO yeni bir taslak yazdı ama sonunda onayladı
        TechErrorReport fixed = service.saveValues(r.getId(), service.report(r.getId()).getVersion(),
                Map.of("fields", Map.of("total-tx", 5000)), tech.getId());
        approvals.request(fixed, ch, team, tech.getId());
        reviewNotes.add(r.getId(), "exec-summary", null, "Vazgeçtiğim not", po2.getId(), "PO İki");
        TechErrorApprovalService.Decision d = approvals.decide(service.report(r.getId()), ch, team, po2.getId(), true, null, "app");
        assertThat(d.state()).isEqualTo("APPROVED");
        List<TechErrorReviewNote> rows = reviewNotes.list(r.getId()).notes();
        assertThat(rows).singleElement().satisfies(n -> {
            assertThat(n.getNote()).isEqualTo("Birinci tur notu");
            assertThat(n.getResolvedAt()).isEqualTo(d.at());
            assertThat(n.getResolvedByName()).isEqualTo("PO İki");
        });
    }

    @Test
    @DisplayName("yeniden onaya gönderim (inceleme 2026-12-25): eskimiş isteğin taslakları yeni istekte silinir; aynı içerik için hatırlatma taslakları korur; kaybeden istek (409) taslağa dokunmaz")
    void newRequestDropsStaleDrafts() {
        TechErrorChannel ch = channel();
        // 1) Kaybeden istek: aynı içerik, 10 dakika dolmadı → 409 APPROVAL_PENDING, taslak yerinde
        TechErrorReport r = pending(ch, 9);
        reviewNotes.add(r.getId(), "summary", null, "Bekleyen not", po1.getId(), "PO Bir");
        assertThatThrownBy(() -> approvals.request(service.report(r.getId()), ch, team, tech.getId()))
                .isInstanceOf(CodedConflictException.class).extracting(TechErrorReviewNoteServiceTest::code).isEqualTo("APPROVAL_PENDING");
        assertThat(reviewNotes.drafts(r.getId())).extracting(TechErrorReviewNote::getNote).containsExactly("Bekleyen not");

        // 2) Hatırlatma (aynı içerik, 10 dakikadan eski istek): aynı istek — taslak korunur
        service.useClock(Clock.fixed(Instant.parse("2026-10-13T09:00:00Z").plus(TechErrorApprovalService.RESEND_AFTER).plusSeconds(60), ZoneOffset.UTC));
        approvals.request(service.report(r.getId()), ch, team, tech.getId());
        assertThat(service.report(r.getId()).getApprovalState()).isEqualTo("PENDING");
        assertThat(reviewNotes.drafts(r.getId())).extracting(TechErrorReviewNote::getNote).containsExactly("Bekleyen not");

        // 3) İçerik değişti (istek eskidi), ekip yeniden onaya gönderdi: eski isteğin taslağı yeni turda görünmez
        TechErrorReport changed = service.saveValues(r.getId(), service.report(r.getId()).getVersion(),
                Map.of("fields", Map.of("total-tx", 4321)), tech.getId());
        assertThat(TechErrorReviewNoteService.isStale(service.report(r.getId()))).isTrue();
        approvals.request(changed, ch, team, tech.getId());
        assertThat(TechErrorReviewNoteService.isStale(service.report(r.getId()))).isFalse();
        assertThat(reviewNotes.drafts(r.getId())).isEmpty();
        // Yeni turda eklenen taslak yerinde kalır ve ret ile yalnız o gönderilir
        reviewNotes.add(r.getId(), "summary", null, "Yeni tur notu", po2.getId(), "PO İki");
        TechErrorApprovalService.Decision d = approvals.decide(service.report(r.getId()), ch, team, po2.getId(), false, "Düzeltin", "app");
        assertThat(d.reviewNotes()).isEqualTo(1);
        assertThat(reviewNotes.list(r.getId()).notes()).extracting(TechErrorReviewNote::getNote).containsExactly("Yeni tur notu");
    }

    @Test
    @DisplayName("sahiplenme doğrudan: kaybeden çağrı taslak silmez; yeniden gönderim bayrağı kilitten sonra okunan satırdan")
    void claimRequestDirect() {
        TechErrorChannel ch = channel();
        TechErrorReport r = pending(ch, 9);
        reviewNotes.add(r.getId(), "summary", null, "Not", po1.getId(), "PO Bir");
        TechErrorReport now = service.report(r.getId());
        long rev = now.getContentRev() == null ? 0L : now.getContentRev();
        Instant at = service.now();
        // Aynı rev, istek taze → kaybeder, resend=true (bekleyen aynı içerik), taslak yerinde
        TechErrorReviewNoteService.RequestClaim lost = reviewNotes.claimRequest(r.getId(), rev, at, tech.getId(), at.minus(TechErrorApprovalService.RESEND_AFTER));
        assertThat(lost.won()).isFalse();
        assertThat(lost.resend()).isTrue();
        assertThat(reviewNotes.drafts(r.getId())).hasSize(1);
        // Yanlış rev (içerik o değil) → kaybeder, resend=false, taslak yine yerinde
        TechErrorReviewNoteService.RequestClaim wrongRev = reviewNotes.claimRequest(r.getId(), rev + 5, at, tech.getId(), at.minus(TechErrorApprovalService.RESEND_AFTER));
        assertThat(wrongRev.won()).isFalse();
        assertThat(wrongRev.resend()).isFalse();
        assertThat(reviewNotes.drafts(r.getId())).hasSize(1);
    }

    @Test
    @DisplayName("silme: yalnız yazarın kendi TASLAĞI; başkasının taslağı ve gönderilmiş not silinmez")
    void deleteOwnDraftOnly() {
        TechErrorChannel ch = channel();
        TechErrorReport r = pending(ch, 9);
        TechErrorReviewNote mine = reviewNotes.add(r.getId(), "summary", null, "Benim", po1.getId(), "PO Bir");
        TechErrorReviewNote other = reviewNotes.add(r.getId(), "summary", null, "Onun", po2.getId(), "PO İki");
        assertThat(reviewNotes.deleteOwnDraft(r.getId(), other.getId(), po1.getId())).isFalse();
        assertThat(reviewNotes.deleteOwnDraft(r.getId(), mine.getId(), null)).isFalse();
        assertThat(reviewNotes.deleteOwnDraft(r.getId() + 1, mine.getId(), po1.getId())).isFalse();
        assertThat(reviewNotes.deleteOwnDraft(r.getId(), mine.getId(), po1.getId())).isTrue();
        approvals.decide(service.report(r.getId()), ch, team, po1.getId(), false, "Bakın", "app");
        assertThat(reviewNotes.deleteOwnDraft(r.getId(), other.getId(), po2.getId())).as("gönderilmiş").isFalse();
        assertThat(reviewNotes.list(r.getId()).notes()).extracting(TechErrorReviewNote::getNote).containsExactly("Onun");
    }

    @Test
    @DisplayName("aynı anda ret ve onay (iki PO): tek kazanan; ret kazanırsa taslaklar gönderilir, onay kazanırsa silinir")
    void concurrentRejectVsApprove() throws Exception {
        TechErrorChannel ch = channel();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 6; round++) {
                TechErrorReport r = pending(ch, 1 + round);
                reviewNotes.add(r.getId(), "summary", null, "Tur " + round, po1.getId(), "PO Bir");
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<String> reject = pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return approvals.decide(service.report(r.getId()), ch, team, po1.getId(), false, "Ret", "app").state();
                });
                Future<String> approve = pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return approvals.decide(service.report(r.getId()), ch, team, po2.getId(), true, null, "app").state();
                });
                List<String> won = new ArrayList<>();
                List<String> lost = new ArrayList<>();
                for (Future<String> f : List.of(reject, approve)) {
                    try {
                        won.add(f.get(30, TimeUnit.SECONDS));
                    } catch (java.util.concurrent.ExecutionException e) {
                        assertThat(e.getCause()).isInstanceOf(CodedConflictException.class);
                        lost.add(code(e.getCause()));
                    }
                }
                assertThat(won).as("tur %s", round).hasSize(1);
                assertThat(lost).hasSize(1).first().isIn("APPROVAL_NOT_PENDING", "APPROVAL_STALE");
                TechErrorReport after = service.report(r.getId());
                assertThat(after.getApprovalState()).isEqualTo(won.get(0));
                List<TechErrorReviewNote> rows = reviewNotes.list(r.getId()).notes();
                if ("REJECTED".equals(won.get(0))) {
                    assertThat(rows).singleElement().satisfies(n -> assertThat(n.getSubmittedAt()).isNotNull());
                } else {
                    assertThat(rows).isEmpty();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("aynı anda not ekleme ve ret: ya not retten önce eklenip GÖNDERİLİR ya da 409 ile reddedilir — taslak kalmaz")
    void concurrentAddVsReject() throws Exception {
        TechErrorChannel ch = channel();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 8; round++) {
                TechErrorReport r = pending(ch, 1 + round);
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Long> add = pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return reviewNotes.add(r.getId(), "summary", null, "Yarış", po2.getId(), "PO İki").getId();
                });
                Future<String> reject = pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return approvals.decide(service.report(r.getId()), ch, team, po1.getId(), false, "Ret", "app").state();
                });
                assertThat(reject.get(30, TimeUnit.SECONDS)).isEqualTo("REJECTED");
                Long added = null;
                try {
                    added = add.get(30, TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOf(CodedConflictException.class);
                    assertThat(code(e.getCause())).isEqualTo("APPROVAL_NOT_PENDING");
                }
                assertThat(reviewNotes.drafts(r.getId())).as("tur %s: ret sonrası taslak kalmaz", round).isEmpty();
                if (added != null) {
                    assertThat(reviewNotes.find(r.getId(), added).getSubmittedAt()).isNotNull();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("rapor ve kanal silinince notları aynı işlemde silinir")
    void deletedWithReportAndChannel() {
        TechErrorChannel ch = channel();
        TechErrorReport r1 = pending(ch, 9);
        TechErrorReport r2 = pending(ch, 8);
        reviewNotes.add(r1.getId(), "summary", null, "Bir", po1.getId(), "PO Bir");
        reviewNotes.add(r2.getId(), "summary", null, "İki", po1.getId(), "PO Bir");
        service.deleteReport(r1.getId(), false);
        assertThat(noteRepo.findAll()).extracting(TechErrorReviewNote::getReportId).containsExactly(r2.getId());
        service.deleteChannel(ch.getId());
        assertThat(noteRepo.findAll()).isEmpty();
    }

    @Test
    @DisplayName("son değiştiren: alan / hedef / birim onayı f:, metin x:, tablo hücresi tabloya, konu parçası konuya; görsel olayları img: ve konuya; en yeni değişiklik kazanır; TEK deyim")
    void fieldAuthorsSingleStatement() throws Exception {
        TechErrorChannel ch = channel();
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        TechErrorReport s1 = service.saveValues(r.getId(), r.getVersion(), Map.of("fields", Map.of("total-tx", 1000)), tech.getId());
        service.useClock(Clock.fixed(Instant.parse("2026-10-13T10:00:00Z"), ZoneOffset.UTC));
        service.saveValues(r.getId(), s1.getVersion(), Map.of("fields", Map.of("total-tx", 1000, "error-count", 5),
                "issues", Map.of("issues", List.of(Map.of("id", "k1", "topic", "Kart", "title_auto", true, "errors", 3)))), po1.getId());
        service.upload(r.getId(), "sla-shot-1", TechErrorImageValidatorTest.png(400, 200), "sla.png", tech.getId());
        service.upload(r.getId(), "iss:issues:k1:1", TechErrorImageValidatorTest.png(400, 200), "konu.png", po2.getId());

        Statistics st = emf.unwrap(SessionFactory.class).getStatistics();
        st.setStatisticsEnabled(true);
        st.clear();
        TechErrorHistoryService.FieldAuthors fa = history.fieldAuthors(r.getId());
        assertThat(st.getPrepareStatementCount()).as("tek sorgu").isEqualTo(1);
        assertThat(fa.capped()).isFalse();
        assertThat(fa.recordedSince()).isEqualTo(Instant.parse("2026-10-13T09:00:00Z"));
        assertThat(fa.keys().get("f:error-count").byName()).isEqualTo("PO Bir");
        assertThat(fa.keys().get("f:total-tx").byName()).as("ilk kayıt; ikinci kayıtta değişmedi").isEqualTo("Teknik");
        assertThat(fa.keys().get("f:total-tx").at()).isEqualTo(Instant.parse("2026-10-13T09:00:00Z"));
        assertThat(fa.keys().get("img:sla-shot-1").byName()).isEqualTo("Teknik");
        assertThat(fa.keys().get("i:issues:k1").byName()).as("konu görseli konuyu da günceller").isEqualTo("PO İki");
        assertThat(fa.keys().get("img:iss:issues:k1:1")).isNotNull();
        assertThat(fa.keys().values()).allSatisfy(a -> assertThat(a.system()).isFalse());
        assertThat(fa.incomplete()).as("her olayın ayrıntısı tam").isFalse();
    }

    @Test
    @DisplayName("son değiştiren: ayrıntısı eksik içerik olayı (more / unavailable / şablon yenileme) daha eski yazarları göstermez")
    void fieldAuthorsStopAtIncompleteContentEvent() {
        TechErrorChannel ch = channel();
        // 1) "more" taşıyan değer olayı: kendi satırları geçerli, daha eski alanlar bilinmiyor
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        service.saveValues(r.getId(), r.getVersion(), Map.of("fields", Map.of("total-tx", 1000)), tech.getId());
        TechErrorReport fresh = service.report(r.getId());
        history.record(fresh, "VALUES", po1.getId(), fresh.getVersion(),
                Map.of("changes", List.of(Map.of("key", "f:error-count", "op", "set")), "more", 3),
                Instant.parse("2026-10-13T10:00:00Z"));
        TechErrorHistoryService.FieldAuthors fa = history.fieldAuthors(r.getId());
        assertThat(fa.keys().get("f:error-count").byName()).isEqualTo("PO Bir");
        assertThat(fa.keys()).as("daha eski olay sayılmaz").doesNotContainKey("f:total-tx");
        assertThat(fa.incomplete()).isTrue();

        // 2) unavailable: aynı kural
        TechErrorReport r2 = service.createReport(ch, 2026, 8, tech.getId());
        service.saveValues(r2.getId(), r2.getVersion(), Map.of("fields", Map.of("total-tx", 1000)), tech.getId());
        TechErrorReport fresh2 = service.report(r2.getId());
        history.record(fresh2, "VALUES", po1.getId(), fresh2.getVersion(),
                Map.of("unavailable", true, "changes", List.of()), Instant.parse("2026-10-13T10:00:00Z"));
        TechErrorHistoryService.FieldAuthors fa2 = history.fieldAuthors(r2.getId());
        assertThat(fa2.keys()).doesNotContainKey("f:total-tx");
        assertThat(fa2.incomplete()).isTrue();

        // 3) şablon yenileme (ayrıntısında değişen alan yok): daha eski hiçbir yazar alınmaz, sonraki olaylar alınır
        TechErrorReport r3 = service.createReport(ch, 2026, 7, tech.getId());
        service.saveValues(r3.getId(), r3.getVersion(), Map.of("fields", Map.of("total-tx", 1000)), tech.getId());
        TechErrorReport fresh3 = service.report(r3.getId());
        history.record(fresh3, "TEMPLATE_REFRESH", po2.getId(), fresh3.getVersion(),
                Map.of("template_version", 2, "removed_values", 0, "removed_images", 0), Instant.parse("2026-10-13T10:00:00Z"));
        history.record(fresh3, "VALUES", po1.getId(), fresh3.getVersion(),
                Map.of("changes", List.of(Map.of("key", "f:error-count", "op", "set"))), Instant.parse("2026-10-13T11:00:00Z"));
        TechErrorHistoryService.FieldAuthors fa3 = history.fieldAuthors(r3.getId());
        assertThat(fa3.keys().get("f:error-count").byName()).as("yenilemeden sonraki olay").isEqualTo("PO Bir");
        assertThat(fa3.keys()).doesNotContainKey("f:total-tx");
        assertThat(fa3.incomplete()).isTrue();
        assertThat(fa3.recordedSince()).as("kayıt başlangıcı yine en eski olay").isEqualTo(Instant.parse("2026-10-13T09:00:00Z"));

        // 4) anahtarsız değişiklik satırı (özellik öncesi olay) de eksik sayılır
        TechErrorReport r4 = service.createReport(ch, 2026, 6, tech.getId());
        service.saveValues(r4.getId(), r4.getVersion(), Map.of("fields", Map.of("total-tx", 1000)), tech.getId());
        TechErrorReport fresh4 = service.report(r4.getId());
        history.record(fresh4, "VALUES", po1.getId(), fresh4.getVersion(),
                Map.of("changes", List.of(Map.of("label", "Teknik hata", "op", "set"))), Instant.parse("2026-10-13T10:00:00Z"));
        TechErrorHistoryService.FieldAuthors fa4 = history.fieldAuthors(r4.getId());
        assertThat(fa4.keys()).doesNotContainKey("f:total-tx");
        assertThat(fa4.incomplete()).isTrue();
    }

    @Test
    @DisplayName("son değiştiren: yuvası yazılmamış eski görsel olayı daha eski görsel / konu yazarlarını göstermez; konu silme süpürmesi dondurmaz")
    void fieldAuthorsOldImageEvents() throws Exception {
        TechErrorChannel ch = channel();
        TechErrorReport r = service.createReport(ch, 2026, 9, tech.getId());
        service.saveValues(r.getId(), r.getVersion(), Map.of("fields", Map.of("total-tx", 1000),
                "issues", Map.of("issues", List.of(Map.of("id", "k1", "topic", "Kart", "title_auto", true, "errors", 3)))), tech.getId());
        service.upload(r.getId(), "sla-shot-1", TechErrorImageValidatorTest.png(400, 200), "sla.png", tech.getId());
        TechErrorReport fresh = service.report(r.getId());
        history.record(fresh, "IMAGE_ADD", po1.getId(), fresh.getVersion(),
                Map.of("slot", "SLA ekran görüntüsü", "file", "eski.png"), Instant.parse("2026-10-13T10:00:00Z"));
        TechErrorHistoryService.FieldAuthors fa = history.fieldAuthors(r.getId());
        assertThat(fa.keys().get("f:total-tx").byName()).as("değer yazarı yine bilinir").isEqualTo("Teknik");
        assertThat(fa.keys()).as("hangi yuvanın değiştiği bilinmiyor").doesNotContainKey("img:sla-shot-1");
        assertThat(fa.keys()).as("konu görseli olabilir").doesNotContainKey("i:issues:k1");
        assertThat(fa.incomplete()).isTrue();

        // Yetim konu görseli süpürmesi (yuva yazmaz, reason=topic_removed) eksik sayılmaz
        TechErrorReport r2 = service.createReport(ch, 2026, 8, tech.getId());
        service.upload(r2.getId(), "sla-shot-1", TechErrorImageValidatorTest.png(400, 200), "sla.png", tech.getId());
        TechErrorReport fresh2 = service.report(r2.getId());
        history.record(fresh2, "IMAGE_DELETE", null, fresh2.getVersion(),
                Map.of("slot", "Konu görseli", "reason", "topic_removed"), Instant.parse("2026-10-13T10:00:00Z"));
        TechErrorHistoryService.FieldAuthors fa2 = history.fieldAuthors(r2.getId());
        assertThat(fa2.keys().get("img:sla-shot-1").byName()).isEqualTo("Teknik");
        assertThat(fa2.incomplete()).isFalse();
    }

    @Test
    @DisplayName("authorKey: f / g / k → f:, x / s aynen, t:<bölüm>, i:<bölüm>:<konu> (sıra satırı yok), bozuk anahtar yok")
    void authorKeys() {
        assertThat(TechErrorHistoryService.authorKey("f:total-tx")).isEqualTo("f:total-tx");
        assertThat(TechErrorHistoryService.authorKey("g:sla-rate")).isEqualTo("f:sla-rate");
        assertThat(TechErrorHistoryService.authorKey("k:total-tx")).isEqualTo("f:total-tx");
        assertThat(TechErrorHistoryService.authorKey("x:trend-note")).isEqualTo("x:trend-note");
        assertThat(TechErrorHistoryService.authorKey("s:exec-summary")).isEqualTo("s:exec-summary");
        assertThat(TechErrorHistoryService.authorKey("t:tbl:r1:c2")).isEqualTo("t:tbl");
        assertThat(TechErrorHistoryService.authorKey("t:tbl")).isEqualTo("t:tbl");
        assertThat(TechErrorHistoryService.authorKey("i:issues:k1:desc")).isEqualTo("i:issues:k1");
        assertThat(TechErrorHistoryService.authorKey("i:issues:k1")).isEqualTo("i:issues:k1");
        assertThat(TechErrorHistoryService.authorKey("i:issues:order")).isNull();
        assertThat(TechErrorHistoryService.authorKey("i:issues")).isNull();
        assertThat(TechErrorHistoryService.authorKey(null)).isNull();
        assertThat(TechErrorHistoryService.authorKey("f:")).isNull();
        assertThat(TechErrorHistoryService.authorKey("zz")).isNull();
        assertThat(TechErrorHistoryService.authorKey("q:x")).isNull();
        assertThat(TechErrorHistoryService.authorKey("fx")).isNull();
    }
}
