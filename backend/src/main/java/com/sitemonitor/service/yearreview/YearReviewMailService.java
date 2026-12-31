package com.sitemonitor.service.yearreview;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.BrandMailAssets;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.evalstate.EvalStateSql;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.mail.YearReviewMail;
import com.sitemonitor.util.Msg;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Yıl Özeti duyuru postası — {@code .eml} dosyası (Outlook'ta açılıp alıcılar elle seçilir) ve "kendime test gönder".
 * Toplu gönderim YOK (ürün kararı): duyuruyu global yönetici kendi posta istemcisinden gönderir.
 *
 * <p>Test gönderimi oturum kullanıcısının e-posta adresine tek posta atar; adres yoksa 409 {@code NO_EMAIL};
 * kişi başına dakikada {@link #TEST_PER_MINUTE} (pod belleği — yük sınırı); her deneme bir {@code notification_logs}
 * satırı bırakır (tetikleyici {@link #TRIGGER}).
 */
@Slf4j
@Service
public class YearReviewMailService {

    public static final String TRIGGER = "YEAR_REVIEW_TEST";
    public static final int TEST_PER_MINUTE = 3;
    private static final long WINDOW_MS = 60_000L;
    private static final int LIMITER_MAX_KEYS = 2_000;
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final YearReviewService reviews;
    private final EmailNotificationService email;
    private final NotificationLogRepository logs;
    private final AppSettingsService settings;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Map<String, Deque<Long>> testCalls = new ConcurrentHashMap<>();

    @Autowired
    public YearReviewMailService(YearReviewService reviews, EmailNotificationService email,
                                 NotificationLogRepository logs, AppSettingsService settings, JdbcTemplate jdbc) {
        this(reviews, email, logs, settings, jdbc, Clock.systemUTC());
    }

    YearReviewMailService(YearReviewService reviews, EmailNotificationService email, NotificationLogRepository logs,
                          AppSettingsService settings, JdbcTemplate jdbc, Clock clock) {
        this.reviews = reviews;
        this.email = email;
        this.logs = logs;
        this.settings = settings;
        this.jdbc = jdbc == null ? null : EvalStateSql.withQueryTimeout(jdbc, 10);
        this.clock = clock;
    }

    /** Postayı kurar (sayfa ile aynı veri). */
    public MailDoc.Mail compose(int year, String lang) {
        Map<String, Object> data = reviews.get(year, false, lang);
        return YearReviewMail.build(data, lang, baseUrl());
    }

    /** {@code .eml} baytları — gönderilmemiş taslak ({@code X-Unsent: 1}), marka logosu CID olarak gömülü. */
    public byte[] eml(int year, String lang) {
        MailDoc.Mail mail = compose(year, lang);
        try {
            MimeMessage msg = new MimeMessage(Session.getInstance(new Properties()));
            MimeMessageHelper helper = new MimeMessageHelper(msg, true, "UTF-8");
            helper.setSubject(YearReviewMail.subject(year, lang));
            String from = email == null ? null : email.fromAddress();
            if (from != null && from.contains("@")) {
                try {
                    helper.setFrom(from);
                } catch (Exception ignored) {
                    // Gönderen biçimi okunamazsa taslak göndericisiz kalır — Outlook kendi hesabını koyar.
                }
            }
            helper.setText(mail.text(), mail.html());
            BrandMailAssets.addInline(helper, mail.html(), "ok");
            msg.setHeader("X-Unsent", "1");
            msg.saveChanges();
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            msg.writeTo(out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("Yıl özeti e-posta dosyası hazırlanamadı: " + e.getClass().getSimpleName(), e);
        }
    }

    /** Test gönderiminin sonucu: hedef adres + posta servisinin durum metni. */
    public record TestResult(String to, String status) {
        public boolean delivered() {
            return status != null && (status.startsWith("SENT") || status.startsWith("QUEUED"));
        }
    }

    /** Kişi başına dakikada {@link #TEST_PER_MINUTE} sınırı aşıldıysa kalan saniye; aşılmadıysa 0 (ve sayılır). */
    long acquireTest(String username) {
        long now = clock.millis();
        String key = username == null ? "" : username.trim().toLowerCase(java.util.Locale.ROOT);
        if (testCalls.size() > LIMITER_MAX_KEYS) {
            testCalls.entrySet().removeIf(en -> {
                synchronized (en.getValue()) {
                    Long last = en.getValue().peekLast();
                    return last == null || now - last >= WINDOW_MS;
                }
            });
        }
        Deque<Long> q = testCalls.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() >= WINDOW_MS) q.pollFirst();
            if (q.size() >= TEST_PER_MINUTE) {
                long wait = WINDOW_MS - (now - q.peekFirst());
                return Math.max(1, (wait + 999) / 1000);
            }
            q.addLast(now);
            return 0;
        }
    }

    /** Sınır aşıldığında fırlatılır (429). */
    public static final class RateLimitedException extends RuntimeException {
        private final long retryAfterSeconds;
        public RateLimitedException(long s) {
            super("rate limited");
            this.retryAfterSeconds = s;
        }
        public long retryAfterSeconds() { return retryAfterSeconds; }
    }

    /**
     * Oturum kullanıcısına test postası. Adres yok → 409 {@code NO_EMAIL} (sayılmaz); sınır → {@link RateLimitedException}.
     */
    public TestResult sendTest(int year, String lang, String username, String displayName) {
        String to = emailOf(username);
        if (to == null) {
            throw new CodedConflictException("NO_EMAIL", Msg.t(
                    "Hesabınızda e-posta adresi yok; test postası gönderilemedi. Adresinizi profilinize ekletin.",
                    "Your account has no e-mail address, so the test e-mail could not be sent. Ask for it to be added to your profile."));
        }
        long wait = acquireTest(username);
        if (wait > 0) throw new RateLimitedException(wait);
        String subject = YearReviewMail.subject(year, lang);
        String status;
        try {
            MailDoc.Mail mail = compose(year, lang);
            status = email.sendHtml(new String[]{to}, null, subject, mail.html(), mail.text(), null, false, null);
        } catch (RuntimeException e) {
            status = "FAILED: " + e.getClass().getSimpleName();
            log.warn("[YIL-ÖZETİ] Test postası hazırlanamadı/gönderilemedi: {}", e.getClass().getSimpleName());
        }
        saveLog(to, displayName, subject, status);
        return new TestResult(to, status);
    }

    private void saveLog(String to, String name, String subject, String status) {
        try {
            NotificationLog row = new NotificationLog();
            row.setAlertEventId(0L);
            row.setSentAt(ISO.format(Instant.now(clock)));
            row.setRecipientName(clip(name, 255));
            row.setRecipientEmail(to);
            row.setRecipientRole("REPORT");
            row.setSubject(clip(subject, 500));
            row.setEmailStatus(clip(status == null ? "FAILED: sonuç yok" : status, 250));
            row.setWebhookStatus("SKIPPED");
            row.setTrigger(TRIGGER);
            try {
                row.setEmailFrom(email.fromAddress());
            } catch (RuntimeException ignored) {
                // Gönderen okunamazsa boş kalır.
            }
            logs.save(row);
        } catch (RuntimeException e) {
            log.warn("[YIL-ÖZETİ] Test postası günlüğe yazılamadı: {}", e.getClass().getSimpleName());
        }
    }

    /** Oturum kullanıcısının e-posta adresi; yoksa / okunamazsa null. */
    String emailOf(String username) {
        if (username == null || username.isBlank() || jdbc == null) return null;
        try {
            List<String> rows = jdbc.queryForList(
                    "SELECT email FROM app_users WHERE LOWER(username) = LOWER(?) AND email IS NOT NULL",
                    String.class, username.trim());
            for (String e : rows) {
                if (e != null && e.contains("@") && !e.isBlank()) return e.trim();
            }
            return null;
        } catch (RuntimeException e) {
            log.warn("[YIL-ÖZETİ] Kullanıcı e-postası okunamadı: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    String baseUrl() {
        try {
            return settings == null ? "" : settings.getString("site.monitor.app.base-url", "");
        } catch (RuntimeException e) {
            return "";
        }
    }

    static String clip(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + "…";
    }

    /** Dosya adı (indirme). */
    public static String emlFileName(int year, String lang) {
        return (YearReviewMail.subject(year, lang).toLowerCase(java.util.Locale.ROOT).contains("year")
                ? "site-monitor-year-in-review-" : "site-monitor-yil-ozeti-") + year + ".eml";
    }

    /** Durum metninin istemciye giden sınıfı (ham SMTP metni dönmez). */
    public static Map<String, Object> resultMap(TestResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        String s = r.status() == null ? "" : r.status();
        String cls = s.startsWith("SENT") ? "sent"
                : s.startsWith("QUEUED") ? "queued"
                : s.startsWith("SKIPPED") ? "skipped" : "failed";
        m.put("result", cls);
        m.put("to", r.to());
        return m;
    }
}
