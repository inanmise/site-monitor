package com.sitemonitor.service.report.executive;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.ExecutiveReportRow;
import com.sitemonitor.model.ExecutiveSummaryReport;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.ExecutiveSummaryReportRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.InactiveRecipientGuard;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.mail.ExecutiveSummaryMail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;

import static com.sitemonitor.service.report.executive.ExecTestSupport.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Gönderim öncesi gözden geçirme (R2, 2026-12-10; kullanıcı kararı): İSTEĞE BAĞLI, VARSAYILAN KAPALI. Açıkken zamanlanmış
 * koşu postayı göndermez, ay AWAITING_REVIEW olur ve yapılandırıcılara "hazır, gözden geçir" postası gider; "Onayla ve
 * gönder" ya da 3 gün sonra kendiliğinden gönderim aynı koşullu talep yolundan (yarışta tek kazanan) gider. Ayın notu
 * gönderilen postanın en üstündedir. Posta servisi SAHTE.
 */
class ExecutiveSummaryReviewDeliveryTest {

    private final ExecutiveSummaryService summaryService = mock(ExecutiveSummaryService.class);
    private final AppSettingsService appSettings = mock(AppSettingsService.class);
    private final ExecutiveSummaryReportRepository repo = mock(ExecutiveSummaryReportRepository.class);
    private final EmailNotificationService email = mock(EmailNotificationService.class);
    private final NotificationLogRepository logs = mock(NotificationLogRepository.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final UserService userService = mock(UserService.class);
    private final ExecutiveSummaryNoteService notes = mock(ExecutiveSummaryNoteService.class);
    private ExecutiveSummaryDeliveryService svc;

    private static final String STARTED = "2026-10-01T06:00:05";

    @BeforeEach
    void setUp() {
        when(appSettings.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> i.getArgument(1));
        when(appSettings.getString(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        when(appSettings.getDouble(anyString(), anyDouble())).thenAnswer(i -> i.getArgument(1));
        when(appSettings.getInt(anyString(), anyInt())).thenAnswer(i -> i.getArgument(1));
        when(appSettings.getBoolean(eq(ExecutiveSummarySettings.ENABLED_KEY), anyBoolean())).thenReturn(true);
        when(appSettings.getBoolean(eq(ExecutiveSummarySettings.INCLUDE_ADMINS_KEY), anyBoolean())).thenReturn(false);
        when(appSettings.getString(eq(ExecutiveSummarySettings.RECIPIENTS_KEY), any())).thenReturn("yonetim@x.com");
        ExecutiveSummarySettings settings = new ExecutiveSummarySettings(appSettings);
        svc = new ExecutiveSummaryDeliveryService(summaryService, settings, repo, email, logs, users, userService, appSettings);
        svc.setInactiveGuard(mock(InactiveRecipientGuard.class));
        svc.setNoteService(notes);
        when(summaryService.now()).thenReturn(NOW);
        when(summaryService.currentMonth()).thenReturn(YearMonth.of(2026, 10));
        when(summaryService.defaultMonth()).thenReturn(YearMonth.of(2026, 9));
        when(summaryService.compute(any())).thenReturn(ExecutiveSummaryDeliveryServiceTest.sample());
        when(repo.findByReportYearAndReportMonth(anyInt(), anyInt())).thenReturn(Optional.empty());
        when(repo.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        when(repo.finishIfClaimed(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(repo.markSendStarted(any(), any(), any(), any(), any())).thenReturn(1);
        when(repo.finishAwaitingReview(any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(repo.claimReview(any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(email.sendHtmlBccWithAttachments(any(), anyString(), anyString(), anyString(), anyList())).thenReturn("SENT");
        AppUser admin = new AppUser();
        admin.setUsername("admin");
        admin.setSystemRole("ADMIN");
        admin.setAuthSource("LOCAL");
        admin.setEmail("admin@x.com");
        admin.setActive(true);
        when(users.findByActiveTrueOrderByUsernameAsc()).thenReturn(List.of(admin));
    }

    private void reviewOn() {
        when(appSettings.getBoolean(eq(ExecutiveSummarySettings.REVIEW_KEY), anyBoolean())).thenReturn(true);
    }

    private ExecutiveSummaryReport awaiting(String sentAt) {
        ExecutiveSummaryReport r = new ExecutiveSummaryReport();
        r.setId(42L);
        r.setReportYear(2026);
        r.setReportMonth(9);
        r.setStatus(ExecutiveReportRow.AWAITING_REVIEW);
        r.setReviewState("PENDING");
        r.setAttempts(1);
        r.setSentAt(sentAt);
        r.setSubject("[Site Monitor] Aylık yönetici özeti");
        r.setSummaryJson(ExecutiveSummaryService.toJson(ExecutiveSummaryDeliveryServiceTest.sample()));
        return r;
    }

    @Test
    @DisplayName("kapalı (varsayılan): zamanlanmış koşu beklemeden gönderir; bekletme yazılmaz; not yoksa posta notsuz")
    void reviewOffSendsAtOnce() {
        ExecutiveSummaryDeliveryService.Result r = svc.runScheduled();
        assertThat(r.status()).isEqualTo(ExecutiveReportRow.SENT);
        verify(repo, never()).finishAwaitingReview(any(), any(), any(), any(), any(), any(), any());
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(email).sendHtmlBccWithAttachments(eq(new String[]{ "yonetim@x.com" }), anyString(), html.capture(), anyString(), anyList());
        assertThat(html.getValue()).doesNotContain("Yöneticinin notu");
    }

    @Test
    @DisplayName("açık: zamanlanmış koşu postayı GÖNDERMEZ — ay bekliyor, yapılandırıcılara tek 'gözden geçir' postası + iz")
    void reviewOnHolds() {
        reviewOn();
        ExecutiveSummaryDeliveryService.Result r = svc.runScheduled();
        assertThat(r.status()).isEqualTo(ExecutiveReportRow.AWAITING_REVIEW);
        verify(repo).finishAwaitingReview(any(), any(), anyString(), anyString(), anyString(), contains("2026-09"), anyString());
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        ArgumentCaptor<String> subj = ArgumentCaptor.forClass(String.class);
        verify(email, times(1)).sendHtmlBccWithAttachments(to.capture(), subj.capture(), anyString(), anyString(), anyList());
        assertThat(to.getValue()).containsExactly("admin@x.com");
        assertThat(subj.getValue()).contains("gözden geçirin");
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logs, atLeastOnce()).save(log.capture());
        assertThat(log.getAllValues()).extracting(NotificationLog::getTrigger)
                .contains(ExecutiveSummaryDeliveryService.TRIGGER_REVIEW);
    }

    @Test
    @DisplayName("elle gönderim (force) gözden geçirmeyi atlar")
    void forceSkipsReview() {
        reviewOn();
        ExecutiveSummaryDeliveryService.Result r = svc.sendNow(YearMonth.of(2026, 9), "ayse");
        assertThat(r.status()).isEqualTo(ExecutiveReportRow.SENT);
        verify(repo, never()).finishAwaitingReview(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("onay: saklı özet + GÜNCEL not alıcılara gider; bekleme başlangıcına koşullu talep")
    void approveSendsWithNote() {
        reviewOn();
        when(repo.findByReportYearAndReportMonth(2026, 9)).thenReturn(Optional.of(awaiting(STARTED)));
        when(notes.noteFor(isNull(), eq(YearMonth.of(2026, 9))))
                .thenReturn(new ExecutiveSummary.Note("Bu ay **iki** kesinti vardı.", "Ayşe Yılmaz", "2026-10-01T07:00:00"));
        ExecutiveSummaryDeliveryService.Result r = svc.approve(null, YearMonth.of(2026, 9), "Ayşe Yılmaz");
        assertThat(r.status()).isEqualTo(ExecutiveReportRow.SENT);
        verify(repo).claimReview(eq(42L), eq(STARTED), anyString(), eq("REVIEW_APPROVED"), eq("Ayşe Yılmaz"), eq("APPROVED"));
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(email).sendHtmlBccWithAttachments(eq(new String[]{ "yonetim@x.com" }), anyString(), html.capture(), anyString(), anyList());
        assertThat(html.getValue()).contains("Yöneticinin notu").contains("<strong>iki</strong>");
    }

    @Test
    @DisplayName("onay yarışı kaybedildi (başkası onayladı / kendiliğinden gitti) → gönderim YOK")
    void approveLostRace() {
        reviewOn();
        when(repo.findByReportYearAndReportMonth(2026, 9)).thenReturn(Optional.of(awaiting(STARTED)));
        when(repo.claimReview(any(), any(), any(), any(), any(), any())).thenReturn(0);
        assertThat(svc.approve(null, YearMonth.of(2026, 9), "Ayşe").status()).isEqualTo("NOT_CLAIMED");
        verify(email, never()).sendHtmlBccWithAttachments(any(), anyString(), anyString(), anyString(), anyList());
    }

    @Test
    @DisplayName("beklemeyen ay onaylanamaz (NOT_AWAITING)")
    void approveNotAwaiting() {
        assertThat(svc.approve(null, YearMonth.of(2026, 9), "Ayşe").status())
                .isEqualTo(ExecutiveSummaryDeliveryService.NOT_AWAITING);
    }

    @Test
    @DisplayName("3 gün dolunca kendiliğinden gider; dolmadan gitmez; kapsam kapatıldıysa gönderilmeden kapanır")
    void autoSendAfterThreeDays() {
        reviewOn();
        String old = ExecutiveSummaryContext.UTC_ISO.format(NOW.minus(Duration.ofDays(3)).minusSeconds(60));
        String fresh = ExecutiveSummaryContext.UTC_ISO.format(NOW.minus(Duration.ofDays(2)));
        when(repo.findByStatusIn(any())).thenReturn(List.of(awaiting(fresh)));
        assertThat(svc.releaseDueReviews()).isZero();
        verify(email, never()).sendHtmlBccWithAttachments(any(), anyString(), anyString(), anyString(), anyList());

        when(repo.findByStatusIn(any())).thenReturn(List.of(awaiting(old)));
        assertThat(svc.releaseDueReviews()).isEqualTo(1);
        verify(repo).claimReview(eq(42L), eq(old), anyString(), eq("REVIEW_AUTO"), eq("system"), eq("AUTO"));
        verify(email, times(1)).sendHtmlBccWithAttachments(any(), anyString(), anyString(), anyString(), anyList());

        // kapsam arada kapatıldı → gönderilmez, SKIPPED_DISABLED
        reset(email);
        when(repo.findByStatusIn(any())).thenReturn(List.of(awaiting(old)));   // gönderim satırı değiştirdi; taze satır
        when(appSettings.getBoolean(eq(ExecutiveSummarySettings.ENABLED_KEY), anyBoolean())).thenReturn(false);
        assertThat(svc.releaseDueReviews()).isEqualTo(1);
        verify(email, never()).sendHtmlBccWithAttachments(any(), anyString(), anyString(), anyString(), anyList());
        verify(repo).finishIfClaimed(eq(42L), anyString(), eq(ExecutiveReportRow.SKIPPED_DISABLED), anyInt(), anyInt(),
                anyString(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("kendiliğinden gönderim anı = bekleme başlangıcı + 3 gün; okunamazsa null")
    void autoSendAt() {
        assertThat(ExecutiveSummaryDeliveryService.reviewAutoSendAt(awaiting(STARTED)))
                .isEqualTo(java.time.Instant.parse("2026-10-04T06:00:05Z"));
        assertThat(ExecutiveSummaryDeliveryService.reviewAutoSendAt(awaiting("bozuk"))).isNull();
        assertThat(ExecutiveSummaryDeliveryService.reviewAutoSendAt(awaiting(null))).isNull();
    }

    // ── Prod kapısı 2026-12-24: bırakma telafi penceresinden SONRA olur — gözden geçirilmiş ay pencereden bağımsız kurtarılır ──

    private ExecutiveSummaryReport reviewed(String status, int attempts, java.time.Instant claimed) {
        ExecutiveSummaryReport r = awaiting(STARTED);
        String at = ExecutiveSummaryContext.UTC_ISO.format(claimed);
        r.setStatus(status);
        r.setReviewState("AUTO");
        r.setReviewedBy("system");
        r.setReviewedAt(at);
        r.setClaimedAt(at);
        r.setTriggerKind("REVIEW_AUTO");
        r.setAttempts(attempts);
        return r;
    }

    @SuppressWarnings("unchecked")
    private static org.springframework.jdbc.core.JdbcTemplate traces(List<String[]> rows) {
        org.springframework.jdbc.core.JdbcTemplate j = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(j.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(), any(), any())).thenReturn(rows);
        return j;
    }

    @Test
    @DisplayName("kendiliğinden bırakma FAILED bitti, telafi penceresi kapalı → sonraki telafi turu saklı özetle yeniden dener (deneme + 1)")
    void autoReleaseFailedIsRetriedOutsideWindow() {
        reviewOn();
        ExecutiveSummaryReport row = reviewed(ExecutiveReportRow.FAILED, 1, NOW.minus(Duration.ofHours(4)));
        when(repo.findByStatusInAndReviewStateIn(any(), any())).thenReturn(List.of(row));
        when(repo.reclaim(eq(42L), eq("FAILED"), eq(1), eq(2), anyString(), eq("REVIEW_AUTO"), eq("system"))).thenReturn(1);

        ExecutiveSummaryDeliveryService.Result r = svc.catchUp();
        assertThat(r.status()).isEqualTo("WINDOW_CLOSED");   // aylık telafi penceresi kapalı — yine de yeniden denendi
        verify(repo).reclaim(eq(42L), eq("FAILED"), eq(1), eq(2), anyString(), eq("REVIEW_AUTO"), eq("system"));
        verify(email, times(1)).sendHtmlBccWithAttachments(eq(new String[]{ "yonetim@x.com" }), anyString(), anyString(),
                anyString(), anyList());
        verify(summaryService, never()).compute(any());   // saklı özet gönderilir, yeniden hesaplanmaz
        verify(repo).finishIfClaimed(eq(42L), anyString(), eq(ExecutiveReportRow.SENT), eq(1), eq(1), any(), any(), any(),
                any(), any());
    }

    @Test
    @DisplayName("gözden geçirilmiş FAILED: deneme hakkı doldu / son denemeden 30 dk geçmedi / bırakma 72 saatten eski / kapsam kapalı → dokunulmaz")
    void reviewedRetryGuards() {
        reviewOn();
        when(repo.findByStatusInAndReviewStateIn(any(), any())).thenReturn(List.of(
                reviewed(ExecutiveReportRow.FAILED, ExecutiveSummaryDeliveryService.MAX_ATTEMPTS, NOW.minus(Duration.ofHours(4))),
                reviewed(ExecutiveReportRow.FAILED, 1, NOW.minus(Duration.ofMinutes(10))),
                reviewed(ExecutiveReportRow.FAILED, 1, NOW.minus(Duration.ofHours(80)))));
        svc.catchUp();
        verify(repo, never()).reclaim(any(), any(), any(), any(), any(), any(), any());
        verify(email, never()).sendHtmlBccWithAttachments(any(), anyString(), anyString(), anyString(), anyList());

        // kurum özeti arada kapatıldı → gönderilmez
        when(repo.findByStatusInAndReviewStateIn(any(), any()))
                .thenReturn(List.of(reviewed(ExecutiveReportRow.FAILED, 1, NOW.minus(Duration.ofHours(4)))));
        when(appSettings.getBoolean(eq(ExecutiveSummarySettings.ENABLED_KEY), anyBoolean())).thenReturn(false);
        svc.catchUp();
        verify(repo, never()).reclaim(any(), any(), any(), any(), any(), any(), any());
        verify(email, never()).sendHtmlBccWithAttachments(any(), anyString(), anyString(), anyString(), anyList());
    }

    @Test
    @DisplayName("kendiliğinden bırakmada pod öldü (bayat SENDING, hiç dilim izi yok) → pencere kapalıyken de FAILED yazılır ve saklı özetle TEK kez yeniden gönderilir")
    void staleAutoReleaseSendingRecovered() {
        reviewOn();
        ExecutiveSummaryReport row = reviewed(ExecutiveReportRow.SENDING, 1, NOW.minus(Duration.ofHours(2)));
        when(repo.findByStatusInAndReviewStateIn(any(), any())).thenReturn(List.of(row));
        svc.setJdbc(traces(List.of()));
        when(repo.reclaim(eq(42L), eq("FAILED"), eq(1), eq(2), anyString(), eq("REVIEW_AUTO"), eq("system"))).thenReturn(1);

        assertThat(svc.catchUp().status()).isEqualTo("WINDOW_CLOSED");
        verify(email, times(1)).sendHtmlBccWithAttachments(any(), anyString(), anyString(), anyString(), anyList());
        verify(summaryService, never()).compute(any());
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logs, atLeastOnce()).save(log.capture());
        assertThat(log.getAllValues()).anySatisfy(n -> assertThat(n.getEmailStatus()).startsWith("SKIPPED: Gönderen pod yarıda durdu"));
    }

    @Test
    @DisplayName("kendiliğinden bırakmada pod öldü, dilim izi var ama işaret yok → sonuç bilinmiyor: PARTIAL, YENİDEN GÖNDERİLMEZ")
    void staleAutoReleaseWithTracesIsUnknown() {
        reviewOn();
        ExecutiveSummaryReport row = reviewed(ExecutiveReportRow.SENDING, 1, NOW.minus(Duration.ofHours(2)));
        when(repo.findByStatusInAndReviewStateIn(any(), any())).thenReturn(List.of(row));
        svc.setJdbc(traces(List.<String[]>of(new String[] { "BCC×1: yonetim@x.com", "SENT" })));

        svc.catchUp();
        verify(email, never()).sendHtmlBccWithAttachments(any(), anyString(), anyString(), anyString(), anyList());
        verify(repo, never()).reclaim(any(), any(), any(), any(), any(), any(), any());
        verify(repo).finishIfClaimed(eq(42L), anyString(), eq(ExecutiveReportRow.PARTIAL), any(), any(), any(), any(), any(),
                any(), any());
    }

    @Test
    @DisplayName("not yok / boş not → özet postası notsuz ile BİREBİR aynı")
    void mailByteIdenticalWithoutNote() {
        ExecutiveSummary s = ExecutiveSummaryDeliveryServiceTest.sample();
        String a = ExecutiveSummaryMail.build(s, "https://sm.example.com", "01.10.2026 09:00", "ozet.pdf").html();
        String b = ExecutiveSummaryMail.build(s.withNote(null), "https://sm.example.com", "01.10.2026 09:00", "ozet.pdf").html();
        String c = ExecutiveSummaryMail.build(s.withNote(new ExecutiveSummary.Note("   ", "x", null)), "https://sm.example.com",
                "01.10.2026 09:00", "ozet.pdf").html();
        assertThat(b).isEqualTo(a);
        assertThat(c).isEqualTo(a);
    }
}
