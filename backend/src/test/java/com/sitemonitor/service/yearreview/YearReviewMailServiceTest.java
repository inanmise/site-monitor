package com.sitemonitor.service.yearreview;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.mail.YearReviewMail;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Yıl Özeti postası: .eml taslağı (X-Unsent, logo CID, sicil yok), kendime test gönderimi (adres yok → 409 sayılmaz,
 * dakikada 3, her deneme bir notification_logs satırı, ham SMTP metni istemciye dönmez).
 */
class YearReviewMailServiceTest {

    /** Elle ilerletilen saat. */
    static final class StepClock extends Clock {
        final AtomicLong now = new AtomicLong(Instant.parse("2026-12-31T10:00:00Z").toEpochMilli());
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
        @Override public long millis() { return now.get(); }
    }

    private YearReviewService reviews;
    private EmailNotificationService email;
    private NotificationLogRepository logs;
    private AppSettingsService settings;
    private JdbcTemplate jdbc;
    private StepClock clock;
    private YearReviewMailService svc;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:yrmail" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE app_users (id BIGINT PRIMARY KEY, username VARCHAR(100), email VARCHAR(255))");
        jdbc.update("INSERT INTO app_users VALUES (1, 'Ornek.Kisi', 'kisi@example.com')");
        jdbc.update("INSERT INTO app_users VALUES (2, 'adressiz', NULL)");
        jdbc.update("INSERT INTO app_users VALUES (3, 'bozuk', 'adres-degil')");

        reviews = mock(YearReviewService.class);
        when(reviews.get(eq(2026), anyBoolean(), anyString()))
                .thenAnswer(inv -> YearReviewSamples.payload(2026, false, inv.getArgument(2)));
        email = mock(EmailNotificationService.class);
        when(email.fromAddress()).thenReturn("Site Monitor <noreply@example.com>");
        when(email.sendHtml(any(String[].class), isNull(), anyString(), anyString(), anyString(), isNull(),
                anyBoolean(), isNull())).thenReturn("SENT");
        logs = mock(NotificationLogRepository.class);
        settings = mock(AppSettingsService.class);
        when(settings.getString(eq("site.monitor.app.base-url"), anyString())).thenReturn("https://sm.example.com");
        clock = new StepClock();
        svc = new YearReviewMailService(reviews, email, logs, settings, jdbc, clock);
    }

    @Test
    @DisplayName(".eml: gönderilmemiş taslak, konu dile göre, logo CID gömülü, gönderen var, maskeli adlar ham değil")
    void emlDraft() {
        byte[] bytes = svc.eml(2026, "tr");
        String eml = new String(bytes, StandardCharsets.UTF_8);
        assertThat(eml).contains("X-Unsent: 1");
        assertThat(eml).contains("Content-ID: <brand-logo>");
        assertThat(eml).contains("noreply@example.com");
        assertThat(eml).doesNotContain("Ornek.Kisi");
        assertThat(eml).contains("multipart/related");

        String en = new String(svc.eml(2026, "en"), StandardCharsets.UTF_8);
        assertThat(en).contains("X-Unsent: 1");
        assertThat(YearReviewMailService.emlFileName(2026, "en")).isEqualTo("site-monitor-year-in-review-2026.eml");
        assertThat(YearReviewMailService.emlFileName(2026, "tr")).isEqualTo("site-monitor-yil-ozeti-2026.eml");
        assertThat(YearReviewMail.subject(2026, "tr")).doesNotContain("SiteMonitor");
    }

    @Test
    @DisplayName(".eml: gönderen okunamazsa taslak göndericisiz oluşur")
    void emlWithoutSender() {
        when(email.fromAddress()).thenReturn(null);
        String eml = new String(svc.eml(2026, "tr"), StandardCharsets.UTF_8);
        assertThat(eml).contains("X-Unsent: 1");
    }

    @Test
    @DisplayName("test postası: oturum kullanıcısının adresine tek posta + tek günlük satırı (tetikleyici YEAR_REVIEW_TEST)")
    void testMailSentAndLogged() {
        YearReviewMailService.TestResult r = svc.sendTest(2026, "tr", "ornek.kisi", "Örnek Kişi");
        assertThat(r.to()).isEqualTo("kisi@example.com");
        assertThat(r.delivered()).isTrue();
        ArgumentCaptor<String[]> to = ArgumentCaptor.forClass(String[].class);
        verify(email).sendHtml(to.capture(), isNull(), eq(YearReviewMail.subject(2026, "tr")), anyString(), anyString(),
                isNull(), eq(false), isNull());
        assertThat(to.getValue()).containsExactly("kisi@example.com");

        ArgumentCaptor<NotificationLog> row = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logs).save(row.capture());
        NotificationLog l = row.getValue();
        assertThat(l.getTrigger()).isEqualTo(YearReviewMailService.TRIGGER);
        assertThat(l.getAlertEventId()).isZero();
        assertThat(l.getRecipientEmail()).isEqualTo("kisi@example.com");
        assertThat(l.getRecipientName()).isEqualTo("Örnek Kişi");
        assertThat(l.getEmailStatus()).isEqualTo("SENT");
        assertThat(l.getSentAt()).isEqualTo("2026-12-31T10:00:00");
        assertThat(YearReviewMailService.resultMap(r)).containsEntry("result", "sent");
    }

    @Test
    @DisplayName("test postası: adres yok / geçersiz → 409 NO_EMAIL, sayılmaz, posta ve günlük yok")
    void noEmailIsConflictAndNotCounted() {
        for (String u : new String[]{"adressiz", "bozuk", "yok-boyle-biri", null}) {
            assertThatThrownBy(() -> svc.sendTest(2026, "tr", u, "X"))
                    .isInstanceOf(CodedConflictException.class)
                    .extracting("code").isEqualTo("NO_EMAIL");
        }
        verify(email, never()).sendHtml(any(String[].class), any(), anyString(), anyString(), anyString(), any(),
                anyBoolean(), any());
        verify(logs, never()).save(any());
        // Sayılmadığı için ardından üç test postası hâlâ gönderilebilir.
        for (int i = 0; i < 3; i++) svc.sendTest(2026, "tr", "ornek.kisi", "Örnek Kişi");
        verify(logs, times(3)).save(any());
    }

    @Test
    @DisplayName("test postası: dakikada 3; dördüncüsü kalan saniyeyle reddedilir; pencere geçince yeniden açılır")
    void rateLimit() {
        for (int i = 0; i < 3; i++) {
            clock.now.addAndGet(1_000);
            svc.sendTest(2026, "tr", "ornek.kisi", "Örnek Kişi");
        }
        clock.now.addAndGet(10_000);
        assertThatThrownBy(() -> svc.sendTest(2026, "tr", "ORNEK.KISI", "Örnek Kişi"))
                .isInstanceOf(YearReviewMailService.RateLimitedException.class)
                .satisfies(e -> assertThat(((YearReviewMailService.RateLimitedException) e).retryAfterSeconds())
                        .isBetween(1L, 60L));
        verify(logs, times(3)).save(any());
        // İlk çağrı 60 sn önce çıktıysa pencere bir yer açar.
        clock.now.addAndGet(60_000);
        svc.sendTest(2026, "tr", "ornek.kisi", "Örnek Kişi");
        verify(logs, times(4)).save(any());
    }

    @Test
    @DisplayName("test postası: gönderim hatası FAILED + sınıf adı olarak günlüğe; istemci sınıfı failed; günlük yazılamazsa sonuç yine döner")
    void sendFailureLogged() {
        when(email.sendHtml(any(String[].class), isNull(), anyString(), anyString(), anyString(), isNull(),
                anyBoolean(), isNull())).thenThrow(new IllegalStateException("smtp.example.com:25 refused"));
        YearReviewMailService.TestResult r = svc.sendTest(2026, "en", "ornek.kisi", "Örnek Kişi");
        assertThat(r.delivered()).isFalse();
        assertThat(r.status()).isEqualTo("FAILED: IllegalStateException");
        assertThat(YearReviewMailService.resultMap(r)).containsEntry("result", "failed");
        ArgumentCaptor<NotificationLog> row = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logs).save(row.capture());
        assertThat(row.getValue().getEmailStatus()).doesNotContain("smtp.example.com");

        when(logs.save(any())).thenThrow(new RuntimeException("db"));
        when(email.sendHtml(any(String[].class), isNull(), anyString(), anyString(), anyString(), isNull(),
                anyBoolean(), isNull())).thenReturn("QUEUED_RETRY: 421");
        YearReviewMailService.TestResult q = svc.sendTest(2026, "tr", "ornek.kisi", "Örnek Kişi");
        assertThat(q.delivered()).isTrue();
        assertThat(YearReviewMailService.resultMap(q)).containsEntry("result", "queued");
        assertThat(YearReviewMailService.resultMap(new YearReviewMailService.TestResult("a@b.c", "SKIPPED_DISABLED")))
                .containsEntry("result", "skipped");
    }
}
