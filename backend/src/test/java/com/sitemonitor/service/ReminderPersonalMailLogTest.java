package com.sitemonitor.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.SmtpSettings;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.mail.ReminderMail;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kişisel hatırlatmanın başlığı uygulama günlüğüne HİÇBİR yoldan düşmez (inceleme 2026-12-24): e-posta kapalıyken "KONU="
 * satırı, SMTP TRACE ayrıntısı ({@code describeMessage}), 421 geri yazımının eşleşmeme uyarısı. 421 sonucu kişisel postanın
 * KENDİ günlük satırına yazılır (konu "#id"e kadar eşlenir) — aynı başlıklı takım satırına asla.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ReminderPersonalMailLogTest {

    static final String TITLE = "Gizli doktor randevusu";

    @Mock SmtpSettingsService settingsService;
    @Mock SmtpMailService smtpMailService;
    @Mock NotificationLogRepository notificationLogRepo;
    @Mock AppSettingsService appSettings;

    EmailNotificationService service;
    Logger appLogger;
    Logger mailLogger;
    Logger classLogger;
    Level appOrig, mailOrig, classOrig;
    ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        when(appSettings.getString(eq("site.monitor.app.base-url"), any())).thenAnswer(inv -> inv.getArgument(1));
        EmailTemplateBuilder templateBuilder = new EmailTemplateBuilder(appSettings);
        service = new EmailNotificationService(settingsService, smtpMailService, notificationLogRepo, appSettings, templateBuilder);
        appLogger = (Logger) LoggerFactory.getLogger("com.sitemonitor");
        mailLogger = (Logger) LoggerFactory.getLogger("com.sitemonitor.mail");
        classLogger = (Logger) LoggerFactory.getLogger(EmailNotificationService.class);
        appOrig = appLogger.getLevel();
        mailOrig = mailLogger.getLevel();
        classOrig = classLogger.getLevel();
        // En ayrıntılı düzey: TRACE dahil hiçbir satır başlığı taşımamalı
        appLogger.setLevel(Level.TRACE);
        mailLogger.setLevel(Level.TRACE);
        classLogger.setLevel(Level.TRACE);
        appender = new ListAppender<>();
        appender.start();
        appLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        appLogger.detachAppender(appender);
        appLogger.setLevel(appOrig);
        mailLogger.setLevel(mailOrig);
        classLogger.setLevel(classOrig);
    }

    static ReminderMail.Info personal(String kind, long days) {
        return new ReminderMail.Info(kind, 42L, TITLE, "not", null, null, "NONE", true, "01.03.2027 09:00", days,
                null, true, 0, 0, "");
    }

    static SmtpSettings settings(boolean enabled) {
        SmtpSettings s = new SmtpSettings();
        s.setEnabled(enabled);
        s.setFromAddress("noreply@sitemonitor");
        s.setRetryDelayMs(90000);
        s.setHost("smtp.test");
        s.setPort(587);
        return s;
    }

    void assertNoTitleInLogs() {
        assertThat(appender.list).isNotEmpty();
        assertThat(appender.list).allSatisfy(e -> {
            assertThat(e.getFormattedMessage()).doesNotContain(TITLE);
            if (e.getThrowableProxy() != null) assertThat(String.valueOf(e.getThrowableProxy().getMessage())).doesNotContain(TITLE);
        });
    }

    @Test
    @DisplayName("kişisel postanın konusu takım konularıyla çakışmaz; günlüğe güvenli konu = günlük satırının konusu")
    void personalSubjectNeverCollidesWithTeamSubjects() {
        ReminderMail.Info p = personal("OVERDUE", -3);
        String subject = ReminderMail.subject(p, false);
        assertThat(subject).startsWith(ReminderMail.PERSONAL_SUBJECT_TR + "42 · ").contains(TITLE).contains("3 gündür gecikiyor")
                .contains("ACİL");
        assertThat(ReminderMail.logSafeSubject(subject)).isEqualTo(ReminderMail.logSubject(p)).doesNotContain(TITLE);
        String en = ReminderMail.subject(p, true);
        assertThat(en).startsWith(ReminderMail.PERSONAL_SUBJECT_EN + "42 · ").contains(TITLE);
        assertThat(ReminderMail.logSafeSubject(en)).isEqualTo(ReminderMail.logSubject(p));   // günlük satırı her zaman TR konuyla
        // Takım hatırlatması — başlığı "Kişisel hatırlatma #" ile başlasa bile konusu kişisel öneke DÜŞMEZ, aynen kalır
        ReminderMail.Info team = new ReminderMail.Info("PRE", 7L, "Kişisel hatırlatma #42 · taklit", null, null, null, "NONE",
                false, "01.03.2027 09:00", 3, "Takım", false, 0, 0, "");
        String ts = ReminderMail.subject(team, false);
        assertThat(ts).doesNotStartWith(ReminderMail.PERSONAL_SUBJECT_TR).doesNotStartWith(ReminderMail.PERSONAL_SUBJECT_EN);
        assertThat(ReminderMail.logSafeSubject(ts)).isEqualTo(ts);
        assertThat(ReminderMail.logSubject(team)).isEqualTo(ts);
        // Diğer konular aynen; null güvenli; kimlik rakamları sınırlı (uzun rakam dizisi kesilir, sonsuz tarama yok)
        assertThat(ReminderMail.logSafeSubject("[SiteMonitor YÜKSEK] x — DNS")).isEqualTo("[SiteMonitor YÜKSEK] x — DNS");
        assertThat(ReminderMail.logSafeSubject(null)).isNull();
        assertThat(ReminderMail.logSafeSubject(ReminderMail.PERSONAL_SUBJECT_TR + "1".repeat(40) + " · x"))
                .isEqualTo(ReminderMail.PERSONAL_SUBJECT_TR + "1".repeat(19));
        // Her tür için kişisel konu önekli
        for (String k : List.of("PRE", "DUE", "VALIDITY")) {
            assertThat(ReminderMail.subject(personal(k, 0), false)).startsWith(ReminderMail.PERSONAL_SUBJECT_TR + "42 · ");
        }
    }

    @Test
    @DisplayName("e-posta kapalı: \"Email devre dışı … KONU=\" satırı başlığı yazmaz (yalnız #id)")
    void disabledLogLineHasNoTitle() {
        when(settingsService.getOrDefaults()).thenReturn(settings(false));
        String subject = ReminderMail.subject(personal("DUE", 0), false);
        String r = service.sendHtml(new String[]{"sahip@example.com"}, null, subject, "<p>x</p>", "x", null, false, null);
        assertThat(r).isEqualTo("SKIPPED_DISABLED");
        assertThat(appender.list).anyMatch(e -> e.getFormattedMessage().contains("KONU=" + ReminderMail.PERSONAL_SUBJECT_TR + "42"));
        assertNoTitleInLogs();
    }

    @Test
    @DisplayName("421 → başarılı yeniden deneme: sonuç kişisel postanın kendi satırına yazılır; başlıklı konuyla hiç sorgu yok, "
            + "TRACE dahil hiçbir günlük satırı başlığı taşımaz")
    void retryWriteBackHitsOwnRowAndNeverLogsTitle() throws Exception {
        when(settingsService.getOrDefaults()).thenReturn(settings(true));
        JavaMailSenderImpl spySender = spy(new JavaMailSenderImpl());
        doThrow(new MailSendException("421 4.4.2 Try again later")).doNothing().when(spySender).send(any(MimeMessage.class));
        when(smtpMailService.currentSender()).thenReturn(spySender);
        ScheduledExecutorService inline = mock(ScheduledExecutorService.class);
        when(inline.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(inv -> { ((Runnable) inv.getArgument(0)).run(); return null; });
        ReflectionTestUtils.setField(service, "mailRetryExecutor", inline);

        ReminderMail.Info p = personal("OVERDUE", -3);
        String logSubject = ReminderMail.logSubject(p);
        NotificationLog own = new NotificationLog();
        own.setId(11L);
        own.setSubject(logSubject);
        own.setRecipientEmail("sahip@example.com");
        own.setEmailStatus("QUEUED_RETRY: 421");
        NotificationLog team = new NotificationLog();   // takım satırı (adressiz alıcı — eski kuralda yedek olurdu)
        team.setId(12L);
        team.setRecipientEmail("Takım A");
        team.setEmailStatus("QUEUED_RETRY: 421");
        when(notificationLogRepo.findTop20BySubjectAndEmailStatusStartingWithOrderByIdDesc(anyString(), anyString()))
                .thenReturn(List.of(team));
        when(notificationLogRepo.findTop20BySubjectAndEmailStatusStartingWithOrderByIdDesc(logSubject, "QUEUED_RETRY"))
                .thenReturn(List.of(own));
        when(notificationLogRepo.findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(anyString(), anyString()))
                .thenReturn(Optional.of(team));

        String r = service.sendHtml(new String[]{"sahip@example.com"}, null, ReminderMail.subject(p, false), "<p>x</p>", "x",
                null, false, null);

        assertThat(r).startsWith("QUEUED_RETRY");
        assertThat(own.getEmailStatus()).isEqualTo("SENT");
        assertThat(team.getEmailStatus()).as("takım satırına yazılmaz").startsWith("QUEUED_RETRY");
        verify(notificationLogRepo).save(own);
        verify(notificationLogRepo, never()).save(team);
        verify(notificationLogRepo, never()).findTop20BySubjectAndEmailStatusStartingWithOrderByIdDesc(
                argThat(s -> s != null && s.contains(TITLE)), anyString());
        verify(notificationLogRepo, never()).findTopBySubjectAndEmailStatusStartingWithOrderByIdDesc(
                argThat(s -> s != null && s.contains(TITLE)), anyString());
        assertThat(appender.list).anyMatch(e -> e.getLevel() == Level.TRACE && e.getFormattedMessage().contains("konu=" + logSubject));
        assertNoTitleInLogs();
    }

    @Test
    @DisplayName("canlılık damgası ve 'başka yerde uzlaştırma' sorgusu da başlıksız konuyla eşler; eşleşmeme uyarısı başlık yazmaz")
    void lookupsUseLogSafeSubject() throws Exception {
        ReminderMail.Info p = personal("PRE", 3);
        MimeMessage msg = new MimeMessage(Session.getInstance(new Properties()));
        msg.setSubject(ReminderMail.subject(p, false), "UTF-8");
        msg.setRecipients(jakarta.mail.Message.RecipientType.TO, "sahip@example.com");
        NotificationLog other = new NotificationLog();   // aynı konulu, BAŞKA alıcılı satır → eşleşmeme uyarısı
        other.setRecipientEmail("baska@example.com");
        other.setEmailStatus("QUEUED_RETRY: 421");
        when(notificationLogRepo.findTop20BySubjectAndEmailStatusStartingWithOrderByIdDesc(anyString(), anyString()))
                .thenReturn(List.of(other));

        assertThat(service.resentElsewhere(msg)).isFalse();
        service.writeBackRetryStatus(msg, "SENT");

        verify(notificationLogRepo, never()).findTop20BySubjectAndEmailStatusStartingWithOrderByIdDesc(
                argThat(s -> s != null && s.contains(TITLE)), anyString());
        verify(notificationLogRepo, never()).save(other);
        assertThat(appender.list).anyMatch(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains(ReminderMail.logSubject(p)));
        assertNoTitleInLogs();
        assertThat(EmailNotificationService.logSafeSubject(msg.getSubject())).isEqualTo(ReminderMail.logSubject(p));
    }
}
